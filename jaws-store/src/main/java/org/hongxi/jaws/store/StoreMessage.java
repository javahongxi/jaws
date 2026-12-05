package org.hongxi.jaws.store;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * A message to append: topic + queueId + body, optionally one tag and a
 * property map. Also the RPC write payload, so it stays a plain serializable
 * POJO.
 *
 * <p>The tag is the broker-side filter identity (RocketMQ {@code setTags}): one
 * tag per message, matched by a subscription expression of possibly many. It is
 * carried opaquely — it never feeds queue or broker routing, so
 * {@link #toString()}'s routing key stays topic + queueId alone.
 *
 * <p>Properties are the semantic base (RocketMQ's {@code Message.properties}):
 * free-form string pairs an application owns, stored verbatim and handed back on
 * the read path. They are NOT indexed and NOT filtered server-side — a property
 * never participates in queue routing, tag coarse filtering or offset
 * bookkeeping. {@code null} and an empty map both mean "no properties" and cost
 * zero bytes on disk, so an untagged, property-less message keeps exactly the
 * record layout it had before this field existed.
 */
public class StoreMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    private String topic;
    private int queueId;
    private byte[] body;
    private String tags;
    private Map<String, String> properties;

    public StoreMessage() {
    }

    public StoreMessage(String topic, int queueId, byte[] body) {
        this.topic = topic;
        this.queueId = queueId;
        this.body = body;
    }

    public StoreMessage(String topic, int queueId, byte[] body, String tags) {
        this.topic = topic;
        this.queueId = queueId;
        this.body = body;
        this.tags = tags;
    }

    public StoreMessage(String topic, int queueId, byte[] body, String tags,
                        Map<String, String> properties) {
        this.topic = topic;
        this.queueId = queueId;
        this.body = body;
        this.tags = tags;
        this.properties = properties;
    }

    public static StoreMessage of(String topic, int queueId, String text) {
        return new StoreMessage(topic, queueId, text.getBytes(StandardCharsets.UTF_8));
    }

    /** Tagged send: one tag, matched later by a subscription expression. */
    public static StoreMessage of(String topic, int queueId, String text, String tags) {
        return new StoreMessage(topic, queueId, text.getBytes(StandardCharsets.UTF_8), tags);
    }

    public String getTopic() {
        return topic;
    }

    public void setTopic(String topic) {
        this.topic = topic;
    }

    public int getQueueId() {
        return queueId;
    }

    public void setQueueId(int queueId) {
        this.queueId = queueId;
    }

    public byte[] getBody() {
        return body;
    }

    public void setBody(byte[] body) {
        this.body = body;
    }

    public String getTags() {
        return tags;
    }

    public void setTags(String tags) {
        this.tags = tags;
    }

    /** Free-form application properties; {@code null} when the message carries none. */
    public Map<String, String> getProperties() {
        return properties;
    }

    public void setProperties(Map<String, String> properties) {
        this.properties = properties;
    }

    /**
     * Routing identity: topic + queueId, body excluded. ConsistentHashLoadBalance
     * hashes the string form of the arguments, so under loadBalance=consistentHash
     * this pins one queue to one broker — the ordered-send hook in multi-master
     * mode. Keeping the body out avoids hashing megabytes per send.
     */
    @Override
    public String toString() {
        return topic + "@" + queueId;
    }
}