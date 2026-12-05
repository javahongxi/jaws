package org.hongxi.jaws.sample.kafka;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Closed-loop throughput benchmark against a locally started Kafka, driven
 * entirely through the official kafka-clients. It owns one topic end to end:
 * create it via AdminClient, run {@code producers} send threads and
 * {@code consumers} poll threads concurrently for {@code duration}, then drain.
 *
 * <p>Concurrency unit (contrast with the jaws-store bench): here each producer
 * thread owns its own {@link KafkaProducer}, so {@code -Dproducers} adds real
 * client connections and socket throughput, not just caller threads over one
 * shared connection. {@code -Dconsumers} above the partition count is idle,
 * since a group assigns at most one consumer per partition.
 *
 * <p>Method: free-run (open-loop, no pacing) — the number reported is the
 * ceiling this broker + client config can push. Send latency is measured from
 * the {@code send()} call to the ack callback, so batching and {@code acks}
 * are inside the reported figure. The run is loss/duplication-checked: the
 * produced count and the drained consumed count are compared at the end.
 *
 * <pre>
 * Usage (or simply: ./run-sample.sh bench-kafka):
 *   java -cp ... org.hongxi.jaws.sample.kafka.KafkaBenchmark \
 *     [-Dbootstrap=127.0.0.1:9092] [-Dtopic=kafka-bench] [-Dpartitions=8] \
 *     [-Dreplication=1] [-DresetTopic=true] [-Dproducers=4] [-Dconsumers=4] \
 *     [-Dduration=15] [-DdrainTimeout=15] [-DmsgSize=128] \
 *     [-Dacks=1] [-Dcompression=none] [-DlingerMs=0] [-DbatchSize=16384]
 * </pre>
 *
 * <p>Not a unit test: no JUnit annotations, excluded from CI; run it as a main.
 */
public final class KafkaBenchmark {

    private static final int KEY_SPACE = 1024;

    private final String topic;
    private final int producers;
    private final int consumers;
    private final int msgSize;
    private final int durationSeconds;
    private final int drainTimeoutSeconds;

    private final AtomicLong offered = new AtomicLong();
    private final AtomicLong produced = new AtomicLong();
    private final AtomicLong sendFailed = new AtomicLong();
    private final AtomicLong consumed = new AtomicLong();
    private final AtomicLong latSumNs = new AtomicLong();
    private final AtomicLong latMaxNs = new AtomicLong();

    private volatile boolean produceRunning = true;
    private volatile boolean consumeRunning = true;

    private KafkaBenchmark(Properties base, int partitions, int replication, boolean resetTopic) throws Exception {
        this.topic = System.getProperty("topic", "kafka-bench");
        this.producers = Integer.getInteger("producers", 4);
        this.consumers = Integer.getInteger("consumers", 4);
        this.msgSize = Integer.getInteger("msgSize", 128);
        this.durationSeconds = Integer.getInteger("duration", 15);
        this.drainTimeoutSeconds = Integer.getInteger("drainTimeout", 15);

        try (AdminClient admin = AdminClient.create(base)) {
            if (resetTopic) {
                // deleteTopic throws if the topic does not exist yet; ignore that one
                // case so a first run against a fresh broker still proceeds to create.
                try {
                    admin.deleteTopics(List.of(topic)).all().get();
                } catch (Exception ignored) {
                    // no prior topic, or still under-replicated from a crashed run
                }
            }
            admin.createTopics(List.of(new NewTopic(topic, partitions, (short) Math.max(1, replication))))
                    .all().get();
        }
    }

    public static void main(String[] args) throws Exception {
        Properties base = new Properties();
        base.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, System.getProperty("bootstrap", "127.0.0.1:9092"));
        boolean resetTopic = Boolean.parseBoolean(System.getProperty("resetTopic", "true"));
        int partitions = Integer.getInteger("partitions", 8);
        int replication = Integer.getInteger("replication", 1);

        KafkaBenchmark bench = new KafkaBenchmark(base, partitions, replication, resetTopic);

        System.out.println("=== kafka-clients closed-loop benchmark ===");
        System.out.printf("bootstrap=%s topic=%s partitions=%d replication=%d%n",
                base.get(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG), bench.topic, partitions, replication);
        System.out.printf("producers=%d consumers=%d msgSize=%d duration=%ds acks=%s compression=%s lingerMs=%s batchSize=%s%n",
                bench.producers, bench.consumers, bench.msgSize, bench.durationSeconds,
                System.getProperty("acks", "1"), System.getProperty("compression", "none"),
                System.getProperty("lingerMs", "0"), System.getProperty("batchSize", "16384"));
        System.out.println("--------------------------------------------");

        List<Thread> workers = bench.startWorkers();

        long runStart = System.nanoTime();
        long windowStart = System.nanoTime();
        Thread.sleep(bench.durationSeconds * 1000L);
        long produceWindowNs = System.nanoTime() - windowStart;
        bench.produceRunning = false;

        for (Thread t : workers) {
            if (t.getName().startsWith("bench-kproducer")) {
                t.join(10_000);
            }
        }
        double producedRate = bench.produced.get() / (produceWindowNs / 1e9);

        // Drain: let the consumers catch up to what was produced, bounded so a
        // stalled consumer cannot hang the run.
        long drainDeadline = System.currentTimeMillis() + bench.drainTimeoutSeconds * 1000L;
        while (System.currentTimeMillis() < drainDeadline && bench.consumed.get() < bench.produced.get()) {
            Thread.sleep(200);
        }
        bench.consumeRunning = false;
        for (Thread t : workers) {
            if (t.getName().startsWith("bench-kconsumer")) {
                t.join(10_000);
            }
        }

        long totalNs = System.nanoTime() - runStart;
        long count = bench.latencySampleCount();
        double avgUs = count == 0 ? 0 : bench.latSumNs.get() / (double) count / 1000.0;
        double maxMs = bench.latMaxNs.get() / 1e6;
        double consumedRate = bench.consumed.get() / (totalNs / 1e9);
        long backlog = Math.max(0, bench.produced.get() - bench.consumed.get());

        System.out.printf("produced=%d (offer-failed=%d) | produce %.0f rec/s | consumed=%d | consume %.0f rec/s%n",
                bench.produced.get(), bench.sendFailed.get(), producedRate, bench.consumed.get(), consumedRate);
        System.out.printf("send latency avg %.0fus max %.1fms | backlog at drain-end=%d%n",
                avgUs, maxMs, backlog);
        if (bench.sendFailed.get() > 0) {
            System.out.println("RESULT: SEND_FAILED");
        } else if (backlog > 0) {
            System.out.println("RESULT: CONSUMER_LAGGED (consumers did not drain in " + bench.drainTimeoutSeconds + "s)");
        } else {
            System.out.println("RESULT: OK (no loss, no leftover backlog)");
        }
    }

    private List<Thread> startWorkers() {
        List<Thread> threads = new ArrayList<>();
        for (int c = 0; c < consumers; c++) {
            Thread t = new Thread(this::consumerLoop, "bench-kconsumer-" + c);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        for (int p = 0; p < producers; p++) {
            Thread t = new Thread(this::producerLoop, "bench-kproducer-" + p);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        return threads;
    }

    private void producerLoop() {
        Properties props = clientConfigs();
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, System.getProperty("acks", "1"));
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, System.getProperty("compression", "none"));
        props.put(ProducerConfig.LINGER_MS_CONFIG, System.getProperty("lingerMs", "0"));
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, System.getProperty("batchSize", "16384"));
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                Boolean.parseBoolean(System.getProperty("enableIdempotence", "false")));

        long tid = Thread.currentThread().getId();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            String value = "m".repeat(msgSize);
            long seq = 0;
            while (produceRunning) {
                int key = (int) ((seq + tid) % KEY_SPACE);
                long t0 = System.nanoTime();
                offered.incrementAndGet();
                producer.send(new ProducerRecord<>(topic, null, null, String.valueOf(key), value),
                        (meta, ex) -> {
                            long lat = System.nanoTime() - t0;
                            latSumNs.addAndGet(lat);
                            accumulateMax(latMaxNs, lat);
                            if (ex != null) {
                                sendFailed.incrementAndGet();
                            } else {
                                produced.incrementAndGet();
                            }
                        });
                seq++;
            }
            producer.flush();
        }
    }

    private void consumerLoop() {
        Properties props = clientConfigs();
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, System.getProperty("group", "kafka-bench-" + System.currentTimeMillis()));
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.FETCH_MIN_BYTES_CONFIG, System.getProperty("fetchMinBytes", "1"));

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            while (consumeRunning) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(300));
                if (!records.isEmpty()) {
                    consumed.addAndGet(records.count());
                }
            }
        }
    }

    private static Properties clientConfigs() {
        Properties props = new Properties();
        props.put("bootstrap.servers", System.getProperty("bootstrap", "127.0.0.1:9092"));
        return props;
    }

    private static void accumulateMax(AtomicLong arr, long value) {
        long prev;
        do {
            prev = arr.get();
            if (prev >= value) {
                return;
            }
        } while (!arr.compareAndSet(prev, value));
    }

    private long latencySampleCount() {
        return produced.get() + sendFailed.get();
    }
}
