package org.hongxi.jaws.extensions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link GovernanceMonitor}, the seam between a governance engine and the
 * metrics layer. What matters here is that neither side has to be present: an unread source
 * and an unrouted refusal are both normal states of a running service, not errors.
 */
class GovernanceMonitorTest {

    /** A source that answers with fixed content, so the seam is what is under test. */
    private static GovernanceMonitor.Source fixedSource(Map<String, Long> counts, Set<String> open) {
        return new GovernanceMonitor.Source() {
            @Override
            public Map<String, Long> ruleCounts() {
                return counts;
            }

            @Override
            public Set<String> openCircuits() {
                return open;
            }
        };
    }

    private static final GovernanceMonitor.Source EMPTY_SOURCE =
            fixedSource(Collections.emptyMap(), Collections.emptySet());

    @AfterEach
    void detachPeers() {
        GovernanceMonitor.reset();
    }

    @Test
    void nothingIsPublishedUntilGovernanceArrives() {
        // Reading the absence must not fail: a service without governance has no governance
        // insight to report, which the metrics layer turns into zeroed gauges.
        assertNull(GovernanceMonitor.source());
    }

    @Test
    void publishedSourceIsWhatReadersGet() {
        GovernanceMonitor.publish(EMPTY_SOURCE);

        assertSame(EMPTY_SOURCE, GovernanceMonitor.source());
        assertTrue(GovernanceMonitor.source().ruleCounts().isEmpty());
        assertTrue(GovernanceMonitor.source().openCircuits().isEmpty());
    }

    @Test
    void publishingReplacesThePreviousSource() {
        GovernanceMonitor.Source another = fixedSource(Map.of(GovernanceMonitor.RULE_FLOW, 4L),
                Set.of("com.example.DemoService:sayHello"));
        GovernanceMonitor.publish(EMPTY_SOURCE);

        GovernanceMonitor.publish(another);

        assertSame(another, GovernanceMonitor.source());
        assertEquals(4L, GovernanceMonitor.source().ruleCounts().get(GovernanceMonitor.RULE_FLOW));
        assertTrue(GovernanceMonitor.source().openCircuits().contains("com.example.DemoService:sayHello"));
    }

    @Test
    void refusalReachesTheAttachedListenerWithItsFacts() {
        List<String> reports = new ArrayList<>();
        GovernanceMonitor.attach((resource, ruleType) -> reports.add(resource + "/" + ruleType));

        GovernanceMonitor.refused("com.example.DemoService:sayHello", GovernanceMonitor.RULE_FLOW);

        assertEquals(Collections.singletonList("com.example.DemoService:sayHello/flow"), reports);
    }

    @Test
    void refusalIsDroppedWhileNoListenerIsAttached() {
        // The governance side runs on the call path; having no metrics peer must cost it
        // nothing it can notice.
        assertDoesNotThrow(() -> GovernanceMonitor.refused(
                "com.example.DemoService:sayHello", GovernanceMonitor.RULE_DEGRADE));
    }

    @Test
    void listenerFailureNeverReachesTheRefusedCall() {
        GovernanceMonitor.attach((resource, ruleType) -> {
            throw new IllegalStateException("registry is gone");
        });

        // A lost count is cheaper than failing a call that is already being refused.
        assertDoesNotThrow(() -> GovernanceMonitor.refused(
                "com.example.DemoService:sayHello", GovernanceMonitor.RULE_SYSTEM));
    }

    @Test
    void attachingNoneDetachesTheListener() {
        List<String> reports = new ArrayList<>();
        GovernanceMonitor.attach((resource, ruleType) -> reports.add(resource));

        GovernanceMonitor.attach(null);
        GovernanceMonitor.refused("com.example.DemoService:sayHello", GovernanceMonitor.RULE_FLOW);

        assertTrue(reports.isEmpty());
    }

    @Test
    void resetClearsBothDirections() {
        GovernanceMonitor.publish(EMPTY_SOURCE);
        List<String> reports = new ArrayList<>();
        GovernanceMonitor.attach((resource, ruleType) -> reports.add(resource));

        GovernanceMonitor.reset();

        assertNull(GovernanceMonitor.source());
        // The listener is gone with it, so a later report is dropped rather than counted.
        GovernanceMonitor.refused("com.example.DemoService:sayHello", GovernanceMonitor.RULE_OTHER);
        assertTrue(reports.isEmpty());
    }
}
