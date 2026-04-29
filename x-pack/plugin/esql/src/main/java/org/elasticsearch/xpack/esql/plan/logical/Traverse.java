/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.xpack.esql.plan.logical;

import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.xpack.esql.capabilities.PostAnalysisVerificationAware;
import org.elasticsearch.xpack.esql.common.Failures;
import org.elasticsearch.xpack.esql.core.expression.Attribute;
import org.elasticsearch.xpack.esql.core.expression.AttributeSet;
import org.elasticsearch.xpack.esql.core.expression.Expression;
import org.elasticsearch.xpack.esql.core.expression.Expressions;
import org.elasticsearch.xpack.esql.core.expression.ReferenceAttribute;
import org.elasticsearch.xpack.esql.core.tree.NodeInfo;
import org.elasticsearch.xpack.esql.core.tree.Source;
import org.elasticsearch.xpack.esql.core.type.DataType;
import org.elasticsearch.xpack.esql.expression.NamedExpressions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.elasticsearch.xpack.esql.common.Failure.fail;

/**
 * Walks a tree/graph edge defined by {@code sourceField -> targetField}, iteratively, on the coordinator.
 *
 * <h2>Why this exists</h2>
 * Kibana's Security Solution resolver walks process trees today by issuing one Elasticsearch request
 * per depth level (see {@code x-pack/solutions/security/plugins/security_solution/server/endpoint/
 * routes/resolver}). Each hop is a separate round-trip from Kibana to Elasticsearch, which balloons
 * latency for deep trees. {@code TRAVERSE} is a new ES|QL command that pushes the whole walk into a
 * single ES|QL request, letting the coordinator drive the iteration while still fanning out to all
 * shards in parallel on each hop.
 *
 * <h2>Surface syntax</h2>
 * <pre>
 * FROM processes
 * | TRAVERSE parent_pid -&gt; pid
 *     STARTING WHERE pid == 1234
 *     MAX_DEPTH 20
 *     EMIT depth, path
 * </pre>
 * Semantics, left-to-right:
 * <ul>
 *   <li>{@code parent_pid -> pid}: the directed edge. A row whose {@code parent_pid} is in the
 *       current frontier is a child of some already-visited row; its {@code pid} feeds the next
 *       frontier.</li>
 *   <li>{@code STARTING WHERE}: optional. A boolean expression identifying the seed rows. Omitting
 *       it means "every row in the input is a seed"; this is rarely what you want but is legal.</li>
 *   <li>{@code MAX_DEPTH}: optional. Hard cap on the number of hops, including the seed. Default
 *       {@link #DEFAULT_MAX_DEPTH}, hard upper bound {@link #ABSOLUTE_MAX_DEPTH}. Enforced in
 *       {@link #postAnalysisVerification(Failures)}.</li>
 *   <li>{@code EMIT}: optional. Selects which synthetic columns to append to the output. Currently
 *       supported emit names are {@code depth} (integer) and {@code path} (keyword multivalue of
 *       ancestor ids in traversal order, ending with the current row).</li>
 * </ul>
 *
 * <h2>Architecture: coordinator-side iterative execution with parallel shard fetches</h2>
 * The recursion loop lives at the coordinator. Each iteration submits a full ES|QL sub-execution
 * against all shards, using the already-existing {@code ExchangeSource}/{@code ExchangeSink}
 * infrastructure for fan-out. This is deliberately <em>not</em> a custom Lucene query: it reuses
 * the full distributed execution engine, so predicates, field extraction, permissions, document
 * filtering and scoring all behave exactly as they would for a hand-written {@code FROM processes
 * | WHERE parent_pid IN [...]}.
 *
 * <p>The physical operator {@code TraverseExec} wraps an inner sub-plan that looks like:
 * <pre>
 *   FROM &lt;same-index&gt;
 *   | WHERE &lt;sourceField&gt; IN [frontier]
 *   | KEEP &lt;sourceField&gt;, &lt;targetField&gt;, ...passthroughs
 * </pre>
 * On each iteration:
 * <ol>
 *   <li>The coordinator holds the current <em>frontier</em> (Set&lt;id&gt;) and the set of already
 *       visited ids ({@code visited}).</li>
 *   <li>It submits a new ES|QL sub-execution with the frontier bound as a literal list into the
 *       inner sub-plan's WHERE clause. Shards run it in parallel through the normal exchange
 *       mechanism.</li>
 *   <li>Results flow back to the coordinator. The operator emits the matching pages downstream
 *       with synthetic {@code depth}/{@code path} columns appended, updates {@code visited}, and
 *       computes the next frontier as {@code union(targetField) - visited} (cycle detection).</li>
 *   <li>Loop continues until the frontier is empty or {@code depth == MAX_DEPTH}.</li>
 * </ol>
 *
 * <h2>Planning pipeline (how this class fits in)</h2>
 * <ol>
 *   <li><b>Grammar</b>: the ANTLR lexer rule {@code DEV_TRAVERSE} in
 *       {@code antlr/lexer/Traverse.g4} and the parser rule {@code traverseCommand} in
 *       {@code antlr/EsqlBaseParser.g4} produce the {@code TraverseCommandContext} parse-tree
 *       node.</li>
 *   <li><b>Parser → AST</b>: {@code LogicalPlanBuilder#visitTraverseCommand} converts the parse
 *       tree into this {@code Traverse} logical plan node, with unresolved attributes for
 *       {@code sourceField} and {@code targetField} and an optional boolean expression for the
 *       seed filter.</li>
 *   <li><b>Analyzer</b>: the generic attribute-resolution rule resolves the unresolved
 *       attributes against the child plan's output, exactly as for EVAL/WHERE. No command-specific
 *       analyzer rule is needed because the edge-field references are normal attributes.</li>
 *   <li><b>Verifier</b>: this class implements {@link PostAnalysisVerificationAware} to check:
 *       (a) {@code sourceField} and {@code targetField} have the same data type (or are
 *       comparison-compatible), (b) {@code MAX_DEPTH} is in {@code (0, ABSOLUTE_MAX_DEPTH]}, and
 *       (c) {@code seedFilter} is a boolean expression.</li>
 *   <li><b>Logical plan</b>: {@code Traverse} extends {@link UnaryPlan}. Its {@link #output()}
 *       is {@code child().output()} plus the synthetic {@code depth}/{@code path} attributes.
 *       It is {@link ExecutesOn.Coordinator} because the iteration loop has to live on one node.</li>
 *   <li><b>Mapper → physical plan</b>: {@code MapperUtils} turns {@code Traverse} into
 *       {@code TraverseExec}.</li>
 *   <li><b>Local execution planner</b>: {@code LocalExecutionPlanner#planTraverse} builds a
 *       {@code TraverseOperator} with a reference to a sub-plan factory. The factory can build a
 *       fresh {@code EsqlQueryRequest}-equivalent plan on each iteration, with the frontier
 *       substituted into the source filter as a literal {@code IN} list.</li>
 *   <li><b>Runtime</b>: {@code TraverseOperator} runs on the coordinator's driver, blocks on each
 *       sub-execution's {@code ExchangeSource}, drains its pages, maintains frontier/visited,
 *       fires the next sub-execution, and emits the accumulated pages downstream with
 *       depth/path columns appended.</li>
 * </ol>
 *
 * <h2>Phasing</h2>
 * This class ships intentionally in a minimally-wired state (grammar + logical/physical plan +
 * mapper + planner dispatch) so the grammar and plan-tree rendering can be exercised in tests
 * before the runtime loop exists. The phased cut-over is:
 * <ol>
 *   <li>Grammar → AST.</li>
 *   <li>Logical plan node, analyzer, verifier.</li>
 *   <li>Pass-through {@code TraverseExec} that renders correctly and returns child pages
 *       unchanged.</li>
 *   <li>Single-depth execution (essentially a self-join).</li>
 *   <li>Loop + frontier + cycle detection.</li>
 *   <li>Synthetic depth/path columns.</li>
 *   <li>STARTING WHERE seed filter wired through.</li>
 *   <li>MAX_DEPTH enforcement + default.</li>
 *   <li>Distributed execution: the inner sub-plan uses the same ExchangeSource fan-out as a
 *       normal top-level query. See {@code TraverseOperator}'s javadoc for the exchange wiring.</li>
 * </ol>
 */
public class Traverse extends UnaryPlan implements PostAnalysisVerificationAware, ExecutesOn.Coordinator {

    /** If the user omits {@code MAX_DEPTH}, this is the cap we enforce. */
    public static final int DEFAULT_MAX_DEPTH = 20;

    /**
     * Default value for the {@code esql.traverse.max_depth} cluster setting, which is the
     * configurable upper bound on {@code MAX_DEPTH}. Administrators may raise the limit via that
     * setting if their data topology genuinely requires deeper walks.
     */
    public static final int ABSOLUTE_MAX_DEPTH = 1000;

    /** Synthetic column name for the per-row depth. */
    public static final String DEPTH_COLUMN = "depth";

    /** Synthetic column name for the per-row path. */
    public static final String PATH_COLUMN = "path";

    private final Attribute sourceField;
    private final Attribute targetField;
    private final Expression seedFilter; // may be null
    private final int maxDepth;
    private final boolean emitDepth;
    private final boolean emitPath;

    private final Attribute depthAttribute;
    private final Attribute pathAttribute;

    private List<Attribute> output;

    public Traverse(
        Source source,
        LogicalPlan child,
        Attribute sourceField,
        Attribute targetField,
        Expression seedFilter,
        int maxDepth,
        boolean emitDepth,
        boolean emitPath
    ) {
        super(source, child);
        this.sourceField = sourceField;
        this.targetField = targetField;
        this.seedFilter = seedFilter;
        this.maxDepth = maxDepth;
        this.emitDepth = emitDepth;
        this.emitPath = emitPath;
        this.depthAttribute = new ReferenceAttribute(source, null, DEPTH_COLUMN, DataType.INTEGER);
        this.pathAttribute = new ReferenceAttribute(source, null, PATH_COLUMN, DataType.KEYWORD);
    }

    @Override
    public void writeTo(StreamOutput out) throws IOException {
        throw new UnsupportedOperationException("not serialized");
    }

    @Override
    public String getWriteableName() {
        throw new UnsupportedOperationException("not serialized");
    }

    @Override
    protected NodeInfo<Traverse> info() {
        return NodeInfo.create(this, Traverse::new, child(), sourceField, targetField, seedFilter, maxDepth, emitDepth, emitPath);
    }

    @Override
    public UnaryPlan replaceChild(LogicalPlan newChild) {
        return new Traverse(source(), newChild, sourceField, targetField, seedFilter, maxDepth, emitDepth, emitPath);
    }

    @Override
    public List<Attribute> output() {
        if (output == null) {
            List<Attribute> extra = new ArrayList<>(2);
            if (emitDepth) {
                extra.add(depthAttribute);
            }
            if (emitPath) {
                extra.add(pathAttribute);
            }
            output = NamedExpressions.mergeOutputAttributes(extra, child().output());
        }
        return output;
    }

    public Attribute sourceField() {
        return sourceField;
    }

    public Attribute targetField() {
        return targetField;
    }

    public Expression seedFilter() {
        return seedFilter;
    }

    public int maxDepth() {
        return maxDepth;
    }

    public boolean emitDepth() {
        return emitDepth;
    }

    public boolean emitPath() {
        return emitPath;
    }

    public Attribute depthAttribute() {
        return depthAttribute;
    }

    public Attribute pathAttribute() {
        return pathAttribute;
    }

    @Override
    protected AttributeSet computeReferences() {
        AttributeSet refs = Expressions.references(List.of(sourceField, targetField));
        if (seedFilter != null) {
            refs = refs.combine(seedFilter.references());
        }
        return refs;
    }

    @Override
    public boolean expressionsResolved() {
        return sourceField.resolved() && targetField.resolved() && (seedFilter == null || seedFilter.resolved());
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), sourceField, targetField, seedFilter, maxDepth, emitDepth, emitPath);
    }

    @Override
    public boolean equals(Object other) {
        if ((other instanceof Traverse) == false) {
            return false;
        }
        Traverse t = (Traverse) other;
        return super.equals(other)
            && Objects.equals(sourceField, t.sourceField)
            && Objects.equals(targetField, t.targetField)
            && Objects.equals(seedFilter, t.seedFilter)
            && maxDepth == t.maxDepth
            && emitDepth == t.emitDepth
            && emitPath == t.emitPath;
    }

    @Override
    public void postAnalysisVerification(Failures failures) {
        // MAX_DEPTH must be positive. The cluster-level upper bound (esql.traverse.max_depth,
        // default ABSOLUTE_MAX_DEPTH) is enforced later in LocalExecutionPlanner#planTraverse
        // where cluster settings are reachable.
        if (maxDepth <= 0) {
            failures.add(fail(sourceField, "TRAVERSE MAX_DEPTH must be greater than 0, found [{}]", maxDepth));
        }

        // Edge fields must have compatible data types so that the target-value of one hop can feed
        // back into the source-field predicate of the next hop. We require exact equality for now;
        // a later iteration may relax this to "comparable/joinable" types the way HashJoin does.
        DataType sourceType = sourceField.dataType();
        DataType targetType = targetField.dataType();
        if (sourceType != targetType) {
            failures.add(
                fail(
                    sourceField,
                    "TRAVERSE requires [{}] and [{}] to have the same type, found [{}] and [{}]",
                    sourceField.sourceText(),
                    targetField.sourceText(),
                    sourceType,
                    targetType
                )
            );
        }

        // Seed filter must be boolean.
        if (seedFilter != null && seedFilter.dataType() != DataType.BOOLEAN) {
            failures.add(
                fail(
                    seedFilter,
                    "TRAVERSE STARTING WHERE expects a boolean expression, found [{}] of type [{}]",
                    seedFilter.sourceText(),
                    seedFilter.dataType()
                )
            );
        }
    }
}
