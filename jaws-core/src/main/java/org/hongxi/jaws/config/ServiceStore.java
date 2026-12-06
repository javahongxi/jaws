package org.hongxi.jaws.config;

import org.hongxi.jaws.common.util.RpcUtils;
import org.hongxi.jaws.rpc.URL;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-wide index of the provider-side services this JVM has exported.
 * <p>
 * {@link ServiceConfig} instances are otherwise held only by the application's
 * bootstrap code, where operational tooling cannot reach them. A config
 * therefore registers itself here for the whole window between
 * {@code export()} and {@code unexport()}, keyed by its service coordinate
 * (group/interface/version, the same key {@link RpcUtils#getServiceKey(URL)}
 * gives consumers), so a QoS or diagnostics endpoint can enumerate what is
 * live and address one service by that key.
 * <p>
 * The index is a read-side view only: nothing in the call path consults it,
 * and registering never keeps a config alive past its own shutdown hook. A
 * re-export of the same service coordinate replaces the prior entry, matching
 * how {@link ServiceConfig}'s own duplicate-export guard treats identity.
 * <p>
 * Typical scenario: a QoS {@code exported} command listing every service this
 * provider exposes with its protocol, address and current online/offline
 * registration state, and {@code online}/{@code offline} commands resolving a
 * service key back to the config whose registry state they toggle.
 *
 * @author shenhongxi
 */
public final class ServiceStore {

    private static final Map<String, ServiceConfig<?>> SERVICES = new ConcurrentHashMap<>();

    private ServiceStore() {
    }

    /**
     * Publishes an exported config under its service coordinate.
     *
     * @param key    service coordinate from {@link RpcUtils#getServiceKey(URL)}
     * @param config the config that owns the live exporters
     */
    public static void register(String key, ServiceConfig<?> config) {
        SERVICES.put(key, config);
    }

    /**
     * Withdraws a config whose service has been unexported. Only removes the
     * entry if it still points at the given config, so a stale config's late
     * unexport cannot evict a re-exported successor under the same key.
     *
     * @param key    the service coordinate given at registration
     * @param config the config being withdrawn
     */
    public static void unregister(String key, ServiceConfig<?> config) {
        SERVICES.remove(key, config);
    }

    /**
     * @return an immutable snapshot of the currently exported services
     */
    public static Map<String, ServiceConfig<?>> snapshot() {
        return Collections.unmodifiableMap(new ConcurrentHashMap<>(SERVICES));
    }

    /**
     * @param key the service coordinate to look up
     * @return the exported config, or null when nothing lives under that key
     */
    public static ServiceConfig<?> get(String key) {
        return SERVICES.get(key);
    }

    /**
     * For tests and for a full provider shutdown that must not leave a config
     * reachable after its ports are gone.
     */
    public static void clear() {
        SERVICES.clear();
    }
}
