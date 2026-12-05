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
 * Official kafka-clients consumer demo for transaction isolation.
 *
 * <p>Polls a topic with the configured {@code isolation.level} and exits after
 * the first record plus {@code -DidleMs} of silence (or the overall window).
 * Run it at {@code read_committed} against what {@link KafkaTxProducerMain}
 * wrote to count only the committed batch, then replay on a fresh group at
 * {@code read_uncommitted} to also see the aborted one.
 *
 * <pre>
 * Properties:
 *   -Dbootstrap=127.0.0.1:9092    broker list
 *   -Dtopic=kafka-tx-demo         topic to subscribe
 *   -Dgroup=kafka-tx-demo-group   consumer group id
 *   -Disolation=read_committed    read_committed|read_uncommitted
 *   -DidleMs=5000                 exit after this much silence once records flowed
 *   -DmaxWaitSeconds=30           overall polling bound
 * </pre>
 */
public class KafkaTxConsumerMain {

    public static void main(String[] args) {
        String topic = System.getProperty("topic", "kafka-tx-demo");
        String group = System.getProperty("group", "kafka-tx-demo-group");
        String isolation = System.getProperty("isolation", "read_committed");
        long idleMillis = Long.parseLong(System.getProperty("idleMs", "5000"));
        long deadlineMillis = System.currentTimeMillis()
                + Long.parseLong(System.getProperty("maxWaitSeconds", "30")) * 1000L;

        long received = 0;
        long lastRecordAt = 0;
        long begin = System.nanoTime();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerConfigs(group, isolation))) {
            consumer.subscribe(List.of(topic));
            while (System.currentTimeMillis() < deadlineMillis) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(250));
                for (ConsumerRecord<String, String> record : records) {
                    received++;
                    lastRecordAt = System.currentTimeMillis();
                    System.out.printf("[%s] %s partition=%d offset=%d%n",
                            isolation, record.value(), record.partition(), record.offset());
                }
                if (received > 0 && System.currentTimeMillis() - lastRecordAt >= idleMillis) {
                    break;
                }
            }
            consumer.commitSync();
        }

        long elapsedMillis = Math.max(1, (System.nanoTime() - begin) / 1_000_000);
        System.out.printf("Consumed %d records from '%s' (group=%s, isolation=%s) in %d ms%n",
                received, topic, group, isolation, elapsedMillis);
    }

    private static Properties consumerConfigs(String group, String isolation) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, System.getProperty("bootstrap", "127.0.0.1:9092"));
        props.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, isolation);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        // no auto-commit: the demo group is either fresh or replays from earliest,
        // so offsets carrying over between runs would only muddle the count
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        return props;
    }
}
