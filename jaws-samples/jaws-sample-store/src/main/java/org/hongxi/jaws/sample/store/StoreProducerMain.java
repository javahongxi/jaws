package org.hongxi.jaws.sample.store;

import org.hongxi.jaws.store.PutResult;
import org.hongxi.jaws.store.StoreMessage;
import org.hongxi.jaws.store.client.StoreProducer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Store producer demo with a throughput readout.
 *
 * <pre>
 * Properties:
 *   -DdirectUrl=127.0.0.1:10911   broker address (direct mode)
 *   -Dregistry=harbor://127.0.0.1:19848   registry mode, overrides directUrl
 *   -DloadBalance=consistentHash  pin one queue to one broker (registry mode)
 *   -Dcount=1000                  messages to send
 *   -Dstart=0                     index of the first message (a second batch continues it)
 *   -Dmode=sync|async|oneway      send semantics (default sync)
 *   -Dtopic=store-demo            target topic
 *   -Dqueues=1                    queue ids round-robined: 0 .. queues-1
 * </pre>
 *
 * <p>Bodies carry their index ("msg-&lt;n&gt;"), which is what lets a demo prove a
 * fan-out neither lost nor duplicated anything: the union of what the consumers
 * received has to be exactly the indices that were sent.
 */
public class StoreProducerMain {

    public static void main(String[] args) throws Exception {
        String directUrl = System.getProperty("directUrl", "127.0.0.1:10911");
        int count = Integer.parseInt(System.getProperty("count", "1000"));
        String mode = System.getProperty("mode", "sync");
        String topic = System.getProperty("topic", "store-demo");
        int start = Integer.parseInt(System.getProperty("start", "0"));
        int queues = Integer.parseInt(System.getProperty("queues", "1"));

        String registry = System.getProperty("registry");
        StoreProducer producer = registry == null
                ? new StoreProducer(directUrl)
                : new StoreProducer(List.of(StoreSampleRegistry.parse(registry)), "fastjson2", 3000,
                        StoreProducer.DEFAULT_MAX_INFLIGHT, System.getProperty("loadBalance"));
        long begin = System.nanoTime();
        switch (mode) {
            case "async" -> {
                List<CompletableFuture<PutResult>> futures = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    int index = start + i;
                    futures.add(producer.sendAsync(
                            StoreMessage.of(topic, index % queues, "msg-" + index)));
                }
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                for (CompletableFuture<PutResult> future : futures) {
                    requireOk(future.join());
                }
            }
            case "oneway" -> {
                for (int i = 0; i < count; i++) {
                    int index = start + i;
                    producer.sendOneway(StoreMessage.of(topic, index % queues, "msg-" + index));
                }
                // no completion signal by definition; give in-flight requests
                // a moment to drain before the process exits
                Thread.sleep(2000);
            }
            default -> {
                for (int i = 0; i < count; i++) {
                    int index = start + i;
                    requireOk(producer.sendSync(
                            StoreMessage.of(topic, index % queues, "msg-" + index)));
                }
            }
        }
        long elapsedMillis = (System.nanoTime() - begin) / 1_000_000;
        System.out.printf("Sent %d messages (%s, indices %d..%d over %d queue(s)) in %d ms, %.0f msg/s%n",
                count, mode, start, start + count - 1, queues, elapsedMillis,
                count * 1000.0 / Math.max(1, elapsedMillis));
        producer.shutdown();
    }

    private static void requireOk(PutResult result) {
        if (!result.isOk()) {
            throw new IllegalStateException("Put rejected: " + result.getStatus());
        }
    }
}