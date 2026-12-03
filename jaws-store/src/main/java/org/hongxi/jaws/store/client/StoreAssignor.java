package org.hongxi.jaws.store.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Stateless queue allocator: the pure function that turns the group's live member
 * list and the queue set into "which queues this instance owns". It is the client
 * side of a RocketMQ 4.x-style self-rebalance — every instance runs the same
 * function over the same inputs and derives the same disjoint cover, so no
 * coordinator is needed; exclusivity is still executed server-side by the lease
 * table, which merely rejects the losers of any transient disagreement.
 *
 * <p>Sorting the inputs is part of the protocol, not code style: the cover is
 * disjoint only because every instance orders {@code mqAll} and {@code cidAll}
 * identically before slicing. The caller may pass any order, any peer naming;
 * the result depends on the sets, never on their arrival sequence. Duplicate
 * consumer ids are collapsed — a registry glitch that lists one instance twice
 * must not steal a second slice.
 *
 * <p>The algorithm is RocketMQ's {@code AllocateMessageQueueAveragely} over a
 * broker-flat list: per topic the queues of every broker form one sorted list,
 * cut into contiguous ranges — the first {@code count % peers} peers take one
 * extra — so per-topic counts never differ by more than one. Slicing per
 * (broker, topic) instead would let a broker holding fewer queues than the group
 * has instances starve the trailing peers in every such group at once, since
 * each group's head is the same sorted-order leader. RocketMQ rebalances one
 * topic at a time; grouping only by topic reproduces that exactly.
 * Sticky/consistent-hash variants would only change this slicing step.
 *
 * <p>Known boundaries, stated rather than compensated:
 * <ul>
 *   <li>fewer queues than live consumers within a topic leaves trailing
 *       instances idle for that topic — the queue model's parallelism ceiling,
 *       same as Kafka partitions or Pulsar bundles; there is no over-subscription
 *       fallback;</li>
 *   <li>a consumer id absent from {@code cidAll} owns nothing, which is the
 *       correct answer while the registry has not surfaced the instance yet;</li>
 *   <li>an empty {@code cidAll} or {@code mqAll} yields an empty set, so an
 *       instance that sees no peers simply claims nothing instead of guessing
 *       that it is alone.</li>
 * </ul>
 *
 * <p>Typical scenario: a {@code StoreConsumer} refreshes its peer list and, on each
 * rebalance tick, calls {@link #allocate(String, List, List)} with its own
 * {@code consumerId} to get the owned subset, then diffs that against its live
 * subscriptions to claim new queues and hand away lost ones.
 */
final class StoreAssignor {

    private StoreAssignor() {
    }

    /**
     * One allocatable queue. Name, not handle: the lease table keys on exactly
     * these three fields, so an allocation result lands on the broker with no
     * further mapping.
     */
    record QueueRef(String brokerName, String topic, int queueId) {

        /** (brokerName, topic, queueId) lexicographic order — the protocol-wide canonical sort. */
        static final Comparator<QueueRef> CANONICAL =
                Comparator.comparing(QueueRef::brokerName)
                        .thenComparing(QueueRef::topic)
                        .thenComparingInt(QueueRef::queueId);
    }

    /**
     * Compute the queues owned by {@code self} for one group.
     *
     * @param self   this instance's consumer id
     * @param mqAll  every queue the group subscribes to; order irrelevant, see class doc
     * @param cidAll the group's live consumer ids; order irrelevant, duplicates collapsed
     * @return the immutable owned subset for {@code self}
     */
    static Set<QueueRef> allocate(String self, List<QueueRef> mqAll, List<String> cidAll) {
        if (self == null || mqAll == null || cidAll == null || mqAll.isEmpty() || cidAll.isEmpty()) {
            return Set.of();
        }
        // Sort/dedupe the peers once; every instance computes the same list because
        // the order here depends only on the set of ids.
        List<String> peers = new ArrayList<>(new LinkedHashSet<>(cidAll));
        peers.remove(null);
        peers.sort(Comparator.naturalOrder());
        if (peers.isEmpty() || !peers.contains(self)) {
            return Set.of();
        }
        int selfIndex = peers.indexOf(self);

        Set<QueueRef> owned = new LinkedHashSet<>();
        // Canonical order first, then flatten per topic: within a topic's segment the
        // brokers sit adjacent in sorted order, which is exactly the list RocketMQ's
        // averaging strategy balances when it rebalances that topic.
        List<QueueRef> sorted = new ArrayList<>(new LinkedHashSet<>(mqAll));
        sorted.sort(QueueRef.CANONICAL);
        Map<String, List<QueueRef>> byTopic = new TreeMap<>();
        for (QueueRef queue : sorted) {
            byTopic.computeIfAbsent(queue.topic(), k -> new ArrayList<>()).add(queue);
        }
        for (List<QueueRef> topicQueues : byTopic.values()) {
            int count = topicQueues.size();
            // Range split: everyone gets floor, the first (count % peers) get one extra.
            int perPeer = count / peers.size();
            int remainder = count % peers.size();
            int slice = perPeer + (selfIndex < remainder ? 1 : 0);
            if (slice == 0) {
                continue;
            }
            int from = 0;
            for (int i = 0; i < selfIndex; i++) {
                from += perPeer + (i < remainder ? 1 : 0);
            }
            owned.addAll(topicQueues.subList(from, from + slice));
        }
        return Collections.unmodifiableSet(owned);
    }
}
