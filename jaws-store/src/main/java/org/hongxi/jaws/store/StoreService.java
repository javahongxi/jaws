package org.hongxi.jaws.store;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * The store's RPC contract, carried by the jaws protocol. Every method is
 * future-typed, but only three of them do asynchronous work on the provider:
 * {@link #putAsync} and {@link #putBatchAsync} hand their durability barrier to
 * the flush thread, and {@link #pullAsync} may stay pending for seconds — a load
 * shape ordinary RPC benchmarks never exercise. Their fast paths still answer
 * inline (async flush, a pull that has something to return or is refused).
 *
 * <p>The other seven never suspend and never leave the calling worker: the three
 * offset methods — two carrying a group's consumption progress, one reporting a
 * queue's tail — plus the three lease methods and {@link #brokerInfoAsync}, which
 * answers a constant. Each is a map lookup or an atomic read, so the future
 * returned is already complete and no second pool hop is paid for it.
 *
 * <p>The uniform signature is kept anyway because the future earns its keep on
 * the client side, not the provider's: offset queries go out one round trip per
 * broker rather than per queue, and lease renewals and offset commits are fired
 * without parking the pump thread.
 *
 * <p>The three lease methods back ordered consumption only. A queue's exclusivity
 * is not a blanket server-side invariant: concurrent consumption runs the way
 * RocketMQ's CLUSTERING model does — clients divide queues by a coordinator-free
 * rebalance, and a diverging view during a convergence window costs a duplicate
 * read rather than a refusal. An ordered consumer instead claims the queue's lease
 * before it acts, renews it on a cadence, and releases it on a clean handover, and
 * passes {@code exclusive=true} on its pulls and commits so the broker refuses
 * anyone but the live holder; that fence is what keeps one ordered reader per
 * queue and stops a partitioned former holder from advancing the group after a
 * handover. Exclusivity is therefore per queue and per mode, never a count of
 * instances per group.
 *
 * <p>Client-side send semantics (sync/async/oneway) are layered on top by
 * StoreProducer; the wire contract stays uniformly future-typed.
 */
public interface StoreService {

    /** Append one message; completes after the configured durability barrier. */
    CompletableFuture<PutResult> putAsync(StoreMessage message);

    /**
     * Append a batch of messages in one RPC. Results come back in input order.
     * This is batching, not group commit: each record is appended on its own,
     * but the whole batch shares one wire frame and (under sync flush) one
     * fsync barrier — a single durability round-trip amortized across the batch.
     */
    CompletableFuture<List<PutResult>> putBatchAsync(List<StoreMessage> messages);

    /**
     * Pull up to maxCount messages from offset. When nothing is new the
     * request is held for up to suspendTimeoutMillis (long polling);
     * 0 disables suspension and returns immediately.
     *
     * <p>When {@code exclusive} is set the call is fenced by the lease:
     * {@code group}+{@code consumerId} must hold this queue's live lease or the
     * answer is {@link PullStatus#NOT_LEASED} — the caller either never attached or
     * has been superseded. When {@code exclusive} is clear the fence is skipped
     * entirely, so a concurrent consumer of the same queue is served regardless of
     * who (if anyone) holds the lease — at-least-once, the way RocketMQ's
     * concurrent consumption is served.
     *
     * <p>{@code tagsCodes} is the subscription's tag filter, precomputed on the
     * client by {@link TagCode} so the broker only hashes once per stored unit and
     * never sees tag text: {@code null} matches all, a non-null set coarse-filters
     * at the ConsumeQueue layer (an excluded unit is never read from the CommitLog)
     * and the answer may be {@link PullStatus#NO_MATCHED_MSG}. The consumer still
     * precise-matches the returned messages on their original tag text to absorb
     * hash collisions. Applied after the lease fence.
     */
    CompletableFuture<PullResult> pullAsync(String group, String consumerId, String topic, int queueId,
                                           long offset, int maxCount, long suspendTimeoutMillis, boolean exclusive,
                                           long[] tagsCodes);

    /**
     * Take the queue's exclusive lease for this consumer. Granted when the queue
     * is free, its current lease has expired, or this consumer already holds it
     * (idempotent re-attach); denied with the live holder otherwise. This is the
     * per-queue point where a competing consumer is refused, and the answer — not
     * any client's computed assignment — is the authority on who holds the queue,
     * so a disagreement inside a group costs one denial rather than two streams.
     */
    CompletableFuture<LeaseResult> claimLeaseAsync(String group, String topic, int queueId,
                                                   String consumerId, long leaseMillis);

    /** Extend this consumer's lease by the duration it was granted. Never grants:
     * a holder whose lease already lapsed must claim again, not renew itself back in. */
    CompletableFuture<LeaseResult> renewLeaseAsync(String group, String topic, int queueId, String consumerId);

    /** Hand the queue back early — on a clean shutdown, or when a reconcile pass gave
     * it to another instance — so the next consumer need not wait out the lease. Only
     * the current holder's release takes effect. */
    CompletableFuture<Boolean> releaseLeaseAsync(String group, String topic, int queueId, String consumerId);

    /** Report the stable broker identity; consumers key offsets by it. */
    CompletableFuture<BrokerInfo> brokerInfoAsync();

    /**
     * Read this broker's stored offset for group@topic@queueId. Absence is
     * reported as {@code notFound()} rather than 0, because 0 is a real
     * position meaning nothing has been consumed yet.
     */
    CompletableFuture<OffsetResult> queryOffsetAsync(String group, String topic, int queueId);

    /**
     * Record a group's progress on this broker. {@code increaseOnly} keeps the
     * record monotonic — a lagging writer cannot rewind a group that already
     * moved ahead — while {@code false} overwrites it, for a deliberate reset
     * after an offset the log rejected. The response holds the authoritative
     * offset after the update, which is the caller's value only when it won.
     *
     * <p>Fenced by the lease like {@link #pullAsync} when {@code exclusive} is set:
     * a consumer that no longer holds the queue (superseded after a partition)
     * cannot commit progress the new holder has not made, which is what keeps the
     * shared offset trustworthy under ordered consumption. Clear {@code exclusive}
     * and the commit is applied for any group member, since concurrent
     * consumption has no server-side owner to protect the position from.
     */
    CompletableFuture<OffsetResult> commitOffsetAsync(String group, String consumerId, String topic, int queueId,
                                                     long offset, boolean increaseOnly, boolean exclusive);

    /**
     * The queue's tail on this broker — the offset one past the last written
     * record. Queue-scoped rather than group-scoped, and always answerable: a
     * queue nothing has been written to has a tail of 0. A consumer whose group
     * has no stored offset starts here instead of replaying the backlog, which is
     * what RocketMQ's CONSUME_FROM_LAST_OFFSET does with GET_MAX_OFFSET.
     */
    CompletableFuture<Long> maxOffsetAsync(String topic, int queueId);
}