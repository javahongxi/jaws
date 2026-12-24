package org.hongxi.jaws.store.client;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the group membership channel: two members of one group listed
 * against the in-process registry see each other, another group's members stay
 * out of the listing, an identity never collapses because each member holds a
 * distinct port, withdrawing shrinks the roster, and an instance that published
 * to nothing (or whose center stopped answering) falls back to sole membership
 * instead of inventing peers. The local registry is used deliberately: it is
 * synchronous, so every assertion is a direct call rather than a wait.
 */
class PeerDirectoryTest {

    private static RegistryConfig localRegistry() {
        RegistryConfig registryConfig = new RegistryConfig();
        registryConfig.setId("storePeers");
        registryConfig.setProtocol(JawsConstants.REGISTRY_PROTOCOL_LOCAL);
        registryConfig.setAddress("127.0.0.1:0");
        return registryConfig;
    }

    private static PeerDirectory published(String group, String consumerId) {
        PeerDirectory directory = new PeerDirectory(localRegistry(), group, consumerId);
        directory.start();
        return directory;
    }

    @Test
    void membersOfOneGroupSeeEachOther() {
        PeerDirectory first = published("peer-group-a", "host-1");
        PeerDirectory second = published("peer-group-a", "host-2");
        try {
            assertEquals(List.of("host-1", "host-2"), first.members());
            assertEquals(List.of("host-1", "host-2"), second.members());
            // Distinct identity ports are what keeps two members on one host from
            // collapsing into a single registry instance.
            assertNotEquals(first.getMemberUrl().getPort(), second.getMemberUrl().getPort());
            assertEquals(first.getMemberUrl().getHost(), second.getMemberUrl().getHost());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void theListingCarriesTheGroupAndThePeerServiceItWasPublishedUnder() {
        PeerDirectory directory = published("peer-group-b", "host-9");
        try {
            URL url = directory.getMemberUrl();
            assertEquals(PeerDirectory.PEER_SERVICE, url.getPath());
            assertEquals("peer-group-b", url.getGroup());
            assertEquals(JawsConstants.ENDPOINT_TYPE_REFERENCE,
                    url.getParameter(UrlParam.Identity.ENDPOINT_TYPE.getName()));
            assertEquals("host-9", url.getParameter(PeerDirectory.PARAM_CONSUMER_ID));
            assertEquals(List.of("host-9"), directory.members());
        } finally {
            directory.close();
        }
    }

    @Test
    void anotherGroupsMembersStayOutOfTheListing() {
        PeerDirectory mine = published("peer-group-c", "mine");
        PeerDirectory theirs = published("peer-group-d", "theirs");
        try {
            assertEquals(List.of("mine"), mine.members(), "a different consumer group is a different roster");
            assertEquals(List.of("theirs"), theirs.members());
        } finally {
            mine.close();
            theirs.close();
        }
    }

    @Test
    void closeWithdrawsTheMemberFromItsPeers() {
        PeerDirectory staying = published("peer-group-e", "staying");
        PeerDirectory leaving = published("peer-group-e", "leaving");
        try {
            assertEquals(List.of("leaving", "staying"), staying.members());
            leaving.close();
            assertEquals(List.of("staying"), staying.members(), "a graceful exit is visible immediately");
        } finally {
            staying.close();
        }
    }

    @Test
    void anInstanceWithNoRegistryReportsOnlyItself() {
        // No registry configured: membership degrades to the pre-rebalance shape,
        // and the identity socket is never even needed.
        PeerDirectory directory = new PeerDirectory(null, "peer-group-f", "lonely");
        directory.start();
        try {
            assertEquals(List.of("lonely"), directory.members());
        } finally {
            directory.close();
        }
    }

    @Test
    void selfStaysOnTheRosterEvenWhenNothingAnswers() {
        PeerDirectory directory = published("peer-group-g", "self-only");
        assertTrue(directory.members().contains("self-only"), "a listing never loses its own reader");
        // Once the published registry is gone the answer stays "just me" rather than empty, so a
        // consumer is never talked out of the queues it is holding.
        directory.close();
        assertEquals(List.of("self-only"), directory.members());
        directory.close();
    }

    @Test
    void aPeerChangePushesToTheSubscriberWithoutWaitingForATick() {
        // The in-process registry notifies synchronously on register/unregister, so this is
        // a direct call rather than a wait: subscribing must deliver the current roster once
        // up front, then push on a peer publishing, then stop once this member unsubscribes.
        AtomicInteger pushes = new AtomicInteger();
        PeerDirectory first = new PeerDirectory(localRegistry(), "peer-group-h", "first");
        first.start(pushes::incrementAndGet);
        int afterSubscribe = pushes.get();
        assertTrue(afterSubscribe >= 1, "subscribing delivers the current roster without a poll");

        PeerDirectory second = new PeerDirectory(localRegistry(), "peer-group-h", "second");
        second.start();
        try {
            assertEquals(afterSubscribe + 1, pushes.get(),
                    "a peer publishing must push to the subscriber, not wait out the 5s tick");
        } finally {
            first.close();
            // Retiring the subscription means a later change no longer reaches this member.
            int afterClose = pushes.get();
            PeerDirectory third = new PeerDirectory(localRegistry(), "peer-group-h", "third");
            third.start();
            try {
                assertEquals(afterClose, pushes.get(), "no push reaches a closed member");
            } finally {
                third.close();
            }
            second.close();
        }
    }
}
