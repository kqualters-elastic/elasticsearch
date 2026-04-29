/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.plugin;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.BytesRefBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.operator.DriverContext;
import org.elasticsearch.compute.test.TestBlockFactory;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.xpack.esql.EsqlIllegalArgumentException;
import org.elasticsearch.xpack.esql.plan.logical.Traverse;
import org.elasticsearch.xpack.esql.planner.PlannerSettings;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Unit tests for the frontier-size and depth-limit guards in {@link TraverseOperator} and
 * {@link PlannerSettings}.
 */
public class TraverseOperatorLimitsTests extends ESTestCase {

    // -------------------------------------------------------------------------
    // PlannerSettings defaults
    // -------------------------------------------------------------------------

    public void testPlannerSettingsTraverseMaxDepthDefault() {
        assertThat(PlannerSettings.DEFAULTS.traverseMaxDepth(), equalTo(Traverse.ABSOLUTE_MAX_DEPTH));
    }

    public void testPlannerSettingsTraverseMaxFrontierSizeDefault() {
        assertThat(PlannerSettings.DEFAULTS.traverseMaxFrontierSize(), equalTo(4096));
    }

    // -------------------------------------------------------------------------
    // Seed frontier size limit (extractAndEmitSeeds)
    // -------------------------------------------------------------------------

    public void testSeedFrontierLimitExceeded() {
        TraverseOperator op = buildOperator(2);
        try {
            op.addInput(pageWithTargets("a", "b", "c"));
            EsqlIllegalArgumentException ex = expectThrows(EsqlIllegalArgumentException.class, op::finish);
            assertThat(ex.getMessage(), containsString(PlannerSettings.TRAVERSE_MAX_FRONTIER_SIZE.getKey()));
            assertThat(ex.getMessage(), containsString("seed frontier size [3]"));
            assertThat(ex.getMessage(), containsString("limit [2]"));
        } finally {
            op.close();
        }
    }

    public void testSeedFrontierLimitNotExceeded() {
        TraverseOperator op = buildOperator(3);
        try {
            op.addInput(pageWithTargets("a", "b", "c"));
            op.finish(); // maxDepth = 0 → goes to DRAINING without calling TraverseService
            assertFalse(op.isFinished()); // DRAINING, not DONE
        } finally {
            op.close();
        }
    }

    public void testSeedFrontierExactlyAtLimit() {
        TraverseOperator op = buildOperator(2);
        try {
            op.addInput(pageWithTargets("a", "b"));
            op.finish();
            assertFalse(op.isFinished());
        } finally {
            op.close();
        }
    }

    public void testSeedFrontierDeduplication() {
        // Three rows but only two distinct target values: limit of 1 → still exceeds (2 > 1)
        TraverseOperator op = buildOperator(1);
        try {
            op.addInput(pageWithTargets("a", "a", "b"));
            EsqlIllegalArgumentException ex = expectThrows(EsqlIllegalArgumentException.class, op::finish);
            // Frontier is deduplicated to 2 unique values
            assertThat(ex.getMessage(), containsString("seed frontier size [2]"));
            assertThat(ex.getMessage(), containsString("limit [1]"));
        } finally {
            op.close();
        }
    }

    public void testSeedFrontierDeduplicationWithinLimit() {
        // Three rows, two distinct targets, limit of 2 → exactly at limit → passes
        TraverseOperator op = buildOperator(2);
        try {
            op.addInput(pageWithTargets("x", "x", "y"));
            op.finish();
            assertFalse(op.isFinished());
        } finally {
            op.close();
        }
    }

    public void testSeedFrontierAcrossMultiplePages() {
        // Frontier accumulates across pages; limit = 2, two pages each adding 1 new value → passes
        TraverseOperator op = buildOperator(2);
        try {
            op.addInput(pageWithTargets("p"));
            op.addInput(pageWithTargets("q"));
            op.finish();
            assertFalse(op.isFinished());
        } finally {
            op.close();
        }
    }

    public void testSeedFrontierAcrossMultiplePagesExceedsLimit() {
        // Limit = 2, first page adds "a","b" (exactly at limit), second page adds "c" → exceeds
        TraverseOperator op = buildOperator(2);
        try {
            op.addInput(pageWithTargets("a", "b"));
            op.addInput(pageWithTargets("c"));
            EsqlIllegalArgumentException ex = expectThrows(EsqlIllegalArgumentException.class, op::finish);
            assertThat(ex.getMessage(), containsString("seed frontier size [3]"));
        } finally {
            op.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Builds a minimal {@link TraverseOperator} with the given {@code maxFrontierSize}.
     * Uses {@code maxDepth=0} so that {@link TraverseOperator#finish()} transitions straight
     * to {@code DRAINING} without invoking {@code TraverseService}.
     * The page layout is: channel 0 = source (unused for seed extraction), channel 1 = target.
     */
    private static TraverseOperator buildOperator(int maxFrontierSize) {
        BlockFactory blockFactory = TestBlockFactory.getNonBreakingInstance();
        DriverContext driverContext = new DriverContext(blockFactory.bigArrays(), blockFactory, null);
        return new TraverseOperator(
            null,       // traverseService — not called when maxDepth=0
            "test-session",
            "",         // clusterAlias
            null,       // parentTask
            null,       // flags
            null,       // configuration
            List.of(),  // esRelations
            null,       // sourceFieldAttr — not used in extractAndEmitSeeds
            null,       // targetFieldAttr — not used in extractAndEmitSeeds
            0,          // sourceChannel
            1,          // targetChannel
            0,          // iterSourceChannel
            1,          // iterTargetChannel
            null,       // seedFilterEvaluator — null means no filter applied
            0,          // maxDepth = 0 → DRAINING without async hops
            false,      // emitDepth
            false,      // emitPath
            maxFrontierSize,
            driverContext
        );
    }

    /**
     * Builds a {@link Page} with two {@link BytesRefBlock} columns:
     * column 0 (source) contains {@code "<target>_src"}, column 1 (target) contains {@code target}.
     */
    private static Page pageWithTargets(String... targets) {
        BlockFactory blockFactory = TestBlockFactory.getNonBreakingInstance();
        BytesRefBlock.Builder srcBuilder = blockFactory.newBytesRefBlockBuilder(targets.length);
        BytesRefBlock.Builder tgtBuilder = blockFactory.newBytesRefBlockBuilder(targets.length);
        for (String t : targets) {
            srcBuilder.appendBytesRef(new BytesRef(t + "_src"));
            tgtBuilder.appendBytesRef(new BytesRef(t));
        }
        return new Page(srcBuilder.build(), tgtBuilder.build());
    }
}
