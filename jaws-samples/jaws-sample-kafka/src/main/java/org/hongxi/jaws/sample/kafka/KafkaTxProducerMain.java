package org.hongxi.jaws.sample.kafka;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

import java.util.Properties;

/**
 * Official kafka-clients transactional producer demo.
 *
 * <p>Opens one transaction, sends {@code -Dcount} records into it, then commits
 * or aborts the whole batch per {@code -Dcommit}. The consumer in
 * {@link KafkaTxConsumerMain} at {@code read_committed} sees the committed
 * batch and never the aborted one; replaying the same topic at
 * {@code read_uncommitted} shows both, which makes the isolation difference
 * visible without reading broker internals.
 *
 * <pre>
 * Properties:
 *   -Dbootstrap=127.0.0.1:9092       broker list
 *   -Dtopic=kafka-tx-demo            target topic
 *   -Dcount=5                        records per transaction
 *   -Dcommit=true                    true commits, false aborts
 *   -DtransactionalId=kafka-tx-demo  producer transactional.id
 * </pre>
 *
 * <p>acks is intentionally not exposed: a transactional producer requires
 * acks=all and the client rejects anything else, so there is no knob to turn.
 */
public class KafkaTxProducerMain {

    private static final int KEY_SPACE = 16;

    public static void main(String[] args) throws Exception {
        String topic = System.getProperty("topic", "kafka-tx-demo");
        int count = Integer.getInteger("count", 5);
        boolean commit = Boolean.parseBoolean(System.getProperty("commit", "true"));

        Properties props = producerConfigs();
        KafkaProducer<String, String> producer = new KafkaProducer<>(props);
        try {
            producer.initTransactions();
            producer.beginTransaction();
            try {
                for (int i = 0; i < count; i++) {
                    producer.send(new ProducerRecord<>(topic,
                            String.valueOf(i % KEY_SPACE), "tx-" + i)).get();
                }
                if (commit) {
                    producer.commitTransaction();
                    System.out.printf("[TX] committed %d records to '%s' (transactional.id=%s)%n",
                            count, topic, props.get(ProducerConfig.TRANSACTIONAL_ID_CONFIG));
                } else {
                    producer.abortTransaction();
                    System.out.printf("[TX] aborted %d records to '%s'; "
                                    + "read_committed consumers will never see them%n",
                            count, topic);
                }
            } catch (Exception e) {
                // any failure inside the transaction aborts it before surfacing
                try {
                    producer.abortTransaction();
                } catch (Exception abortFailure) {
                    e.addSuppressed(abortFailure);
                }
                throw e;
            }
        } finally {
            producer.close();
        }
    }

    private static Properties producerConfigs() {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, System.getProperty("bootstrap", "127.0.0.1:9092"));
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, System.getProperty("transactionalId", "kafka-tx-demo"));
        return props;
    }
}
