package org.hongxi.jaws.sample.store;

import org.hongxi.jaws.store.MessageView;
import org.hongxi.jaws.store.client.StoreConsumer;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Store consumer demo. The {@code expected} property selects between two shapes:
 * wait for a message count and exit (the store / store-cluster one-shot), or run
 * for a bounded soak while logging every body it receives (the store-rebalance
 * demo, where two instances of one group split the fleet's queues and the script
 * unions their keys to show nothing was delivered twice or dropped).
 *
 * <pre>
 * Properties:
 *   -DdirectUrl=127.0.0.1:10911   broker address(es), comma-separated
 *   -Dregistry=harbor://127.0.0.1:19848   registry mode, overrides directUrl
 *   -Dexpected=1000               messages to wait for; 0 or less runs soak mode
 *   -DsoakSeconds=20              soak-mode runtime (used when expected &lt;= 0)
 *   -DreportSeconds=2             soak-mode progress line interval
 *   -DprintKeys=true              log every received body as "KEY &lt;body&gt;"
 *   -DconsumerId=c1               pin the instance identity (default: generated)
 *   -Dgroup=store-demo-group      consumer group (broker-side offset key)
 *   -Dtopic=store-demo            source topic
 *   -Dqueues=1                    queue ids subscribed: 0 .. queues-1
 *   -Dorderly=true                ordered consumption (default): a per-queue server-side
 *                                 lease makes one reader per queue and lets the rebalance
 *                                 demo promise no message is delivered twice; false runs the
 *                                 concurrent path (CLUSTERING at-least-once), which claims no
 *                                 lease and may duplicate during a convergence window
 * </pre>
 *
 * <p>Progress lives on the broker, so a re-run resumes where the group left off.
 * A group the broker has never seen starts at the queue tail and skips whatever
 * is already in the log — start these consumers before the producer when the demo
 * needs every message (which is also what the long-polling hold wants).
 */
public class StoreConsumerMain {

    public static void main(String[] args) throws Exception {
        String directUrl = System.getProperty("directUrl", "127.0.0.1:10911");
        int expected = Integer.parseInt(System.getProperty("expected", "1000"));
        int soakSeconds = Integer.parseInt(System.getProperty("soakSeconds", "20"));
        int reportSeconds = Integer.parseInt(System.getProperty("reportSeconds", "2"));
        int queues = Integer.parseInt(System.getProperty("queues", "1"));
        boolean printKeys = Boolean.parseBoolean(System.getProperty("printKeys", "false"));
        String group = System.getProperty("group", "store-demo-group");
        String topic = System.getProperty("topic", "store-demo");
        // Ordered by default: the rebalance demo unions two instances' keys and promises no
        // message reached both, which only holds when a queue has one server-side-fenced reader.
        boolean orderly = Boolean.parseBoolean(System.getProperty("orderly", "true"));

        boolean soak = expected <= 0;
        AtomicInteger received = new AtomicInteger();
        CountDownLatch latch = soak ? null : new CountDownLatch(expected);
        String registry = System.getProperty("registry");
        StoreConsumer consumer = registry == null
                ? new StoreConsumer(directUrl, group)
                : new StoreConsumer(StoreSampleRegistry.parse(registry), group);
        consumer.setOrderly(orderly);
        String consumerId = System.getProperty("consumerId");
        if (consumerId != null && !consumerId.isEmpty()) {
            consumer.setConsumerId(consumerId);
        }
        for (int queueId = 0; queueId < queues; queueId++) {
            consumer.subscribe(topic, queueId, messages -> {
                received.addAndGet(messages.size());
                for (MessageView message : messages) {
                    if (printKeys) {
                        System.out.println("KEY " + message.bodyAsString());
                    }
                    if (latch != null) {
                        latch.countDown();
                    }
                }
            });
        }
        // Under orderly, SIGTERM has to take the graceful path — drain the delivered offsets,
        // then hand the leases back — because that is exactly the scale-down being measured: a
        // peer adopts on the released lease instead of waiting out its expiry. Under concurrent
        // there is no lease to release, so the peer simply adopts on the next reconcile pass.
        // The flag keeps this and the normal exit from running the sequence twice.
        AtomicBoolean closed = new AtomicBoolean();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (closed.compareAndSet(false, true)) {
                consumer.shutdown();
            }
        }, "store-consumer-shutdown-hook"));
        consumer.start();
        System.out.println("Consumer " + consumer.getConsumerId() + " started, queues=" + queues + (soak
                ? ", soaking " + soakSeconds + "s ..."
                : ", waiting for " + expected + " messages ..."));

        boolean complete;
        if (soak) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(soakSeconds);
            while (System.nanoTime() < deadline) {
                Thread.sleep(TimeUnit.SECONDS.toMillis(reportSeconds));
                System.out.println("PROGRESS received=" + received.get());
            }
            // A soak always ends on schedule; whether it saw everything is the
            // script's call, made from the keys both instances printed.
            complete = true;
        } else {
            complete = latch.await(30, TimeUnit.SECONDS);
        }
        System.out.println("Received " + received.get() + " message(s), complete=" + complete);
        if (closed.compareAndSet(false, true)) {
            consumer.shutdown();
        }
        if (!complete) {
            System.exit(1);
        }
    }
}
