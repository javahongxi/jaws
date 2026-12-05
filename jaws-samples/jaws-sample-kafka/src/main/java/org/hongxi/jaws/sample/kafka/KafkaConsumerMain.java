package org.hongxi.jaws.sample.kafka;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.time.Duration;
import java.util.List;
import java.util.Properties;

/**
 * Official kafka-clients consumer demo with a throughput readout.
 *
 * <p>Joins one consumer group and polls until it has seen {@code -Dexpected}
 * records or {@code -DmaxWaitSeconds} elapses, whichever comes first. Offsets
 * are committed synchronously at the end, so a second run against a fresh group
 * starts from {@code auto.offset.reset}. The group coordinator assigns
 * partitions server-side (the KIP-848 heartbeat protocol in kafka-clients 4.x);
 * nothing here rebalances by hand.
 *
 * <pre>
 * Properties:
 *   -Dbootstrap=127.0.0.1:9092   broker list
 *   -Dtopic=kafka-demo           topic to subscribe
 *   -Dgroup=kafka-demo-group     consumer group id
 *   -Dexpected=0                 stop after N records (0 = rely on maxWaitSeconds)
 *   -DmaxWaitSeconds=30          overall polling window
 *   -DautoOffsetReset=earliest   earliest|latest (earliest so a fresh group replays)
 *   -DfetchMinBytes=1            broker-side fetch accumulation threshold
 *   -DfetchMaxWaitMs=500         fetch.max.wait.ms paired with fetchMinBytes
 *   -DprintKeys=false            log the index of each received record (for a
 *                                key-level loss/duplication check across instances)
 * </pre>
 */
public class KafkaConsumerMain {

    public static void main(String[] args) {
        String topic = System.getProperty("topic", "kafka-demo");
        String group = System.getProperty("group", "kafka-demo-group");
        long expected = Long.parseLong(System.getProperty("expected", "0"));
        long deadlineMillis = System.currentTimeMillis()
                + Long.parseLong(System.getProperty("maxWaitSeconds", "30")) * 1000L;
        boolean printKeys = Boolean.parseBoolean(System.getProperty("printKeys", "false"));

        long received = 0;
        long begin = System.nanoTime();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerConfigs())) {
            consumer.subscribe(List.of(topic));
            while (System.currentTimeMillis() < deadlineMillis) {
                if (expected > 0 && received >= expected) {
                    break;
                }
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> r : records) {
                    received++;
                    if (printKeys) {
                        // value is "msg-<n>|..."; print the index so a fan-out run can
                        // union the indices across instances like the store demo does
                        String body = r.value();
                        int bar = body.indexOf('|');
                        System.out.println("KEY " + (bar > 0 ? body.substring(0, bar) : body));
                    }
                }
            }
            consumer.commitSync();
        }

        long elapsedMillis = Math.max(1, (System.nanoTime() - begin) / 1_000_000);
        System.out.printf("Consumed %d records from '%s' (group=%s) in %d ms, %.0f rec/s%n",
                received, topic, group, elapsedMillis, received * 1000.0 / elapsedMillis);
        if (expected > 0 && received < expected) {
            System.out.printf("!! expected %d but only received %d%n", expected, received);
            System.exit(1);
        }
    }

    static Properties consumerConfigs() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, System.getProperty("bootstrap", "127.0.0.1:9092"));
        props.put(ConsumerConfig.GROUP_ID_CONFIG, System.getProperty("group", "kafka-demo-group"));
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, System.getProperty("autoOffsetReset", "earliest"));
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.FETCH_MIN_BYTES_CONFIG, Integer.parseInt(System.getProperty("fetchMinBytes", "1")));
        props.put(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, System.getProperty("fetchMaxWaitMs", "500"));
        return props;
    }
}
