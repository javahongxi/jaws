package org.hongxi.jaws.cluster.support;

import org.hongxi.jaws.cluster.LoadBalance;
import org.hongxi.jaws.exception.JawsBizException;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.exception.JawsServiceException;
import org.hongxi.jaws.rpc.DefaultRequest;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FailoverCluster unit tests
 */
class FailoverClusterTest {

    /* ==================== stubs ==================== */

    private static class StubResponse implements Response {
        private final Object value;
        private final Throwable throwable;

        StubResponse() { this("ok", null); }
        StubResponse(Object value) { this(value, null); }
        StubResponse(Object value, Throwable throwable) { this.value = value; this.throwable = throwable; }

        @Override public Object getValue() {
            if (throwable != null) {
                throw throwable instanceof RuntimeException re ? re
                        : new org.hongxi.jaws.exception.JawsServiceException(throwable.getMessage(), throwable);
            }
            return value;
        }
        @Override public Object getRawValue() { return value; }
        @Override public Throwable getThrowable() { return throwable; }
        @Override public long getRequestId() { return 1L; }
        @Override public long getProcessTime() { return 0; }
        public void setProcessTime(long time) {}
        @Override public int getTimeout() { return 0; }
        @Override public Map<String, String> getAttachments() { return new HashMap<>(); }
        @Override public void setAttachment(String key, String value) {}
        @Override public byte getSerializationNumber() { return 0; }
        public void setSerializationNumber(byte number) {}
    }

    private static class StubRequest extends DefaultRequest {
        StubRequest() {
            setInterfaceName("testService");
            setMethodName("testMethod");
        }
    }

    private static class StubReference implements Reference<String> {
        private final URL url;
        private final AtomicInteger callCount = new AtomicInteger(0);
        private final List<Response> responses = new ArrayList<>();
        private final List<RuntimeException> exceptions = new ArrayList<>();
        private boolean asyncMode = false;

        StubReference(URL url) { this.url = url; }

        StubReference thenReturn(Response response) {
            responses.add(response);
            exceptions.add(null);
            return this;
        }

        StubReference thenThrow(RuntimeException ex) {
            responses.add(null);
            exceptions.add(ex);
            return this;
        }

        /** Enable async mode: callAsync returns completedFuture with response/throwable instead of throwing */
        StubReference asyncMode() {
            this.asyncMode = true;
            return this;
        }

        int getCallCount() { return callCount.get(); }

        @Override public URL getUrl() { return url; }
        @Override public URL getServiceUrl() { return url; }
        @Override public Class<String> getInterface() { return String.class; }
        @Override public int activeCallCount() { return 0; }
        @Override public void init() {}
        @Override public void destroy() {}
        @Override public boolean isAvailable() { return true; }
        @Override public String desc() { return "stub-ref"; }

        @Override
        public Response call(Request request) {
            int idx = callCount.getAndIncrement();
            if (idx < exceptions.size() && exceptions.get(idx) != null) {
                throw exceptions.get(idx);
            }
            if (idx < responses.size()) {
                return responses.get(idx);
            }
            return new StubResponse();
        }

        @Override
        public CompletableFuture<Response> callAsync(Request request) {
            int idx = callCount.getAndIncrement();
            if (asyncMode) {
                // In async mode, return completedFuture with throwable instead of throwing
                Response resp;
                if (idx < responses.size() && responses.get(idx) != null) {
                    resp = responses.get(idx);
                } else if (idx < exceptions.size() && exceptions.get(idx) != null) {
                    resp = new StubResponse(null, exceptions.get(idx));
                } else {
                    resp = new StubResponse();
                }
                return CompletableFuture.completedFuture(resp);
            }
            // Sync mode: delegate to call()
            return CompletableFuture.completedFuture(call(request));
        }
    }

    private static class StubLoadBalance implements LoadBalance<String> {
        private final List<Reference<String>> refs = new ArrayList<>();

        StubLoadBalance(Reference<String>... references) {
            for (Reference<String> ref : references) {
                refs.add(ref);
            }
        }

        @Override public void onRefresh(List<Reference<String>> references) {}
        @Override public Reference<String> select(Request request, Set<Reference<String>> excluded) {
            // mirrors AbstractLoadBalance semantics: drop the excluded refs in
            // list order, fall back to the full list when all are excluded
            // (the old failover candidate cycling)
            List<Reference<String>> remaining = new ArrayList<>(refs);
            remaining.removeAll(excluded);
            List<Reference<String>> pool = remaining.isEmpty() ? refs : remaining;
            if (pool.isEmpty()) {
                throw new JawsServiceException("no references");
            }
            return pool.get(0);
        }
        @Override public Reference<String> select(Request request) {
            return select(request, new HashSet<>());
        }
    }

    private static URL urlWithRetries(int retries) {
        Map<String, String> params = new HashMap<>();
        params.put("retries", String.valueOf(retries));
        return new URL("jaws", "127.0.0.1", 8080, "testService", params);
    }

    private static URL defaultUrl() {
        return new URL("jaws", "127.0.0.1", 8080, "testService");
    }

    private FailoverCluster<String> newCluster(URL url, LoadBalance<String> lb) {
        FailoverCluster<String> cluster = new FailoverCluster<>(url, lb);
        cluster.init();
        return cluster;
    }

    /* ==================== test cases ==================== */

    @Test
    void firstCallSucceedsShouldReturnImmediately() {
        URL url = urlWithRetries(2);
        StubReference ref = new StubReference(url).thenReturn(new StubResponse("result-1"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.call(request);

        assertEquals("result-1", result.getValue());
        assertEquals(1, ref.getCallCount());
    }

    @Test
    void frameworkExceptionThenRetryShouldSucceed() {
        URL url = urlWithRetries(2);
        StubReference ref = new StubReference(url)
                .thenThrow(new RuntimeException("timeout"))
                .thenReturn(new StubResponse("retry-ok"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.call(request);

        assertEquals("retry-ok", result.getValue());
        assertEquals(2, ref.getCallCount());
    }

    /**
     * A provider that is shutting down refuses the call at its accept gate, which
     * means no node has run it — so moving to another reference cannot duplicate
     * the business effect, and the caller should get a real answer rather than a
     * refusal.
     */
    @Test
    void shutdownRefusalResponseShouldMoveToAnotherNode() {
        URL url = urlWithRetries(2);
        StubReference draining = new StubReference(url).thenReturn(new StubResponse(null,
                new JawsServiceException("server is shutting down", JawsErrorCode.SERVICE_SHUTDOWN)));
        StubReference healthy = new StubReference(url).thenReturn(new StubResponse("moved-on"));
        StubLoadBalance lb = new StubLoadBalance(draining, healthy);
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.call(new StubRequest());

        assertNull(result.getThrowable(), "the retry should have hidden the refusal");
        assertEquals("moved-on", result.getValue());
        assertEquals(1, draining.getCallCount());
        assertEquals(1, healthy.getCallCount());
    }

    /**
     * The guard on the above: an error response whose throwable says nothing about
     * whether the business method already ran must NOT be retried, or every
     * provider-side error becomes a duplicate-execution risk.
     */
    @Test
    void ordinaryErrorResponseIsReturnedWithoutRetrying() {
        URL url = urlWithRetries(2);
        StubReference ref = new StubReference(url).thenReturn(new StubResponse(null,
                new JawsServiceException("pool full", JawsErrorCode.SERVICE_REJECT)))
                .thenReturn(new StubResponse("should-not-be-reached"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.call(new StubRequest());

        assertEquals(JawsErrorCode.SERVICE_REJECT,
                ((JawsServiceException) result.getThrowable()).getErrorCode());
        assertEquals(1, ref.getCallCount(), "non-shutdown error responses must not be retried");
    }

    /** Exhausting the budget must surface the refusal, not fall out of the loop. */
    @Test
    void shutdownRefusalWithoutRetriesIsReturnedToCaller() {
        URL url = urlWithRetries(0);
        StubReference draining = new StubReference(url).thenReturn(new StubResponse(null,
                new JawsServiceException("server is shutting down", JawsErrorCode.SERVICE_SHUTDOWN)));
        StubLoadBalance lb = new StubLoadBalance(draining);
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.call(new StubRequest());

        assertEquals(JawsErrorCode.SERVICE_SHUTDOWN,
                ((JawsServiceException) result.getThrowable()).getErrorCode());
        assertEquals(1, draining.getCallCount());
    }

    @Test
    void allRetriesFailShouldThrowLastException() {
        URL url = urlWithRetries(1);
        RuntimeException firstEx = new RuntimeException("err-1");
        RuntimeException secondEx = new RuntimeException("err-2");
        StubReference ref = new StubReference(url)
                .thenThrow(firstEx)
                .thenThrow(secondEx);
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> cluster.call(request));

        assertTrue(thrown.getMessage().contains("FailoverCluster call failed"));
        assertEquals(secondEx, thrown.getCause());
        assertEquals(2, ref.getCallCount());
    }

    @Test
    void bizExceptionShouldNotRetry() {
        URL url = urlWithRetries(3);
        JawsBizException bizEx = new JawsBizException("biz error");
        StubReference ref = new StubReference(url).thenThrow(bizEx);
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        RuntimeException thrown = assertThrows(JawsBizException.class, () -> cluster.call(request));

        assertTrue(thrown.getMessage().contains("biz error"));
        assertEquals(1, ref.getCallCount());
    }

    @Test
    void emptyReferencesShouldThrowServiceException() {
        URL url = defaultUrl();
        StubLoadBalance lb = new StubLoadBalance();
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        assertThrows(JawsServiceException.class, () -> cluster.call(request));
    }

    @Test
    void defaultRetriesIsZeroShouldNotRetry() {
        URL url = defaultUrl();
        StubReference ref = new StubReference(url).thenThrow(new RuntimeException("fail"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        assertThrows(RuntimeException.class, () -> cluster.call(request));

        assertEquals(1, ref.getCallCount());
    }

    @Test
    void negativeRetriesShouldBeTreatedAsZero() {
        URL url = urlWithRetries(-1);
        StubReference ref = new StubReference(url).thenThrow(new RuntimeException("fail"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        assertThrows(RuntimeException.class, () -> cluster.call(request));

        assertEquals(1, ref.getCallCount());
    }

    @Test
    void multipleReferencesShouldRoundRobin() {
        URL url1 = urlWithRetries(2);
        URL url2 = new URL("jaws", "127.0.0.2", 8080, "testService", url1.getParameters());
        StubReference ref1 = new StubReference(url1).thenThrow(new RuntimeException("fail-1"));
        StubReference ref2 = new StubReference(url2).thenReturn(new StubResponse("from-ref2"));
        StubLoadBalance lb = new StubLoadBalance(ref1, ref2);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url1, lb);

        Response result = cluster.call(request);

        assertEquals("from-ref2", result.getValue());
        assertEquals(1, ref1.getCallCount());
        assertEquals(1, ref2.getCallCount());
    }

    @Test
    void rpcContextServerUrlShouldBeSet() {
        URL url = urlWithRetries(0);
        StubReference ref = new StubReference(url).thenReturn(new StubResponse());
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        cluster.call(request);

        assertEquals(url, org.hongxi.jaws.rpc.RpcContext.getContext().getServerUrl());
    }

    /**
     * The regression this rework exists for: retries must re-run the load
     * balance with the tried references excluded, not walk a candidate list
     * snapshotted before the first call.
     */
    @Test
    void eachRetryShouldReSelectWithTriedReferencesExcluded() {
        URL url = urlWithRetries(2);
        StubReference ref1 = new StubReference(url).thenThrow(new RuntimeException("fail-1"));
        StubReference ref2 = new StubReference(url).thenThrow(new RuntimeException("fail-2"));
        StubReference ref3 = new StubReference(url).thenReturn(new StubResponse("third-time"));
        List<Set<Reference<String>>> seenExcluded = new ArrayList<>();
        LoadBalance<String> lb = new StubLoadBalance(ref1, ref2, ref3) {
            @Override public Reference<String> select(Request request, Set<Reference<String>> excluded) {
                seenExcluded.add(new HashSet<>(excluded));
                return super.select(request, excluded);
            }
        };
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.call(new StubRequest());

        assertEquals("third-time", result.getValue());
        assertEquals(3, seenExcluded.size());
        assertTrue(seenExcluded.get(0).isEmpty(), "first attempt excludes nothing");
        assertEquals(Set.of(ref1), seenExcluded.get(1));
        assertEquals(Set.of(ref1, ref2), seenExcluded.get(2));
    }

    /* ==================== callAsync tests ==================== */

    @Test
    void callAsyncFirstCallSucceeds() {
        URL url = urlWithRetries(2);
        StubReference ref = new StubReference(url)
                .asyncMode()
                .thenReturn(new StubResponse("async-result"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.callAsync(request).join();

        assertEquals("async-result", result.getValue());
        assertEquals(1, ref.getCallCount());
    }

    @Test
    void callAsyncRetryThenSucceed() {
        URL url = urlWithRetries(2);
        StubReference ref = new StubReference(url)
                .asyncMode()
                .thenThrow(new RuntimeException("timeout"))
                .thenReturn(new StubResponse("retry-ok"));
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.callAsync(request).join();

        assertEquals("retry-ok", result.getValue());
        assertEquals(2, ref.getCallCount());
    }

    @Test
    void callAsyncAllRetriesFailShouldReturnLastErrorResponse() {
        URL url = urlWithRetries(1);
        RuntimeException firstEx = new RuntimeException("err-1");
        RuntimeException secondEx = new RuntimeException("err-2");
        StubReference ref = new StubReference(url)
                .asyncMode()
                .thenThrow(firstEx)
                .thenThrow(secondEx);
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        // callAsync returns completedFuture with throwable set (not failed future)
        Response result = cluster.callAsync(request).join();

        assertEquals(secondEx, result.getThrowable());
        assertEquals(2, ref.getCallCount());
    }

    @Test
    void callAsyncBizExceptionShouldNotRetry() {
        URL url = urlWithRetries(3);
        JawsBizException bizEx = new JawsBizException("biz error");
        StubReference ref = new StubReference(url)
                .asyncMode()
                .thenThrow(bizEx);
        StubLoadBalance lb = new StubLoadBalance(ref);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url, lb);

        Response result = cluster.callAsync(request).join();

        assertSame(bizEx, result.getThrowable());
        assertEquals(1, ref.getCallCount());
    }

    @Test
    void callAsyncMultipleReferencesShouldRoundRobin() {
        URL url1 = urlWithRetries(2);
        URL url2 = new URL("jaws", "127.0.0.2", 8080, "testService", url1.getParameters());
        StubReference ref1 = new StubReference(url1)
                .asyncMode()
                .thenThrow(new RuntimeException("fail-1"));
        StubReference ref2 = new StubReference(url2)
                .asyncMode()
                .thenReturn(new StubResponse("from-ref2"));
        StubLoadBalance lb = new StubLoadBalance(ref1, ref2);
        StubRequest request = new StubRequest();
        FailoverCluster<String> cluster = newCluster(url1, lb);

        Response result = cluster.callAsync(request).join();

        assertEquals("from-ref2", result.getValue());
        assertEquals(1, ref1.getCallCount());
        assertEquals(1, ref2.getCallCount());
    }


}
