package org.hongxi.jaws.store;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * CommitLog record layout (big-endian), a minimal cousin of RocketMQ's
 * CommitLog encoding — fixed header, body, then topic and tag in the variable
 * tail:
 *
 * <pre>
 * offset  field            type
 * 0       totalSize        int
 * 4       magic            int    ("JAWS")
 * 8       queueId          int
 * 12      bodyCrc          int
 * 16      queueOffset      long
 * 24      physicalOffset   long
 * 32      storeTimestamp   long
 * 40      bodyLen          int
 * 44      body             bytes
 * 44+n    topicLen         byte
 * 45+n    topic            bytes
 * 45+n+m  tagLen           byte    (0 when the message carries no tag)
 * 46+n+m  tag              bytes
 * </pre>
 *
 * <p>The tag lives in the variable tail exactly like the topic — HEADER_SIZE is
 * unchanged — because the record must keep the tag ORIGINAL TEXT for the
 * consumer's precise match (hash collisions), while the ConsumeQueue holds only
 * its hash for the broker's coarse filter. The fixed header stays offset-stable
 * for the in-lock patch positions.
 *
 * <p>physicalOffset, storeTimestamp and queueOffset are patched inside the
 * global put lock (their values are only known there); everything else is
 * encoded outside it. Assigning the queue offset under the global lock is
 * what keeps same-queue offsets in physical order — an offset taken earlier
 * but appended later would leave a not-yet-written unit ahead of the ConsumeQueue
 * write position, and a reader following that position would hit a zero hole.
 */
public final class MessageCodec {

    public static final int MESSAGE_MAGIC = 0x4A415753; // "JAWS"
    public static final int HEADER_SIZE = 44;
    public static final int QUEUE_OFFSET_POS = 16;
    public static final int PHYSICAL_OFFSET_POS = 24;
    public static final int STORE_TIMESTAMP_POS = 32;

    private MessageCodec() {
    }

    /** Encoded size of a message with the given body, topic and tag. */
    public static int calTotalSize(int bodyLen, int topicBytesLen, int tagBytesLen) {
        return HEADER_SIZE + bodyLen + 1 + topicBytesLen + 1 + tagBytesLen;
    }

    /**
     * Encode into the given buffer starting at its current position.
     * physicalOffset/storeTimestamp are left as zero placeholders, and
     * queueOffset is passed as one too by the put path, which assigns and
     * patches it inside the global lock (see CommitLog#putMessage).
     */
    public static void encode(StoreMessage message, long queueOffset, ByteBuffer buffer) {
        byte[] body = message.getBody();
        byte[] topicBytes = message.getTopic().getBytes(StandardCharsets.UTF_8);
        byte[] tagBytes = message.getTags() == null
                ? new byte[0] : message.getTags().getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(body);
        buffer.putInt(calTotalSize(body.length, topicBytes.length, tagBytes.length));
        buffer.putInt(MESSAGE_MAGIC);
        buffer.putInt(message.getQueueId());
        buffer.putInt((int) crc.getValue());
        buffer.putLong(queueOffset);
        buffer.putLong(0L); // physicalOffset, patched under the global lock
        buffer.putLong(0L); // storeTimestamp, patched under the global lock
        buffer.putInt(body.length);
        buffer.put(body);
        buffer.put((byte) topicBytes.length);
        buffer.put(topicBytes);
        buffer.put((byte) tagBytes.length);
        buffer.put(tagBytes);
    }

    /** Decode one record from the slice's current position. */
    public static MessageView decode(ByteBuffer record) {
        MessageView view = new MessageView();
        view.setStoreSize(record.getInt());
        record.getInt(); // magic, already validated by the caller
        view.setQueueId(record.getInt());
        record.getInt(); // bodyCrc, not re-verified on the read path
        view.setQueueOffset(record.getLong());
        view.setCommitLogOffset(record.getLong());
        view.setStoreTimestamp(record.getLong());
        int bodyLen = record.getInt();
        byte[] body = new byte[bodyLen];
        record.get(body);
        view.setBody(body);
        int topicLen = record.get() & 0xFF;
        byte[] topicBytes = new byte[topicLen];
        record.get(topicBytes);
        view.setTopic(new String(topicBytes, StandardCharsets.UTF_8));
        int tagLen = record.get() & 0xFF;
        if (tagLen > 0) {
            byte[] tagBytes = new byte[tagLen];
            record.get(tagBytes);
            view.setTags(new String(tagBytes, StandardCharsets.UTF_8));
        }
        return view;
    }
}