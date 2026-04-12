/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.plugin;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.OriginalIndices;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.operator.IsBlockedResult;
import org.elasticsearch.compute.operator.exchange.ExchangeSource;
import org.elasticsearch.compute.operator.exchange.ExchangeSourceHandler;
import org.elasticsearch.tasks.CancellableTask;
import org.elasticsearch.transport.RemoteClusterAware;
import org.elasticsearch.xpack.esql.core.expression.Attribute;
import org.elasticsearch.xpack.esql.core.expression.Expression;
import org.elasticsearch.xpack.esql.core.expression.Literal;
import org.elasticsearch.xpack.esql.core.tree.Source;
import org.elasticsearch.xpack.esql.expression.predicate.operator.comparison.In;
import org.elasticsearch.xpack.esql.plan.logical.EsRelation;
import org.elasticsearch.xpack.esql.plan.logical.Filter;
import org.elasticsearch.xpack.esql.plan.logical.LogicalPlan;
import org.elasticsearch.xpack.esql.plan.logical.Project;
import org.elasticsearch.xpack.esql.plan.physical.ExchangeSinkExec;
import org.elasticsearch.xpack.esql.plan.physical.FragmentExec;
import org.elasticsearch.xpack.esql.plan.physical.PhysicalPlan;
import org.elasticsearch.xpack.esql.session.Configuration;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fires a single hop of a {@code TRAVERSE} traversal against all data-node shards.
 *
 * <p>Each call to {@link #iterateAsync} issues one fan-out query of the form
 * {@code WHERE sourceField IN [frontier]} against the original index.  The
 * result pages are collected asynchronously and returned to the caller once
 * the exchange source is drained.
 *
 * <p>This class lives in the {@code plugin} package so it can access
 * {@link DataNodeComputeHandler}, which is package-private.
 */
public class TraverseService {

    private final DataNodeComputeHandler dataNodeComputeHandler;
    private final org.elasticsearch.compute.operator.exchange.ExchangeService exchangeService;
    private final ComputeService computeService;
    private final Executor searchExecutor;

    TraverseService(
        DataNodeComputeHandler dataNodeComputeHandler,
        org.elasticsearch.compute.operator.exchange.ExchangeService exchangeService,
        ComputeService computeService,
        Executor searchExecutor
    ) {
        this.dataNodeComputeHandler = dataNodeComputeHandler;
        this.exchangeService = exchangeService;
        this.computeService = computeService;
        this.searchExecutor = searchExecutor;
    }

    /**
     * Asynchronously executes one traversal hop.
     *
     * <p>Builds a data-node plan of the form
     * {@code ExchangeSinkExec(FragmentExec(Filter(esRelation, In(sourceField, frontier))))}
     * and fans it out to all shards.  Once the exchange source is fully drained
     * the {@code listener} is notified with the collected pages.  The caller
     * owns all returned pages and is responsible for releasing them.
     */
    public void iterateAsync(
        String sessionId,
        String clusterAlias,
        CancellableTask parentTask,
        EsqlFlags flags,
        Configuration configuration,
        EsRelation esRelation,
        Attribute sourceFieldAttr,
        Attribute targetFieldAttr,
        List<BytesRef> frontier,
        ActionListener<List<Page>> listener
    ) {
        // Generate a unique child-session id for this iteration
        String iterSessionId = computeService.newChildSession(sessionId);

        // Build the frontier as Literal expressions for the IN predicate
        List<Expression> literals = new ArrayList<>(frontier.size());
        for (BytesRef val : frontier) {
            literals.add(new Literal(Source.EMPTY, BytesRef.deepCopyOf(val), sourceFieldAttr.dataType()));
        }
        Expression inExpr = new In(Source.EMPTY, sourceFieldAttr, literals);
        LogicalPlan filterPlan = new Filter(Source.EMPTY, esRelation, inExpr);

        // Wrap the filter in a Project that references all EsRelation output fields.
        // Without this, the data-node local physical optimizer (InsertFieldExtraction) only
        // extracts sourceField (referenced by the filter condition) and ignores targetField
        // and all other fields.  The Project makes every EsRelation field appear as a
        // referenced attribute, so FieldExtractExec extracts them all.  The resulting pages
        // therefore have the same layout as the seed pages (EsRelation.output() order), which
        // is what iterSourceChannel / iterTargetChannel in TraverseOperator expect.
        List<Attribute> nodeOutput = esRelation.output();
        LogicalPlan projectedPlan = new Project(Source.EMPTY, filterPlan, nodeOutput);
        PhysicalPlan dataNodePlan = new ExchangeSinkExec(Source.EMPTY, nodeOutput, false, new FragmentExec(projectedPlan));

        // Resolve index info for this cluster from the EsRelation
        String effectiveAlias = clusterAlias.isEmpty() ? RemoteClusterAware.LOCAL_CLUSTER_GROUP_KEY : clusterAlias;
        List<String> originalList = esRelation.originalIndices().getOrDefault(effectiveAlias, List.of());
        OriginalIndices originalIndices = new OriginalIndices(originalList.toArray(String[]::new), SearchRequest.DEFAULT_INDICES_OPTIONS);
        Set<String> concreteIndices = new HashSet<>(esRelation.concreteIndices().getOrDefault(effectiveAlias, List.of()));

        if (concreteIndices.isEmpty()) {
            listener.onResponse(List.of());
            return;
        }

        // Set up the exchange source for this iteration
        int bufferSize = configuration.pragmas().exchangeBufferSize();
        ExchangeSourceHandler exchangeSource = new ExchangeSourceHandler(bufferSize, searchExecutor);
        exchangeService.addExchangeSourceHandler(iterSessionId, exchangeSource);

        ExchangeSource drainSource = exchangeSource.createExchangeSource();
        List<Page> collected = new ArrayList<>();

        // Both the data-node listener and the drain loop must complete before we fire the final listener
        AtomicInteger pending = new AtomicInteger(2);
        AtomicReference<Exception> firstFailure = new AtomicReference<>();

        Runnable finalizeIfDone = () -> {
            if (pending.decrementAndGet() == 0) {
                exchangeService.removeExchangeSourceHandler(iterSessionId);
                Exception err = firstFailure.get();
                if (err != null) {
                    // Release any collected pages on failure
                    for (Page p : collected) {
                        p.releaseBlocks();
                    }
                    listener.onFailure(err);
                } else {
                    listener.onResponse(collected);
                }
            }
        };

        // Data-node completion listener
        ActionListener<ComputeResponse> dataNodesListener = ActionListener.wrap(r -> finalizeIfDone.run(), e -> {
            firstFailure.compareAndSet(null, e);
            finalizeIfDone.run();
        });

        // Start computation on data nodes (DataNodeComputeHandler adds its own addEmptySink)
        dataNodeComputeHandler.startComputeOnDataNodes(
            iterSessionId,
            clusterAlias,
            parentTask,
            flags,
            configuration,
            dataNodePlan,
            concreteIndices,
            originalIndices,
            exchangeSource,
            () -> {},
            dataNodesListener
        );

        // Start async drain loop (runs concurrently with data-node computation)
        drainExchangeSource(drainSource, collected, ActionListener.wrap(unused -> {
            drainSource.finish();
            finalizeIfDone.run();
        }, e -> {
            firstFailure.compareAndSet(null, e);
            drainSource.finish();
            finalizeIfDone.run();
        }));
    }

    /**
     * Asynchronously drains all pages from {@code source} into {@code result},
     * then notifies {@code onDone}.  If {@code source.pollPage()} throws, the
     * exception is forwarded to {@code onDone.onFailure}.
     */
    private void drainExchangeSource(ExchangeSource source, List<Page> result, ActionListener<Void> onDone) {
        while (true) {
            Page page;
            try {
                page = source.pollPage();
            } catch (Exception e) {
                onDone.onFailure(e);
                return;
            }
            if (page != null) {
                // Mark blocks as safe to pass across driver boundaries
                page.allowPassingToDifferentDriver();
                result.add(page);
            } else if (source.isFinished()) {
                onDone.onResponse(null);
                return;
            } else {
                // No page yet; wait asynchronously
                IsBlockedResult blocked = source.waitForReading();
                if (blocked.listener().isDone()) {
                    continue;
                }
                blocked.listener()
                    .addListener(ActionListener.running(() -> searchExecutor.execute(() -> drainExchangeSource(source, result, onDone))));
                return;
            }
        }
    }
}
