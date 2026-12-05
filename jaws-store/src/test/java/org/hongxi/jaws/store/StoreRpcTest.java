package org.hongxi.jaws.store;

import org.hongxi.jaws.store.client.StoreConsumer;
import org.hongxi.jaws.store.client.StoreProducer;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end test over the real jaws protocol: StoreBroker + StoreProducer
 * + StoreConsumer on a local Netty port. The consumer starts before any
 * message exists, so its first pulls exercise long polling over RPC.
 */
class StoreRpcTest {

    @TempDir
    Path tempDir;

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * Small mapped files, like the other RPC tests: these exercise the wire
     * protocol, not the storage shape, and the 1G default commitlog costs
     * seconds of mmap warm-up per broker start.
     */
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
    void produceConsumeOverJawsProtocol() throws Exception {
        StoreConfig config = config("store");

        int port = freePort();
        StoreBroker broker = new StoreBroker(config, port);
        broker.start();
        String directUrl = "127.0.0.1:" + port;
        StoreProducer producer = new StoreProducer(directUrl);
        StoreConsumer consumer = new StoreConsumer(directUrl, "rpc-test-group");
        try {
            int total = 50;
            List<String> received = new CopyOnWriteArrayList<>();
            CountDownLatch latch = new CountDownLatch(total);
            consumer.subscribe("rpc-demo", 0, messages -> {
                for (MessageView view : messages) {
                    received.add(view.bodyAsString());
                    latch.countDown();
                }
            });
            consumer.start();

            for (int i = 0; i < total; i++) {
                PutResult result = producer.sendSync(StoreMessage.of("rpc-demo", 0, "msg-" + i));
                assertEquals(PutStatus.PUT_OK, result.getStatus());
            }
            assertTrue(latch.await(15, TimeUnit.SECONDS), "consumer should receive all messages");
            assertEquals(total, received.size());
            // No cross-RPC FIFO here: queue offsets are assigned under the broker's
            // global append lock, and puts run inline on the multi-threaded RPC dispatch
            // pool, so two sequential sends handled by different workers may race for the
            // lock and land in either order.
            // The broker promises dense offsets matching physical order (pinned by
            // concurrentProducersOnOneQueueNeverExposeIndexHoles), never send order —
            // so pin completeness and distinctness, not the arrival sequence.
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                expected.add("msg-" + i);
            }
            List<String> actual = new ArrayList<>(received);
            // Sort both sides lexicographically ("msg-10" < "msg-2" as strings);
            // the point is set equality, not numeric order.
            Collections.sort(expected);
            Collections.sort(actual);
            assertEquals(expected, actual);
        } finally {
            consumer.shutdown();
            producer.shutdown();
            broker.shutdown();
        }
    }

    /**
     * Properties must cross the wire POJO round-trip (fastjson2) intact, not just
     * the storage layout — the map is part of the RPC write payload.
     */
    @Test
    void propertiesSurviveRpcRoundTrip() throws Exception {
        StoreConfig config = config("store-props");

        int port = freePort();
        StoreBroker broker = new StoreBroker(config, port);
        broker.start();
        String directUrl = "127.0.0.1:" + port;
        StoreProducer producer = new StoreProducer(directUrl);
        StoreConsumer consumer = new StoreConsumer(directUrl, "props-group");
        try {
            Map<String, String> properties = new LinkedHashMap<>();
            properties.put("orderId", "1001");
            properties.put("trace", "abc-123");
            List<Map<String, String>> received = new CopyOnWriteArrayList<>();
            CountDownLatch latch = new CountDownLatch(1);
            consumer.subscribe("props-demo", 0, messages -> {
                for (MessageView view : messages) {
                    received.add(view.getProperties());
                    latch.countDown();
                }
            });
            consumer.start();

            PutResult result = producer.sendSync(new StoreMessage("props-demo", 0,
                    "payload".getBytes(StandardCharsets.UTF_8), "tagA", properties));
            assertEquals(PutStatus.PUT_OK, result.getStatus());
            assertTrue(latch.await(15, TimeUnit.SECONDS), "consumer should receive the message");
            assertEquals(List.of(properties), received);
        } finally {
            consumer.shutdown();
            producer.shutdown();
            broker.shutdown();
        }
    }

    /**
     * Short polling (suspendTimeoutMillis <= 0): the broker never holds an empty
     * read, so it returns instantly. The consumer must space out the next pump by
     * the configured interval instead of hammering the broker. A busy loop would
     * fire hundreds of pulls in the same window; we assert the count stays in the
     * range the interval implies.
     */
    @Test
    void shortPollingSpacesOutEmptyPulls() throws Exception {
        StoreConfig config = config("store-sp");

        int port = freePort();
        StoreBroker broker = new StoreBroker(config, port);
        broker.start();
        String directUrl = "127.0.0.1:" + port;
        StoreConsumer consumer = new StoreConsumer(directUrl, "short-poll-group");
        try {
            consumer.setSuspendTimeoutMillis(0);        // disable the broker hold
            consumer.setShortPollingIntervalMillis(500); // one empty round every 500ms
            consumer.subscribe("sp-demo", 0, messages -> { });
            consumer.start();

            Thread.sleep(2100);
            long pulls = broker.getMessageStore().getPullCount();
            // ~2100ms / 500ms = ~4-5 rounds (+ initial kick). Lower bound proves the
            // pump is actually running; the tight upper bound proves it backed off
            // instead of busy-looping (which would be in the hundreds).
            assertTrue(pulls >= 2, "expected multiple short-poll rounds, got " + pulls);
            assertTrue(pulls <= 15, "short polling should be spaced by the interval, got "
                    + pulls + " pulls in ~2.1s");
        } finally {
            consumer.shutdown();
            broker.shutdown();
        }
    }

    /**
     * Batch send over the real protocol: one wire call carries several records,
     * results come back in order, and the consumer pump delivers every one. This
     * exercises the large-frame write path a single put never produces.
     */
    @Test
    void batchSendDeliveredOverJawsProtocol() throws Exception {
        StoreConfig config = config("store-batch");

        int port = freePort();
        StoreBroker broker = new StoreBroker(config, port);
        broker.start();
        String directUrl = "127.0.0.1:" + port;
        StoreProducer producer = new StoreProducer(directUrl);
        StoreConsumer consumer = new StoreConsumer(directUrl, "batch-group");
        try {
            int total = 20;
            List<String> received = new CopyOnWriteArrayList<>();
            CountDownLatch latch = new CountDownLatch(total);
            consumer.subscribe("batch-demo", 0, messages -> {
                for (MessageView view : messages) {
                    received.add(view.bodyAsString());
                    latch.countDown();
                }
            });
            consumer.start();

            List<StoreMessage> batch = new java.util.ArrayList<>();
            for (int i = 0; i < total; i++) {
                batch.add(StoreMessage.of("batch-demo", 0, "bm-" + i));
            }
            List<PutResult> results = producer.sendBatchSync(batch);
            assertEquals(total, results.size());
            for (int i = 0; i < total; i++) {
                assertEquals(PutStatus.PUT_OK, results.get(i).getStatus());
                assertEquals(i, results.get(i).getQueueOffset(), "batch offsets stay dense and ordered");
            }
            assertTrue(latch.await(15, TimeUnit.SECONDS), "consumer should receive the whole batch");
            assertEquals(total, received.size());
            List<String> expected = new java.util.ArrayList<>();
            for (int i = 0; i < total; i++) {
                expected.add("bm-" + i);
            }
            assertTrue(received.containsAll(expected), "every batch body must be delivered");
        } finally {
            consumer.shutdown();
            producer.shutdown();
            broker.shutdown();
        }
    }

    /**
     * Regression for shutdown noise: when a broker is already gone the lease hand-back
     * cannot land, and its in-memory lease dies with it — an expected outcome, not a
     * fault. Attaching a direct-mode ordered consumer then taking the broker down before
     * consumer.shutdown() reproduces the path that used to log a WARN with a stack. The
     * release must instead take the quiet debug skip, producing no WARN at all. Only the
     * ordered path holds a lease to hand back, so the consumer is set orderly here.
     */
    @Test
    void shutdownAgainstDownBrokerSkipsLeaseReleaseQuietly() throws Exception {
        StoreConfig config = config("store-quiet");

        int port = freePort();
        StoreBroker broker = new StoreBroker(config, port);
        broker.start();
        String directUrl = "127.0.0.1:" + port;
        StoreConsumer consumer = new StoreConsumer(directUrl, "quiet-shutdown-group");
        consumer.setOrderly(true);

        // Capture StoreConsumer's own log while the shutdown path runs.
        Logger log = (Logger) LoggerFactory.getLogger(StoreConsumer.class);
        Level previous = log.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        log.addAppender(appender);
        log.setLevel(Level.DEBUG);

        boolean brokerDown = false;
        boolean consumerDown = false;
        try {
            consumer.subscribe("quiet-demo", 0, messages -> { });
            consumer.start();

            // Broker dies while the consumer still holds the queue attached: direct mode
            // never re-detects the loss, so shutdown still attempts the hand-back.
            broker.shutdown();
            brokerDown = true;
            consumer.shutdown();
            consumerDown = true;

            boolean warned = appender.list.stream().anyMatch(e ->
                    e.getLevel() == Level.WARN
                            && e.getFormattedMessage().contains("Lease release on shutdown failed"));
            boolean skipped = appender.list.stream().anyMatch(e ->
                    e.getLevel() == Level.DEBUG
                            && e.getFormattedMessage().contains("Skipping lease hand-back"));
            assertFalse(warned, "shutdown must not warn when the broker is unreachable");
            assertTrue(skipped, "the unreachable hand-back should take the quiet debug skip");
        } finally {
            log.detachAppender(appender);
            appender.stop();
            log.setLevel(previous);
            if (!consumerDown) {
                consumer.shutdown();
            }
            if (!brokerDown) {
                broker.shutdown();
            }
        }
    }

    /**
     * The concurrent path holds no lease, so there is nothing to hand back on shutdown. A
     * direct-mode consumer that is not orderly attaches and pumps without ever claiming, the
     * broker's lease table stays empty while it runs, and its clean stop sends no release —
     * locking the narrowed semantics that exclusivity is an ordered-consumption feature only.
     */
    @Test
    void concurrentConsumerClaimsNoLeaseAndReleasesNone() throws Exception {
        StoreConfig config = config("store-no-lease");
        int port = freePort();
        StoreBroker broker = new StoreBroker(config, port);
        broker.start();
        String directUrl = "127.0.0.1:" + port;
        StoreProducer producer = new StoreProducer(directUrl);
        StoreConsumer consumer = new StoreConsumer(directUrl, "no-lease-group");
        consumer.setOrderly(false);
        try {
            AtomicInteger delivered = new AtomicInteger();
            CountDownLatch latch = new CountDownLatch(3);
            consumer.subscribe("no-lease", 0, messages -> {
                delivered.addAndGet(messages.size());
                messages.forEach(m -> latch.countDown());
            });
            consumer.start();
            assertEquals(0, broker.getLeaseStore().size(),
                    "a concurrent consumer claims no lease");
            for (int i = 0; i < 3; i++) {
                assertEquals(PutStatus.PUT_OK,
                        producer.sendSync(StoreMessage.of("no-lease", 0, "n-" + i)).getStatus());
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the concurrent consumer must still consume");
            assertEquals(0, broker.getLeaseStore().size(), "consuming never created a lease");
            consumer.shutdown();
            assertEquals(0, broker.getLeaseStore().size(),
                    "a concurrent shutdown neither claims nor releases anything");
        } finally {
            consumer.shutdown();
            producer.shutdown();
            broker.shutdown();
        }
    }

    /**
     * A graceful shutdown must leave the group's stored offset equal to what the listener has
     * already seen, with no settle wait after shutdown() returns: that return is the moment by
     * which the delivered progress must already stand in the broker's table. The drain in
     * StoreConsumer.shutdown() is what makes this an ordering guarantee rather than an outcome.
     *
     * <p>Honest scope: before the drain existed this assertion still passed, because the lease
     * hand-back's own round trip usually left the trailing fire-and-forget commit time to land
     * first. The window is real but needs the release to get ahead of the commit — forcing that
     * order lost 11 of 20 rounds, and lost them silently, since a fenced commit answers with the
     * offset that currently stands instead of failing. So this test guards the contract; it does
     * not reproduce the race by itself. The release that competes with the drain only exists on
     * the ordered path, so the consumer is set orderly.
     */
    @Test
    void gracefulShutdownFlushesTheDeliveredProgress() throws Exception {
        int total = 8;
        for (int round = 0; round < 12; round++) {
            StoreConfig config = config("drain-" + round);
            int port = freePort();
            StoreBroker broker = new StoreBroker(config, port);
            broker.start();
            String directUrl = "127.0.0.1:" + port;
            StoreProducer producer = new StoreProducer(directUrl);
            StoreConsumer consumer = new StoreConsumer(directUrl, "drain-group");
            consumer.setOrderly(true);
            try {
                AtomicInteger delivered = new AtomicInteger();
                CountDownLatch latch = new CountDownLatch(total);
                consumer.subscribe("drain-demo", 0, messages -> {
                    delivered.addAndGet(messages.size());
                    messages.forEach(m -> latch.countDown());
                });
                consumer.start();
                for (int i = 0; i < total; i++) {
                    assertEquals(PutStatus.PUT_OK,
                            producer.sendSync(StoreMessage.of("drain-demo", 0, "d-" + i)).getStatus());
                }
                assertTrue(latch.await(15, TimeUnit.SECONDS),
                        "round " + round + " delivered only " + delivered.get());
                consumer.shutdown();
                Long stored = broker.getOffsetStore().queryOffset("drain-group", "drain-demo", 0);
                assertEquals(total, stored == null ? -1L : stored,
                        "round " + round + ": the delivered progress must stand in the broker once shutdown returns");
            } finally {
                consumer.shutdown();
                producer.shutdown();
                broker.shutdown();
            }
        }
    }
}