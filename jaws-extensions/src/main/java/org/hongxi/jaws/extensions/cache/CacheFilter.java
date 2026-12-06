package org.hongxi.jaws.extensions.cache;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.common.util.ReflectUtils;
import org.hongxi.jaws.filter.Filter;
import org.hongxi.jaws.rpc.Caller;
import org.hongxi.jaws.rpc.DefaultResponse;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Consumer-side method-level result cache: intercepts calls whose interface method
 * carries {@link Cache}, answers repeated argument lists from a local Guava cache,
 * and stores a fresh entry whenever the underlying call succeeds.
 * <p>
 * The filter is registered in the SPI file and auto-activated on the reference side
 * only ({@code keys = "reference"}); a provider-side chain never sees it. Each
 * annotated method gets one cache keyed by {@code Arrays.asList(arguments)} — an
 * equality-based key, unlike Dubbo's LRU cache which keys on a method-name-plus-argument-
 * hash and can silently alias colliding calls. Entries are resolved lazily per
 * {@code interface#method(paramDesc)} on the first call and reused for the JVM's life,
 * so scanning an interface happens once. A generic {@code $}-prefixed invocation is
 * passed through: its real method identity is an argument, not the request's.
 * <p>
 * Caching is success-only in both failure shapes the async chain produces: a response
 * carrying a throwable is not stored, and neither is a future completed exceptionally,
 * so a transient provider fault is retried by the cluster rather than pinned. The
 * order (15) places the filter inside token auth, sentinel, tracing and metrics, so a
 * hit is still governed and metered as a served call while never reaching the access
 * log or the transport. The whole filter is additionally switchable at runtime through
 * the generic {@code filter.enabled.cache} dynamic-configuration key.
 * <p>
 * Typical scenario: a hot read path — profile or config lookups — where the same few
 * argument lists dominate the traffic and the consumer tolerates answers stale within
 * the annotation's expiry window.
 */
@Extension(value = "cache", order = 15, keys = {"reference"})
public class CacheFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(CacheFilter.class);

    /** Guava caches reject null values; this sentinel stands in for a cached {@code null} result. */
    private static final Object NULL_RESULT = new Object();

    /**
     * Per-method resolution outcome, keyed by {@code interfaceName#method(paramDesc)}:
     * a built cache for an annotated method, empty for any other. The filter instance is
     * a shared SPI singleton, so the map has to name the interface as well as the method.
     */
    private final Map<String, Optional<com.google.common.cache.Cache<List<Object>, Object>>> resolutions =
            new ConcurrentHashMap<>();

    @Override
    public CompletableFuture<Response> filter(Caller<?> caller, Request request) {
        if (!(caller instanceof Reference<?>) || isGeneric(request.getMethodName())) {
            return caller.callAsync(request);
        }

        Optional<com.google.common.cache.Cache<List<Object>, Object>> resolution =
                resolutions.computeIfAbsent(methodKey(request),
                        key -> resolve(caller.getInterface(), request));
        if (resolution.isEmpty()) {
            return caller.callAsync(request);
        }

        com.google.common.cache.Cache<List<Object>, Object> cache = resolution.get();
        List<Object> key = request.getArguments() == null
                ? Collections.emptyList() : Arrays.asList(request.getArguments());

        Object hit = cache.getIfPresent(key);
        if (hit != null) {
            return CompletableFuture.completedFuture(replay(request, hit));
        }

        return caller.callAsync(request).thenApply(response -> {
            // Success-only: a returned throwable says the call must not be pinned.
            if (response.getThrowable() == null) {
                Object value = response.getRawValue();
                cache.put(key, value != null ? value : NULL_RESULT);
            }
            return response;
        });
    }

    private static boolean isGeneric(String methodName) {
        return methodName != null && methodName.startsWith("$");
    }

    private static String methodKey(Request request) {
        String paramDesc = request.getParamDesc();
        if (paramDesc == null || paramDesc.isEmpty()) {
            paramDesc = ReflectUtils.EMPTY_PARAM;
        }
        return request.getInterfaceName() + "#" + request.getMethodName() + "(" + paramDesc + ")";
    }

    /**
     * Locate the interface method behind the request and build its cache if annotated.
     * The overload is picked by exact parameter-descriptor equality; a descriptor the
     * interface does not carry resolves as "not cacheable" and simply passes through.
     */
    private Optional<com.google.common.cache.Cache<List<Object>, Object>> resolve(
            Class<?> interfaceClass, Request request) {
        Method method = findMethod(interfaceClass, request.getMethodName(), request.getParamDesc());
        if (method == null) {
            return Optional.empty();
        }
        Cache annotation = method.getAnnotation(Cache.class);
        if (annotation == null) {
            return Optional.empty();
        }

        com.google.common.cache.CacheBuilder<Object, Object> builder =
                com.google.common.cache.CacheBuilder.newBuilder().maximumSize(annotation.maxSize());
        if (annotation.expireAfterWriteSeconds() > 0) {
            builder.expireAfterWrite(annotation.expireAfterWriteSeconds(), TimeUnit.SECONDS);
        }
        if (log.isDebugEnabled()) {
            log.debug("Cache enabled for method: {}, maxSize={}, expireAfterWriteSeconds={}",
                    method, annotation.maxSize(), annotation.expireAfterWriteSeconds());
        }
        return Optional.of(builder.build());
    }

    private static Method findMethod(Class<?> interfaceClass, String methodName, String paramDesc) {
        String wanted = paramDesc == null || paramDesc.isEmpty() ? ReflectUtils.EMPTY_PARAM : paramDesc;
        for (Method method : interfaceClass.getMethods()) {
            if (method.getName().equals(methodName)
                    && ReflectUtils.getMethodParamDesc(method).equals(wanted)) {
                return method;
            }
        }
        return null;
    }

    /**
     * Rebuild a response around a cached value. The consumer-side chain above the filter
     * reads only value/throwable/requestId from this point on, so a fresh response object
     * keeps a replay indistinguishable from a live call at that boundary.
     */
    private static Response replay(Request request, Object hit) {
        DefaultResponse response = new DefaultResponse(hit == NULL_RESULT ? null : hit);
        response.setRequestId(request.getRequestId());
        return response;
    }
}
