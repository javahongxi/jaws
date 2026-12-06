package org.hongxi.jaws.common.threadpool;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Process-wide registry of the framework's live business thread pools.
 * <p>
 * Servers create their executor per listen address and keep it behind the
 * {@code ExecutorService} field of their transport class, where operational
 * tooling cannot reach it. {@link org.hongxi.jaws.transport.AbstractNettyServer}
 * therefore publishes each pool here under its thread-name key right after
 * creation and withdraws it once the pool is shut down, making the live set
 * enumerable without exposing transport internals.
 * <p>
 * The registry is a read-side view only: registering never keeps a pool alive,
 * and nothing in the call path consults it. Entries are keyed by pool name, so
 * a recreated server with the same name replaces its predecessor's entry.
 * <p>
 * Typical scenario: a QoS or diagnostics endpoint dumping queue depth, active
 * and largest pool sizes, and task counts per business pool to explain an
 * {@link AbortPolicyWithStats} rejection burst.
 *
 * @author shenhongxi
 */
public final class ThreadPoolIndex {

    private static final Map<String, ThreadPoolExecutor> POOLS = new ConcurrentHashMap<>();

    private ThreadPoolIndex() {
    }

    /**
     * Publishes a freshly created business pool under its name.
     *
     * @param name pool name, matching the executor's thread factory prefix
     * @param pool the live executor
     */
    public static void register(String name, ThreadPoolExecutor pool) {
        POOLS.put(name, pool);
    }

    /**
     * Withdraws a pool whose executor has been shut down.
     *
     * @param name the pool name given at registration
     */
    public static void unregister(String name) {
        POOLS.remove(name);
    }

    /**
     * @return an immutable snapshot of the currently registered pools
     */
    public static Map<String, ThreadPoolExecutor> snapshot() {
        return Collections.unmodifiableMap(new ConcurrentHashMap<>(POOLS));
    }
}
