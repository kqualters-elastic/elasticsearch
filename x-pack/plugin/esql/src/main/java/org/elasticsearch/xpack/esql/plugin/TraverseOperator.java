/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.plugin;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.ExceptionsHelper;
import org.elasticsearch.xpack.esql.EsqlIllegalArgumentException;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.support.SubscribableListener;
import org.elasticsearch.common.util.BigArrays;
import org.elasticsearch.common.util.BytesRefHash;
import org.elasticsearch.compute.data.Block;
import org.elasticsearch.compute.data.BooleanBlock;
import org.elasticsearch.compute.data.BytesRefBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.expression.ExpressionEvaluator;
import org.elasticsearch.compute.operator.DriverContext;
import org.elasticsearch.compute.operator.IsBlockedResult;
import org.elasticsearch.compute.operator.Operator;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.Releasables;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.xpack.esql.core.expression.Attribute;
import org.elasticsearch.xpack.esql.plan.logical.EsRelation;
import org.elasticsearch.xpack.esql.planner.PlannerSettings;
import org.elasticsearch.xpack.esql.session.Configuration;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinator-side operator that implements the iterative {@code TRAVERSE} loop.
 *
 * <p>State machine:
 * <pre>
 *   COLLECTING  (accepts seed pages from the child operator)
 *     → finish() called → seeds processed → ITERATING or DRAINING
 *   ITERATING   (blocked on async shard fan-out via TraverseService; one hop per depth)
 *     → frontier empty or maxDepth reached → DRAINING
 *   DRAINING    (emits buffered result pages with synthetic columns appended)
 *     → output queue empty → DONE
 * </pre>
 *
 * <p>Thread safety: the driver thread calls all {@link Operator} methods.  The async
 * callback from {@link TraverseService#iterateAsync} runs on a search-executor thread.
 * Shared state is limited to:
 * <ul>
 *   <li>{@link #asyncResultBuffer} — raw pages deposited by the callback, drained on the
 *       driver thread after the iteration future completes</li>
 *   <li>{@link #iterFuture} — volatile {@link SubscribableListener} completed by the callback</li>
 *   <li>{@link #iterationError} — volatile error reference set by the callback</li>
 * </ul>
 * All other mutable state is accessed only on the driver thread.
 */
public class TraverseOperator implements Operator {

    private enum State {
        COLLECTING,
        ITERATING,
        DRAINING,
        DONE
    }

    // -------------------------------------------------------------------------
    // Factory
    // -------------------------------------------------------------------------

    /**
     * Factory for {@link TraverseOperator}.
     *
     * @param sourceChannel     channel of {@code sourceField} in seed/input pages (child layout)
     * @param targetChannel     channel of {@code targetField} in seed/input pages (child layout)
     * @param iterSourceChannel channel of {@code sourceField} in iteration-result pages
     *                          ({@code esRelation.output()} order)
     * @param iterTargetChannel channel of {@code targetField} in iteration-result pages
     *                          ({@code esRelation.output()} order)
     */
    public record Factory(
        TraverseService traverseService,
        String sessionId,
        String clusterAlias,
        CancellableTask parentTask,
        EsqlFlags flags,
        Configuration configuration,
        List<EsRelation> esRelations,
        Attribute sourceFieldAttr,
        Attribute targetFieldAttr,
        int sourceChannel,
        int targetChannel,
        int iterSourceChannel,
        int iterTargetChannel,
        @Nullable ExpressionEvaluator.Factory seedFilterFactory,
        int maxDepth,
        boolean emitDepth,
        boolean emitPath,
        int maxFrontierSize
    ) implements OperatorFactory {

        @Override
        public Operator get(DriverContext driverContext) {
            ExpressionEvaluator seedFilterEval = seedFilterFactory != null ? seedFilterFactory.get(driverContext) : null;
            return new TraverseOperator(
                traverseService,
                sessionId,
                clusterAlias,
                parentTask,
                flags,
                configuration,
                esRelations,
                sourceFieldAttr,
                targetFieldAttr,
                sourceChannel,
                targetChannel,
                iterSourceChannel,
                iterTargetChannel,
                seedFilterEval,
                maxDepth,
                emitDepth,
                emitPath,
                maxFrontierSize,
                driverContext
            );
        }

        @Override
        public String describe() {
            return "TraverseOperator[sourceField="
                + sourceFieldAttr.name()
                + " targetField="
                + targetFieldAttr.name()
                + " maxDepth="
                + maxDepth
                + "]";
        }
    }

    // -------------------------------------------------------------------------
    // Fields
    // -------------------------------------------------------------------------

    private final TraverseService traverseService;
    private final String sessionId;
    private final String clusterAlias;
    private final CancellableTask parentTask;
    private final EsqlFlags flags;
    private final Configuration configuration;
    private final List<EsRelation> esRelations;
    private final Attribute sourceFieldAttr;
    private final Attribute targetFieldAttr;
    private final int sourceChannel;
    private final int targetChannel;
    private final int iterSourceChannel;
    private final int iterTargetChannel;
    @Nullable
    private final ExpressionEvaluator seedFilterEvaluator;
    private final int maxDepth;
    private final boolean emitDepth;
    private final boolean emitPath;
    private final int maxFrontierSize;
    private final DriverContext driverContext;

    // --- mutable state (driver thread only, unless noted) ---

    private State state = State.COLLECTING;

    /** Depth of the most recently completed iteration (0 = seeds, 1 = first hop, …). */
    private int currentDepth = 0;

    /** Seed pages collected during the COLLECTING phase. */
    private final List<Page> seedPages = new ArrayList<>();

    /** Cycle-detection set. {@code visited.add(v) >= 0} means v is newly discovered. */
    private final BytesRefHash visited;

    /** Values of {@code targetField} that form the frontier for the next hop. */
    private List<BytesRef> frontier = new ArrayList<>();

    /** Annotated output pages ready to be emitted downstream. */
    private final ArrayDeque<Page> outputQueue = new ArrayDeque<>();

    /**
     * Maps each discovered {@code targetField} value to the full traversal path ending
     * at that node (in order from the seed). {@code null} when {@code emitPath == false}.
     */
    @Nullable
    private final Map<BytesRef, BytesRef[]> pathMap;

    // --- async coordination (shared between driver and callback thread) ---

    /**
     * Raw result pages deposited by the async callback; drained on the driver thread
     * in {@link #processAsyncResults()}.
     */
    private final ConcurrentLinkedQueue<Page> asyncResultBuffer = new ConcurrentLinkedQueue<>();

    /**
     * Completed by the async callback once all iteration result pages have been deposited
     * into {@link #asyncResultBuffer}.  A new listener is created for each iteration.
     */
    private volatile SubscribableListener<Void> iterFuture;

    /**
     * First error captured by the async callback.  Inspected in {@link #getOutput()}.
     */
    private volatile Exception iterationError;

    /**
     * Set to {@code true} by {@link #onIterationFailure} so that concurrent
     * {@link #onIterationResult} callbacks release their pages immediately instead of
     * buffering them, closing the window where a page deposited after the failure-path
     * drain of {@link #asyncResultBuffer} would otherwise leak.  The definitive cleanup
     * is the drain performed in {@code fireNextIteration}'s {@code onAllComplete} runnable
     * once all per-relation callbacks have returned.
     */
    private volatile boolean iterationFailed = false;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    TraverseOperator(
        TraverseService traverseService,
        String sessionId,
        String clusterAlias,
        CancellableTask parentTask,
        EsqlFlags flags,
        Configuration configuration,
        List<EsRelation> esRelations,
        Attribute sourceFieldAttr,
        Attribute targetFieldAttr,
        int sourceChannel,
        int targetChannel,
        int iterSourceChannel,
        int iterTargetChannel,
        @Nullable ExpressionEvaluator seedFilterEvaluator,
        int maxDepth,
        boolean emitDepth,
        boolean emitPath,
        int maxFrontierSize,
        DriverContext driverContext
    ) {
        this.traverseService = traverseService;
        this.sessionId = sessionId;
        this.clusterAlias = clusterAlias;
        this.parentTask = parentTask;
        this.flags = flags;
        this.configuration = configuration;
        this.esRelations = esRelations;
        this.sourceFieldAttr = sourceFieldAttr;
        this.targetFieldAttr = targetFieldAttr;
        this.sourceChannel = sourceChannel;
        this.targetChannel = targetChannel;
        this.iterSourceChannel = iterSourceChannel;
        this.iterTargetChannel = iterTargetChannel;
        this.seedFilterEvaluator = seedFilterEvaluator;
        this.maxDepth = maxDepth;
        this.emitDepth = emitDepth;
        this.emitPath = emitPath;
        this.maxFrontierSize = maxFrontierSize;
        this.driverContext = driverContext;
        this.visited = new BytesRefHash(16, BigArrays.NON_RECYCLING_INSTANCE);
        this.pathMap = emitPath ? new HashMap<>() : null;
    }

    // -------------------------------------------------------------------------
    // Operator interface
    // -------------------------------------------------------------------------

    @Override
    public boolean needsInput() {
        return state == State.COLLECTING;
    }

    @Override
    public void addInput(Page page) {
        assert state == State.COLLECTING;
        seedPages.add(page);
    }

    @Override
    public void finish() {
        if (state != State.COLLECTING) {
            return;
        }
        for (Page raw : seedPages) {
            Page filtered = applySeedFilter(raw);
            if (filtered == null) {
                continue;
            }
            if (filtered.getPositionCount() == 0) {
                filtered.releaseBlocks();
                continue;
            }
            extractAndEmitSeeds(filtered);
        }
        seedPages.clear();

        if (frontier.isEmpty() || maxDepth == 0) {
            state = State.DRAINING;
        } else {
            state = State.ITERATING;
            fireNextIteration();
        }
    }

    @Override
    public boolean isFinished() {
        return state == State.DONE;
    }

    @Override
    public IsBlockedResult isBlocked() {
        // If there are pages ready to emit, never block the driver
        if (outputQueue.isEmpty() == false) {
            return Operator.NOT_BLOCKED;
        }
        if (state == State.ITERATING) {
            SubscribableListener<Void> future = iterFuture;
            if (future != null && future.isDone() == false) {
                return new IsBlockedResult(future, "traverse-iteration");
            }
        }
        return Operator.NOT_BLOCKED;
    }

    @Override
    public Page getOutput() {
        Exception err = iterationError;
        if (err != null) {
            throw ExceptionsHelper.convertToRuntime(err);
        }

        // If the current iteration just completed, drain its results on the driver thread
        if (state == State.ITERATING) {
            SubscribableListener<Void> future = iterFuture;
            if (future != null && future.isDone()) {
                processAsyncResults();
            }
        }

        Page result = outputQueue.poll();
        if (result == null && state == State.DRAINING) {
            state = State.DONE;
        }
        return result;
    }

    @Override
    public boolean canProduceMoreDataWithoutExtraInput() {
        return outputQueue.isEmpty() == false;
    }

    @Override
    public void close() {
        Releasables.closeExpectNoException(() -> { if (seedFilterEvaluator != null) seedFilterEvaluator.close(); }, visited, () -> {
            for (Page p : seedPages) {
                p.releaseBlocks();
            }
            seedPages.clear();
        }, () -> {
            Page p;
            while ((p = outputQueue.poll()) != null) {
                p.releaseBlocks();
            }
        }, () -> {
            Page p;
            while ((p = asyncResultBuffer.poll()) != null) {
                p.releaseBlocks();
            }
        });
    }

    // -------------------------------------------------------------------------
    // Seed processing
    // -------------------------------------------------------------------------

    /**
     * Applies {@link #seedFilterEvaluator} to {@code page}.
     * Returns the (possibly filtered) page, which the caller must release.
     * Returns {@code null} if the filter eliminates all rows (the page has been released).
     * Returns the original page unchanged when there is no filter.
     */
    @Nullable
    private Page applySeedFilter(Page page) {
        if (seedFilterEvaluator == null) {
            return page;
        }
        int rowCount = 0;
        int[] positions = new int[page.getPositionCount()];
        try (BooleanBlock test = (BooleanBlock) seedFilterEvaluator.eval(page)) {
            for (int p = 0; p < page.getPositionCount(); p++) {
                if (test.isNull(p) || test.getValueCount(p) != 1) {
                    continue;
                }
                if (test.getBoolean(test.getFirstValueIndex(p))) {
                    positions[rowCount++] = p;
                }
            }
        }
        if (rowCount == 0) {
            page.releaseBlocks();
            return null;
        }
        if (rowCount == page.getPositionCount()) {
            return page;
        }
        Page filtered = page.filter(false, Arrays.copyOf(positions, rowCount));
        page.releaseBlocks();
        return filtered;
    }

    /**
     * Emits the seed page at depth 0, extracting {@code targetField} values into
     * the initial {@link #frontier} and {@link #visited}.  Takes ownership of {@code page}.
     */
    private void extractAndEmitSeeds(Page page) {
        BytesRefBlock targetBlock = page.getBlock(targetChannel);
        BytesRef scratch = new BytesRef();
        int n = page.getPositionCount();

        for (int i = 0; i < n; i++) {
            if (targetBlock.isNull(i) || targetBlock.getValueCount(i) == 0) {
                continue;
            }
            BytesRef val = BytesRef.deepCopyOf(targetBlock.getBytesRef(targetBlock.getFirstValueIndex(i), scratch));
            if (visited.add(val) >= 0) {
                frontier.add(val);
                if (pathMap != null) {
                    pathMap.put(val, new BytesRef[] { val });
                }
            }
        }

        if (frontier.size() > maxFrontierSize) {
            // Do not release the page here: finish() still owns it via seedPages, and close()
            // will release it when the exception propagates out of finish().
            throw new EsqlIllegalArgumentException(
                "TRAVERSE seed frontier size [{}] exceeds the cluster limit [{}]; raise [{}] to allow wider traversals",
                frontier.size(),
                maxFrontierSize,
                PlannerSettings.TRAVERSE_MAX_FRONTIER_SIZE.getKey()
            );
        }

        outputQueue.add(annotateSeedPage(page, n));
    }

    // -------------------------------------------------------------------------
    // Page annotation helpers
    // -------------------------------------------------------------------------

    /**
     * Annotates a seed page (depth 0) with optional synthetic columns.
     * The path for a seed row is {@code [targetField_value]}.
     * Takes ownership of {@code page}; returns the annotated page.
     */
    private Page annotateSeedPage(Page page, int n) {
        if (emitDepth == false && emitPath == false) {
            return page;
        }
        Page result = page;
        if (emitDepth) {
            Block depthBlock = driverContext.blockFactory().newConstantIntBlockWith(0, n);
            result = result.appendBlock(depthBlock);
            // result owns depthBlock; do not close it separately
        }
        if (emitPath) {
            Block pathBlock = buildSeedPathBlock(page, n);
            result = result.appendBlock(pathBlock);
            // result owns pathBlock; do not close it separately
        }
        return result;
    }

    /**
     * Annotates an iteration result page (depth {@code depth}) with optional synthetic columns.
     * The path for a row is {@code pathMap[sourceField] + [targetField]}.
     * Takes ownership of {@code page}; returns the annotated page.
     */
    private Page annotateIterPage(Page page, int depth) {
        if (emitDepth == false && emitPath == false) {
            return page;
        }
        int n = page.getPositionCount();
        Page result = page;
        if (emitDepth) {
            Block depthBlock = driverContext.blockFactory().newConstantIntBlockWith(depth, n);
            result = result.appendBlock(depthBlock);
            // result owns depthBlock; do not close it separately
        }
        if (emitPath) {
            // Build path block from the original page channels (before synthetic columns)
            Block pathBlock = buildIterPathBlock(page, n);
            result = result.appendBlock(pathBlock);
            // result owns pathBlock; do not close it separately
        }
        return result;
    }

    /**
     * Builds the path block for a seed page: each row's path is {@code [targetField_value]}.
     */
    private Block buildSeedPathBlock(Page page, int n) {
        BytesRefBlock tgtBlock = page.getBlock(targetChannel);
        BytesRef scratch = new BytesRef();
        try (BytesRefBlock.Builder builder = driverContext.blockFactory().newBytesRefBlockBuilder(n)) {
            for (int i = 0; i < n; i++) {
                if (tgtBlock.isNull(i)) {
                    builder.appendNull();
                    continue;
                }
                BytesRef val = tgtBlock.getBytesRef(tgtBlock.getFirstValueIndex(i), scratch);
                builder.beginPositionEntry();
                builder.appendBytesRef(val);
                builder.endPositionEntry();
            }
            return builder.build();
        }
    }

    /**
     * Builds the path block for an iteration result page.
     * For each row: path = {@code pathMap.get(sourceField)} + {@code [targetField]}.
     */
    private Block buildIterPathBlock(Page page, int n) {
        BytesRefBlock srcBlock = page.getBlock(iterSourceChannel);
        BytesRefBlock tgtBlock = page.getBlock(iterTargetChannel);
        BytesRef scratch = new BytesRef();
        try (BytesRefBlock.Builder builder = driverContext.blockFactory().newBytesRefBlockBuilder(n)) {
            for (int i = 0; i < n; i++) {
                if (srcBlock.isNull(i) || tgtBlock.isNull(i)) {
                    builder.appendNull();
                    continue;
                }
                BytesRef srcVal = srcBlock.getBytesRef(srcBlock.getFirstValueIndex(i), scratch);
                BytesRef tgtVal = tgtBlock.getBytesRef(tgtBlock.getFirstValueIndex(i), new BytesRef());
                BytesRef[] parentPath = pathMap != null ? pathMap.get(srcVal) : null;
                builder.beginPositionEntry();
                if (parentPath != null) {
                    for (BytesRef step : parentPath) {
                        builder.appendBytesRef(step);
                    }
                }
                builder.appendBytesRef(tgtVal);
                builder.endPositionEntry();
            }
            return builder.build();
        }
    }

    // -------------------------------------------------------------------------
    // Async iteration
    // -------------------------------------------------------------------------

    /**
     * Fires the next traversal hop asynchronously.  Must only be called on the driver thread
     * in the ITERATING state.  Increments {@link #currentDepth} and starts a new
     * {@link #iterFuture}.
     */
    private void fireNextIteration() {
        currentDepth++;
        iterFuture = new SubscribableListener<>();
        driverContext.addAsyncAction();

        AtomicInteger remaining = new AtomicInteger(esRelations.size());
        Runnable onAllComplete = () -> {
            if (remaining.decrementAndGet() == 0) {
                // Definitive drain: at this point every per-relation callback has returned,
                // so no further pages can be added to asyncResultBuffer. Any page that slipped
                // through the narrow window between iterationFailed being set and the eager
                // drain in onIterationFailure is caught here.
                if (iterationFailed) {
                    Page p;
                    while ((p = asyncResultBuffer.poll()) != null) {
                        p.releaseBlocks();
                    }
                }
                driverContext.removeAsyncAction();
                iterFuture.onResponse(null);
            }
        };

        for (EsRelation esRelation : esRelations) {
            traverseService.iterateAsync(
                sessionId,
                clusterAlias,
                parentTask,
                flags,
                configuration,
                esRelation,
                sourceFieldAttr,
                targetFieldAttr,
                frontier,
                ActionListener.runAfter(ActionListener.wrap(this::onIterationResult, this::onIterationFailure), onAllComplete)
            );
        }
    }

    /**
     * Called on a search-executor thread when an iteration completes successfully.
     * Deposits raw pages into {@link #asyncResultBuffer}; cycle detection and annotation
     * are deferred to the driver thread in {@link #processAsyncResults()}.
     * If a sibling relation has already failed ({@link #iterationFailed} is set), pages
     * are released immediately rather than buffered to avoid leaking memory.
     */
    private void onIterationResult(List<Page> pages) {
        for (Page page : pages) {
            if (page.getPositionCount() > 0) {
                if (iterationFailed) {
                    page.releaseBlocks();
                } else {
                    page.allowPassingToDifferentDriver();
                    asyncResultBuffer.add(page);
                }
            } else {
                page.releaseBlocks();
            }
        }
    }

    /**
     * Called on a search-executor thread when an iteration fails.
     * Sets {@link #iterationFailed} so concurrent {@link #onIterationResult} callbacks
     * skip buffering, then eagerly drains any pages already in {@link #asyncResultBuffer}.
     * A definitive drain also runs in {@code fireNextIteration}'s {@code onAllComplete}
     * once all per-relation callbacks have returned, catching any page that slipped through
     * the narrow window between the flag write and this drain.
     */
    private void onIterationFailure(Exception e) {
        iterationFailed = true;
        iterationError = e;
        Page p;
        while ((p = asyncResultBuffer.poll()) != null) {
            p.releaseBlocks();
        }
    }

    /**
     * Called on the driver thread after {@link #iterFuture} completes.
     * Drains {@link #asyncResultBuffer}, performs cycle detection, annotates pages,
     * updates {@link #frontier}, and either fires the next iteration or transitions
     * to {@link State#DRAINING}.
     */
    private void processAsyncResults() {
        List<BytesRef> nextFrontier = new ArrayList<>();
        BytesRef scratch = new BytesRef();

        Page raw;
        while ((raw = asyncResultBuffer.poll()) != null) {
            int n = raw.getPositionCount();
            BytesRefBlock tgtBlock = raw.getBlock(iterTargetChannel);
            BytesRefBlock srcBlock = raw.getBlock(iterSourceChannel);

            int[] keepPositions = new int[n];
            int keepCount = 0;

            for (int i = 0; i < n; i++) {
                if (tgtBlock.isNull(i) || tgtBlock.getValueCount(i) == 0) {
                    continue;
                }
                BytesRef tgt = BytesRef.deepCopyOf(tgtBlock.getBytesRef(tgtBlock.getFirstValueIndex(i), scratch));
                if (visited.add(tgt) >= 0) {
                    // Newly discovered node
                    keepPositions[keepCount++] = i;
                    nextFrontier.add(tgt);

                    if (pathMap != null) {
                        BytesRef src = srcBlock.isNull(i)
                            ? null
                            : BytesRef.deepCopyOf(srcBlock.getBytesRef(srcBlock.getFirstValueIndex(i), scratch));
                        BytesRef[] parentPath = src != null ? pathMap.get(src) : null;
                        int pLen = parentPath != null ? parentPath.length : 0;
                        BytesRef[] newPath = new BytesRef[pLen + 1];
                        if (pLen > 0) {
                            System.arraycopy(parentPath, 0, newPath, 0, pLen);
                        }
                        newPath[pLen] = tgt;
                        pathMap.put(tgt, newPath);
                    }
                }
            }

            if (keepCount == 0) {
                raw.releaseBlocks();
                continue;
            }

            Page kept = keepCount == n ? raw : raw.filter(false, Arrays.copyOf(keepPositions, keepCount));
            if (keepCount < n) {
                raw.releaseBlocks();
            }
            outputQueue.add(annotateIterPage(kept, currentDepth));
        }

        if (nextFrontier.size() > maxFrontierSize) {
            throw new EsqlIllegalArgumentException(
                "TRAVERSE frontier at depth [{}] contains [{}] nodes, exceeding the cluster limit [{}]; raise [{}] to allow wider traversals",
                currentDepth,
                nextFrontier.size(),
                maxFrontierSize,
                PlannerSettings.TRAVERSE_MAX_FRONTIER_SIZE.getKey()
            );
        }

        frontier = nextFrontier;
        iterFuture = null;

        if (frontier.isEmpty() || currentDepth >= maxDepth) {
            state = State.DRAINING;
        } else {
            fireNextIteration();
        }
    }
}
