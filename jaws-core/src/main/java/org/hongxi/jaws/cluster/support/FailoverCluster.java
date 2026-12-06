package org.hongxi.jaws.cluster.support;

import org.hongxi.jaws.cluster.LoadBalance;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.common.util.ExceptionUtils;
import org.hongxi.jaws.common.util.RpcUtils;
import org.hongxi.jaws.configcenter.DynamicConfigurationKeys;
import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.exception.JawsFrameworkException;
import org.hongxi.jaws.exception.JawsAbstractException;
import org.hongxi.jaws.exception.JawsServiceException;
import org.hongxi.jaws.rpc.DefaultRequest;
import org.hongxi.jaws.rpc.DefaultResponse;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.hongxi.jaws.rpc.RpcContext;
import org.hongxi.jaws.rpc.URL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Failover cluster: retries on failure by selecting a different reference.
 * <p>
 * Every attempt, first or retry, goes through the load balance with the
 * already-tried references excluded, so the strategy decides each hop against
 * the freshest view — rather than picking from a candidate list snapshotted
 * before the first call. A snapshot would freeze the route (idle providers
 * tie at the head of a load-sorted list and every call sticks to it) and go
 * stale exactly when a timeout has proven the snapshot wrong.
 * <p>
 * The number of retries is resolved with dynamic configuration priority:
 * method-level dynamic &gt; service-level dynamic &gt; global dynamic &gt; URL config.
 */
@Extension("failover")
public class FailoverCluster<T> extends AbstractCluster<T> {

    private static final Logger log = LoggerFactory.getLogger(FailoverCluster.class);

    public FailoverCluster(URL url, LoadBalance<T> loadBalance) {
        super(url, loadBalance);
    }

    @Override
    public Response call(Request request) {
        if (!available.get()) {
            throw new JawsServiceException("Cluster not available, interface=" + getInterface(),
                    JawsErrorCode.SERVICE_NOT_FOUND, false);
        }

        try {
            return doCall(request);
        } catch (Exception e) {
            return handleException(request, e);
        }
    }

    private Response doCall(Request request) {
        // Resolve retries with dynamic configuration priority:
        // method-level dynamic > service-level dynamic > global dynamic > URL config
        int urlRetries = url.getMethodParameter(request.getMethodName(), request.getParamDesc(),
                UrlParam.Cluster.RETRIES.getName(), UrlParam.Cluster.RETRIES.intValue());
        int tryCount = resolveRetries(request, urlRetries);
        if (tryCount < 0) {
            tryCount = 0;
        }

        Set<Reference<T>> tried = new HashSet<>();
        for (int i = 0; i <= tryCount; i++) {
            Reference<T> refer = loadBalance.select(request, tried);
            tried.add(refer);
            try {
                ((DefaultRequest) request).setRetries(i);
                RpcContext.getContext().setServerUrl(refer.getUrl());
                Response response = refer.call(request);
                // A shutdown refusal is the one error response safe to retry: the
                // provider refused it at the accept gate, before dispatching to
                // the business handler, so no other node can have run it. Error
                // responses in general stay out of this loop precisely because a
                // returned throwable says nothing about whether the business
                // method already ran.
                if (isShutdownRefusal(response) && i < tryCount) {
                    log.warn("FailoverCluster got shutdown refusal from {}, retrying: {}",
                            refer.getUrl().getUri(), RpcUtils.toString(request));
                    continue;
                }
                return response;
            } catch (RuntimeException e) {
                Throwable cause = unwrap(e);
                if (ExceptionUtils.isBizException(cause)) {
                    // Rethrow the business exception itself rather than the future
                    // wrapper around it, so the caller sees the type the provider threw.
                    throw cause instanceof RuntimeException re ? re : e;
                }
                JawsAbstractException rejection = governanceRejection(cause);
                if (rejection != null) {
                    // Rethrow the refusal itself rather than the future wrapper
                    // around it, so the caller reads the error code off it.
                    throw rejection;
                }
                if (i >= tryCount) {
                    throw e;
                }
                log.warn("FailoverCluster call failed, retrying: {}", request, e);
            }
        }

        throw new JawsFrameworkException("FailoverCluster.call should never reach here after the retry loop");
    }

    /**
     * @param response a completed call, possibly carrying an error
     * @return whether the provider refused this call because it is shutting down
     */
    private static boolean isShutdownRefusal(Response response) {
        return response != null
                && response.getThrowable() instanceof JawsAbstractException jae
                && jae.getErrorCode() == JawsErrorCode.SERVICE_SHUTDOWN;
    }

    /**
     * Unwrap the {@link CompletableFuture} plumbing a failure may arrive in, so the
     * classification below judges the exception the call actually produced.
     * <p>
     * A business exception reaches the cluster wrapped whenever the call went
     * through a filter chain — {@code join()} wraps it in a
     * {@link CompletionException} — or through the transport's own future.
     * Judging the wrapper alone mistakes the method's own outcome for a transient
     * fault and spends a retry on it.
     *
     * @param throwable a failure observed on the call, possibly wrapped
     * @return the unwrapped failure
     */
    private static Throwable unwrap(Throwable throwable) {
        Throwable t = throwable;
        while ((t instanceof CompletionException || t instanceof ExecutionException)
                && t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }

    /**
     * Locate a traffic governance refusal inside a failure, looking through the
     * wrappers the call path puts around it: {@link CompletableFuture} plumbing
     * on the consumer side, and the transport's "process request failed" wrapper
     * when the refusal travelled back from a provider.
     * <p>
     * A governance refusal is the one failure a failover cluster must not retry:
     * the rule shed this call on purpose, so another attempt against another node
     * only multiplies the pressure the rule exists to shed.
     *
     * @param throwable a failure observed on the call, possibly wrapped
     * @return the refusal itself, or null when this failure is not one
     */
    private static JawsAbstractException governanceRejection(Throwable throwable) {
        Throwable t = throwable;
        while (t != null) {
            if (t instanceof JawsAbstractException jae
                    && jae.getErrorCode() == JawsErrorCode.SERVICE_GOVERNANCE_REJECT) {
                return jae;
            }
            t = t.getCause() == t ? null : t.getCause();
        }
        return null;
    }

    /**
     * Resolve retries from dynamic configuration with fallback chain:
     * method-level key -> service-level key -> global key -> URL default.
     */
    private int resolveRetries(Request request, int urlDefault) {
        String interfaceName = request.getInterfaceName();
        String methodName = request.getMethodName();
        return DynamicConfigurationUtils.resolveIntConfig(urlDefault,
                DynamicConfigurationKeys.retries(interfaceName, methodName),
                DynamicConfigurationKeys.retries(interfaceName),
                DynamicConfigurationKeys.GLOBAL_RETRIES);
    }

    private Response handleException(Request request, Exception e) {
        Throwable cause = unwrap(e);
        if (ExceptionUtils.isBizException(cause)) {
            throw cause instanceof RuntimeException re ? re : (RuntimeException) e;
        }
        if (!url.getBoolParameter(UrlParam.Client.THROW_EXCEPTION)) {
            return RpcUtils.buildErrorResponse(request, e);
        }
        if (cause instanceof JawsAbstractException jae) {
            throw jae;
        }
        throw new JawsServiceException("FailoverCluster call failed, request=" + request, e);
    }

    @Override
    public CompletableFuture<Response> callAsync(Request request) {
        if (!available.get()) {
            return CompletableFuture.failedFuture(new JawsServiceException(
                    "Cluster not available, interface=" + getInterface(),
                    JawsErrorCode.SERVICE_NOT_FOUND, false));
        }

        // resolve retries from the consumer URL (the reference urls carry the
        // same interface-level config; the cluster url is the stable source)
        int urlRetries = url.getMethodParameter(request.getMethodName(), request.getParamDesc(),
                UrlParam.Cluster.RETRIES.getName(), UrlParam.Cluster.RETRIES.intValue());
        int tryCount = resolveRetries(request, urlRetries);
        if (tryCount < 0) {
            tryCount = 0;
        }

        return doCallAsync(request, new HashSet<>(), tryCount, 0);
    }

    private CompletableFuture<Response> doCallAsync(Request request, Set<Reference<T>> tried,
                                                     int maxRetries, int attempt) {
        Reference<T> refer;
        try {
            refer = loadBalance.select(request, tried);
        } catch (Exception e) {
            // selection failures complete the future with an error response, the
            // same shape the transport failures below take
            return CompletableFuture.completedFuture(RpcUtils.buildErrorResponse(request, e));
        }
        tried.add(refer);
        ((DefaultRequest) request).setRetries(attempt);
        RpcContext.getContext().setServerUrl(refer.getUrl());

        // Convert async exceptional completion to normal completion with error response,
        // so the retry logic in thenCompose can handle it uniformly.
        // Business exceptions are re-thrown to preserve exceptional completion semantics.
        CompletableFuture<Response> responseFuture = refer.callAsync(request).exceptionally(ex -> {
            Throwable cause = unwrap(ex);
            if (ExceptionUtils.isBizException(cause)) {
                throw cause instanceof RuntimeException re ? re : new RuntimeException(cause);
            }
            Exception e = ex instanceof Exception exc ? exc : new RuntimeException(ex);
            return RpcUtils.buildErrorResponse(request, e);
        });

        return responseFuture.thenCompose(response -> {
            Throwable throwable = response.getThrowable();
            if (throwable == null) {
                return CompletableFuture.completedFuture(response);
            }
            JawsAbstractException rejection = governanceRejection(throwable);
            if (rejection != null) {
                // Surface the refusal itself instead of the wrapper around it, so
                // the caller reads the error code off it.
                if (response instanceof DefaultResponse dr) {
                    dr.setThrowable(rejection);
                }
                return CompletableFuture.completedFuture(response);
            }
            if (ExceptionUtils.isBizException(unwrap(throwable)) || attempt >= maxRetries) {
                return CompletableFuture.completedFuture(response);
            }
            log.warn("FailoverCluster callAsync failed, retrying: {}", request, throwable);
            return doCallAsync(request, tried, maxRetries, attempt + 1);
        });
    }
}
