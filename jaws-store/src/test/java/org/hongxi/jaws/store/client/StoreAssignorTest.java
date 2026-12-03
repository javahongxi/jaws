package org.hongxi.jaws.store.client;

import org.hongxi.jaws.store.client.StoreAssignor.QueueRef;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the stateless rebalance allocator: the disjoint cover invariant
 * (every queue lands with exactly one live instance), input-order irrelevance
 * (sorting is the protocol, so any arrival sequence must produce the same
 * ownership), per-topic balance (queue counts within one topic, brokers flattened,
 * differ by at most one), and the declared empty/idle boundaries (no peers, unknown self,
 * more instances than queues) plus idempotency of repeated calls.
 */
class StoreAssignorTest {

    private static QueueRef q(String broker, String topic, int queueId) {
        return new QueueRef(broker, topic, queueId);
    }

    private static List<QueueRef> queues(String broker, String topic, int count) {
        List<QueueRef> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(q(broker, topic, i));
        }
        return list;
    }

    /** Every queue with exactly one owner, summed across all live instances. */
    private static void assertDisjointCover(List<QueueRef> mqAll, List<String> cidAll) {
        Map<QueueRef, Integer> owners = new HashMap<>();
        // Count distinct instances: a duplicated cid is one instance calling twice,
        // not two owners of the same queue.
        for (String cid : new LinkedHashSet<>(cidAll)) {
            for (QueueRef owned : StoreAssignor.allocate(cid, mqAll, cidAll)) {
                owners.merge(owned, 1, Integer::sum);
            }
        }
        assertEquals(mqAll.size(), owners.size(), "every queue must find at least one owner");
        owners.forEach((queue, count) ->
                assertEquals(1, count, () -> queue + " owned by " + count + " instances, expected exactly one"));
    }

    /** Within one topic — brokers flattened, RocketMQ's shape — owned counts differ by at most one. */
    private static void assertTopicBalance(List<QueueRef> mqAll, List<String> cidAll) {
        Set<String> topics = new TreeSet<>();
        for (QueueRef queue : mqAll) {
            topics.add(queue.topic());
        }
        Map<String, int[]> minMax = new HashMap<>();
        for (String cid : cidAll) {
            Map<String, Integer> perInstance = new HashMap<>();
            for (QueueRef owned : StoreAssignor.allocate(cid, mqAll, cidAll)) {
                perInstance.merge(owned.topic(), 1, Integer::sum);
            }
            for (String topic : topics) {
                int count = perInstance.getOrDefault(topic, 0);
                int[] mm = minMax.computeIfAbsent(topic, k -> new int[]{Integer.MAX_VALUE, 0});
                mm[0] = Math.min(mm[0], count);
                mm[1] = Math.max(mm[1], count);
            }
        }
        minMax.forEach((topic, mm) -> assertTrue(mm[1] - mm[0] <= 1,
                () -> topic + " split unevenly: min=" + mm[0] + " max=" + mm[1]));
    }

    @Test
    void coverIsDisjointAndCompleteAcrossShapes() {
        assertDisjointCover(queues("broker-a", "T", 8), List.of("c1", "c2", "c3"));
        assertDisjointCover(queues("broker-a", "T", 7), List.of("c1", "c2"));
        assertDisjointCover(queues("broker-a", "T", 1), List.of("c1", "c2", "c3"));
        List<QueueRef> mixed = new ArrayList<>();
        mixed.addAll(queues("broker-a", "T", 4));
        mixed.addAll(queues("broker-b", "T", 3));
        mixed.addAll(queues("broker-b", "U", 5));
        assertDisjointCover(mixed, List.of("c1", "c2"));
        assertTopicBalance(mixed, List.of("c1", "c2"));
        assertTopicBalance(queues("broker-a", "T", 8), List.of("c1", "c2", "c3"));
    }

    @Test
    void brokerFlatRangesKeepSmallGroupsFromStarvingTrailingPeers() {
        // One queue per broker on one topic, two instances: a per-(broker, topic) cut
        // would hand both queues to the sorted-order leader because every group's head
        // is the same peer; the flat per-topic range gives one each.
        List<QueueRef> mqAll = new ArrayList<>();
        mqAll.addAll(queues("broker-a", "T", 1));
        mqAll.addAll(queues("broker-b", "T", 1));
        List<String> cidAll = List.of("c1", "c2");
        assertEquals(Set.of(q("broker-a", "T", 0)), StoreAssignor.allocate("c1", mqAll, cidAll));
        assertEquals(Set.of(q("broker-b", "T", 0)), StoreAssignor.allocate("c2", mqAll, cidAll));
        assertDisjointCover(mqAll, cidAll);
        assertTopicBalance(mqAll, cidAll);
    }

    @Test
    void rangeSplitGivesRemainderToLeadingPeers() {
        List<QueueRef> mqAll = queues("broker-a", "T", 7);
        List<String> cidAll = List.of("c1", "c2", "c3");
        // 7 = 3+2+2: the sorted-order leading peers absorb the remainder.
        assertEquals(3, StoreAssignor.allocate("c1", mqAll, cidAll).size());
        assertEquals(2, StoreAssignor.allocate("c2", mqAll, cidAll).size());
        assertEquals(2, StoreAssignor.allocate("c3", mqAll, cidAll).size());
        // Contiguity inside the group: c1 takes the head of the canonical order.
        assertEquals(Set.of(q("broker-a", "T", 0), q("broker-a", "T", 1), q("broker-a", "T", 2)),
                StoreAssignor.allocate("c1", mqAll, cidAll));
    }

    @Test
    void resultIgnoresInputArrivalOrder() {
        List<QueueRef> mqAll = new ArrayList<>();
        mqAll.addAll(queues("broker-b", "U", 5));
        mqAll.addAll(queues("broker-a", "T", 4));
        mqAll.addAll(queues("broker-c", "T", 3));
        List<String> cidAll = List.of("alice", "bob", "carol", "dave");

        Map<String, Set<QueueRef>> baseline = new TreeMap<>();
        for (String cid : cidAll) {
            baseline.put(cid, StoreAssignor.allocate(cid, mqAll, cidAll));
        }
        Random random = new Random(42);
        for (int round = 0; round < 20; round++) {
            List<QueueRef> shuffledMq = new ArrayList<>(mqAll);
            Collections.shuffle(shuffledMq, random);
            List<String> shuffledCid = new ArrayList<>(cidAll);
            Collections.shuffle(shuffledCid, random);
            for (String cid : cidAll) {
                assertEquals(baseline.get(cid), StoreAssignor.allocate(cid, shuffledMq, shuffledCid),
                        "ownership must depend on the sets, not their order (round " + round + ")");
            }
        }
    }

    @Test
    void duplicateIdsAndUnknownSelfHitTheDeclaredBoundaries() {
        List<QueueRef> mqAll = queues("broker-a", "T", 4);
        // A peer listed twice must not claim a second slice: the cover stays disjoint.
        List<String> withDup = List.of("c1", "c2", "c2");
        assertEquals(StoreAssignor.allocate("c1", mqAll, List.of("c1", "c2")),
                StoreAssignor.allocate("c1", mqAll, withDup), "a duplicated cid acts as one instance");
        assertDisjointCover(mqAll, new ArrayList<>(withDup));

        // Self not yet surfaced by the registry: own nothing rather than guess.
        assertTrue(StoreAssignor.allocate("c3", mqAll, List.of("c1", "c2")).isEmpty());

        // Empty or null lists allocate nothing.
        assertTrue(StoreAssignor.allocate("c1", List.of(), List.of("c1")).isEmpty());
        assertTrue(StoreAssignor.allocate("c1", mqAll, List.of()).isEmpty());
        assertTrue(StoreAssignor.allocate(null, mqAll, List.of("c1")).isEmpty());
    }

    @Test
    void moreInstancesThanQueuesLeaveTrailingPeersIdle() {
        List<QueueRef> mqAll = queues("broker-a", "T", 2);
        List<String> cidAll = List.of("c1", "c2", "c3", "c4");
        assertEquals(1, StoreAssignor.allocate("c1", mqAll, cidAll).size());
        assertEquals(1, StoreAssignor.allocate("c2", mqAll, cidAll).size());
        assertTrue(StoreAssignor.allocate("c3", mqAll, cidAll).isEmpty(), "idle, not compensated");
        assertTrue(StoreAssignor.allocate("c4", mqAll, cidAll).isEmpty(), "idle, not compensated");
        assertDisjointCover(mqAll, cidAll);
    }

    @Test
    void allocationIsIdempotentAndImmutable() {
        List<QueueRef> mqAll = queues("broker-a", "T", 6);
        List<String> cidAll = List.of("c1", "c2");
        Set<QueueRef> first = StoreAssignor.allocate("c1", mqAll, cidAll);
        Set<QueueRef> second = StoreAssignor.allocate("c1", mqAll, cidAll);
        assertEquals(first, second, "same inputs, same answer");
        // The pure function hands out a view no caller may mutate into another's answer.
        assertEquals(3, first.size());
        assertThrows(UnsupportedOperationException.class, () -> first.add(q("broker-a", "T", 99)),
                "the owned set must be unmodifiable");
    }
}
