package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.AsyncEntry;
import com.alibaba.csp.sentinel.EntryType;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.Tracer;
import com.alibaba.csp.sentinel.context.ContextUtil;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.common.UrlParam;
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
 * <p>
 * An inbound call also names its caller to the engine, so a rule can be scoped to one
 * consumer application — see {@link #originOf(Request)}.
 */
final class SentinelGuard {

    private static final Logger log = LoggerFactory.getLogger(SentinelGuard.class);

    /**
     * Name of the Sentinel context opened around an inbound entry. One fixed name on purpose:
     * contexts live in a global map capped at {@code Constants.MAX_CONTEXT_NAME_SIZE}, and past
     * that cap Sentinel stops checking rules in the new context altogether. A single name also
     * keeps every call on one statistics node per resource, so scoping by caller adds origin
     * nodes without splitting the totals the unscoped rules read.
     */
    private static final String CONTEXT_NAME = JawsConstants.FRAMEWORK_NAME;

    CompletableFuture<Response> filter(Caller<?> caller, Request request) {
        SentinelRuleLoader.ensureWatched(request.getInterfaceName());
        if (!SentinelRuleLoader.hasRules()) {
            return caller.callAsync(request);
        }

        String resource = resourceName(request);
        // Only inbound traffic carries a caller to name: for an outbound entry the caller is
        // this process itself, and Sentinel reads the origin at the entrance of the chain.
        boolean inbound = caller instanceof Provider;
        EntryType entryType = inbound ? EntryType.IN : EntryType.OUT;
        AsyncEntry entry;
        try {
            // Rules are loaded, so the engine is about to be consulted: publish what it knows
            // for the metrics layer, and register the circuit observer that keeps it current.
            SentinelStatistics.ensurePublished();
            if (inbound) {
                ContextUtil.enter(CONTEXT_NAME, originOf(request));
            }
            try {
                entry = SphU.asyncEntry(resource, entryType, 1);
            } finally {
                if (inbound) {
                    // The async entry has already detached itself from this thread's context,
                    // so the context is spent here: what it selects lives on the entry.
                    ContextUtil.exit();
                }
            }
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
     * @return resource name like "org.hongxi.jaws.sample.sentinel.GovernanceService:greet"
     */
    static String resourceName(Request request) {
        return request.getInterfaceName() + ":" + request.getMethodName();
    }

    /**
     * The application name a rule's {@code limitApp} is matched against.
     * <p>
     * No protocol change was needed: the consumer side stamps its own {@code application}
     * onto every request as an attachment, and the transports carry attachments through, so
     * the identity is already on the request when the provider filter chain runs. A caller
     * that does not name itself — an unconfigured application, a hand-built request, a
     * non-Jaws client — reads as no origin at all: resource level rules still apply to it,
     * caller scoped ones cannot, which is how Sentinel treats an empty origin everywhere.
     *
     * @param request the inbound RPC request
     * @return the caller application name, or the empty string when it carries none
     */
    static String originOf(Request request) {
        String application = request.getAttachments().get(UrlParam.Identity.APPLICATION.getName());
        return application != null ? application : "";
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
