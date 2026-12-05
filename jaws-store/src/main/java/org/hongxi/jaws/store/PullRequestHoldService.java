package org.hongxi.jaws.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Long polling: pulls with no new message are held here instead of returning
 * empty. Message arrival (fired by reput AFTER the CQ unit is built) wakes
 * matching requests immediately; a periodic scan is the safety net for
 * missed notifications and deadlines.
 *
 * <p>Latency approaches push, cost approaches pull — the broker keeps no
 * per-consumer push state.
 */
public class PullRequestHoldService {

    private static final Logger log = LoggerFactory.getLogger(PullRequestHoldService.class);

    /** One suspended pull. {@code completed} guards the wakeup/timeout race:
     * exactly one path may complete the future. {@code tagsCodes} is this pull's
     * subscription filter (null = match-all); it drives both the precise arrival
     * wake and the re-read on wakeup. */
    static class HoldRequest {
        final String topic;
        final int queueId;
        final long offset;
        final int maxCount;
        final long[] tagsCodes;
        final long deadlineMillis;
        final CompletableFuture<PullResult> future = new CompletableFuture<>();
        final AtomicBoolean completed = new AtomicBoolean(false);

        HoldRequest(String topic, int queueId, long offset, int maxCount, long suspendTimeoutMillis, long[] tagsCodes) {
            this.topic = topic;
            this.queueId = queueId;
            this.offset = offset;
            this.maxCount = maxCount;
            this.tagsCodes = tagsCodes;
            this.deadlineMillis = System.currentTimeMillis() + suspendTimeoutMillis;
        }

        /** Whether an arriving tagsCode is one this hold cares about. */
        boolean accepts(long tagsCode) {
            if (tagsCodes == null) {
                return true; // match-all: any arrival is progress
            }
            for (long c : tagsCodes) {
                if (c == tagsCode) {
                    return true;
                }
            }
            return false;
        }
    }

    private final MessageStore messageStore;
    private final int scanIntervalMillis;
    private final ConcurrentMap<String, List<HoldRequest>> holdTable = new ConcurrentHashMap<>();
    private volatile boolean stopped;
    private Thread scanThread;

    /**
     * Which path completed a held pull. The dispatcher only TRIGGERS a wakeup;
     * the completion itself — the read plus every downstream callback already
     * chained on the future, up to encoding the response and handing it to the
     * connection EventLoop — now runs on the {@code StoreWakeup} pool, not on
     * whichever thread noticed the arrival. This mirrors RocketMQ's
     * {@code executeRequestWhenWakeup} re-dispatching to {@code pullMessageExecutor}
     * instead of reading inline on the reput dispatcher. The probe below keeps
     * charging each completion to its SOURCE and to the reput thread
     * ({@link ReputMessageService#THREAD_NAME}): after the offload the
     * dispatcher count for {@link #ARRIVE} is expected to sit at zero, and only
     * climbs if someone ever folds the read back onto the dispatch thread.
     */
    public enum WakeupSource {
        /** Arrival noticed by the dispatcher right after the CQ unit landed. */
        ARRIVE,
        /** Deadline sweep / missed-notification safety net. */
        SCAN,
        /** Re-check on the pull thread right after registering the hold. */
        RECHECK,
        /** Shutdown drain releasing every held pull. */
        QUIESCE
    }

    private static final int SOURCES = WakeupSource.values().length;
    private final LongAdder[] wakeupCount = new LongAdder[SOURCES];
    private final LongAdder[] wakeupNanos = new LongAdder[SOURCES];
    private final AtomicLong[] wakeupMaxNanos = new AtomicLong[SOURCES];
    private final LongAdder[] wakeupOnDispatcher = new LongAdder[SOURCES];

    /**
     * Pool that runs held-pull completions off the reput dispatcher. Unbounded
     * queue on purpose: it never rejects, so the dispatcher's submit is a plain
     * enqueue and never falls back to running the read inline (a CallerRuns
     * policy would defeat the whole point by putting the read back on reput).
     * The backlog is naturally bounded by the number of outstanding held pulls.
     */
    private final ExecutorService wakeupExecutor;

    public PullRequestHoldService(MessageStore messageStore, int scanIntervalMillis, int wakeupThreads) {
        this.messageStore = messageStore;
        this.scanIntervalMillis = scanIntervalMillis;
        int threads = Math.max(1, wakeupThreads);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "StoreWakeup");
            t.setDaemon(true);
            return t;
        };
        this.wakeupExecutor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), factory);
        for (int i = 0; i < SOURCES; i++) {
            wakeupCount[i] = new LongAdder();
            wakeupNanos[i] = new LongAdder();
            wakeupMaxNanos[i] = new AtomicLong();
            wakeupOnDispatcher[i] = new LongAdder();
        }
    }

    public void start() {
        scanThread = new Thread(this::scanLoop, "StoreHoldScan");
        scanThread.setDaemon(true);
        scanThread.start();
    }

    void suspend(HoldRequest request) {
        holdTable.computeIfAbsent(CommitLog.topicQueueKey(request.topic, request.queueId),
                k -> new CopyOnWriteArrayList<>()).add(request);
    }

    /**
     * Called by reput after the index unit is in place. Note there is no per-group
     * key here: the table is addressed by {@code topic@queueId}, so one arrival
     * fans out to every group currently holding a pull on that queue, each with its
     * own read and its own response frame, serially on the dispatcher thread.
     *
     * <p>With a tag subscription the arrival's {@code tagsCode} gates the wake: a
     * hold is woken only if it {@link HoldRequest#accepts accepts} this code (or
     * matches all). A producer busy with a tag some group excluded therefore no
     * longer churns that group's pulls — the read only happens for arrivals that
     * could actually match. Non-matching arrivals still fall through to the periodic
     * scan, so no wake is ever permanently lost, only deferred.
     */
    public void notifyMessageArrive(String topic, int queueId, long maxOffset, long tagsCode) {
        List<HoldRequest> requests = holdTable.get(CommitLog.topicQueueKey(topic, queueId));
        if (requests == null) {
            return;
        }
        for (HoldRequest request : requests) {
            if (maxOffset > request.offset && request.accepts(tagsCode)) {
                wakeup(request, WakeupSource.ARRIVE);
            }
        }
    }

    void wakeup(HoldRequest request, WakeupSource source) {
        if (!request.completed.compareAndSet(false, true)) {
            return;
        }
        // Detach on the caller (possibly the reput dispatcher): this is only the
        // CAS, the list removal and the hand-off, so the dispatcher never reads,
        // encodes or writes here. Ordering is still safe because the CQ unit was
        // built before notifyMessageArrive fired, so the pool read finds its index.
        List<HoldRequest> requests = holdTable.get(CommitLog.topicQueueKey(request.topic, request.queueId));
        if (requests != null) {
            requests.remove(request);
        }
        // Everything below runs on the StoreWakeup pool, off the dispatcher:
        // the synchronous read plus every downstream callback already registered
        // on the future, up to and including handing the encoded frame to the
        // connection's EventLoop.
        wakeupExecutor.execute(() -> completeHeld(request, source));
    }

    private void completeHeld(HoldRequest request, WakeupSource source) {
        long begin = System.nanoTime();
        request.future.complete(messageStore.getMessage(
                request.topic, request.queueId, request.offset, request.maxCount, request.tagsCodes));
        recordWakeup(source, System.nanoTime() - begin);
    }

    private void recordWakeup(WakeupSource source, long elapsedNanos) {
        int i = source.ordinal();
        wakeupCount[i].increment();
        wakeupNanos[i].add(elapsedNanos);
        wakeupMaxNanos[i].accumulateAndGet(elapsedNanos, Math::max);
        if (ReputMessageService.THREAD_NAME.equals(Thread.currentThread().getName())) {
            wakeupOnDispatcher[i].increment();
        }
    }

    /** Cumulative wakeup activity per source since the last {@link #resetProbe()}. */
    public WakeupSnapshot snapshot() {
        long[] count = new long[SOURCES];
        long[] nanos = new long[SOURCES];
        long[] maxNanos = new long[SOURCES];
        long[] onDispatcher = new long[SOURCES];
        for (int i = 0; i < SOURCES; i++) {
            count[i] = wakeupCount[i].sum();
            nanos[i] = wakeupNanos[i].sum();
            maxNanos[i] = wakeupMaxNanos[i].get();
            onDispatcher[i] = wakeupOnDispatcher[i].sum();
        }
        return new WakeupSnapshot(count, nanos, maxNanos, onDispatcher);
    }

    /** Clear the probe; only ever used between measurement phases. */
    public void resetProbe() {
        for (int i = 0; i < SOURCES; i++) {
            wakeupCount[i].reset();
            wakeupNanos[i].reset();
            wakeupMaxNanos[i].set(0);
            wakeupOnDispatcher[i].reset();
        }
    }

    /**
     * Immutable per-source view of the wakeup probe, indexed by
     * {@link WakeupSource#ordinal()}.
     */
    public record WakeupSnapshot(long[] count, long[] totalNanos, long[] maxNanos, long[] onDispatcherThread) {

        public long count(WakeupSource source) {
            return count[source.ordinal()];
        }

        /** Mean time one completion of this source kept its thread busy, in milliseconds. */
        public double avgMillis(WakeupSource source) {
            int i = source.ordinal();
            return count[i] == 0 ? 0 : totalNanos[i] / 1e6 / count[i];
        }

        public double totalMillis(WakeupSource source) {
            return totalNanos[source.ordinal()] / 1e6;
        }

        public double maxMillis(WakeupSource source) {
            return maxNanos[source.ordinal()] / 1e6;
        }

        public long onDispatcherThread(WakeupSource source) {
            return onDispatcherThread[source.ordinal()];
        }
    }

    /**
     * Complete every held pull with its current (empty or partial) read and stop
     * holding new ones. Called before the RPC graceful drain so a suspended
     * long poll — which by design outlives its client by up to the hold window,
     * and whose server-side completion a closed channel never triggers — does
     * not pin the drain at its full timeout.
     */
    public void quiesce() {
        stopped = true;
        for (List<HoldRequest> requests : holdTable.values()) {
            for (HoldRequest request : requests) {
                wakeup(request, WakeupSource.QUIESCE);
            }
        }
    }

    /** Whether {@link #quiesce()} or {@link #shutdown()} has run; no new holds after. */
    public boolean isStopped() {
        return stopped;
    }

    private void scanLoop() {
        while (!stopped) {
            try {
                Thread.sleep(scanIntervalMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            long now = System.currentTimeMillis();
            for (List<HoldRequest> requests : holdTable.values()) {
                for (HoldRequest request : requests) {
                    if (now >= request.deadlineMillis
                            || messageStore.getMaxOffsetInQueue(request.topic, request.queueId) > request.offset) {
                        wakeup(request, WakeupSource.SCAN);
                    }
                }
            }
        }
    }

    public void shutdown() {
        quiesce();
        if (scanThread != null) {
            scanThread.interrupt();
            try {
                scanThread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // Drain the handed-off completions so no held pull is left un-completed;
        // the unbounded queue means everything quiesce submitted is already enqueued.
        wakeupExecutor.shutdown();
        try {
            if (!wakeupExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                wakeupExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            wakeupExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("PullRequestHoldService stopped");
    }
}