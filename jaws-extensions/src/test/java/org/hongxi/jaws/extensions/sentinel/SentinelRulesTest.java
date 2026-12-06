package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the governance rule document parser: which entries become
 * sentinel-core rules, which defaults they carry, and which unusable entries are
 * dropped on their own instead of taking every other rule in the document down.
 */
class SentinelRulesTest {

    private static final String RESOURCE = "com.example.DemoService:sayHello";

    /* ==================== document level ==================== */

    /**
     * A blank value is how an operator says "no rules here", so it must parse into an
     * empty set rather than look like a broken document: the caller only keeps the
     * previously loaded rules when parsing returns null.
     */
    @Test
    void blankDocumentMeansAnExplicitEmptyRuleSet() {
        for (String json : new String[]{null, "", "   "}) {
            SentinelRules rules = SentinelRules.parse(json);

            assertNotNull(rules, "blank is a valid empty document");
            assertTrue(rules.flow().isEmpty());
            assertTrue(rules.degrade().isEmpty());
            assertTrue(rules.system().isEmpty());
            assertTrue(rules.authority().isEmpty());
        }
    }

    /** Anything that is not a JSON object is a typo, not an empty rule set. */
    @Test
    void nonObjectDocumentIsReportedAsUnusable() {
        assertNull(SentinelRules.parse("not a json object"));
        assertNull(SentinelRules.parse("[{\"resource\":\"" + RESOURCE + "\",\"count\":1}]"));
    }

    /** An object without any of the four arrays is a valid document that loads nothing. */
    @Test
    void emptyObjectIsUsableButCarriesNoRules() {
        SentinelRules rules = SentinelRules.parse("{}");

        assertNotNull(rules);
        assertTrue(rules.flow().isEmpty());
        assertTrue(rules.authority().isEmpty());
    }

    /* ==================== flow ==================== */

    /** Optional fields keep the sentinel-core defaults, and QPS is the assumed grade. */
    @Test
    void flowRuleKeepsDefaultsForOptionalFields() {
        SentinelRules rules = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 100}]}
                """.formatted(RESOURCE));

        assertEquals(1, rules.flow().size());
        FlowRule rule = rules.flow().get(0);
        assertEquals(RESOURCE, rule.getResource());
        assertEquals(100d, rule.getCount());
        assertEquals(RuleConstant.FLOW_GRADE_QPS, rule.getGrade());
        assertEquals(RuleConstant.STRATEGY_DIRECT, rule.getStrategy());
        assertEquals(RuleConstant.CONTROL_BEHAVIOR_DEFAULT, rule.getControlBehavior());
        assertEquals(RuleConstant.LIMIT_APP_DEFAULT, rule.getLimitApp());
    }

    /** Enum fields accept either the name or the sentinel-core constant, case-insensitively. */
    @Test
    void flowEnumFieldsAcceptNamesAndNumbersAlike() {
        SentinelRules byName = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "grade": "thread",
                           "controlBehavior": "rate_limiter", "maxQueueingTimeMs": 200}]}
                """.formatted(RESOURCE));
        SentinelRules byNumber = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5,
                           "grade": "%d", "controlBehavior": "%d", "maxQueueingTimeMs": 200}]}
                """.formatted(RESOURCE, RuleConstant.FLOW_GRADE_THREAD,
                RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER));

        assertEquals(RuleConstant.FLOW_GRADE_THREAD, byName.flow().get(0).getGrade());
        assertEquals(RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER,
                byName.flow().get(0).getControlBehavior());
        assertEquals(byName.flow().get(0).getGrade(), byNumber.flow().get(0).getGrade());
        assertEquals(byName.flow().get(0).getControlBehavior(),
                byNumber.flow().get(0).getControlBehavior());
    }

    /** A relation strategy is meaningless without the resource it follows. */
    @Test
    void nonDirectFlowStrategyCarriesItsReferenceResource() {
        SentinelRules withRef = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "strategy": "RELATE",
                           "refResource": "com.example.DemoService:other"}]}
                """.formatted(RESOURCE));
        SentinelRules withoutRef = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "strategy": "CHAIN"}]}
                """.formatted(RESOURCE));

        assertEquals(1, withRef.flow().size());
        assertEquals("com.example.DemoService:other", withRef.flow().get(0).getRefResource());
        assertEquals(RuleConstant.STRATEGY_RELATE, withRef.flow().get(0).getStrategy());
        assertTrue(withoutRef.flow().isEmpty());
    }

    /**
     * One incomplete entry must not disable the rest of the scope: a rule that cannot
     * work is dropped by itself, so a typo costs one rule rather than the whole document.
     */
    @Test
    void brokenFlowEntryIsDroppedWhileItsSiblingsSurvive() {
        SentinelRules rules = SentinelRules.parse("""
                {"flow": [
                  {"count": 10},
                  {"resource": "svc:keep", "count": 20},
                  {"resource": "svc:also-keep", "count": 30, "grade": "THREAD"},
                  {"resource": "svc-only"}
                ]}
                """);

        assertEquals(2, rules.flow().size());
        assertEquals("svc:keep", rules.flow().get(0).getResource());
        assertEquals("svc:also-keep", rules.flow().get(1).getResource());
    }

    /** An unrecognised enum spelling is dropped instead of silently meaning the default. */
    @Test
    void flowRuleWithUnknownEnumSpellingIsDropped() {
        assertTrue(SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "grade": "CPU"}]}
                """.formatted(RESOURCE)).flow().isEmpty());
        assertTrue(SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "controlBehavior": "QUEUE"}]}
                """.formatted(RESOURCE)).flow().isEmpty());
        assertTrue(SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "strategy": "RANDOM"}]}
                """.formatted(RESOURCE)).flow().isEmpty());
        // A number outside the enum's range is as unusable as a wrong word.
        assertTrue(SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "grade": "9"}]}
                """.formatted(RESOURCE)).flow().isEmpty());
    }

    /**
     * Cluster flow control needs the sentinel-cluster token server, which this module
     * deliberately does not depend on: accepting the rule would look configured and
     * enforce nothing.
     */
    @Test
    void clusterFlowRuleIsDropped() {
        assertTrue(SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "clusterMode": true}]}
                """.formatted(RESOURCE)).flow().isEmpty());
    }

    /** A negative threshold is rejected here rather than by the slot chain at runtime. */
    @Test
    void negativeCountFlowRuleIsDropped() {
        assertTrue(SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": -1}]}
                """.formatted(RESOURCE)).flow().isEmpty());
    }

    /**
     * A warm-up or queuing rule is only unsafe when the operator states a threshold of
     * zero; leaving the field out keeps the sentinel-core default, which is positive, so
     * the rule still works.
     */
    @Test
    void shapedFlowRuleNeedsAPositiveShapingThresholdWhenItStatesOne() {
        SentinelRules defaulted = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "controlBehavior": "WARM_UP"}]}
                """.formatted(RESOURCE));
        SentinelRules zeroWarmUp = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "controlBehavior": "WARM_UP",
                           "warmUpPeriodSec": 0}]}
                """.formatted(RESOURCE));
        SentinelRules zeroQueue = SentinelRules.parse("""
                {"flow": [{"resource": "%s", "count": 5, "controlBehavior": "RATE_LIMITER",
                           "maxQueueingTimeMs": 0}]}
                """.formatted(RESOURCE));

        assertEquals(1, defaulted.flow().size());
        assertEquals(10, defaulted.flow().get(0).getWarmUpPeriodSec());
        assertTrue(zeroWarmUp.flow().isEmpty());
        assertTrue(zeroQueue.flow().isEmpty());
    }

    /* ==================== degrade ==================== */

    /**
     * The degrade grade has to be stated: sentinel's own default is RT, so a document
     * that only says "count" would silently protect the wrong signal.
     */
    @Test
    void degradeRuleRequiresGradeResourceCountAndTimeWindow() {
        assertTrue(SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "count": 200, "timeWindow": 10}]}
                """.formatted(RESOURCE)).degrade().isEmpty());
        assertTrue(SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "grade": "RT", "count": 200,
                              "slowRatioThreshold": 0.5}]}
                """.formatted(RESOURCE)).degrade().isEmpty());
        assertTrue(SentinelRules.parse("""
                {"degrade": [{"grade": "EXCEPTION_RATIO", "count": 0.5, "timeWindow": 10}]}
                """).degrade().isEmpty());
    }

    /**
     * The slow-request ratio is the field that actually trips the breaker: left at the
     * sentinel default of 1.0 it can never be reached, so such a rule protects nothing and
     * is dropped rather than loaded.
     */
    @Test
    void slowRequestRatioDegradeRuleRequiresItsRatio() {
        assertTrue(SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "grade": "RT", "count": 200, "timeWindow": 10}]}
                """.formatted(RESOURCE)).degrade().isEmpty());

        SentinelRules rules = SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "grade": "SLOW_REQUEST_RATIO", "count": 200,
                              "slowRatioThreshold": 0.5, "timeWindow": 10}]}
                """.formatted(RESOURCE));

        assertEquals(1, rules.degrade().size());
        DegradeRule rule = rules.degrade().get(0);
        assertEquals(RuleConstant.DEGRADE_GRADE_RT, rule.getGrade());
        assertEquals(200d, rule.getCount());
        assertEquals(0.5d, rule.getSlowRatioThreshold());
        assertEquals(10, rule.getTimeWindow());
        // Counting window defaults: the circuit breaker needs traffic before it judges it.
        assertEquals(5, rule.getMinRequestAmount());
        assertEquals(1000, rule.getStatIntervalMs());
        assertEquals(RuleConstant.LIMIT_APP_DEFAULT, rule.getLimitApp());
    }

    /**
     * Whatever the parser accepts still has to pass the sentinel validator, so a ratio
     * outside its legal range never reaches the rule manager through this path either.
     */
    @Test
    void degradeRuleMustPassSentinelValidation() {
        assertTrue(SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 1.5,
                              "timeWindow": 10}]}
                """.formatted(RESOURCE)).degrade().isEmpty(),
                "an exception ratio above 1 is not a legal rule");
        assertTrue(SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "timeWindow": 0}]}
                """.formatted(RESOURCE)).degrade().isEmpty(),
                "a zero break window would let traffic through immediately");

        SentinelRules rules = SentinelRules.parse("""
                {"degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "timeWindow": 10, "minRequestAmount": 1, "statIntervalMs": 10000}]}
                """.formatted(RESOURCE));

        assertEquals(1, rules.degrade().size());
        assertEquals(RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO,
                rules.degrade().get(0).getGrade());
        assertEquals(1, rules.degrade().get(0).getMinRequestAmount());
        assertEquals(10000, rules.degrade().get(0).getStatIntervalMs());
    }

    /* ==================== system ==================== */

    /**
     * Every system threshold defaults to "disabled", so an entry that names none would
     * occupy the slot without constraining anything.
     */
    @Test
    void systemRuleRequiresAtLeastOneThreshold() {
        assertTrue(SentinelRules.parse("{\"system\": [{}]}").system().isEmpty());
        assertTrue(SentinelRules.parse("""
                {"system": [{"limitApp": "app-a"}]}
                """).system().isEmpty());

        SentinelRules rules = SentinelRules.parse("""
                {"system": [{"qps": 2000, "maxThread": 500, "highestCpuUsage": 0.8}]}
                """);

        assertEquals(1, rules.system().size());
        SystemRule rule = rules.system().get(0);
        assertEquals(2000d, rule.getQps());
        assertEquals(500L, rule.getMaxThread());
        assertEquals(0.8d, rule.getHighestCpuUsage());
        // Thresholds left out stay disabled rather than becoming zero.
        assertEquals(-1d, rule.getAvgRt());
        assertEquals(-1d, rule.getHighestSystemLoad());
    }

    /* ==================== authority ==================== */

    /** Whitelist is the assumed strategy, since a black list must be stated on purpose. */
    @Test
    void authorityRuleDefaultsToWhitelistAndKeepsItsAppList() {
        SentinelRules rules = SentinelRules.parse("""
                {"authority": [
                  {"resource": "%s", "limitApp": "app-a,app-b"},
                  {"resource": "svc:c", "limitApp": "app-x", "strategy": "BLACK"}
                ]}
                """.formatted(RESOURCE));

        assertEquals(2, rules.authority().size());
        AuthorityRule white = rules.authority().get(0);
        assertEquals(RuleConstant.AUTHORITY_WHITE, white.getStrategy());
        assertEquals("app-a,app-b", white.getLimitApp());
        assertEquals(RuleConstant.AUTHORITY_BLACK, rules.authority().get(1).getStrategy());
    }

    /** An origin list or a strategy the source cannot match makes the rule meaningless. */
    @Test
    void authorityRuleWithoutOriginOrWithUnknownStrategyIsDropped() {
        assertTrue(SentinelRules.parse("""
                {"authority": [{"resource": "%s"}]}
                """.formatted(RESOURCE)).authority().isEmpty());
        assertTrue(SentinelRules.parse("""
                {"authority": [{"resource": "%s", "limitApp": "app-a", "strategy": "GREY"}]}
                """.formatted(RESOURCE)).authority().isEmpty());
    }
}
