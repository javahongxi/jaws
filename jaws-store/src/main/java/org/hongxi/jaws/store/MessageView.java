package org.hongxi.jaws.store;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * A message read back from the store, carrying both the logical position
 * (queueOffset) and the physical position (commitLogOffset).
 *
 * <p>{@link #getProperties()} is {@code null} for a record written without
 * properties — including every record written before the property tail existed,
 * which is how a legacy record stays readable without a layout version bump.
 */
public class MessageView implements Serializable {

    private static final long serialVersionUID = 1L;

    private String topic;
    private int queueId;
    private byte[] body;
    private String tags;
    private Map<String, String> properties;
    private long queueOffset;
    private long commitLogOffset;
    private long storeTimestamp;
    private int storeSize;

    public String bodyAsString() {
        return new String(body, StandardCharsets.UTF_8);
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

    /** Application properties as stored; {@code null} when the record carries none. */
    public Map<String, String> getProperties() {
        return properties;
    }

    public void setProperties(Map<String, String> properties) {
        this.properties = properties;
    }

    public long getQueueOffset() {
        return queueOffset;
    }

    public void setQueueOffset(long queueOffset) {
        this.queueOffset = queueOffset;
    }

    public long getCommitLogOffset() {
        return commitLogOffset;
    }

    public void setCommitLogOffset(long commitLogOffset) {
        this.commitLogOffset = commitLogOffset;
    }

    public long getStoreTimestamp() {
        return storeTimestamp;
    }

    public void setStoreTimestamp(long storeTimestamp) {
        this.storeTimestamp = storeTimestamp;
    }

    public int getStoreSize() {
        return storeSize;
    }

    public void setStoreSize(int storeSize) {
        this.storeSize = storeSize;
    }
}