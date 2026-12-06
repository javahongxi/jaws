package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.AsyncEntry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import org.hongxi.jaws.extensions.GovernanceMonitor;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.exception.JawsServiceException;
import org.hongxi.jaws.rpc.Caller;
import org.hongxi.jaws.rpc.Provider;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/**
 * The sentinel-typed half of {@link SentinelFilter}, kept out of the SPI-listed
 * class so that a missing sentinel-core cannot break extension loading.
 * <p>
 * The entry is an {@link SphU#asyncEntry} rather than a plain one: its async
 * context lets the exit happen on whichever thread completes the call, so the
 * non-blocking chain keeps its thread model. Failures are reported through
 * {@link Tracer#traceEntry} before the exit, which is what the exception-ratio
 * and exception-count circuit breakers count. With no rule loaded the call
 * bypasses Sentinel entirely, leaving sentinel-core uninitialized.
 * <p>
 * Observability rides the same path: the first governed call publishes
 * {@link SentinelStatistics} through {@link GovernanceMonitor}, and a refusal is reported
 * there with the rule type that caused it, so counts reach the meters without this class
 * naming a metrics type.
 */
final class SentinelGuard {

    private static final Logger log = LoggerFactory.getLogger(SentinelGuard.class);

    CompletableFuture<Response> filter(Caller<?> caller, Request request) {
        SentinelRuleLoader.ensureWatched(request.getInterfaceName());
        if (!SentinelRuleLoader.hasRules()) {
            return caller.callAsync(request);
        }

        String resource = resourceName(request);
        EntryType entryType = caller instanceof Provider ? EntryType.IN : EntryType.OUT;
        AsyncEntry entry;
        try {
            // Rules are loaded, so the engine is about to be consulted: publish what it knows
            // for the metrics layer, and register the circuit observer that keeps it current.
            SentinelStatistics.ensurePublished();
            entry = SphU.asyncEntry(resource, entryType, 1);
        } catch (BlockException e) {
            // Debug rather than warn: under a real limit this fires per rejected
            // call, and Sentinel's own metric log already accounts for the blocks.
            // The dedicated error code tells a failover cluster this refusal is
            // deliberate, so it must not spend a retry on it.
            String ruleType = SentinelStatistics.ruleTypeOf(e.getRule());
            log.debug("Blocked by sentinel: resource={}, rule={}", resource, e.getRule());
            GovernanceMonitor.refused(resource, ruleType);
            return CompletableFuture.failedFuture(new JawsServiceException(
                    "Request blocked by sentinel: resource=" + resource + ", rule=" + e.getRule(),
                    JawsErrorCode.SERVICE_GOVERNANCE_REJECT));
        } catch (Throwable t) {
            // Governance must never take the call path down with it.
            log.warn("Sentinel entry failed, passing the call through: resource={}", resource, t);
            return caller.callAsync(request);
        }

        CompletableFuture<Response> future;
        try {
            future = caller.callAsync(request);
        } catch (Throwable t) {
            exit(entry, t);
            return CompletableFuture.failedFuture(t);
        }
        return future.whenComplete((response, throwable) -> exit(entry, errorOf(response, throwable)));
    }

    /**
     * Build the Sentinel resource name of a request.
     *
     * @param request the RPC request
     * @return resource name like "com.example.DemoService:sayHello"
     */
    static String resourceName(Request request) {
        return request.getInterfaceName() + ":" + request.getMethodName();
    }

    private static Throwable errorOf(Response response, Throwable throwable) {
        if (throwable != null) {
            return throwable;
        }
        return response != null ? response.getThrowable() : null;
    }

    private static void exit(AsyncEntry entry, Throwable error) {
        try {
            if (error != null) {
                Tracer.traceEntry(error, entry);
            }
        } finally {
            try {
                entry.exit();
            } catch (Throwable t) {
                log.warn("Failed to exit the sentinel entry: resource={}",
                        entry.getResourceWrapper().getName(), t);
            }
        }
    }
}
