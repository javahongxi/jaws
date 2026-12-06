package org.hongxi.jaws.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the background pre-allocation pipeline of
 * {@link MappedFileQueue}: the successor is staged off the write path only once
 * the active file has begun receiving data, stays invisible to readers until a
 * roll adopts it, and is dropped (not left as a stray empty file) on shutdown.
 */
class AllocateMappedFileTest {

    @TempDir
    Path tempDir;

    private static final int FILE_SIZE = 1024;

    private MappedFileQueue queue(boolean preallocate) {
        return new MappedFileQueue(
                tempDir.resolve("commitlog").toString(), FILE_SIZE, preallocate);
    }

    private boolean fileExists(long startOffset) {
        String name = String.format("%020d", startOffset);
        return tempDir.resolve("commitlog").resolve(name).toFile().exists();
    }

    @Test
    void stagesOneWarmedSuccessorAndRollAdoptsIt() {
        MappedFileQueue queue = queue(true);
        MappedFile first = queue.getLastMappedFile(0);
        assertNotNull(first);
        assertEquals(0, first.getFileFromOffset());

        // A pristine active file needs no successor yet.
        queue.tryPreallocateNext();
        assertFalse(fileExists(FILE_SIZE), "no successor staged before any data is written");

        // Once the first file starts receiving data, the successor is staged.
        first.appendMessage(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
        queue.tryPreallocateNext();
        assertTrue(fileExists(FILE_SIZE), "successor pre-built off the write path");
        // ...but it stays invisible to readers and does not move the frontier.
        assertSame(first, queue.getLastMappedFile(), "staged file is not yet the write target");
        assertEquals(5, queue.getMaxOffset());

        // The roll adopts the already-warmed successor instead of creating one.
        MappedFile rolled = queue.rollNextFile();
        assertEquals(FILE_SIZE, rolled.getFileFromOffset());
        assertSame(queue.getLastMappedFile(), rolled);
        assertEquals(FILE_SIZE, queue.getMaxOffset());
        queue.shutdown();
    }

    @Test
    void keepsOnlyOneFileAhead() {
        MappedFileQueue queue = queue(true);
        MappedFile first = queue.getLastMappedFile(0);
        first.appendMessage(ByteBuffer.wrap("x".getBytes(StandardCharsets.UTF_8)));
        queue.tryPreallocateNext();
        queue.tryPreallocateNext();
        queue.tryPreallocateNext();
        assertTrue(fileExists(FILE_SIZE));
        assertFalse(fileExists(2L * FILE_SIZE), "at most one successor is ever staged");
        queue.shutdown();
    }

    @Test
    void disabledQueueNeverPreallocates() {
        MappedFileQueue queue = queue(false);
        MappedFile first = queue.getLastMappedFile(0);
        first.appendMessage(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
        queue.tryPreallocateNext();
        assertFalse(fileExists(FILE_SIZE), "pre-allocation off means no staged successor");
        // Roll still works, falling back to synchronous creation.
        MappedFile rolled = queue.rollNextFile();
        assertEquals(FILE_SIZE, rolled.getFileFromOffset());
        queue.shutdown();
    }

    @Test
    void shutdownDropsStagedSuccessor() {
        MappedFileQueue queue = queue(true);
        MappedFile first = queue.getLastMappedFile(0);
        first.appendMessage(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
        queue.tryPreallocateNext();
        assertTrue(fileExists(FILE_SIZE));
        queue.shutdown();
        // The committed file survives; the never-adopted staged file is removed.
        assertTrue(fileExists(0));
        assertFalse(fileExists(FILE_SIZE), "a staged file with no committed data is dropped on shutdown");
    }

    @Test
    void adoptClearsStagedSlotForNextRound() {
        MappedFileQueue queue = queue(true);
        MappedFile first = queue.getLastMappedFile(0);
        first.appendMessage(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
        queue.tryPreallocateNext();
        MappedFile rolled = queue.rollNextFile();
        // After adoption the staged slot is clear, and the new write target is
        // pristine — so no successor is staged until it too starts receiving data.
        queue.tryPreallocateNext();
        assertFalse(fileExists(2L * FILE_SIZE), "adopted-but-untouched file stages no successor yet");
        rolled.appendMessage(ByteBuffer.wrap("y".getBytes(StandardCharsets.UTF_8)));
        queue.tryPreallocateNext();
        assertTrue(fileExists(2L * FILE_SIZE), "second successor staged after the adopted file starts writing");
        queue.shutdown();
    }

    @Test
    void commitLogEndToEndWithPreallocateKeepsRollCorrect() {
        StoreConfig config = new StoreConfig();
        config.setStorePath(tempDir.toString());
        config.setMappedFileSizeCommitLog(FILE_SIZE);
        config.setMaxMessageSize(4096);
        config.setCommitlogPreallocateEnabled(true);
        config.setCommitlogPreallocateScanIntervalMillis(5);
        CommitLog commitLog = new CommitLog(config);
        commitLog.preallocateFirstFile();
        commitLog.start();
        try {
            int count = 40;
            long[] offsets = new long[count];
            for (int i = 0; i < count; i++) {
                PutResult result = commitLog.putMessage(StoreMessage.of("topic-a", 0, "message-" + i));
                assertEquals(PutStatus.PUT_OK, result.getStatus());
                assertEquals(i, result.getQueueOffset());
                offsets[i] = result.getCommitLogOffset();
            }
            assertTrue(commitLog.getMaxOffset() > FILE_SIZE, "writes must roll past the first file");
            for (int i = 0; i < count; i++) {
                DispatchEntry entry = commitLog.readEntry(offsets[i]);
                assertNotNull(entry, "entry " + i + " must survive rolling with pre-allocation");
                MessageView view = commitLog.getMessage(offsets[i], entry.getSize());
                assertEquals("message-" + i, view.bodyAsString());
                assertEquals(i, view.getQueueOffset());
            }
        } finally {
            commitLog.shutdown();
        }
    }
}
