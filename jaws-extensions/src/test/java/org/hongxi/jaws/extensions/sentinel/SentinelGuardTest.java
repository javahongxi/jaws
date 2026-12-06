package org.hongxi.jaws.extensions.sentinel;

import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.exception.JawsServiceException;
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
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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
        DefaultRequest request = new DefaultRequest();
        request.setInterfaceName(interfaceName);
        request.setMethodName(methodName);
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
}
