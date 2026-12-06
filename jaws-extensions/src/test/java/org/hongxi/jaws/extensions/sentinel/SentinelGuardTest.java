package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.context.ContextUtil;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.exception.JawsServiceException;
import org.hongxi.jaws.extensions.GovernanceMonitor;
import org.hongxi.jaws.rpc.Caller;
import org.hongxi.jaws.rpc.DefaultRequest;
import org.hongxi.jaws.rpc.DefaultResponse;
import org.hongxi.jaws.rpc.Provider;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests for the guard that sits in front of the call chain: what a refused call
 * looks like on the way out, and that governance never changes the outcome of a
 * call it did not refuse.
 * <p>
 * Rules are published through the configuration center the loader watches, and every
 * case uses its own service interface so that Sentinel's per-resource statistics stay
 * independent.
 */
class SentinelGuardTest {

    private final SentinelGuard guard = new SentinelGuard();

    @AfterEach
    void clearRules() {
        // A blank scope is an explicit clear, so the next case starts without rules.
        DynamicConfigurationUtils.removeConfig(SentinelRuleLoader.GLOBAL_RULES_KEY);
        GovernanceMonitor.reset();
    }

    /* ==================== stubs ==================== */

    private static class StubCaller implements Caller<String> {
        final AtomicInteger calls = new AtomicInteger();
        volatile Supplier<CompletableFuture<Response>> answer =
                () -> CompletableFuture.completedFuture(new DefaultResponse("ok"));

        @Override
        public CompletableFuture<Response> callAsync(Request request) {
            calls.incrementAndGet();
            return answer.get();
        }

        @Override
        public Response call(Request request) {
            throw new AssertionError("the guard only uses the async path");
        }

        @Override public Class<String> getInterface() { return String.class; }
        @Override public void init() {}
        @Override public void destroy() {}
        @Override public boolean isAvailable() { return true; }
        @Override public String desc() { return "stub-caller"; }
        @Override public URL getUrl() {
            return new URL("jaws", "127.0.0.1", 8080, "com.example.StubService", new HashMap<>());
        }
    }

    /** A caller that reads as a provider, so the guard opens an inbound entry. */
    private static class StubProvider extends StubCaller implements Provider<String> {
        @Override public Method lookupMethod(String methodName, String paramDesc) { return null; }
        @Override public String getImpl() { return "impl"; }
    }

    private static Request request(String interfaceName, String methodName) {
        return request(interfaceName, methodName, null);
    }

    /** The consumer side carries its application name along, the way the real call chain does. */
    private static Request request(String interfaceName, String methodName, String application) {
        DefaultRequest request = new DefaultRequest();
        request.setInterfaceName(interfaceName);
        request.setMethodName(methodName);
        if (application != null) {
            request.setAttachment(UrlParam.Identity.APPLICATION.getName(), application);
        }
        return request;
    }

    private static void publish(String json) {
        DynamicConfigurationUtils.setConfig(SentinelRuleLoader.GLOBAL_RULES_KEY, json);
    }

    /* ==================== test cases ==================== */

    /**
     * With no rule loaded the guard must stay out of the way entirely: the call goes
     * straight through, and Sentinel is never initialized for users who configured nothing.
     */
    @Test
    void requestWithoutLoadedRuleReachesTheTransportUntouched() {
        String iface = "com.example.NoRuleService";
        StubCaller caller = new StubCaller();

        Response response = guard.filter(caller, request(iface, "ping")).join();

        assertEquals("ok", response.getValue());
        assertEquals(1, caller.calls.get());
        assertFalse(SentinelRuleLoader.hasRules());
    }

    /** The resource name is what an operator writes in a rule, so it has to be exact. */
    @Test
    void resourceNameCombinesInterfaceAndMethod() {
        assertEquals("com.example.DemoService:sayHello",
                SentinelGuard.resourceName(request("com.example.DemoService", "sayHello")));
    }

    /**
     * The refusal this extension exists for: a call over the threshold is answered by the
     * dedicated governance error code and never reaches the transport, so a retrying cluster
     * can recognise a deliberate refusal and skip the retry.
     */
    @Test
    void flowRuleRefusesTheCallOverTheThreshold() {
        String iface = "com.example.FlowService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 1}]}
                """.formatted(iface));
        StubCaller caller = new StubCaller();

        Response passed = guard.filter(caller, request(iface, "ping")).join();
        CompletionException refused = assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());

        assertEquals("ok", passed.getValue());
        assertInstanceOf(JawsServiceException.class, refused.getCause());
        JawsServiceException rejection = (JawsServiceException) refused.getCause();
        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT, rejection.getErrorCode());
        assertEquals(1, caller.calls.get(), "a refused call must not reach the transport");
    }

    /**
     * The same guard serves both sides, differing only in the entry direction it opens: a
     * provider-side rule protects the service from the traffic it accepts.
     */
    @Test
    void providerSideRuleRefusesToo() {
        String iface = "com.example.ProviderSideService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 1}]}
                """.formatted(iface));
        StubProvider provider = new StubProvider();

        guard.filter(provider, request(iface, "ping")).join();
        CompletionException refused = assertThrows(CompletionException.class,
                () -> guard.filter(provider, request(iface, "ping")).join());

        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT,
                ((JawsServiceException) refused.getCause()).getErrorCode());
        assertEquals(1, provider.calls.get());
    }

    /**
     * Rules that name a caller are written against the application the consumer carries on the
     * request, so reading that attachment back is the whole of what the guard adds: a caller
     * that never identified itself stays in the bucket Sentinel has no origin for.
     */
    @Test
    void callerIdentityIsReadFromTheApplicationAttachment() {
        assertEquals("app-a", SentinelGuard.originOf(request("com.example.OriginService", "ping", "app-a")));
        assertEquals("", SentinelGuard.originOf(request("com.example.OriginService", "ping")));
    }

    /** A whitelist refuses the callers it does not list, and only those. */
    @Test
    void authorityWhitelistRefusesACallerOutsideTheList() {
        String iface = "com.example.AuthorityService";
        publish("""
                {"authority": [{"resource": "%s:ping", "limitApp": "app-a", "strategy": "WHITE"}]}
                """.formatted(iface));
        StubProvider provider = new StubProvider();

        assertEquals("ok", guard.filter(provider, request(iface, "ping", "app-a")).join().getValue());
        CompletionException refused = assertThrows(CompletionException.class,
                () -> guard.filter(provider, request(iface, "ping", "app-b")).join());

        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT,
                ((JawsServiceException) refused.getCause()).getErrorCode());
        assertEquals(1, provider.calls.get(), "a caller off the whitelist must not reach the transport");
    }

    /** A blacklist stops the caller it names while the rest keep their traffic. */
    @Test
    void authorityBlacklistRefusesOnlyTheCallerItNames() {
        String iface = "com.example.BlacklistService";
        publish("""
                {"authority": [{"resource": "%s:ping", "limitApp": "app-noisy", "strategy": "BLACK"}]}
                """.formatted(iface));
        StubProvider provider = new StubProvider();

        CompletionException refused = assertThrows(CompletionException.class,
                () -> guard.filter(provider, request(iface, "ping", "app-noisy")).join());

        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT,
                ((JawsServiceException) refused.getCause()).getErrorCode());
        assertEquals("ok", guard.filter(provider, request(iface, "ping", "app-quiet")).join().getValue());
    }

    /**
     * A rate limit aimed at one caller counts that caller's traffic alone, which is what lets an
     * operator cap a noisy consumer without spending the quota of the quiet ones on the same
     * resource: a rule whose limitApp does not match selects no node and simply does not apply.
     */
    @Test
    void flowRuleScopedToACallerLeavesTheOthersAlone() {
        String iface = "com.example.OriginFlowService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 1, "limitApp": "app-a"}]}
                """.formatted(iface));
        StubProvider provider = new StubProvider();

        guard.filter(provider, request(iface, "ping", "app-a")).join();
        assertThrows(CompletionException.class,
                () -> guard.filter(provider, request(iface, "ping", "app-a")).join());
        assertEquals("ok", guard.filter(provider, request(iface, "ping", "app-b")).join().getValue());
    }

    /**
     * The caller name reaches Sentinel through a thread local context, and that context has to
     * be gone once the entry is open: left behind it would hand the next call on this thread to
     * the previous caller, which is exactly the wrong traffic to count it against.
     */
    @Test
    void callerContextDoesNotOutliveTheEntry() {
        String iface = "com.example.ContextService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 100}]}
                """.formatted(iface));
        StubProvider provider = new StubProvider();

        guard.filter(provider, request(iface, "ping", "app-a")).join();

        assertNull(ContextUtil.getContext());
        assertEquals("ok", guard.filter(provider, request(iface, "ping", "app-b")).join().getValue());
    }

    /**
     * A refusal is a completed-with-failure future rather than a thrown exception, so the
     * caller sees it through the same async chain a normal answer uses and the filter chain
     * keeps its non-blocking shape.
     */
    @Test
    void circuitBreakerOpensOnTheFailureRatio() {
        String iface = "com.example.DegradeService";
        publish("""
                {"degrade": [{"resource": "%s:ping", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "minRequestAmount": 1, "statIntervalMs": 10000, "timeWindow": 10}]}
                """.formatted(iface));
        StubCaller caller = new StubCaller();
        caller.answer = () -> CompletableFuture.failedFuture(new IllegalStateException("boom"));

        assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());
        CompletionException broken = assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());

        assertInstanceOf(JawsServiceException.class, broken.getCause());
        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT,
                ((JawsServiceException) broken.getCause()).getErrorCode(),
                "the open circuit refuses, it does not replay the business failure");
        assertEquals(1, caller.calls.get(), "an open circuit must not probe the transport");
    }

    /**
     * The failure the guard reports to Sentinel is the one that counts for the circuit
     * breaker, whether the call fails exceptionally or completes with an error response:
     * the latter is how the jaws call chain carries a provider-side failure.
     */
    @Test
    void failureCarriedInsideTheResponseIsReportedForCircuitBreaking() {
        String iface = "com.example.ErrorResponseService";
        publish("""
                {"degrade": [{"resource": "%s:ping", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "minRequestAmount": 1, "statIntervalMs": 10000, "timeWindow": 10}]}
                """.formatted(iface));
        StubCaller caller = new StubCaller();
        caller.answer = () -> CompletableFuture.completedFuture(errorResponse(
                new IllegalStateException("provider failed")));

        guard.filter(caller, request(iface, "ping")).join();
        CompletionException broken = assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());

        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT,
                ((JawsServiceException) broken.getCause()).getErrorCode());
        assertEquals(1, caller.calls.get());
    }

    /** A rule with headroom must not alter the outcome, including an error response. */
    @Test
    void acceptedCallIsHandedThroughExactlyAsTheTransportAnsweredIt() {
        String iface = "com.example.HeadroomService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 100}]}
                """.formatted(iface));
        StubCaller caller = new StubCaller();
        IllegalStateException failure = new IllegalStateException("provider failed");
        caller.answer = () -> CompletableFuture.completedFuture(errorResponse(failure));

        Response response = guard.filter(caller, request(iface, "ping")).join();

        assertInstanceOf(IllegalStateException.class, response.getThrowable());
        assertEquals(failure, response.getThrowable());
        assertEquals(1, caller.calls.get());
    }

    /**
     * A caller that fails synchronously still gets its entry released, otherwise the
     * concurrency count Sentinel tracks would leak and eventually block every call.
     */
    @Test
    void callerThatThrowsSynchronouslyPropagatesTheFailureAsIs() {
        String iface = "com.example.SyncThrowService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 100}]}
                """.formatted(iface));
        StubCaller caller = new StubCaller();
        IllegalStateException failure = new IllegalStateException("cannot write");
        caller.answer = () -> {
            throw failure;
        };

        CompletionException thrown = assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());

        assertEquals(failure, thrown.getCause());

        // The entry was released, so the next call is still allowed through.
        caller.answer = () -> CompletableFuture.completedFuture(new DefaultResponse("ok"));
        assertEquals("ok", guard.filter(caller, request(iface, "ping")).join().getValue());
        assertEquals(2, caller.calls.get());
    }

    private static Response errorResponse(Throwable throwable) {
        DefaultResponse response = new DefaultResponse();
        response.setThrowable(throwable);
        return response;
    }

    /**
     * A refusal is only actionable once it is visible: the guard reports it to the metrics seam
     * with the resource that was refused and the type of rule that refused it, and reading a
     * governed service publishes the statistics those reports are counted against.
     */
    @Test
    void refusedCallIsReportedWithTheFlowRuleThatRefusedIt() {
        String iface = "com.example.ReportedService";
        publish("""
                {"flow": [{"resource": "%s:ping", "count": 1}]}
                """.formatted(iface));
        List<String> reports = new ArrayList<>();
        GovernanceMonitor.attach((resource, ruleType) -> reports.add(resource + "/" + ruleType));
        StubCaller caller = new StubCaller();

        guard.filter(caller, request(iface, "ping")).join();
        assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());

        // Only the refusal is reported; the accepted call before it costs the seam nothing.
        assertEquals(Collections.singletonList(iface + ":ping/flow"), reports);
        assertNotNull(GovernanceMonitor.source(),
                "a service under governance publishes what its rules hold");
    }

    /**
     * Telling a rate limit from a failing dependency is the question an operator asks first, so
     * a call the circuit broke must arrive as a degrade refusal rather than another flow hit.
     */
    @Test
    void brokenCircuitIsReportedAsADegradeRefusal() {
        String iface = "com.example.ReportedDegradeService";
        publish("""
                {"degrade": [{"resource": "%s:ping", "grade": "EXCEPTION_RATIO", "count": 0.5,
                              "minRequestAmount": 1, "statIntervalMs": 10000, "timeWindow": 10}]}
                """.formatted(iface));
        List<String> reports = new ArrayList<>();
        GovernanceMonitor.attach((resource, ruleType) -> reports.add(resource + "/" + ruleType));
        StubCaller caller = new StubCaller();
        caller.answer = () -> CompletableFuture.failedFuture(new IllegalStateException("boom"));

        assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());
        assertThrows(CompletionException.class,
                () -> guard.filter(caller, request(iface, "ping")).join());

        // The first call failed on the dependency and was never refused, so only the refusal
        // that the open circuit produced is reported.
        assertEquals(Collections.singletonList(iface + ":ping/degrade"), reports);
    }
}
