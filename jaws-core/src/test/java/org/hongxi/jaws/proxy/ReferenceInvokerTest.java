package org.hongxi.jaws.proxy;

import org.hongxi.jaws.cluster.Cluster;
import org.hongxi.jaws.exception.JawsBizException;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.exception.JawsServiceException;
import org.hongxi.jaws.rpc.DefaultRequest;
import org.hongxi.jaws.rpc.DefaultResponse;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.hongxi.jaws.rpc.URL;
import org.hongxi.jaws.stream.StreamSource;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ReferenceInvoker}: what the proxy hands the caller when a
 * call fails, in particular that a business exception keeps the type the
 * provider threw instead of being replaced by its cause or a synthetic
 * framework exception.
 */
class ReferenceInvokerTest {

    /* ==================== stubs ==================== */

    private static class StubCluster implements Cluster<String> {
        private final URL url;
        private RuntimeException failure;

        StubCluster(URL url) {
            this.url = url;
        }

        StubCluster failWith(RuntimeException failure) {
            this.failure = failure;
            return this;
        }

        @Override public Class<String> getInterface() { return String.class; }

        @Override public Response call(Request request) {
            if (failure != null) {
                throw failure;
            }
            return new DefaultResponse("ok");
        }

        @Override public StreamSource<Object> callStream(Request request, StreamSource<Object> requestStream) {
            if (failure != null) {
                throw failure;
            }
            throw new AssertionError("a streaming answer is not set up in this case");
        }

        @Override public void init() {}
        @Override public void destroy() {}
        @Override public boolean isAvailable() { return true; }
        @Override public String desc() { return "stub-cluster"; }
        @Override public URL getUrl() { return url; }
        @Override public void onRefresh(List<Reference<String>> references) {}
        @Override public List<Reference<String>> getReferences() { return List.of(); }
    }

    private static Request request() {
        DefaultRequest request = new DefaultRequest();
        request.setInterfaceName("testService");
        request.setMethodName("testMethod");
        return request;
    }

    private static URL url(Map<String, String> params) {
        return new URL("jaws", "127.0.0.1", 8080, "testService", params);
    }

    private static ReferenceInvoker<String> invoker(Cluster<String> cluster) {
        return new ReferenceInvoker<>(List.of(cluster), "testService");
    }

    /* ==================== test cases ==================== */

    /**
     * The provider wrapped the method's own failure into a JawsBizException and the
     * cluster already unwrapped the future plumbing, so the business exception is
     * what the caller must receive. Digging for its cause would swap the type the
     * provider chose for whatever happened to sit underneath.
     */
    @Test
    void topLevelBizExceptionIsRethrownAsItself() throws Throwable {
        JawsBizException biz = new JawsBizException("provider call failed",
                new IllegalStateException("business rule"));
        StubCluster cluster = new StubCluster(url(new HashMap<>())).failWith(biz);

        Throwable thrown = assertThrows(Throwable.class, () -> {
            invoker(cluster).invoke(request(), String.class);
        });

        assertSame(biz, thrown, "the business exception keeps its type");
        assertSame(biz.getCause(), thrown.getCause());
    }

    /**
     * The blind point the rethrow used to have: a business exception carrying no
     * cause was replaced by a synthetic JawsServiceException announcing "cause is
     * null", which left the caller with neither the original type nor its error code.
     */
    @Test
    void bizExceptionWithoutCauseKeepsItsTypeAndErrorCode() throws Throwable {
        JawsBizException biz = new JawsBizException("rejected by rule",
                JawsErrorCode.SERVICE_GOVERNANCE_REJECT);
        StubCluster cluster = new StubCluster(url(new HashMap<>())).failWith(biz);

        Throwable thrown = assertThrows(Throwable.class, () -> {
            invoker(cluster).invoke(request(), String.class);
        });

        assertSame(biz, thrown);
        assertNull(thrown.getCause());
        assertEquals(JawsErrorCode.SERVICE_GOVERNANCE_REJECT,
                ((JawsBizException) thrown).getErrorCode());
    }

    /** A framework failure is not a business outcome: it is rethrown unchanged. */
    @Test
    void frameworkFailureIsRethrownUnchanged() throws Throwable {
        JawsServiceException service = new JawsServiceException("provider is shutting down",
                JawsErrorCode.SERVICE_SHUTDOWN);
        StubCluster cluster = new StubCluster(url(new HashMap<>())).failWith(service);

        Throwable thrown = assertThrows(Throwable.class, () -> {
            invoker(cluster).invoke(request(), String.class);
        });

        assertSame(service, thrown);
    }

    /**
     * With throwException disabled the caller asked for a degraded answer instead of
     * a failure, and a primitive return type still needs a usable value.
     */
    @Test
    void disabledThrowExceptionReturnsDefaultValuePerReturnType() throws Throwable {
        Map<String, String> params = new HashMap<>();
        params.put("throwException", "false");
        StubCluster throwing = new StubCluster(url(params))
                .failWith(new JawsServiceException("timeout", JawsErrorCode.SERVICE_TIMEOUT));

        Object objectResult = invoker(throwing).invoke(request(), Object.class);
        Object intResult = invoker(throwing).invoke(request(), int.class);

        assertNull(objectResult);
        assertEquals(0, intResult);
    }

    /** A business exception must survive the same way on the streaming path. */
    @Test
    void streamingBizExceptionIsRethrownAsItself() throws Throwable {
        JawsBizException biz = new JawsBizException("provider call failed");
        StubCluster cluster = new StubCluster(url(new HashMap<>())).failWith(biz);

        Throwable thrown = assertThrows(Throwable.class, () -> {
            invoker(cluster).invokeStream(request(), null);
        });

        assertSame(biz, thrown);
        assertTrue(thrown instanceof JawsBizException);
    }
}
