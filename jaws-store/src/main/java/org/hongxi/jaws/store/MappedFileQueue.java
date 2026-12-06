package org.hongxi.jaws.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The ordered sequence of mapped files forming one logical log (CommitLog
 * or a ConsumeQueue). File names are zero-padded start offsets, so lexical
 * order equals physical order.
 *
 * <p>Reclamation is a single age/watermark sweep driven from outside (see
 * {@link #deleteExpiredFiles}), not RocketMQ's dedicated clean services; the
 * newest files are always kept so the write frontier and recent reads survive.
 *
 * <p>When {@code preallocateEnabled} is set (CommitLog only), a background
 * {@link AllocateMappedFileService} stages one already-warmed successor ahead
 * of the write frontier via {@link #tryPreallocateNext()}; a roll then adopts
 * that staged file instead of creating + warming a fresh mapping under the
 * caller's write lock. ConsumeQueue leaves it disabled and keeps the lazy
 * build-on-demand path.
 */
public class MappedFileQueue {

    private static final Logger log = LoggerFactory.getLogger(MappedFileQueue.class);

    private final String storePath;
    private final int mappedFileSize;
    private final boolean preallocateEnabled;
    private final CopyOnWriteArrayList<MappedFile> mappedFiles = new CopyOnWriteArrayList<>();
    private final ReentrantLock createLock = new ReentrantLock();

    /** Warmed successor staged by {@link #tryPreallocateNext()}, NOT yet part of
     * {@link #mappedFiles} so it never becomes the write target or is seen by
     * readers until a roll adopts it. Only ever one file ahead, mirroring
     * RocketMQ's AllocateMappedFileService. Null when pre-allocation is disabled
     * or none is staged. */
    private volatile MappedFile preAllocated;

    public MappedFileQueue(String storePath, int mappedFileSize) {
        this(storePath, mappedFileSize, false);
    }

    public MappedFileQueue(String storePath, int mappedFileSize, boolean preallocateEnabled) {
        this.storePath = storePath;
        this.mappedFileSize = mappedFileSize;
        this.preallocateEnabled = preallocateEnabled;
    }

    /** Load existing files from disk; every loaded file is marked full and
     * recovery later corrects the write position of the last one. */
    public boolean load() {
        File dir = new File(storePath);
        File[] files = dir.listFiles();
        if (files == null) {
            return true;
        }
        Arrays.sort(files);
        for (File file : files) {
            if (file.length() != mappedFileSize) {
                log.warn("Skip file {} with unexpected length {}", file.getName(), file.length());
                continue;
            }
            try {
                MappedFile mappedFile = new MappedFile(file.getPath(), mappedFileSize);
                mappedFile.setWrotePosition(mappedFileSize);
                mappedFiles.add(mappedFile);
            } catch (IOException e) {
                log.error("Failed to load mapped file {}", file.getName(), e);
                return false;
            }
        }
        return true;
    }

    public MappedFile getLastMappedFile() {
        return mappedFiles.isEmpty() ? null : mappedFiles.get(mappedFiles.size() - 1);
    }

    /**
     * Return the last file, creating a new one when absent or full. The new
     * file starts at {@code startOffset} rounded down to a file boundary.
     */
    public MappedFile getLastMappedFile(long startOffset) {
        MappedFile last = getLastMappedFile();
        if (last != null && !last.isFull()) {
            return last;
        }
        createLock.lock();
        try {
            last = getLastMappedFile();
            if (last != null && !last.isFull()) {
                return last;
            }
            long fromOffset = last == null
                    ? startOffset - startOffset % mappedFileSize
                    : last.getFileFromOffset() + mappedFileSize;
            return createOrAdopt(fromOffset);
        } finally {
            createLock.unlock();
        }
    }

    /**
     * Force-roll to the successor of the current last file. Needed when the
     * last file is not full yet but its remaining space cannot fit the
     * pending append — getLastMappedFile would keep returning it. Adopts the
     * staged successor when one is ready (the common CommitLog case), so no
     * create/warm cost runs under the caller's lock.
     */
    public MappedFile rollNextFile() {
        createLock.lock();
        try {
            MappedFile last = getLastMappedFile();
            long fromOffset = last == null ? 0 : last.getFileFromOffset() + mappedFileSize;
            return createOrAdopt(fromOffset);
        } finally {
            createLock.unlock();
        }
    }

    /**
     * Return a mapped file starting at {@code fromOffset} as the new tail,
     * preferring the staged successor when its offset matches (adopt it into
     * the list and clear the slot), else creating one synchronously. Must be
     * called under {@code createLock}.
     */
    private MappedFile createOrAdopt(long fromOffset) {
        MappedFile pre = preAllocated;
        if (pre != null && pre.getFileFromOffset() == fromOffset) {
            preAllocated = null;
            mappedFiles.add(pre);
            log.info("Adopted pre-allocated mapped file {}", pre.getFileName());
            return pre;
        }
        return createMappedFile(fromOffset);
    }

    /**
     * Stage a warmed successor for the current last file, off the write path.
     * Runs on the {@link AllocateMappedFileService} thread. Only ever keeps one
     * file ahead: no-op when pre-allocation is disabled, when a successor is
     * already staged, or when the active file has not started receiving data
     * (a pristine last file needs no successor yet). {@code createLock}
     * serializes staging against a concurrent roll, so an adopted file is never
     * re-staged at a stale offset.
     */
    void tryPreallocateNext() {
        if (!preallocateEnabled || preAllocated != null) {
            return;
        }
        MappedFile last = getLastMappedFile();
        if (last == null || last.getWrotePosition() == 0) {
            return;
        }
        createLock.lock();
        try {
            // Re-check under the lock: a roll may have adopted a successor and
            // advanced the last file since the fast-path checks above.
            if (preAllocated != null) {
                return;
            }
            last = getLastMappedFile();
            if (last == null || last.getWrotePosition() == 0) {
                return;
            }
            long fromOffset = last.getFileFromOffset() + mappedFileSize;
            String fileName = String.format("%020d", fromOffset);
            MappedFile created = new MappedFile(storePath + File.separator + fileName, mappedFileSize);
            preAllocated = created;
            log.info("Pre-allocated next mapped file {}", fileName);
        } catch (IOException e) {
            // Shutdown interrupts this thread on purpose; a force() landing mid
            // warm-up throws ClosedByInterruptException. That is an expected exit,
            // not a disk failure — the write path still creates the file on demand.
            if (Thread.currentThread().isInterrupted()) {
                log.debug("Pre-allocation interrupted by shutdown");
            } else {
                log.warn("Failed to pre-allocate next mapped file", e);
            }
        } finally {
            createLock.unlock();
        }
    }

    private MappedFile createMappedFile(long fromOffset) {
        String fileName = String.format("%020d", fromOffset);
        try {
            MappedFile created = new MappedFile(storePath + File.separator + fileName, mappedFileSize);
            mappedFiles.add(created);
            return created;
        } catch (IOException e) {
            log.error("Failed to create mapped file {}", fileName, e);
            return null;
        }
    }

    public MappedFile findMappedFileByOffset(long offset) {
        MappedFile first = mappedFiles.isEmpty() ? null : mappedFiles.get(0);
        if (first == null) {
            return null;
        }
        int index = (int) (offset / mappedFileSize - first.getFileFromOffset() / mappedFileSize);
        if (index < 0 || index >= mappedFiles.size()) {
            return null;
        }
        return mappedFiles.get(index);
    }

    /** Global end of data: start offset of the last file plus its write position. */
    public long getMaxOffset() {
        MappedFile last = getLastMappedFile();
        return last == null ? 0 : last.getFileFromOffset() + last.getWrotePosition();
    }

    /**
     * Flush every dirty file and return the global flushed offset. Flushing
     * older files first keeps the returned offset a true durability frontier.
     */
    public long flush() {
        for (MappedFile mappedFile : mappedFiles) {
            if (mappedFile.getFlushedPosition() < mappedFile.getWrotePosition()) {
                mappedFile.flush();
            }
        }
        MappedFile last = getLastMappedFile();
        return last == null ? 0 : last.getFileFromOffset() + last.getFlushedPosition();
    }

    public void shutdown() {
        flush();
        MappedFile pre = preAllocated;
        if (pre != null) {
            // staged successor carries no committed data; drop it rather than
            // leave an empty file that a later load() would mis-mark as full
            pre.destroy();
            preAllocated = null;
        }
        for (MappedFile mappedFile : mappedFiles) {
            mappedFile.close();
        }
    }

    /** Global offset of the oldest byte still on disk; 0 when nothing loaded. */
    public long getMinOffset() {
        return mappedFiles.isEmpty() ? 0 : mappedFiles.get(0).getFileFromOffset();
    }

    /** Global durability frontier: start offset of the last file plus its flush position. */
    public long getFlushedOffset() {
        MappedFile last = getLastMappedFile();
        return last == null ? 0 : last.getFileFromOffset() + last.getFlushedPosition();
    }

    /**
     * Reclaim the oldest CommitLog files, from the head of the sequence inward.
     * A file is deleted only when all of these hold: it is not among the newest
     * {@code keepMinFiles}, it is fully written, its whole range lies below
     * {@code protectFromOffset} (so the reput dispatcher has already consumed
     * it — never delete undispatched data), and either it has aged past
     * {@code retentionMillis} or {@code forceByDiskPressure} is set.
     *
     * <p>The loop breaks on the first non-eligible head file: files are ordered
     * by offset, so if the oldest is not old enough, none behind it are. A file
     * is treated as sealed once a successor exists (the {@code keepMinFiles} guard
     * leaves the active last file untouched) — a rolled file's tail gap means it
     * is not {@code isFull}, so fullness is not the eligibility test.
     *
     * @return the number of files deleted
     */
    public int deleteExpiredFiles(long retentionMillis, int keepMinFiles, boolean forceByDiskPressure,
                                  long protectFromOffset) {
        int keep = Math.max(1, keepMinFiles);
        int deleted = 0;
        while (mappedFiles.size() > keep) {
            MappedFile first = mappedFiles.get(0);
            if (first.getFileFromOffset() + first.getFileSize() > protectFromOffset) {
                break;
            }
            if (!forceByDiskPressure
                    && System.currentTimeMillis() - first.getLastModifiedTime() < retentionMillis) {
                break;
            }
            first.destroy();
            mappedFiles.remove(0);
            deleted++;
            log.info("Deleted expired file {} (retention={}ms, protectOffset={})",
                    first.getFileName(), retentionMillis, protectFromOffset);
        }
        return deleted;
    }

    /**
     * Reclaim ConsumeQueue files from the head while a caller-supplied predicate
     * approves each oldest file. Mirrors {@link #deleteExpiredFiles} minus the
     * age/disk logic: the caller decides eligibility by inspecting the file's
     * index units (a CQ file is only droppable once every CommitLog offset it
     * references is itself gone). The active last file and the newest
     * {@code keepMinFiles} are always preserved.
     *
     * @return the number of files deleted
     */
    public int deleteFilesFromHead(int keepMinFiles, java.util.function.Predicate<MappedFile> canDelete) {
        int keep = Math.max(1, keepMinFiles);
        int deleted = 0;
        while (mappedFiles.size() > keep) {
            MappedFile first = mappedFiles.get(0);
            if (!canDelete.test(first)) {
                break;
            }
            first.destroy();
            mappedFiles.remove(0);
            deleted++;
        }
        return deleted;
    }

    public String getStorePath() {
        return storePath;
    }

    public int getMappedFileSize() {
        return mappedFileSize;
    }
}