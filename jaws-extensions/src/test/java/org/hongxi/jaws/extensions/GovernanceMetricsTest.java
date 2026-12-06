package org.hongxi.jaws.extensions;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@link GovernanceMetrics}. A stub {@link GovernanceMonitor.Source} stands in
 * for a governance engine, so the meters are checked against the numbers the seam carries
 * rather than against Sentinel's own state.
 */
class GovernanceMetricsTest {

    private static final String REFUSED = "jaws.rpc.governance.refused";
    private static final String CIRCUIT_OPEN = "jaws.rpc.governance.circuit-open";
    private static final String RULES = "jaws.rpc.governance.rules";
    private static final String DEMO_CALL = "com.example.DemoService:sayHello";

    /** Source whose contents the test drives, mirroring what an engine would report. */
    private static class StubSource implements GovernanceMonitor.Source {
        private final Map<String, Long> counts = new LinkedHashMap<>();
        private final Set<String> open = new LinkedHashSet<>();

        @Override
        public Map<String, Long> ruleCounts() {
            return counts;
        }

        @Override
        public Set<String> openCircuits() {
            return open;
        }
    }

    private StubSource source;
    private MeterRegistry registry;

    @BeforeEach
    void bindToAFreshRegistry() {
        source = new StubSource();
        GovernanceMonitor.publish(source);
        registry = new SimpleMeterRegistry();
        GovernanceMetrics.bind(registry);
    }

    @AfterEach
    void detach() {
        GovernanceMetrics.unbind();
        GovernanceMonitor.reset();
    }

    private double refusalCount(String service, String method, String rule) {
        return registry.get(REFUSED)
                .tag("service", service)
                .tag("method", method)
                .tag("rule", rule)
                .counter()
                .count();
    }

    private double ruleGauge(String rule) {
        return registry.get(RULES).tag("rule", rule).gauge().value();
    }

    private double circuitGauge(String service, String method) {
        return registry.get(CIRCUIT_OPEN)
                .tag("service", service)
                .tag("method", method)
                .gauge()
                .value();
    }

    @Test
    void everyRuleTypeGetsAGaugeEvenWhenNoneIsLoaded() {
        // A service reporting zero loaded rules never published its limits, which is a
        // different incident from a limit being hit — so the meter must exist either way.
        assertEquals(0d, ruleGauge(GovernanceMonitor.RULE_FLOW));
        assertEquals(0d, ruleGauge(GovernanceMonitor.RULE_OTHER));
    }

    @Test
    void loadedRuleCountsAreReadFromTheGovernanceSide() {
        source.counts.put(GovernanceMonitor.RULE_FLOW, 3L);
        source.counts.put(GovernanceMonitor.RULE_DEGRADE, 1L);

        assertEquals(3d, ruleGauge(GovernanceMonitor.RULE_FLOW));
        assertEquals(1d, ruleGauge(GovernanceMonitor.RULE_DEGRADE));
    }

    @Test
    void ruleGaugesFallBackToZeroWithoutAnyGovernanceEngine() {
        GovernanceMonitor.reset();

        assertEquals(0d, ruleGauge(GovernanceMonitor.RULE_FLOW));
    }

    @Test
    void refusalIsCountedPerServiceMethodAndRuleType() {
        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);
        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);
        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_DEGRADE);

        assertEquals(2d, refusalCount("DemoService", "sayHello", GovernanceMonitor.RULE_FLOW));
        assertEquals(1d, refusalCount("DemoService", "sayHello", GovernanceMonitor.RULE_DEGRADE));
        assertNull(registry.find(REFUSED).tag("rule", GovernanceMonitor.RULE_SYSTEM).counter());
    }

    @Test
    void resourceWithoutAMethodKeepsTheServiceAndMarksTheMethodUnknown() {
        GovernanceMonitor.refused("com.example.OnlyInterface", GovernanceMonitor.RULE_AUTHORITY);

        assertEquals(1d, refusalCount("OnlyInterface", "unknown", GovernanceMonitor.RULE_AUTHORITY));
    }

    @Test
    void emptyResourceIsCountedAsUnknownRatherThanDropped() {
        GovernanceMonitor.refused("", GovernanceMonitor.RULE_OTHER);

        assertEquals(1d, refusalCount("unknown", "unknown", GovernanceMonitor.RULE_OTHER));
    }

    @Test
    void circuitGaugeExistsOnlyOnceTheResourceHasBeenSeenRefusing() {
        assertNull(registry.find(CIRCUIT_OPEN).tag("service", "DemoService").gauge());

        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_DEGRADE);
        assertEquals(0d, circuitGauge("DemoService", "sayHello"));

        // The source counts a half-open probe as breaking, so the gauge stays up while the
        // probe decides, and only a closed breaker lets it fall.
        source.open.add(DEMO_CALL);
        assertEquals(1d, circuitGauge("DemoService", "sayHello"));

        source.open.clear();
        assertEquals(0d, circuitGauge("DemoService", "sayHello"));
    }

    @Test
    void refusalsPastTheTrackingCapShareOneOverflowMeter() {
        // 64 resources are tracked individually; every further one lands on the same
        // overflow tags, so a runaway tag set cannot grow meters without bound.
        for (int i = 0; i < 70; i++) {
            GovernanceMonitor.refused("com.example.Svc" + i + ":call", GovernanceMonitor.RULE_FLOW);
        }

        assertEquals(1d, refusalCount("Svc0", "call", GovernanceMonitor.RULE_FLOW));
        assertEquals(6d, refusalCount("*", "*", GovernanceMonitor.RULE_FLOW));
    }

    @Test
    void unbindingStopsRecording() {
        GovernanceMetrics.unbind();

        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);

        assertNull(registry.find(REFUSED).counter());
    }

    @Test
    void bindingANullRegistryIsADetach() {
        GovernanceMetrics.bind(null);

        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);

        assertNull(registry.find(REFUSED).counter());
    }

    @Test
    void rebindingMovesTheMetersToTheNewRegistry() {
        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);
        MeterRegistry next = new SimpleMeterRegistry();

        GovernanceMetrics.bind(next);
        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);

        // The old registry keeps the count it had at rebind time and gains nothing after.
        assertEquals(1d, refusalCount("DemoService", "sayHello", GovernanceMonitor.RULE_FLOW));
        assertEquals(1d, next.get(REFUSED)
                .tag("service", "DemoService").tag("method", "sayHello")
                .tag("rule", GovernanceMonitor.RULE_FLOW).counter().count());
        assertNotNull(next.get(RULES).tag("rule", GovernanceMonitor.RULE_FLOW).gauge());
    }

    @Test
    void bindingWithoutAGovernanceEngineStillCountsRefusals() {
        // Defensive: a source that knows nothing yet cannot make the meters disappear, since
        // a refusal report carries the facts its counter needs.
        GovernanceMonitor.publish(new StubSource());

        GovernanceMonitor.refused(DEMO_CALL, GovernanceMonitor.RULE_FLOW);

        assertEquals(1d, refusalCount("DemoService", "sayHello", GovernanceMonitor.RULE_FLOW));
    }
}
