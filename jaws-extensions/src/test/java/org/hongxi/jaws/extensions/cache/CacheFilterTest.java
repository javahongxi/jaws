package org.hongxi.jaws.extensions.cache;

import org.hongxi.jaws.exception.JawsServiceException;
import org.hongxi.jaws.rpc.Caller;
import org.hongxi.jaws.rpc.DefaultRequest;
import org.hongxi.jaws.rpc.DefaultResponse;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.hongxi.jaws.rpc.Response;
import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for the consumer-side result cache: which calls earn a local replay,
 * and which ones must always fall through to the underlying reference.
 */
class CacheFilterTest {

    private final CacheFilter filter = new CacheFilter();

    /* ==================== fixtures ==================== */

    interface ProfileService {

        @Cache(maxSize = 4)
        Profile profileById(long id);

        @Cache(maxSize = 4)
        Profile profileById(long id, boolean verbose);

        Profile profileById(long id, String region);

        @Cache
        String ping();

        @Cache
        Profile missing(int which);

        String uncached(long id);
    }

    record Profile(String name) {
    }

    private static class StubReference implements Reference<ProfileService> {
        final AtomicInteger calls = new AtomicInteger();
        volatile Supplier<CompletableFuture<Response>> answer =
                () -> CompletableFuture.completedFuture(new DefaultResponse(new Profile("live")));

        @Override
        public CompletableFuture<Response> callAsync(Request request) {
            calls.incrementAndGet();
            return answer.get();
        }

        @Override
        public Response call(Request request) {
            throw new AssertionError("the cache filter only uses the async path");
        }

        @Override public Class<ProfileService> getInterface() { return ProfileService.class; }
        @Override public int activeCallCount() { return 0; }
        @Override public URL getServiceUrl() { return url(); }
        @Override public URL getUrl() { return url(); }
        @Override public void init() {}
        @Override public void destroy() {}
        @Override public boolean isAvailable() { return true; }
        @Override public String desc() { return "stub-reference"; }

        private URL url() {
            return new URL("jaws", "127.0.0.1", 8080, ProfileService.class.getName(), new HashMap<>());
        }
    }

    private static Request request(String methodName, String paramDesc, Object... args) {
        DefaultRequest request = new DefaultRequest();
        request.setInterfaceName(ProfileService.class.getName());
        request.setMethodName(methodName);
        request.setParamDesc(paramDesc);
        request.setArguments(args.length == 0 ? null : args);
        request.setRequestId(42L);
        return request;
    }

    private static Object valueOf(CompletableFuture<Response> future) {
        return future.join().getValue();
    }

    /* ==================== test cases ==================== */

    /** The point of the whole filter: the second identical call never reaches the reference. */
    @Test
    void sameArgumentsAreServedFromCache() {
        StubReference reference = new StubReference();

        Profile first = (Profile) valueOf(filter.filter(reference, request("profileById", "long", 1L)));
        Profile second = (Profile) valueOf(filter.filter(reference, request("profileById", "long", 1L)));

        assertEquals(1, reference.calls.get());
        assertSame(first, second, "a hit replays the cached object itself");
    }

    /** The key is the argument list, so a new id has to pay for a real call. */
    @Test
    void differentArgumentsGetTheirOwnEntry() {
        StubReference reference = new StubReference();

        valueOf(filter.filter(reference, request("profileById", "long", 1L)));
        valueOf(filter.filter(reference, request("profileById", "long", 2L)));
        valueOf(filter.filter(reference, request("profileById", "long", 1L)));

        assertEquals(2, reference.calls.get());
    }

    /** Without the annotation the method is not cacheable: every call passes through. */
    @Test
    void unannotatedMethodNeverCached() {
        StubReference reference = new StubReference();

        valueOf(filter.filter(reference, request("uncached", "long", 1L)));
        valueOf(filter.filter(reference, request("uncached", "long", 1L)));

        assertEquals(2, reference.calls.get());
    }

    /** Overloads share a method name, so the parameter descriptor has to split them. */
    @Test
    void overloadsResolveByParamDesc() {
        StubReference reference = new StubReference();

        valueOf(filter.filter(reference, request("profileById", "long", 1L)));
        valueOf(filter.filter(reference, request("profileById", "long", 1L)));
        // the (long, String) overload carries no @Cache: it always passes through
        valueOf(filter.filter(reference, request("profileById", "long,java.lang.String", 1L, "eu")));
        valueOf(filter.filter(reference, request("profileById", "long,java.lang.String", 1L, "eu")));

        assertEquals(3, reference.calls.get(),
                "one cached miss plus two pass-throughs on the unannotated overload");
    }

    /** A no-arg method arrives with an empty descriptor and still resolves against "void". */
    @Test
    void noArgMethodResolvesWithEmptyDescriptor() {
        StubReference reference = new StubReference();
        reference.answer = () -> CompletableFuture.completedFuture(new DefaultResponse("pong"));

        assertEquals("pong", valueOf(filter.filter(reference, request("ping", null))));
        assertEquals("pong", valueOf(filter.filter(reference, request("ping", "void"))));

        assertEquals(1, reference.calls.get());
    }

    /** A response carrying a throwable is a failed outcome: it must not be pinned. */
    @Test
    void errorResponseIsNotCached() {
        StubReference reference = new StubReference();
        DefaultResponse failure = new DefaultResponse();
        failure.setThrowable(new JawsServiceException("provider exploded"));
        reference.answer = () -> CompletableFuture.completedFuture(failure);

        filter.filter(reference, request("profileById", "long", 1L)).join();
        filter.filter(reference, request("profileById", "long", 1L)).join();

        assertEquals(2, reference.calls.get());

        // once the provider heals, the success is cached and replays
        reference.answer = () -> CompletableFuture.completedFuture(new DefaultResponse(new Profile("fresh")));
        valueOf(filter.filter(reference, request("profileById", "long", 1L)));
        valueOf(filter.filter(reference, request("profileById", "long", 1L)));

        assertEquals(3, reference.calls.get());
    }

    /** The other failure shape: a future completed exceptionally never produces an entry either. */
    @Test
    void exceptionalCompletionIsNotCached() {
        StubReference reference = new StubReference();
        reference.answer = () -> CompletableFuture.failedFuture(new JawsServiceException("channel gone"));

        // the filter adds no stage to the failure path: join() wraps, the cause passes through
        assertThrows(CompletionException.class,
                () -> filter.filter(reference, request("profileById", "long", 1L)).join());
        assertThrows(CompletionException.class,
                () -> filter.filter(reference, request("profileById", "long", 1L)).join());

        assertEquals(2, reference.calls.get());
    }

    /** Guava rejects null values; the sentinel must make a null result cacheable anyway. */
    @Test
    void nullResultIsCachedAsASentinelEntry() {
        StubReference reference = new StubReference();
        reference.answer = () -> CompletableFuture.completedFuture(new DefaultResponse());

        assertNull(valueOf(filter.filter(reference, request("missing", "int", 7))));
        Response replay = filter.filter(reference, request("missing", "int", 7)).join();

        assertEquals(1, reference.calls.get());
        assertNull(replay.getValue());
        assertNull(replay.getThrowable(), "a replay must read as a clean success");
    }

    /** A generic $-invocation hides the real method in its arguments: never key on it. */
    @Test
    void genericInvocationPassesThrough() {
        StubReference reference = new StubReference();

        valueOf(filter.filter(reference, request("$invoke", "java.lang.String", "profileById")));
        valueOf(filter.filter(reference, request("$invoke", "java.lang.String", "profileById")));

        assertEquals(2, reference.calls.get());
    }

    /** A replay must be indistinguishable at the boundary the consumer chain reads. */
    @Test
    void replayedResponseKeepsRequestIdAndCarriesNoThrowable() {
        StubReference reference = new StubReference();

        filter.filter(reference, request("profileById", "long", 1L)).join();
        Response replay = filter.filter(reference, request("profileById", "long", 1L)).join();

        assertEquals(42L, replay.getRequestId());
        assertNull(replay.getThrowable());
        assertNotNull(replay.getValue());
    }

    /** Even if the filter were wrongly placed in a provider chain, only references get cached. */
    @Test
    void nonReferenceCallerIsPassedThrough() {
        AtomicInteger calls = new AtomicInteger();
        Caller<ProfileService> plain = new Caller<>() {
            @Override
            public CompletableFuture<Response> callAsync(Request request) {
                calls.incrementAndGet();
                return CompletableFuture.completedFuture(new DefaultResponse(new Profile("live")));
            }

            @Override
            public Response call(Request request) {
                throw new AssertionError("the cache filter only uses the async path");
            }

            @Override public Class<ProfileService> getInterface() { return ProfileService.class; }
            @Override public void init() {}
            @Override public void destroy() {}
            @Override public boolean isAvailable() { return true; }
            @Override public String desc() { return "plain-caller"; }
            @Override public URL getUrl() {
                return new URL("jaws", "127.0.0.1", 8080, ProfileService.class.getName(), new HashMap<>());
            }
        };

        valueOf(filter.filter(plain, request("profileById", "long", 1L)));
        valueOf(filter.filter(plain, request("profileById", "long", 1L)));

        assertEquals(2, calls.get());
    }
}
