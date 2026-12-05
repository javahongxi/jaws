package org.hongxi.jaws.store;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * CommitLog record layout (big-endian), a minimal cousin of RocketMQ's
 * CommitLog encoding — fixed header, body, then topic, tag and an optional
 * property tail:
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
 * ...     propCount        short   (OMITTED when the message carries no properties)
 * ...     per entry        keyLen short + key bytes + valLen short + val bytes
 * </pre>
 *
 * <p>The tag lives in the variable tail exactly like the topic — HEADER_SIZE is
 * unchanged — because the record must keep the tag ORIGINAL TEXT for the
 * consumer's precise match (hash collisions), while the ConsumeQueue holds only
 * its hash for the broker's coarse filter. The fixed header stays offset-stable
 * for the in-lock patch positions.
 *
 * <p>The property tail is deliberately version-free: a record without properties
 * writes NOTHING for it, so its totalSize is byte-for-byte what it was before
 * the field existed, and a reader handed an exact-size slice detects the tail by
 * the bytes left after the tag. Legacy records therefore keep decoding with
 * {@code null} properties and no magic bump is needed — while the recovery scan
 * and the reput dispatcher, which read the header and the topic/tag by absolute
 * offset, ignore the tail entirely.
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

    /** Unsigned-short ceiling for the property count and for each key/value length. */
    private static final int MAX_PROPERTIES_FIELD = 0xFFFF;

    private MessageCodec() {
    }

    /**
     * Encoded size of a message with the given body, topic, tag and property
     * tail. {@code propertiesBytesLen} is 0 for a message without properties,
     * which reproduces the pre-property layout exactly.
     */
    public static int calTotalSize(int bodyLen, int topicBytesLen, int tagBytesLen, int propertiesBytesLen) {
        return HEADER_SIZE + bodyLen + 1 + topicBytesLen + 1 + tagBytesLen + propertiesBytesLen;
    }

    /**
     * Encoded length of the optional property tail, or -1 when the map cannot be
     * encoded: a null key, more than 65535 entries, or a key/value whose UTF-8
     * form exceeds the unsigned-short length field. Callers turn -1 into a
     * refused put rather than writing a truncated record.
     *
     * <p>A null map and an empty map both cost 0 bytes — the tail is omitted
     * entirely — so property-less records keep their original size and every
     * existing size expectation still holds. A null VALUE is stored as an empty
     * string; a null KEY is refused because it cannot be addressed on the way back.
     */
    public static int propertiesSize(Map<String, String> properties) {
        if (properties == null || properties.isEmpty()) {
            return 0;
        }
        if (properties.size() > MAX_PROPERTIES_FIELD) {
            return -1;
        }
        int size = 2; // entry count
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                return -1;
            }
            String value = entry.getValue();
            int keyLen = key.getBytes(StandardCharsets.UTF_8).length;
            int valueLen = value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
            if (keyLen > MAX_PROPERTIES_FIELD || valueLen > MAX_PROPERTIES_FIELD) {
                return -1;
            }
            size += 2 + keyLen + 2 + valueLen;
        }
        return size;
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
        Map<String, String> properties = message.getProperties();
        int propertiesSize = propertiesSize(properties);
        CRC32 crc = new CRC32();
        crc.update(body);
        buffer.putInt(calTotalSize(body.length, topicBytes.length, tagBytes.length, propertiesSize));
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
        if (propertiesSize > 0) {
            buffer.putShort((short) properties.size());
            for (Map.Entry<String, String> entry : properties.entrySet()) {
                byte[] keyBytes = entry.getKey().getBytes(StandardCharsets.UTF_8);
                String value = entry.getValue();
                byte[] valueBytes = value == null
                        ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
                buffer.putShort((short) keyBytes.length);
                buffer.put(keyBytes);
                buffer.putShort((short) valueBytes.length);
                buffer.put(valueBytes);
            }
        }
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
        // The property tail is optional, and the slice covers exactly storeSize
        // bytes, so "bytes left after the tag" IS the compatibility test: a record
        // written before the tail existed leaves nothing here and decodes with null
        // properties — no layout version needed. Truncated input stops the read
        // rather than throwing, mirroring how bodyCrc is trusted on this path.
        if (record.remaining() >= 2) {
            int count = record.getShort() & 0xFFFF;
            Map<String, String> properties = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                if (record.remaining() < 2) {
                    break;
                }
                int keyLen = record.getShort() & 0xFFFF;
                if (record.remaining() < keyLen + 2) {
                    break;
                }
                byte[] keyBytes = new byte[keyLen];
                record.get(keyBytes);
                int valueLen = record.getShort() & 0xFFFF;
                if (record.remaining() < valueLen) {
                    break;
                }
                byte[] valueBytes = new byte[valueLen];
                record.get(valueBytes);
                properties.put(new String(keyBytes, StandardCharsets.UTF_8),
                        new String(valueBytes, StandardCharsets.UTF_8));
            }
            if (!properties.isEmpty()) {
                view.setProperties(properties);
            }
        }
        return view;
    }
}