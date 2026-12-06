package org.hongxi.jaws.extensions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

/**
 * The neutral seam between a traffic governance implementation and the metrics layer.
 * <p>
 * Both sides are optional in their own right: a user may run governance without
 * Micrometer on the classpath, or observability without the governance engine. Neither
 * class may therefore name a type from the other's dependency, and this class is what
 * they both depend on instead — every signature here is plain JDK.
 * <p>
 * The governance side {@link #publish(Source) publishes} a {@link Source} describing what
 * it currently knows and reports each refusal through {@link #refused}. The metrics side
 * {@link #attach attaches} a {@link Listener} to turn those reports into meters and reads
 * the source whenever a scraper asks. Both directions tolerate a peer that never shows up:
 * an unreported refusal is simply not counted, and an absent source yields no meters.
 * <p>
 * Typical scenario: the Sentinel-backed statistics inside
 * {@code org.hongxi.jaws.extensions.sentinel} publish themselves as soon as a rule is
 * loaded, and {@link GovernanceMetrics} binds to the registry the application injected, so
 * an operator can read how many calls each rule type shed and which resource is breaking.
 */
public final class GovernanceMonitor {

    private static final Logger log = LoggerFactory.getLogger(GovernanceMonitor.class);

    /** Rule type names shared by the refusal reports and the loaded-rule gauges. */
    public static final String RULE_FLOW = "flow";
    public static final String RULE_DEGRADE = "degrade";
    public static final String RULE_SYSTEM = "system";
    public static final String RULE_AUTHORITY = "authority";
    /** A refusal no known rule type explains: counted, but not attributed to a rule. */
    public static final String RULE_OTHER = "other";

    /**
     * What a governance implementation is willing to say about itself.
     */
    public interface Source {

        /**
         * @return loaded rule count per {@link #RULE_FLOW rule type}, empty when nothing is loaded
         */
        Map<String, Long> ruleCounts();

        /**
         * A resource counts as breaking while its circuit is open, including while a
         * half-open probe decides whether traffic may flow again.
         *
         * @return resources currently refused by their circuit breaker
         */
        Set<String> openCircuits();
    }

    /**
     * Consumes refusal reports. One listener at a time: the metrics layer owns it.
     */
    public interface Listener {

        /**
         * @param resource the governed resource identifier
         * @param ruleType which {@link Source rule type} refused the call
         */
        void onRefusal(String resource, String ruleType);
    }

    private static volatile Source source;
    private static volatile Listener listener;

    private GovernanceMonitor() {
    }

    /**
     * Hand the metrics layer a way to ask what governance currently holds.
     *
     * @param next the source to publish, replacing any previous one
     */
    public static void publish(Source next) {
        source = next;
    }

    /**
     * @return the published source, or null while no governance implementation is live
     */
    public static Source source() {
        return source;
    }

    /**
     * Route refusal reports to the metrics layer.
     *
     * @param next the listener to receive reports, or null to detach
     */
    public static void attach(Listener next) {
        listener = next;
    }

    /**
     * Report a call governance refused. The hot path of the metrics layer, so it never
     * propagates a failure: losing a count is cheap, failing a refused call is not.
     *
     * @param resource the governed resource identifier
     * @param ruleType which {@link Source rule type} refused the call
     */
    public static void refused(String resource, String ruleType) {
        Listener current = listener;
        if (current == null) {
            return;
        }
        try {
            current.onRefusal(resource, ruleType);
        } catch (Throwable t) {
            log.warn("Failed to record a governance refusal: resource={}, rule={}", resource, ruleType, t);
        }
    }

    /**
     * For tests and for a shutdown that must not leave a listener writing to a stale registry.
     */
    public static void reset() {
        source = null;
        listener = null;
    }
}
