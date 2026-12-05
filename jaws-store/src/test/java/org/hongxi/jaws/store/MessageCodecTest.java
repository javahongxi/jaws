package org.hongxi.jaws.store;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for the record codec's optional property tail: round-trip,
 * zero-cost absence (which is what keeps legacy records readable) and the
 * encodability gate.
 */
class MessageCodecTest {

    private static ByteBuffer encode(StoreMessage message) {
        ByteBuffer buffer = ByteBuffer.allocate(8192);
        MessageCodec.encode(message, 7L, buffer);
        buffer.flip();
        return buffer;
    }

    private static Map<String, String> properties(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    @Test
    void propertiesRoundTripWithTopicTagAndBody() {
        Map<String, String> properties = properties("orderId", "1001", "trace", "abc-123");
        StoreMessage message = new StoreMessage("topic-a", 3,
                "hello".getBytes(StandardCharsets.UTF_8), "tagA", properties);

        MessageView view = MessageCodec.decode(encode(message));

        assertEquals("topic-a", view.getTopic());
        assertEquals(3, view.getQueueId());
        assertEquals("hello", view.bodyAsString());
        assertEquals("tagA", view.getTags());
        assertEquals(7L, view.getQueueOffset());
        assertEquals(properties, view.getProperties());
    }

    /**
     * The tail is omitted entirely when there are no properties, so the encoded
     * record is byte-for-byte the layout that existed before the field did — a
     * record written by an older build decodes with null properties, and no
     * magic bump is needed to tell the two apart.
     */
    @Test
    void absentPropertiesKeepTheLegacyLayout() {
        byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
        int legacySize = MessageCodec.HEADER_SIZE + body.length + 1 + "topic-a".length() + 1 + "tagA".length();

        ByteBuffer tagged = encode(new StoreMessage("topic-a", 0, body, "tagA"));
        assertEquals(legacySize, tagged.remaining(), "no properties must cost zero bytes");
        assertNull(MessageCodec.decode(tagged).getProperties());

        ByteBuffer untagged = encode(StoreMessage.of("topic-a", 0, "hello"));
        assertEquals(MessageCodec.HEADER_SIZE + body.length + 1 + "topic-a".length() + 1,
                untagged.remaining());
        assertNull(MessageCodec.decode(untagged).getProperties());
    }

    @Test
    void emptyPropertyMapIsTreatedAsAbsent() {
        StoreMessage message = new StoreMessage("topic-a", 0,
                "hello".getBytes(StandardCharsets.UTF_8), null, new LinkedHashMap<>());

        assertEquals(0, MessageCodec.propertiesSize(message.getProperties()));
        assertNull(MessageCodec.decode(encode(message)).getProperties());
    }

    @Test
    void propertiesSizeCountsTheTail() {
        // count(2) + keyLen(2)+"key"(3) + valLen(2)+"valu"(4)
        assertEquals(2 + 2 + 3 + 2 + 4, MessageCodec.propertiesSize(properties("key", "valu")));
        assertEquals(0, MessageCodec.propertiesSize(null));
    }

    @Test
    void unencodablePropertiesAreReported() {
        Map<String, String> nullKey = new LinkedHashMap<>();
        nullKey.put(null, "v");
        assertEquals(-1, MessageCodec.propertiesSize(nullKey),
                "a null key cannot be addressed on the way back");

        assertEquals(-1, MessageCodec.propertiesSize(properties("k", "x".repeat(70_000))),
                "a value past the unsigned-short length field must be refused, not truncated");
    }

    @Test
    void nullValueIsStoredAsEmptyString() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("k", null);

        MessageView view = MessageCodec.decode(encode(new StoreMessage("topic-a", 0,
                "hello".getBytes(StandardCharsets.UTF_8), null, map)));

        assertEquals("", view.getProperties().get("k"));
    }
}
