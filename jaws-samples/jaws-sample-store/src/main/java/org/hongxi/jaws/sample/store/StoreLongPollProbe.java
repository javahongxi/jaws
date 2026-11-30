package org.hongxi.jaws.sample.store;

import org.hongxi.jaws.store.MessageStore;
import org.hongxi.jaws.store.PullResult;
import org.hongxi.jaws.store.PullRequestHoldService;
import org.hongxi.jaws.store.PullStatus;
import org.hongxi.jaws.store.StoreConfig;
import org.hongxi.jaws.store.StoreMessage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

/**
 * Measurement rig for the one honest cost admitted in async-full-chain.md §9: with
 * long polling, the response read + decode + serialize of a woken pull runs inline
 * on the reput dispatcher thread (zero-handoff completion), so arrival-triggered
 * wakeups are CPU/heap work charged to the same single thread that must keep the
 * ConsumeQueue index current. Two claims are turned into numbers here:
 *
 * <ul>
 *   <li><b>Fan-out amplifier</b>: the hold table is keyed by {@code topic@queueId}
 *       and does NOT include the consumer group, so one arrival wakes every held
 *       pull on that queue serially. With G groups holding the same queue, a single
 *       put costs G reads on reput, not 1 — so dispatcher busy time scales with G.</li>
 *   <li><b>Hot-tail bound</b>: a pull is only held when its read returned
 *       {@code NO_NEW_MSG}, which requires {@code offset == maxOffset}; so the wakeup
 *       read is always the freshly appended tail, and the per-wakeup cost is body
 *       decode + response serialize (pure CPU + heap copy), never a cold disk seek.
 *       Body size, not queue depth, is what moves the per-wakeup cost.</li>
 * </ul>
 *
 * <p>Method: for each (bodyKb, groups) cell, drive one queue with a strict
 * arrive-per-iteration loop — register G held long polls at the current tail, then
 * put exactly one message, then await all G futures. Because every hold resolves in
 * the same iteration, the expected ARRIVE wakeups are exactly {@code G * arrivals},
 * which the probe reports against reality. A background sampler records peak reput
 * lag (write frontier minus dispatch position). A final short-poll control (suspend
 * off) shows the dispatcher going idle: no holds, so no read charged to reput.
 *
 * <p>Not a unit test: no JUnit annotations, excluded from CI; run it as a main.
 * Drives {@link MessageStore} directly (like {@link StoreBenchmark}) so the RPC and
 * connection layers add no noise to the dispatcher-side accounting.
 *
 * <pre>
 * Usage (or via the sample module classpath):
 *   java -cp ... org.hongxi.jaws.sample.store.StoreLongPollProbe \
 *     [-DstorePath=/tmp/jaws-longpoll-probe] [-DbodyKbList=1,16,64] \
 *     [-DgroupList=1,4,16] [-Darrivals=1000] [-DmaxCount=16] \
 *     [-DsuspendTimeout=5000] [-DholdScanInterval=5000]
 * </pre>
 */
public final class StoreLongPollProbe {

    private static final String TOPIC = "probe-topic";
    private static final int QUEUE = 0;

    private final String storePath = System.getProperty("storePath",
            System.getProperty("user.home") + "/jaws-longpoll-probe");
    private final int[] bodyKbList = parseInts(System.getProperty("bodyKbList", "1,16,64"));
    private final int[] groupList = parseInts(System.getProperty("groupList", "1,4,16"));
    private final int arrivals = Integer.getInteger("arrivals", 1000);
    private final int maxCount = Integer.getInteger("maxCount", 16);
    private final long suspendTimeout = Long.getLong("suspendTimeout", 5_000L);
    private final int holdScanInterval = Integer.getInteger("holdScanInterval", 5_000);
    // Open-loop producer: fixed offered volume, never waits on the wakeups, so arrivals
    // outpace the dispatcher and the fan-out cost surfaces as lag growth + drain time.
    private final int openPuts = Integer.getInteger("openPuts", 3000);

    private MessageStore store;
    private volatile boolean sampling;
    private final AtomicLong peakLagBytes = new AtomicLong();

    public static void main(String[] args) throws Exception {
        new StoreLongPollProbe().run();
    }

    private void run() throws Exception {
        wipeDir(storePath);
        StoreConfig config = new StoreConfig();
        config.setStorePath(storePath);
        config.setSyncFlush(false);                 // ASYNC_FLUSH; write path stays off the measured thread
        config.setHoldScanIntervalMillis(holdScanInterval); // big, so ARRIVE (not SCAN) drives the wakeups
        config.setFileRetentionMillis(Long.MAX_VALUE);      // no cleanup noise during the run
        config.setCleanupIntervalMillis(0);                 // cleanup ticker disabled
        config.setMaxMessageSize(64 * 1024 * 1024);
        store = new MessageStore(config);
        store.start();

        System.out.println("=== jaws-store long-polling reput-cost probe ===");
        System.out.printf("storePath=%s arrivals=%d maxCount=%d suspendTimeout=%dms holdScan=%dms%n",
                storePath, arrivals, maxCount, suspendTimeout, holdScanInterval);
        System.out.printf("bodiesKb=%s groups=%s%n",
                java.util.Arrays.toString(bodyKbList), java.util.Arrays.toString(groupList));
        System.out.println();
        System.out.printf("%-8s %-6s %-9s %-10s %-10s %-11s %-10s %-10s %-11s %-10s%n",
                "mode", "bodyKb", "groups", "expWakeup", "ARRIVEcnt", "onDispatch",
                "avgUs", "maxUs", "reputBusyMs", "peakLagB");

        // Warm the topic/queue so the very first held pull is a clean tail read.
        store.putMessageAsync(new StoreMessage(TOPIC, QUEUE, new byte[1])).get(5, TimeUnit.SECONDS);
        awaitIndex(store.getMaxOffsetInQueue(TOPIC, QUEUE));

        for (int bodyKb : bodyKbList) {
            for (int groups : groupList) {
                measure(bodyKb, groups, true);
            }
        }
        // Control: same largest load with suspend off (short poll), so nothing is held
        // and the dispatcher reads nothing on arrival — the counter-image of the sweep.
        int maxBody = bodyKbList[bodyKbList.length - 1];
        int maxGroups = groupList[groupList.length - 1];
        measure(maxBody, maxGroups, false);

        System.out.println();
        System.out.println("[open-loop] producer does NOT wait on wakeups, so reput absorbs the fan-out");
        System.out.printf("          while still indexing: puts=%d, lag/drain are the real impact.%n", openPuts);
        System.out.printf("%-8s %-6s %-9s %-10s %-10s %-11s %-10s %-10s %-11s %-10s %-9s%n",
                "mode", "bodyKb", "groups", "puts", "ARRIVEcnt", "onDispatch",
                "avgUs", "maxUs", "reputBusyMs", "peakLagB", "drainMs");
        for (int groups : groupList) {
            openLoop(maxBody, groups, true);
        }
        // Counter-image at the same fan-out: short poll charges reput nothing on arrival.
        openLoop(maxBody, maxGroups, false);

        store.shutdown();
        System.out.println();
        System.out.println("Regression check (completions are handed off to the StoreWakeup pool):");
        System.out.println("  PASS  -> onDispatch sits at ~0 for every ARRIVE row (read+encode+write ran");
        System.out.println("           off reput), and open-loop suspend peakLagB is at/below the short-poll");
        System.out.println("           baseline — the dispatcher kept indexing while wakeups drained.");
        System.out.println("  FAIL  -> onDispatch climbs toward ARRIVEcnt: someone folded the completion back");
        System.out.println("           onto StoreReput, so arrival fan-out once again charges read CPU/heap");
        System.out.println("           to the single dispatcher and inflates lag (this is what the inline");
        System.out.println("           zero-handoff shape measured before the offload: lag several-x the control).");
        System.out.println("  ARRIVEcnt still tracks the fan-out (=groups*overlapped arrivals), proving the");
        System.out.println("  held pulls are woken correctly — only the thread that pays for it changed.");
        System.out.println("Data left under " + storePath);
    }

    /**
     * One measurement cell. Suspended mode registers {@code groups} held long polls per
     * arrival so each put fans out to {@code groups} on-dispatcher wakeups; short-poll
     * mode (suspend off) returns immediately and holds nothing, charging no read to reput.
     */
    private void measure(int bodyKb, int groups, boolean suspend) throws Exception {
        byte[] body = fillBody(bodyKb);
        store.resetWakeupProbe();
        peakLagBytes.set(0);
        startLagSampler();

        long wall0 = System.nanoTime();
        for (int i = 0; i < arrivals; i++) {
            long tail = store.getMaxOffsetInQueue(TOPIC, QUEUE);
            CompletableFuture<PullResult>[] holds = heldPolls(tail, groups, suspend);
            store.putMessageAsync(new StoreMessage(TOPIC, QUEUE, body)).get(5, TimeUnit.SECONDS);
            awaitHolds(holds);
        }
        long wallMs = (System.nanoTime() - wall0) / 1_000_000;
        stopLagSampler();

        PullRequestHoldService.WakeupSnapshot snap = store.getWakeupSnapshot();
        long arriveCount = snap.count(PullRequestHoldService.WakeupSource.ARRIVE);
        long onDispatch = snap.onDispatcherThread(PullRequestHoldService.WakeupSource.ARRIVE);
        double avgUs = snap.avgMillis(PullRequestHoldService.WakeupSource.ARRIVE) * 1000.0;
        double maxUs = snap.maxMillis(PullRequestHoldService.WakeupSource.ARRIVE) * 1000.0;
        double busyMs = snap.totalMillis(PullRequestHoldService.WakeupSource.ARRIVE);
        long expected = (long) groups * arrivals;

        System.out.printf("%-8s %-6d %-9d %-10d %-10d %-11d %-10.1f %-10.1f %-11.1f %-10d%n",
                suspend ? "suspend" : "shortpoll", bodyKb, groups, expected,
                arriveCount, onDispatch, avgUs, maxUs, busyMs, peakLagBytes.get());
    }

    /** Register {@code groups} pulls at {@code tail}; suspended ones block until arrival wakes them. */
    @SuppressWarnings("unchecked")
    private CompletableFuture<PullResult>[] heldPolls(long tail, int groups, boolean suspend) {
        CompletableFuture<PullResult>[] holds = new CompletableFuture[groups];
        long timeout = suspend ? suspendTimeout : 0L;   // timeout<=0 => short poll, never enters the hold table
        for (int g = 0; g < groups; g++) {
            holds[g] = store.getMessageAsync(TOPIC, QUEUE, tail, maxCount, timeout);
        }
        return holds;
    }

    /** Await every held pull; short-poll futures are already complete, so this is a no-op there. */
    private void awaitHolds(CompletableFuture<PullResult>[] holds) throws Exception {
        CompletableFuture.allOf(holds).get(suspendTimeout + 5_000L, TimeUnit.MILLISECONDS);
    }

    /**
     * Open-loop cell: {@code groups} pumps keep held pulls re-armed at the tail while a
     * producer offers {@code openPuts} messages and never waits on the wakeups. Unlike the
     * closed-loop {@link #measure}, arrivals can outpace the dispatcher, so the fan-out read
     * work shows up directly as peak reput lag and the drain time once the writer stops.
     * Short-poll mode is the counter-image: same pumps, but reads run on the pump threads,
     * so arrival charges the dispatcher nothing.
     */
    private void openLoop(int bodyKb, int groups, boolean suspend) throws Exception {
        byte[] body = fillBody(bodyKb);
        store.resetWakeupProbe();
        peakLagBytes.set(0);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong puts = new AtomicLong();
        startLagSampler();

        List<Thread> pumps = new ArrayList<>();
        for (int g = 0; g < groups; g++) {
            Thread t = new Thread(() -> pumpLoop(running, suspend), "probe-pump-" + g);
            t.setDaemon(true);
            pumps.add(t);
            t.start();
        }
        // Producer ignores the wakeups: put returns once appended (async flush), not once
        // dispatched, so it can drive the write frontier ahead of reput — the regime where
        // fan-out work on the single dispatcher actually costs lag.
        Thread producer = new Thread(() -> {
            while (running.get() && puts.get() < openPuts && !diskGuard()) {
                try {
                    store.putMessageAsync(new StoreMessage(TOPIC, QUEUE, body)).get(2, TimeUnit.SECONDS);
                    puts.incrementAndGet();
                } catch (Exception ignore) {
                    // A transient reject just shortens the offered volume; not the subject here.
                }
            }
            running.set(false);
        }, "probe-producer");
        producer.setDaemon(true);
        producer.start();

        producer.join(TimeUnit.SECONDS.toMillis(60));
        for (Thread t : pumps) {
            t.join(suspendTimeout + 3_000L);
        }
        // Drain: time for the dispatcher to catch up to the last append after writes stop.
        long drainMs = awaitLagZero(suspendTimeout + 10_000L);
        stopLagSampler();

        PullRequestHoldService.WakeupSnapshot snap = store.getWakeupSnapshot();
        long arriveCount = snap.count(PullRequestHoldService.WakeupSource.ARRIVE);
        long onDispatch = snap.onDispatcherThread(PullRequestHoldService.WakeupSource.ARRIVE);
        double avgUs = snap.avgMillis(PullRequestHoldService.WakeupSource.ARRIVE) * 1000.0;
        double maxUs = snap.maxMillis(PullRequestHoldService.WakeupSource.ARRIVE) * 1000.0;
        double busyMs = snap.totalMillis(PullRequestHoldService.WakeupSource.ARRIVE);

        System.out.printf("%-8s %-6d %-9d %-10d %-10d %-11d %-10.1f %-10.1f %-11.1f %-10d %-9d%n",
                suspend ? "suspend" : "shortpoll", bodyKb, groups, puts.get(),
                arriveCount, onDispatch, avgUs, maxUs, busyMs, peakLagBytes.get(), drainMs);
    }

    /**
     * One pump: hold a pull at the current tail, advance on FOUND, re-arm. Keeps roughly
     * one held request outstanding per pump, so {@code groups} pumps fan each arrival out
     * {@code groups} times on the dispatcher.
     */
    private void pumpLoop(AtomicBoolean running, boolean suspend) {
        long tail = store.getMaxOffsetInQueue(TOPIC, QUEUE);
        long timeout = suspend ? suspendTimeout : 0L;
        while (running.get()) {
            try {
                PullResult result = store.getMessageAsync(TOPIC, QUEUE, tail, maxCount, timeout)
                        .get(suspendTimeout + 2_000L, TimeUnit.MILLISECONDS);
                if (result.getStatus() == PullStatus.FOUND) {
                    tail = result.getNextBeginOffset();
                } else if (!suspend) {
                    LockSupport.parkNanos(1_000_000L);   // short poll: 1ms idle before re-checking the tail
                }
            } catch (Exception e) {
                return;
            }
        }
    }

    /** Millis until reput catches up to the write frontier, or the cap if it never does. */
    private long awaitLagZero(long capMillis) {
        long begin = System.nanoTime();
        while (store.getReputLagBytes() > 0) {
            long elapsedMs = (System.nanoTime() - begin) / 1_000_000;
            if (elapsedMs >= capMillis) {
                return elapsedMs;
            }
            LockSupport.parkNanos(1_000_000L);
        }
        return (System.nanoTime() - begin) / 1_000_000;
    }

    /** Hard stop the producer if the volume drops under 15% free — mirrors the bench disk guard. */
    private boolean diskGuard() {
        File dir = new File(storePath);
        long total = dir.getTotalSpace();
        return total > 0 && dir.getUsableSpace() < 0.15 * total;
    }

    private static byte[] fillBody(int bodyKb) {
        byte[] body = new byte[bodyKb * 1024];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) ('a' + i % 26);
        }
        return body;
    }

    /**
     * Sample reput lag (write frontier - dispatch position) as fast as we can; the peak
     * is what shows the dispatcher falling behind while it is busy running wakeups.
     */
    private void startLagSampler() {
        sampling = true;
        Thread t = new Thread(() -> {
            long max = 0;
            while (sampling) {
                long lag = store.getReputLagBytes();
                if (lag > max) {
                    max = lag;
                    peakLagBytes.set(max);
                }
                LockSupport.parkNanos(200_000L);   // 0.2ms: fine enough to catch intra-iteration stalls
            }
        }, "probe-lag-sampler");
        t.setDaemon(true);
        sampler = t;
        t.start();
    }

    private Thread sampler;

    private void stopLagSampler() throws InterruptedException {
        sampling = false;
        if (sampler != null) {
            sampler.join(2000);
        }
    }

    private void awaitIndex(long expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (store.getMaxOffsetInQueue(TOPIC, QUEUE) < expected) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("reput did not catch up during warm-up");
            }
            Thread.sleep(5);
        }
    }

    private static int[] parseInts(String raw) {
        String[] parts = raw.split(",");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = Integer.parseInt(parts[i].trim());
        }
        return out;
    }

    private static void wipeDir(String path) throws IOException {
        File dir = new File(path);
        if (!dir.exists()) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir.toPath())) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException("Failed to wipe " + p, e);
                }
            });
        }
    }
}
