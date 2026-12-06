package org.hongxi.jaws.common.threadpool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link DefaultThreadFactory} names threads as
 * {@code <prefix>-<pool>-thread-<n>}, increments the per-factory thread counter,
 * and honors the daemon flag.
 */
class DefaultThreadFactoryTest {

    private static final Runnable NOOP = () -> {
    };

    @Test
    void threadNameFollowsPrefixPoolThreadPattern() {
        Thread thread = new DefaultThreadFactory("jaws").newThread(NOOP);

        assertTrue(thread.getName().startsWith("jaws-"));
        assertTrue(thread.getName().matches("jaws-\\d+-thread-\\d+"));
    }

    @Test
    void threadNumberIncrementsPerFactory() {
        DefaultThreadFactory factory = new DefaultThreadFactory("svc");

        Thread first = factory.newThread(NOOP);
        Thread second = factory.newThread(NOOP);

        assertTrue(first.getName().endsWith("-thread-1"));
        assertTrue(second.getName().endsWith("-thread-2"));
    }

    @Test
    void nonDaemonByDefault() {
        assertFalse(new DefaultThreadFactory("jaws").newThread(NOOP).isDaemon());
    }

    @Test
    void daemonFlagIsAppliedWhenRequested() {
        assertTrue(new DefaultThreadFactory("jaws", true).newThread(NOOP).isDaemon());
    }

    @Test
    void distinctFactoriesProduceDistinctPoolNumbers() {
        String a = new DefaultThreadFactory("same").newThread(NOOP).getName();
        String b = new DefaultThreadFactory("same").newThread(NOOP).getName();

        // shared pool counter keeps names unique across factories with same prefix
        assertNotEquals(a, b);
    }
}
