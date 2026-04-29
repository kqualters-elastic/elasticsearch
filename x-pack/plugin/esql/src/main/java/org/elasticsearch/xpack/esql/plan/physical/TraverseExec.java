/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.plan.physical;

import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.xpack.esql.core.expression.Attribute;
import org.elasticsearch.xpack.esql.core.expression.AttributeSet;
import org.elasticsearch.xpack.esql.core.expression.Expression;
import org.elasticsearch.xpack.esql.core.expression.Expressions;
import org.elasticsearch.xpack.esql.core.tree.NodeInfo;
import org.elasticsearch.xpack.esql.core.tree.Source;
import org.elasticsearch.xpack.esql.expression.NamedExpressions;
import org.elasticsearch.xpack.esql.plan.logical.EsRelation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Physical plan counterpart of {@link org.elasticsearch.xpack.esql.plan.logical.Traverse}.
 *
 * <p>This node is a planning placeholder: the actual iterative, coordinator-side loop is built
 * by {@code LocalExecutionPlanner#planTraverse}, which compiles it into a {@code TraverseOperator}
 * that wraps an inner sub-plan factory. See the {@link org.elasticsearch.xpack.esql.plan.logical.Traverse}
 * Javadoc for the architecture.
 */
public class TraverseExec extends UnaryExec {

    private final Attribute sourceField;
    private final Attribute targetField;
    private final Expression seedFilter; // may be null
    private final int maxDepth;
    private final boolean emitDepth;
    private final boolean emitPath;

    private final Attribute depthAttribute;
    private final Attribute pathAttribute;

    /**
     * The index relations that back this traversal, captured at physical-planning time
     * (before exchange insertion replaces the child with an ExchangeSourceExec).
     * Used by {@code TraverseService} to issue per-hop sub-queries against the same indices.
     * May be empty in test environments where the child is not a fragment.
     */
    private final List<EsRelation> esRelations;

    private List<Attribute> output;

    public TraverseExec(
        Source source,
        PhysicalPlan child,
        Attribute sourceField,
        Attribute targetField,
        Expression seedFilter,
        int maxDepth,
        boolean emitDepth,
        boolean emitPath,
        Attribute depthAttribute,
        Attribute pathAttribute,
        List<EsRelation> esRelations
    ) {
        super(source, child);
        this.sourceField = sourceField;
        this.targetField = targetField;
        this.seedFilter = seedFilter;
        this.maxDepth = maxDepth;
        this.emitDepth = emitDepth;
        this.emitPath = emitPath;
        this.depthAttribute = depthAttribute;
        this.pathAttribute = pathAttribute;
        this.esRelations = esRelations;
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
    protected NodeInfo<? extends TraverseExec> info() {
        return NodeInfo.create(
            this,
            TraverseExec::new,
            child(),
            sourceField,
            targetField,
            seedFilter,
            maxDepth,
            emitDepth,
            emitPath,
            depthAttribute,
            pathAttribute,
            esRelations
        );
    }

    @Override
    public TraverseExec replaceChild(PhysicalPlan newChild) {
        return new TraverseExec(
            source(),
            newChild,
            sourceField,
            targetField,
            seedFilter,
            maxDepth,
            emitDepth,
            emitPath,
            depthAttribute,
            pathAttribute,
            esRelations
        );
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

    /**
     * Returns the index relations captured at planning time, before exchange insertion replaces
     * the child with an {@code ExchangeSourceExec}. Used by {@code TraverseService} for per-hop
     * sub-queries. May be empty in test environments where the child has no fragment.
     */
    public List<EsRelation> esRelations() {
        return esRelations;
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), sourceField, targetField, seedFilter, maxDepth, emitDepth, emitPath);
    }

    @Override
    public boolean equals(Object other) {
        if ((other instanceof TraverseExec) == false) {
            return false;
        }
        TraverseExec t = (TraverseExec) other;
        return super.equals(other)
            && Objects.equals(sourceField, t.sourceField)
            && Objects.equals(targetField, t.targetField)
            && Objects.equals(seedFilter, t.seedFilter)
            && maxDepth == t.maxDepth
            && emitDepth == t.emitDepth
            && emitPath == t.emitPath
            && Objects.equals(esRelations, t.esRelations);
    }
}
