package org.hongxi.jaws.extensions.cache;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a service-interface method as consumer-side result-cacheable: identical
 * arguments within the freshness window are answered from the local cache and
 * never reach the transport, mirroring Dubbo's {@code @Cache} annotation.
 * <p>
 * The annotation is only a declaration — it takes effect on a consumer that has
 * jaws-extensions on its classpath, where the SPI-loaded {@link CacheFilter}
 * reads it and keeps a per-method Guava cache keyed by the argument list. A
 * consumer (or provider) without the filter simply ignores it.
 * <p>
 * Only successful results are cached: a response carrying a throwable, or a
 * call that fails outright, is always passed through to the next attempt.
 * Cached values are replayed by reference, so callers must treat a returned
 * object as read-only — mutating it would corrupt every subsequent hit.
 *
 * <p>Typical scenario: hot read-only queries against a provider — a user-profile
 * or dictionary lookup called in a loop with a few distinct ids — where the
 * caller tolerates answers stale by at most {@link #expireAfterWriteSeconds()}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Cache {

    /**
     * Maximum number of distinct argument lists kept per method; the least
     * recently used entry is evicted past this bound.
     *
     * @return maximum cache entries
     */
    int maxSize() default 1024;

    /**
     * Write-time expiry of an entry, in seconds. A value {@code <= 0} means no
     * time-based expiry: entries live until size eviction or JVM exit.
     *
     * @return expire-after-write in seconds, 0 for none
     */
    long expireAfterWriteSeconds() default 0;
}
