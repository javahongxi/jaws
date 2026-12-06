package org.hongxi.jaws.extensions.sentinel;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.filter.Filter;
import org.hongxi.jaws.rpc.Caller;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/**
 * Traffic governance filter: flow control, circuit breaking, system protection
 * and authority checks, evaluated by sentinel-core on a per-request entry whose
 * resource is named {@code interfaceName:methodName}.
 * <p>
 * Only sentinel-core is involved — no dashboard, transport or datasource module
 * — so the filter adds no transitive dependency. Rules are read from the
 * framework's own {@link org.hongxi.jaws.configcenter.DynamicConfiguration},
 * which lets a Harbor or Nacos config center hot-update them.
 * <p>
 * This class deliberately carries no sentinel type: it is listed in the SPI file,
 * and the loader force-initializes every listed class, so a sentinel-typed class
 * here would break every user of this module that does not also pull in
 * sentinel-core. The sentinel-typed logic therefore lives in
 * {@link SentinelGuard}, touched only after a probe confirms sentinel-core is on
 * the classpath; without it the filter passes calls through and logs once.
 * <p>
 * Typical scenario: a provider sheds a traffic burst or stops a cascading
 * failure with flow and degrade rules on its own resources, while a consumer
 * declares the same rules to fail fast before paying for the round trip.
 */
@Extension(value = "sentinel", order = 2, keys = {"service", "reference"})
public class SentinelFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(SentinelFilter.class);

    private static final String SENTINEL_ENTRY_CLASS = "com.alibaba.csp.sentinel.SphU";

    private static volatile SentinelGuard guard;
    private static volatile boolean unavailable;

    @Override
    public CompletableFuture<Response> filter(Caller<?> caller, Request request) {
        SentinelGuard current = guard();
        if (current == null) {
            return caller.callAsync(request);
        }
        try {
            return current.filter(caller, request);
        } catch (Throwable t) {
            // Governance must never take the call path down with it.
            log.warn("Sentinel governance failed, passing the call through", t);
            return caller.callAsync(request);
        }
    }

    private static SentinelGuard guard() {
        SentinelGuard current = guard;
        if (current != null || unavailable) {
            return current;
        }
        synchronized (SentinelFilter.class) {
            if (guard == null && !unavailable) {
                if (sentinelOnClasspath()) {
                    guard = new SentinelGuard();
                } else {
                    unavailable = true;
                    log.warn("sentinel-core is not on the classpath, traffic governance stays disabled");
                }
            }
            return guard;
        }
    }

    private static boolean sentinelOnClasspath() {
        try {
            Class.forName(SENTINEL_ENTRY_CLASS, false, SentinelFilter.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
