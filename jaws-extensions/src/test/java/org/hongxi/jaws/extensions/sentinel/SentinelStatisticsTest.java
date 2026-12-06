package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.slots.block.Rule;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreaker;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreakerStateChangeObserver;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.EventObserverRegistry;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.extensions.GovernanceMonitor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for what this extension exposes to the metrics layer: which rules the engine holds,
 * which resource is currently breaking, and which rule type refused a call.
 * <p>
 * Rules reach the engine the way an operator pushes them, through the configuration key the
 * loader watches, so the numbers asserted here are the ones the managers actually hold rather
 * than a hand-built approximation. Each case uses its own resources and clears the scope
 * afterwards, because both the rule sets and the circuit states are process-wide.
 */
class SentinelStatisticsTest {

    private static final String STATS_INTERFACE = "com.example.StatsService";
    private static final String DEGRADE_RESOURCE = STATS_INTERFACE + ":ping";

    @AfterEach
    void clearRulesAndSource() {
        DynamicConfigurationUtils.removeConfig(SentinelRuleLoader.GLOBAL_RULES_KEY);
        GovernanceMonitor.reset();
    }

    /**
     * Push a rule document the way an operator does.
     * <p>
     * The loader only listens on the global scope once a governed call has asked it to watch
     * an interface, so the test opens that watch first instead of relying on another test
     * class having run a call already.
     */
    private static void publish(String json) {
        SentinelRuleLoader.ensureWatched(STATS_INTERFACE);
        DynamicConfigurationUtils.setConfig(SentinelRuleLoader.GLOBAL_RULES_KEY, json);
    }

    /** A degrade rule for {@link #DEGRADE_RESOURCE}, the shape the parser produces. */
    private static DegradeRule degradeRule(String resource) {
        DegradeRule rule = new DegradeRule(resource);
        rule.setGrade(1);
        rule.setCount(0.5);
        rule.setTimeWindow(10);
        return rule;
    }

    /** Publish the statistics and hand back the source the metrics layer would read. */
    private static GovernanceMonitor.Source publishedSource() {
        SentinelStatistics.ensurePublished();
        GovernanceMonitor.Source source = GovernanceMonitor.source();
        assertNotNull(source, "publishing on the first governed call is what the guard relies on");
        return source;
    }

    /* ==================== rule type attribution ==================== */

    /**
     * The refusal counter is only useful if it says which rule shed the load, and the rule
     * object arriving with the block exception is the authority on that.
     */
    @Test
    void ruleTypeFollowsTheRuleThatBlocked() {
        assertEquals(GovernanceMonitor.RULE_FLOW, SentinelStatistics.ruleTypeOf(new FlowRule("a:ping")));
        assertEquals(GovernanceMonitor.RULE_DEGRADE, SentinelStatistics.ruleTypeOf(degradeRule("a:ping")));
        assertEquals(GovernanceMonitor.RULE_SYSTEM, SentinelStatistics.ruleTypeOf(new SystemRule()));
        assertEquals(GovernanceMonitor.RULE_AUTHORITY, SentinelStatistics.ruleTypeOf(new AuthorityRule()));

        // A rule type this extension does not know is still worth counting, just not worth
        // attributing to a category it does not belong to.
        Rule foreign = () -> "a:ping";
        assertEquals(GovernanceMonitor.RULE_OTHER, SentinelStatistics.ruleTypeOf(foreign));
        assertEquals(GovernanceMonitor.RULE_OTHER, SentinelStatistics.ruleTypeOf(null));
    }

    /* ==================== publishing the source ==================== */

    /**
     * Sentinel is only consulted once rules exist, so the statistics are only published on the
     * first call that needs them, and the observer that keeps circuit states current must be
     * registered by then — a metrics layer that subscribes afterwards would miss the openings
     * that already happened.
     */
    @Test
    void publishingSubscribesTheCircuitObserverExactlyOnce() {
        publish("""
                {"degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "timeWindow": 10}]}
                """.formatted(DEGRADE_RESOURCE));

        SentinelStatistics.ensurePublished();
        SentinelStatistics.ensurePublished();

        assertInstanceOf(SentinelStatistics.class, GovernanceMonitor.source());
        List<CircuitBreakerStateChangeObserver> observers =
                EventObserverRegistry.getInstance().getStateChangeObservers();
        assertEquals(1, observers.size(), "re-publishing must not stack duplicate observers");

        // The registered observer is the one that records, not merely some observer.
        observers.get(0).onStateChange(CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN,
                degradeRule(DEGRADE_RESOURCE), 0.8);
        assertTrue(GovernanceMonitor.source().openCircuits().contains(DEGRADE_RESOURCE));
    }

    /**
     * A shutdown that detaches the source must not leave the metrics layer blind for the rest
     * of the process: the next governed call publishes the statistics again.
     */
    @Test
    void publishingAgainAfterADetachRestoresTheSource() {
        GovernanceMonitor.reset();

        assertInstanceOf(SentinelStatistics.class, publishedSource());
    }

    /* ==================== loaded rules ==================== */

    /**
     * Loaded-rule gauges distinguish "the limit was hit" from "the limit was never published",
     * so they have to count what each manager actually holds, per rule type.
     */
    @Test
    void loadedRuleCountsComeFromTheEngine() {
        publish("""
                {"flow": [{"resource": "com.example.StatsA:ping", "count": 10},
                          {"resource": "com.example.StatsB:ping", "count": 20}],
                 "degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "timeWindow": 10}],
                 "system": [{"qps": 2000}],
                 "authority": [{"resource": "com.example.StatsC:ping", "limitApp": "attacker",
                                "strategy": "BLACK"}]}
                """.formatted(DEGRADE_RESOURCE));

        Map<String, Long> counts = publishedSource().ruleCounts();

        assertEquals(2L, counts.get(GovernanceMonitor.RULE_FLOW));
        assertEquals(1L, counts.get(GovernanceMonitor.RULE_DEGRADE));
        assertEquals(1L, counts.get(GovernanceMonitor.RULE_SYSTEM));
        assertEquals(1L, counts.get(GovernanceMonitor.RULE_AUTHORITY));
    }

    /**
     * Clearing the scope is an explicit withdraw, and the gauge has to follow it: a stale
     * non-zero count would advertise protection that is no longer running.
     */
    @Test
    void withdrawingTheRulesBringsTheCountsBackToZero() {
        publish("""
                {"flow": [{"resource": "com.example.StatsA:ping", "count": 10}]}
                """);
        assertEquals(1L, publishedSource().ruleCounts().get(GovernanceMonitor.RULE_FLOW));

        DynamicConfigurationUtils.removeConfig(SentinelRuleLoader.GLOBAL_RULES_KEY);

        Set<Map.Entry<String, Long>> entries = publishedSource().ruleCounts().entrySet();
        assertTrue(entries.stream().allMatch(entry -> entry.getValue() == 0L),
                "every rule type reports zero, saw " + entries);
        assertTrue(FlowRuleManager.getRules().isEmpty());
    }

    /* ==================== circuit states ==================== */

    /**
     * A breaker is reported as broken from the moment it opens and stays reported through the
     * half-open probe, because traffic is still being withheld while the probe decides.
     */
    @Test
    void openAndHalfOpenBothReadAsBreaking() {
        publish("""
                {"degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "timeWindow": 10}]}
                """.formatted(DEGRADE_RESOURCE));
        GovernanceMonitor.Source source = publishedSource();
        DegradeRule rule = degradeRule(DEGRADE_RESOURCE);

        SentinelStatistics.onCircuitStateChange(CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN,
                rule, 0.9);
        assertTrue(source.openCircuits().contains(DEGRADE_RESOURCE));

        SentinelStatistics.onCircuitStateChange(CircuitBreaker.State.OPEN, CircuitBreaker.State.HALF_OPEN,
                rule, 0.9);
        assertTrue(source.openCircuits().contains(DEGRADE_RESOURCE),
                "a half-open probe is still a resource under circuit breaking");

        SentinelStatistics.onCircuitStateChange(CircuitBreaker.State.HALF_OPEN, CircuitBreaker.State.CLOSED,
                rule, null);
        assertFalse(source.openCircuits().contains(DEGRADE_RESOURCE));
    }

    /**
     * Withdrawing a rule never produces a closing callback, so an entry left behind would keep
     * reporting a resource as broken forever. Reading the state prunes those.
     */
    @Test
    void staleCircuitIsForgottenWhenItsRuleIsWithdrawn() {
        publish("""
                {"degrade": [{"resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "timeWindow": 10}]}
                """.formatted(DEGRADE_RESOURCE));
        GovernanceMonitor.Source source = publishedSource();
        SentinelStatistics.onCircuitStateChange(CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN,
                degradeRule(DEGRADE_RESOURCE), 0.9);
        assertTrue(source.openCircuits().contains(DEGRADE_RESOURCE));

        publish("""
                {"flow": [{"resource": "com.example.StatsA:ping", "count": 10}]}
                """);

        assertFalse(source.openCircuits().contains(DEGRADE_RESOURCE),
                "the breaker is gone with its rule, so the resource must stop reading as broken");
    }

    /**
     * The engine hands over the rule that fired, but a rule without a resource identifies
     * nothing, and a null rule identifies less: neither may corrupt the reported set.
     */
    @Test
    void reportWithoutAResourceIsIgnored() {
        GovernanceMonitor.Source source = publishedSource();

        assertDoesNotThrow(() -> SentinelStatistics.onCircuitStateChange(
                CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN, null, null));
        assertDoesNotThrow(() -> SentinelStatistics.onCircuitStateChange(
                CircuitBreaker.State.CLOSED, CircuitBreaker.State.OPEN, new DegradeRule(), 0.9));

        assertTrue(source.openCircuits().isEmpty());
    }
}
