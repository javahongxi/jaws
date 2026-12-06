package org.hongxi.jaws.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Background pre-allocation of the next CommitLog file — the counterpart of
 * RocketMQ's AllocateMappedFileService.
 *
 * <p>A single daemon thread drives {@link MappedFileQueue#tryPreallocateNext()}
 * on a fixed scan interval, staging one already-warmed successor ahead of the
 * write frontier. When a roll finally happens it adopts that staged file, so the
 * per-file {@code warmUp} (page-by-page touch + fsync of a fresh 1G mapping) no
 * longer runs inside the global {@code putMessageLock} — the source of the
 * multi-hundred-millisecond stall observed at every file roll
 * (store-benchmark §5). Only the CommitLog queue enables it; ConsumeQueue keeps
 * its lazy build-on-demand behavior.
 *
 * <p>The thread owns no durability promise: a failed or interrupted pre-
 * allocation pass is logged and retried next tick, and the write path still
 * falls back to synchronous creation whenever no successor is staged.
 */
public class AllocateMappedFileService {

    private static final Logger log = LoggerFactory.getLogger(AllocateMappedFileService.class);

    private final MappedFileQueue mappedFileQueue;
    private final int scanIntervalMillis;
    private volatile boolean stopped;
    private Thread thread;

    public AllocateMappedFileService(MappedFileQueue mappedFileQueue, int scanIntervalMillis) {
        this.mappedFileQueue = mappedFileQueue;
        this.scanIntervalMillis = Math.max(1, scanIntervalMillis);
    }

    public void start() {
        thread = new Thread(this::runLoop, "StoreAllocateMappedFile");
        thread.setDaemon(true);
        thread.start();
        log.info("AllocateMappedFileService started, scanInterval={}ms", scanIntervalMillis);
    }

    private void runLoop() {
        while (!stopped) {
            try {
                mappedFileQueue.tryPreallocateNext();
            } catch (Throwable t) {
                // never let one bad pass kill the ticker; the write path's
                // synchronous creation is the always-present fallback
                log.warn("Pre-allocation pass failed, retry next interval", t);
            }
            try {
                Thread.sleep(scanIntervalMillis);
            } catch (InterruptedException e) {
                // shutdown interrupts on purpose; exit without another pass
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    public void shutdown() {
        stopped = true;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("AllocateMappedFileService stopped");
    }
}
