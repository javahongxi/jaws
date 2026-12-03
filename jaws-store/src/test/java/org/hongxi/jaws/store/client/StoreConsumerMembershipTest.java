package org.hongxi.jaws.store.client;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.RegistryConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for how a consumer exposes its group roster: an instance in registry
 * mode publishes itself and primes its member view at start, so an instance that
 * starts second already sees the one before it, while an instance with no registry
 * at all (direct mode) reports only itself — which is what keeps the
 * one-instance-per-group rule intact there. No broker is involved: membership is a
 * naming-side concern, and the local registry answers synchronously so nothing waits.
 */
class StoreConsumerMembershipTest {

    private static RegistryConfig localRegistry() {
        RegistryConfig registryConfig = new RegistryConfig();
        registryConfig.setId("storePeers");
        registryConfig.setProtocol(JawsConstants.REGISTRY_PROTOCOL_LOCAL);
        registryConfig.setAddress("127.0.0.1:0");
        return registryConfig;
    }

    @Test
    void aSecondConsumerSeesTheFirstFromItsOwnStart() {
        StoreConsumer first = new StoreConsumer(localRegistry(), "roster-group");
        StoreConsumer second = new StoreConsumer(localRegistry(), "roster-group");
        first.setConsumerId("roster-1");
        second.setConsumerId("roster-2");
        try {
            first.start();
            second.start();
            // The start-time refresh is synchronous, so the newcomer's roster is
            // complete the moment start() returns — no discovery interval to wait out.
            assertEquals(List.of("roster-1", "roster-2"), second.currentMembers());
            // Whoever started earlier still lists at least itself; its own view catches
            // up on the next tick, which the tick-driven path is responsible for.
            assertTrue(first.currentMembers().contains("roster-1"), "a consumer never leaves its own roster");
        } finally {
            first.shutdown();
            second.shutdown();
        }
    }

    @Test
    void twoGroupsKeepSeparateRosters() {
        StoreConsumer alpha = new StoreConsumer(localRegistry(), "group-alpha");
        StoreConsumer beta = new StoreConsumer(localRegistry(), "group-beta");
        alpha.setConsumerId("alpha-1");
        beta.setConsumerId("beta-1");
        try {
            alpha.start();
            beta.start();
            assertEquals(List.of("alpha-1"), alpha.currentMembers());
            assertEquals(List.of("beta-1"), beta.currentMembers());
        } finally {
            alpha.shutdown();
            beta.shutdown();
        }
    }

    @Test
    void directModeReportsSoleMembership() {
        // Direct mode never builds a membership channel, so the roster this instance
        // allocates against is exactly itself.
        StoreConsumer consumer = new StoreConsumer("127.0.0.1:20999", "direct-group");
        consumer.setConsumerId("direct-1");
        assertEquals(List.of("direct-1"), consumer.currentMembers());
        consumer.shutdown();
    }
}
