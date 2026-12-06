package org.hongxi.jaws.extensions;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Micrometer meters for traffic governance, answering the two questions an operator
 * asks when a service starts shedding load: how many calls did the rules refuse, and
 * which resource is currently broken.
 * <p>
 * Three meters carry that, all under the {@code jaws.rpc.governance} prefix and tagged
 * the way {@link MetricsFilter} tags RPC meters ({@code service} holding the simple
 * interface name, {@code method} the method name):
 * <ul>
 *   <li>{@code ...refused} — counter per service, method and rule type</li>
 *   <li>{@code ...circuit-open} — gauge per service and method, 1 while its circuit is
 *       open or half-open</li>
 *   <li>{@code ...rules} — gauge per rule type, how many rules are loaded right now</li>
 * </ul>
 * The meters describe what governance is holding, so they exist even before a refusal
 * happens: a service reporting zero loaded rules is a service whose limits were never
 * published, which is a different incident from a limit being hit.
 * <p>
 * Everything arrives through {@link GovernanceMonitor}, so this class names no governance
 * engine type and stays usable when the engine is absent — the gauges then read zero.
 * <p>
 * Typical scenario: the observability starter calls {@link #bind} with the application's
 * registry, after which a dashboard plots the refusal rate per rule type and fires on a
 * circuit gauge that has stayed at 1.
 */
public final class GovernanceMetrics {

    private static final String METRIC_PREFIX = "jaws.rpc.governance.";
    private static final String TAG_SERVICE = "service";
    private static final String TAG_METHOD = "method";
    private static final String TAG_RULE = "rule";
    private static final String UNKNOWN = "unknown";
    /** Refusals past the tracking cap land here, keeping meter count bounded. */
    private static final String OVERFLOW = "*";

    private static final String[] RULE_TYPES = {
            GovernanceMonitor.RULE_FLOW, GovernanceMonitor.RULE_DEGRADE,
            GovernanceMonitor.RULE_SYSTEM, GovernanceMonitor.RULE_AUTHORITY,
            GovernanceMonitor.RULE_OTHER
    };

    /**
     * One tag set per refused resource, so the number of tracked resources is capped. A
     * service refusing far more distinct resources than this is misconfigured, and letting
     * meters grow with it would turn an incident into an out-of-memory error.
     */
    private static final int MAX_TRACKED_RESOURCES = 64;

    private static volatile MeterRegistry registry;
    private static final Set<String> trackedResources = ConcurrentHashMap.newKeySet();
    private static final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();

    private GovernanceMetrics() {
    }

    /**
     * Start recording governance refusals into the given registry and expose what the
     * governance side holds. Binding twice re-points the meters at the new registry, and a
     * null registry detaches, leaving the governance path untouched.
     *
     * @param meterRegistry the registry to publish to, or null to unbind
     */
    public static void bind(MeterRegistry meterRegistry) {
        if (meterRegistry == null) {
            unbind();
            return;
        }
        // Cached meters belong to whichever registry created them, so a rebind starts from
        // scratch rather than writing refusals into a registry nobody scrapes anymore.
        counters.clear();
        trackedResources.clear();
        registry = meterRegistry;
        GovernanceMonitor.attach(GovernanceMetrics::recordRefusal);
        for (String ruleType : RULE_TYPES) {
            Gauge.builder(METRIC_PREFIX + "rules", ruleType, GovernanceMetrics::loadedRules)
                    .description("Rules currently loaded per governance rule type")
                    .tag(TAG_RULE, ruleType)
                    .register(meterRegistry);
        }
    }

    /** Stop recording, and forget the meters so a later bind starts clean. */
    public static void unbind() {
        registry = null;
        GovernanceMonitor.attach(null);
        counters.clear();
        trackedResources.clear();
    }

    private static void recordRefusal(String resource, String ruleType) {
        MeterRegistry current = registry;
        if (current == null) {
            return;
        }
        String[] parts = splitResource(resource);
        if (!trackedResources.contains(resource)) {
            if (trackedResources.size() >= MAX_TRACKED_RESOURCES) {
                increment(current, OVERFLOW, OVERFLOW, ruleType);
                return;
            }
            if (trackedResources.add(resource)) {
                Gauge.builder(METRIC_PREFIX + "circuit-open", resource, GovernanceMetrics::isCircuitOpen)
                        .description("1 while the resource circuit is open or half-open")
                        .tag(TAG_SERVICE, parts[0])
                        .tag(TAG_METHOD, parts[1])
                        .register(current);
            }
        }
        increment(current, parts[0], parts[1], ruleType);
    }

    private static void increment(MeterRegistry current, String service, String method, String ruleType) {
        String key = service + "|" + method + "|" + ruleType;
        counters.computeIfAbsent(key, ignored -> Counter.builder(METRIC_PREFIX + "refused")
                        .description("Calls refused by a traffic governance rule")
                        .tag(TAG_SERVICE, service)
                        .tag(TAG_METHOD, method)
                        .tag(TAG_RULE, ruleType)
                        .register(current))
                .increment();
    }

    private static double loadedRules(String ruleType) {
        GovernanceMonitor.Source source = GovernanceMonitor.source();
        if (source == null) {
            return 0d;
        }
        Map<String, Long> counts = source.ruleCounts();
        Long count = counts.get(ruleType);
        return count == null ? 0d : count.doubleValue();
    }

    private static double isCircuitOpen(String resource) {
        GovernanceMonitor.Source source = GovernanceMonitor.source();
        if (source == null) {
            return 0d;
        }
        return source.openCircuits().contains(resource) ? 1d : 0d;
    }

    /**
     * Split a governance resource back into the tags the RPC meters use. The name is
     * {@code interfaceName:methodName} by the convention
     * {@code org.hongxi.jaws.extensions.sentinel} writes, so a resource that does not
     * carry the separator is reported as an unknown method rather than dropped.
     */
    private static String[] splitResource(String resource) {
        if (resource == null || resource.isEmpty()) {
            return new String[]{UNKNOWN, UNKNOWN};
        }
        int separator = resource.indexOf(':');
        if (separator < 0) {
            return new String[]{simpleName(resource), UNKNOWN};
        }
        return new String[]{simpleName(resource.substring(0, separator)), resource.substring(separator + 1)};
    }

    private static String simpleName(String fullName) {
        int lastDot = fullName.lastIndexOf('.');
        return lastDot >= 0 ? fullName.substring(lastDot + 1) : fullName;
    }
}
