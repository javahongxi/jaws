package org.hongxi.jaws.store;

/**
 * The hash a tag is filtered by. One message carries one tag; the broker's
 * ConsumeQueue stores only this 8-byte code (never the text) so a pull can
 * coarse-filter at the index layer without touching the CommitLog, and the
 * consumer does the precise match on the original tag afterwards to absorb
 * collisions.
 *
 * <p>The algorithm mirrors RocketMQ's {@code MessageDecoder.hashCode} applied to
 * {@code topic + " " + tags}: the same function MUST be used on the write side
 * (reput fills the slot) and the subscribe side (client pushes its code set), or
 * the hashes never line up. Scoping the hash to the topic — not the tag alone —
 * matches RocketMQ and keeps one tag distinct across topics.
 */
public final class TagCode {

    private TagCode() {
    }

    /** {@code 0} for an untagged message; a specific-tag subscription never matches it. */
    public static long of(String topic, String tags) {
        if (tags == null || tags.isEmpty()) {
            return 0L;
        }
        return hashCode(topic + " " + tags);
    }

    /** RocketMQ's code-point hash: 31-based over Unicode code points, not UTF-16 units. */
    private static long hashCode(String str) {
        long h = 0;
        for (int i = 0; i < str.length(); ) {
            int codePoint = str.codePointAt(i);
            h = 31 * h + codePoint;
            i += Character.charCount(codePoint);
        }
        return h;
    }
}
