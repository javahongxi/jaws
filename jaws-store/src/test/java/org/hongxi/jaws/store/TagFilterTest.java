package org.hongxi.jaws.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Broker-side tag coarse filter: the tagsCode written into the ConsumeQueue's
 * reserved slot drives a pull that never touches the CommitLog for excluded
 * units, advances nextBeginOffset past every scanned unit (matched or not), and
 * distinguishes NO_MATCHED_MSG from NO_NEW_MSG. Exercises the engine directly;
 * the two-stage (hash + original-text) path over RPC is in TagFilterRpcTest.
 */
class TagFilterTest {

    @TempDir
    Path tempDir;

    private StoreConfig config(String name) {
        StoreConfig config = new StoreConfig();
        config.setStorePath(tempDir.resolve(name).toString());
        config.setMappedFileSizeCommitLog(4096);
        config.setMappedFileSizeConsumeQueue(100 * ConsumeQueue.CQ_STORE_UNIT_SIZE);
        config.setMaxMessageSize(4096);
        config.setHoldScanIntervalMillis(50);
        return config;
    }

    private MessageStore started(StoreConfig config) throws IOException {
        MessageStore store = new MessageStore(config);
        store.start();
        return store;
    }

    private void awaitIndex(MessageStore store, String topic, int queueId, long expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (store.getMaxOffsetInQueue(topic, queueId) < expected) {
            assertTrue(System.currentTimeMillis() < deadline, "reput did not catch up in time");
            Thread.sleep(10);
        }
    }

    private void put(MessageStore store, String topic, int queueId, String body, String tags) throws Exception {
        PutResult result = store.putMessageAsync(StoreMessage.of(topic, queueId, body, tags)).get(2, TimeUnit.SECONDS);
        assertEquals(PutStatus.PUT_OK, result.getStatus());
    }

    /** A tagged message round-trips its original text so the consumer can precise-match. */
    @Test
    void tagSurvivesRoundTrip() throws Exception {
        MessageStore store = started(config("roundtrip"));
        put(store, "t", 0, "a", "tagA");
        put(store, "t", 0, "b", "tagB");
        put(store, "t", 0, "none", null);
        awaitIndex(store, "t", 0, 3);

        PullResult all = store.getMessage("t", 0, 0, 32);
        assertEquals(PullStatus.FOUND, all.getStatus());
        List<MessageView> views = all.getMessages();
        assertEquals(3, views.size());
        assertEquals("tagA", views.get(0).getTags());
        assertEquals("tagB", views.get(1).getTags());
        assertNull(views.get(2).getTags());
        store.shutdown();
    }

    /** A specific subscription returns only the matching tag and still advances past all scanned units. */
    @Test
    void filteredPullReturnsOnlyMatchingTagAndAdvancesPastScanned() throws Exception {
        MessageStore store = started(config("filter"));
        put(store, "t", 0, "a1", "tagA");
        put(store, "t", 0, "b1", "tagB");
        put(store, "t", 0, "a2", "tagA");
        awaitIndex(store, "t", 0, 3);

        long[] onlyA = {TagCode.of("t", "tagA")};
        PullResult result = store.getMessage("t", 0, 0, 32, onlyA);
        assertEquals(PullStatus.FOUND, result.getStatus());
        assertEquals(2, result.getMessages().size());
        for (MessageView view : result.getMessages()) {
            assertEquals("tagA", view.getTags());
        }
        // nextBeginOffset runs past all three scanned units, not the two returned — otherwise
        // the next pull rescans the excluded record forever and never catches the tail.
        assertEquals(3, result.getNextBeginOffset());
        store.shutdown();
    }

    /** A subscription nothing satisfies is NO_MATCHED_MSG, not NO_NEW_MSG, and still advances. */
    @Test
    void unmatchedFilterIsReportedSeparately() throws Exception {
        MessageStore store = started(config("nomatch"));
        put(store, "t", 0, "b1", "tagB");
        put(store, "t", 0, "b2", "tagB");
        awaitIndex(store, "t", 0, 2);

        long[] onlyA = {TagCode.of("t", "tagA")};
        PullResult result = store.getMessage("t", 0, 0, 32, onlyA);
        assertEquals(PullStatus.NO_MATCHED_MSG, result.getStatus());
        assertTrue(result.getMessages().isEmpty());
        // Scanned both units, matched none — the offset moves past them so the consumer does
        // not re-read the same excluded region on the next pull.
        assertEquals(2, result.getNextBeginOffset());

        // Once past the tail, the same subscription reads NO_NEW_MSG, the ordinary idle answer.
        PullResult atTail = store.getMessage("t", 0, result.getNextBeginOffset(), 32, onlyA);
        assertEquals(PullStatus.NO_NEW_MSG, atTail.getStatus());
        store.shutdown();
    }

    /** An untagged message (tagsCode 0) is never matched by a specific-tag subscription. */
    @Test
    void untaggedMessageIsExcludedBySpecificTag() throws Exception {
        MessageStore store = started(config("untagged"));
        put(store, "t", 0, "none", null);
        awaitIndex(store, "t", 0, 1);

        long[] onlyA = {TagCode.of("t", "tagA")};
        PullResult result = store.getMessage("t", 0, 0, 32, onlyA);
        assertEquals(PullStatus.NO_MATCHED_MSG, result.getStatus());
        assertEquals(1, result.getNextBeginOffset());
        store.shutdown();
    }

    /** Restart replay rebuilds the ConsumeQueue with tagsCode intact, so the filter survives. */
    @Test
    void rebuildPreservesTagsCode() throws Exception {
        StoreConfig config = config("rebuild");
        MessageStore first = started(config);
        put(first, "t", 0, "a", "tagA");
        put(first, "t", 0, "b", "tagB");
        awaitIndex(first, "t", 0, 2);
        first.shutdown();

        MessageStore second = started(config);
        assertEquals(2, second.getMaxOffsetInQueue("t", 0), "CQ must be rebuilt from replay");
        long[] onlyB = {TagCode.of("t", "tagB")};
        PullResult result = second.getMessage("t", 0, 0, 32, onlyB);
        assertEquals(PullStatus.FOUND, result.getStatus());
        assertEquals(1, result.getMessages().size());
        assertEquals("b", result.getMessages().get(0).bodyAsString());
        second.shutdown();
    }
}
