package org.hongxi.jaws.sample.kafka;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Future;

/**
 * Official kafka-clients producer demo with a throughput readout.
 *
 * <p>Unlike the jaws-store sample, nothing here is built in-process: a broker is
 * expected to be reachable at {@code -Dbootstrap} (a locally started Kafka, by
 * default {@code 127.0.0.1:9092}). The topic is auto-created by the broker when
 * {@code auto.create.topics.enable} is on; pre-create it for a controlled
 * partition count (see {@code KafkaBenchmark}, which does this via AdminClient).
 *
 * <pre>
 * Properties:
 *   -Dbootstrap=127.0.0.1:9092      broker list
 *   -Dtopic=kafka-demo              target topic
 *   -Dcount=10000                   records to send
 *   -DmsgSize=128                   record value size in bytes
 *   -Dmode=sync|async|oneway        send semantics (default async)
 *   -Dacks=1                        acks (0/1/all); 0 is oneway at the protocol level
 *   -Dcompression=none              none|gzip|snappy|lz4|zstd
 *   -DlingerMs=0                    producer linger; batch without waiting by default
 *   -DbatchSize=16384               producer batch.size in bytes
 * </pre>
 *
 * <p>Bodies carry their index ("msg-&lt;n&gt;") and keys round-robin across a fixed
 * key space, so a matching consumer run can be checked for loss/duplication the
 * same way the store demo does.
 */
public class KafkaProducerMain {

    private static final int KEY_SPACE = 16;

    public static void main(String[] args) throws Exception {
        String topic = System.getProperty("topic", "kafka-demo");
        int count = Integer.parseInt(System.getProperty("count", "10000"));
        int msgSize = Integer.parseInt(System.getProperty("msgSize", "128"));
        String mode = System.getProperty("mode", "async");

        KafkaProducer<String, String> producer = new KafkaProducer<>(producerConfigs());
        String value = "m".repeat(msgSize);
        long begin = System.nanoTime();
        List<Future<org.apache.kafka.clients.producer.RecordMetadata>> futures = new ArrayList<>();
        final int[] errors = {0};

        try {
            for (int i = 0; i < count; i++) {
                String key = String.valueOf(i % KEY_SPACE);
                ProducerRecord<String, String> record =
                        new ProducerRecord<>(topic, key, "msg-" + i + "|" + value);
                switch (mode) {
                    case "sync" -> {
                        // block on each send: correct but throughput-bound, used for a
                        // small demo count or as a correctness leg
                        producer.send(record).get();
                    }
                    case "oneway" -> producer.send(record);   // fire, no per-record completion
                    default -> futures.add(producer.send(record, (meta, ex) -> {
                        if (ex != null) {
                            synchronized (errors) {
                                errors[0]++;
                            }
                        }
                    }));
                }
            }
            if ("oneway".equals(mode) || "async".equals(mode)) {
                producer.flush();
                for (Future<org.apache.kafka.clients.producer.RecordMetadata> f : futures) {
                    f.get();
                }
            }
        } finally {
            producer.close();
        }

        long elapsedMillis = Math.max(1, (System.nanoTime() - begin) / 1_000_000);
        System.out.printf("Sent %d records to '%s' (%s, msgSize=%d) in %d ms, %.0f rec/s, errors=%d%n",
                count, topic, mode, msgSize, elapsedMillis, count * 1000.0 / elapsedMillis, errors[0]);
        if (errors[0] > 0) {
            System.exit(1);
        }
    }

    static Properties producerConfigs() {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, System.getProperty("bootstrap", "127.0.0.1:9092"));
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, System.getProperty("acks", "1"));
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, System.getProperty("compression", "none"));
        props.put(ProducerConfig.LINGER_MS_CONFIG, System.getProperty("lingerMs", "0"));
        props.put(ProducerConfig.BATCH_SIZE_CONFIG, System.getProperty("batchSize", "16384"));
        // Idempotence is off by default here so a raw acks=0/1 throughput number is
        // visible; set -Dacks=all -DenableIdempotence=true to exercise exactly-once.
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                Boolean.parseBoolean(System.getProperty("enableIdempotence", "false")));
        return props;
    }
}
