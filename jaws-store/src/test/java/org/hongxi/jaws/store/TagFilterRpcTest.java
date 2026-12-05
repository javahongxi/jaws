package org.hongxi.jaws.store;

import org.hongxi.jaws.store.client.StoreConsumer;
import org.hongxi.jaws.store.client.StoreProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tag filter over the real protocol: the client hashes its subscription
 * expression and pushes the code set down, the broker coarse-filters at the index
 * layer, and the consumer precise-matches the returned text. A pump subscribed to
 * one tag must sail past messages of other tags (NO_MATCHED_MSG advances the offset)
 * rather than stall, and receive exactly its tag.
 */
class TagFilterRpcTest {

    @TempDir
    Path tempDir;

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private StoreConfig config(String name) {
        StoreConfig config = new StoreConfig();
        config.setStorePath(tempDir.resolve(name).toString());
        config.setMappedFileSizeCommitLog(4096);
        config.setMappedFileSizeConsumeQueue(100 * ConsumeQueue.CQ_STORE_UNIT_SIZE);
        config.setMaxMessageSize(4096);
        config.setHoldScanIntervalMillis(200);
        return config;
    }

    @Test
    void taggedConsumerGetsOnlyItsTagAndSkipsTheRest() throws Exception {
        int port = freePort();
        StoreBroker broker = new StoreBroker(config("tag-rpc"), port);
        broker.start();
        String url = "127.0.0.1:" + port;
        StoreProducer producer = new StoreProducer(url);
        StoreConsumer aGroup = new StoreConsumer(url, "group-a");
        StoreConsumer allGroup = new StoreConsumer(url, "group-all");
        try {
            int aCount = 12;
            int bCount = 30;
            List<String> aReceived = new CopyOnWriteArrayList<>();
            List<String> allReceived = new CopyOnWriteArrayList<>();
            CountDownLatch aLatch = new CountDownLatch(aCount);
            CountDownLatch allLatch = new CountDownLatch(aCount + bCount);
            aGroup.subscribe("tags", 0, "tagA", messages -> {
                for (MessageView view : messages) {
                    aReceived.add(view.bodyAsString());
                    aLatch.countDown();
                }
            });
            allGroup.subscribe("tags", 0, messages -> {
                for (MessageView view : messages) {
                    allReceived.add(view.bodyAsString());
                    allLatch.countDown();
                }
            });
            aGroup.start();
            allGroup.start();

            // Interleave so the tagA consumer repeatedly hits runs of excluded units.
            for (int i = 0; i < bCount; i++) {
                producer.sendSync(StoreMessage.of("tags", 0, "b-" + i, "tagB"));
                if (i < aCount) {
                    producer.sendSync(StoreMessage.of("tags", 0, "a-" + i, "tagA"));
                }
            }

            assertTrue(aLatch.await(15, TimeUnit.SECONDS),
                    "tagA consumer must be woken by its tag past the tagB noise, got " + aReceived);
            assertEquals(aCount, aReceived.size());
            for (String body : aReceived) {
                assertTrue(body.startsWith("a-"), "only tagA bodies: " + aReceived);
            }

            assertTrue(allLatch.await(15, TimeUnit.SECONDS), "* consumer must see everything");
            assertEquals(aCount + bCount, allReceived.size());
        } finally {
            aGroup.shutdown();
            allGroup.shutdown();
            producer.shutdown();
            broker.shutdown();
        }
    }

    /**
     * Precise match on the original text: a subscription for a tag no message carries
     * receives nothing and never stalls, and the broker's NO_MATCHED advance lets the
     * pump keep running (pull count keeps climbing rather than the consumer hanging).
     */
    @Test
    void noMatchSubscriptionStaysAliveWithoutDelivering() throws Exception {
        int port = freePort();
        StoreBroker broker = new StoreBroker(config("tag-nomatch"), port);
        broker.start();
        String url = "127.0.0.1:" + port;
        StoreProducer producer = new StoreProducer(url);
        StoreConsumer consumer = new StoreConsumer(url, "group-none");
        try {
            List<String> received = new CopyOnWriteArrayList<>();
            consumer.subscribe("tags", 0, "tagZ", messages -> received.addAll(
                    messages.stream().map(MessageView::bodyAsString).toList()));
            consumer.start();
            for (int i = 0; i < 10; i++) {
                producer.sendSync(StoreMessage.of("tags", 0, "x-" + i, "tagX"));
            }
            // Give the pump several rounds; a broken offset advance would spin or the
            // consumer would hang. Nothing matches tagZ, so nothing may be delivered.
            Thread.sleep(1000);
            assertTrue(received.isEmpty(), "no message carries tagZ: " + received);
            assertTrue(broker.getMessageStore().getPullCount() > 0, "the pump kept polling past the filtered units");
        } finally {
            consumer.shutdown();
            producer.shutdown();
            broker.shutdown();
        }
    }
}
