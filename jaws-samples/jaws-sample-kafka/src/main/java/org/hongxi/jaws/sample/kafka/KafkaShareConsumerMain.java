package org.hongxi.jaws.sample.kafka;

import org.apache.kafka.clients.consumer.AcknowledgeType;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaShareConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Official kafka-clients share consumer demo (KIP-932, GA since Kafka 4.2).
 *
 * <p>A share group is Kafka's queue model: the partition-to-member binding of a
 * classic consumer group is gone, so every member can consume from the same
 * partition in parallel. The broker hands out records one by one under an
 * acquisition lock, and each record is acknowledged individually - ACCEPT
 * keeps it done, RELEASE makes it available for redelivery, REJECT skips it
 * for good, with the broker bounding redelivery attempts.
 *
 * <p>{@code -Dack=implicit} keeps {@code share.acknowledgement.mode} at its
 * default and never calls {@code acknowledge()}: delivery is accepted on the
 * next poll or commit (the implicit-confirm style of the Spring sample).
 * {@code -Dack=accept} switches to explicit mode and accepts every record;
 * {@code -Dack=mixed} additionally releases every 5th task on its first
 * delivery and rejects every 7th, so the counters diverge and a released task
 * appears twice in the log. A single-partition topic is enough for this demo:
 * unlike a classic group, all {@code -Dthreads} members still get work.
 *
 * <p>A brand-new share group initializes its share-partition state at the log
 * end, so records produced before the group existed are never handed out -
 * start the consumers first and produce afterwards.
 *
 * <pre>
 * Properties:
 *   -Dbootstrap=127.0.0.1:9092    broker list (Kafka 4.2+ with share.version on)
 *   -Dtopic=kafka-share-demo      topic to subscribe
 *   -Dgroup=kafka-share-group     share group id
 *   -Dthreads=3                   share consumers in this process, same group
 *   -Dack=implicit|accept|mixed   per-record acknowledgement pattern
 *   -DidleMs=0                    exit after this much silence once records flowed
 *   -DmaxWaitSeconds=15           overall polling window
 * </pre>
 *
 * <p>Records are expected in the {@code msg-<n>|<padding>} shape written by
 * {@link KafkaProducerMain}; the index drives the mixed-ack decisions.
 */
public class KafkaShareConsumerMain {

    private static final Duration POLL_TIMEOUT = Duration.ofMillis(300);

    public static void main(String[] args) throws Exception {
        String topic = System.getProperty("topic", "kafka-share-demo");
        String group = System.getProperty("group", "kafka-share-group");
        int threads = Integer.getInteger("threads", 3);
        String ack = System.getProperty("ack", "accept");
        boolean explicit = !"implicit".equals(ack);
        boolean mixed = "mixed".equals(ack);
        long idleMillis = Long.parseLong(System.getProperty("idleMs", "0"));
        long deadlineMillis = System.currentTimeMillis()
                + Long.parseLong(System.getProperty("maxWaitSeconds", "15")) * 1000L;

        AtomicLong deliveries = new AtomicLong();
        AtomicLong accepted = new AtomicLong();
        AtomicLong released = new AtomicLong();
        AtomicLong rejected = new AtomicLong();
        AtomicLong lastDeliveryAt = new AtomicLong();
        AtomicBoolean running = new AtomicBoolean(true);
        // release only on the first delivery of a record, otherwise a RELEASE
        // would loop forever on the same task while the window is open
        Set<String> releasedOnce = ConcurrentHashMap.newKeySet();

        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String clientId = "share-consumer-" + i;
            Thread t = new Thread(() -> poll(clientId, topic, group, explicit, mixed, idleMillis,
                    deadlineMillis, running, deliveries, accepted, released, rejected,
                    lastDeliveryAt, releasedOnce), clientId);
            t.start();
            workers.add(t);
        }
        for (Thread t : workers) {
            t.join();
        }

        System.out.printf("Share summary: deliveries=%d accepted=%d released=%d rejected=%d "
                        + "(threads=%d, ack=%s, group=%s)%n",
                deliveries.get(), accepted.get(), released.get(), rejected.get(),
                threads, ack, group);
    }

    private static void poll(String clientId, String topic, String group, boolean explicit,
                             boolean mixed, long idleMillis, long deadlineMillis,
                             AtomicBoolean running, AtomicLong deliveries, AtomicLong accepted,
                             AtomicLong released, AtomicLong rejected, AtomicLong lastDeliveryAt,
                             Set<String> releasedOnce) {
        try (KafkaShareConsumer<String, String> consumer =
                     new KafkaShareConsumer<>(shareConsumerConfigs(group, clientId, explicit))) {
            consumer.subscribe(List.of(topic));
            while (running.get() && System.currentTimeMillis() < deadlineMillis) {
                ConsumerRecords<String, String> records = consumer.poll(POLL_TIMEOUT);
                for (ConsumerRecord<String, String> record : records) {
                    int task = taskId(record.value());
                    deliveries.incrementAndGet();
                    lastDeliveryAt.set(System.currentTimeMillis());
                    AcknowledgeType type = decideAck(record, task, mixed, releasedOnce);
                    if (type == AcknowledgeType.ACCEPT) {
                        accepted.incrementAndGet();
                    } else if (type == AcknowledgeType.RELEASE) {
                        released.incrementAndGet();
                    } else if (type == AcknowledgeType.REJECT) {
                        rejected.incrementAndGet();
                    }
                    if (explicit) {
                        // implicit mode rejects acknowledge() outright: the delivery
                        // is accepted by the next poll/commit instead
                        consumer.acknowledge(record, type);
                    }
                    System.out.printf("[%s] %s task=%d partition=%d offset=%d%n",
                            clientId, type, task, record.partition(), record.offset());
                }
                if (idleMillis > 0 && deliveries.get() > 0
                        && System.currentTimeMillis() - lastDeliveryAt.get() >= idleMillis) {
                    running.set(false);
                }
            }
        }
    }

    private static AcknowledgeType decideAck(ConsumerRecord<String, String> record, int task,
                                             boolean mixed, Set<String> releasedOnce) {
        if (!mixed || task < 0) {
            return AcknowledgeType.ACCEPT;
        }
        if (task % 7 == 0) {
            // permanent failure: never redelivered, the broker just skips it
            return AcknowledgeType.REJECT;
        }
        String receipt = record.topic() + "-" + record.partition() + "-" + record.offset();
        if (task % 5 == 0 && releasedOnce.add(receipt)) {
            // transient failure: released once, the broker hands it out again
            return AcknowledgeType.RELEASE;
        }
        return AcknowledgeType.ACCEPT;
    }

    private static Properties shareConsumerConfigs(String group, String clientId, boolean explicit) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, System.getProperty("bootstrap", "127.0.0.1:9092"));
        props.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, clientId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        // implicit is the default and forbids acknowledge(); per-record
        // ACCEPT/RELEASE/REJECT needs explicit mode
        props.put(ConsumerConfig.SHARE_ACKNOWLEDGEMENT_MODE_CONFIG, explicit ? "explicit" : "implicit");
        // no auto.offset.reset here: ShareConsumerConfig rejects it along with the
        // other classic-group knobs (enable.auto.commit, partition.assignment.strategy...)
        return props;
    }

    private static int taskId(String value) {
        if (value == null || !value.startsWith("msg-")) {
            return -1;
        }
        int bar = value.indexOf('|');
        String head = bar > 0 ? value.substring(0, bar) : value;
        try {
            return Integer.parseInt(head.substring("msg-".length()));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
