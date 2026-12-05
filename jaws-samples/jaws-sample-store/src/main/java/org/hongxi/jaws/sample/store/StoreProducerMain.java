package org.hongxi.jaws.sample.store;

import org.hongxi.jaws.store.PutResult;
import org.hongxi.jaws.store.StoreMessage;
import org.hongxi.jaws.store.client.StoreProducer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 *   -Dprops=true                  attach a bornTimestamp property to every message
 * </pre>
 *
 * <p>Bodies carry their index ("msg-&lt;n&gt;"), which is what lets a demo prove a
 * fan-out neither lost nor duplicated anything: the union of what the consumers
 * received has to be exactly the indices that were sent.
 *
 * <p>Every message also carries one application property — {@code bornTimestamp},
 * the producer-side wall clock in millis — so the consumer demo can read it back
 * and report the end-to-end delay. That is the point of the record's property tail:
 * it is the storage-level carrier for whatever an upper-layer feature needs to
 * travel with the message (trace ids, delay levels, transaction markers), and
 * reading it on the far side proves it survived the whole put → CommitLog →
 * ConsumeQueue → pull → wire path. {@code -Dprops=false} sends property-less
 * records again, which keeps the record byte-for-byte the pre-property layout.
 */
public class StoreProducerMain {

    public static void main(String[] args) throws Exception {
        String directUrl = System.getProperty("directUrl", "127.0.0.1:10911");
        int count = Integer.parseInt(System.getProperty("count", "1000"));
        String mode = System.getProperty("mode", "sync");
        String topic = System.getProperty("topic", "store-demo");
        int start = Integer.parseInt(System.getProperty("start", "0"));
        int queues = Integer.parseInt(System.getProperty("queues", "1"));
        boolean props = Boolean.parseBoolean(System.getProperty("props", "true"));

        String registry = System.getProperty("registry");
        StoreProducer producer = registry == null
                ? new StoreProducer(directUrl)
                : new StoreProducer(StoreSampleRegistry.parse(registry), "fastjson2", 3000,
                        StoreProducer.DEFAULT_MAX_INFLIGHT, System.getProperty("loadBalance"));
        long begin = System.nanoTime();
        switch (mode) {
            case "async" -> {
                List<CompletableFuture<PutResult>> futures = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    int index = start + i;
                    futures.add(producer.sendAsync(
                            message(topic, index % queues, index, props)));
                }
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                for (CompletableFuture<PutResult> future : futures) {
                    requireOk(future.join());
                }
            }
            case "oneway" -> {
                for (int i = 0; i < count; i++) {
                    int index = start + i;
                    producer.sendOneway(message(topic, index % queues, index, props));
                }
                // no completion signal by definition; give in-flight requests
                // a moment to drain before the process exits
                Thread.sleep(2000);
            }
            default -> {
                for (int i = 0; i < count; i++) {
                    int index = start + i;
                    requireOk(producer.sendSync(
                            message(topic, index % queues, index, props)));
                }
            }
        }
        long elapsedMillis = (System.nanoTime() - begin) / 1_000_000;
        System.out.printf("Sent %d messages (%s, indices %d..%d over %d queue(s)) in %d ms, %.0f msg/s%n",
                count, mode, start, start + count - 1, queues, elapsedMillis,
                count * 1000.0 / Math.max(1, elapsedMillis));
        producer.shutdown();
    }

    /**
     * One demo message: body "msg-&lt;index&gt;" plus, when {@code props} is set, a
     * single {@code bornTimestamp} property. The property-less branch keeps using the
     * plain three-argument constructor so the record stays exactly the legacy layout.
     */
    private static StoreMessage message(String topic, int queueId, int index, boolean props) {
        byte[] body = ("msg-" + index).getBytes(StandardCharsets.UTF_8);
        if (!props) {
            return new StoreMessage(topic, queueId, body);
        }
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("bornTimestamp", String.valueOf(System.currentTimeMillis()));
        return new StoreMessage(topic, queueId, body, null, properties);
    }

    private static void requireOk(PutResult result) {
        if (!result.isOk()) {
            throw new IllegalStateException("Put rejected: " + result.getStatus());
        }
    }
}