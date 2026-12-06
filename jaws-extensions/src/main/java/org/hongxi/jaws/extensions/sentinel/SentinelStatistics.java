package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.slots.block.Rule;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRule;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreaker;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.EventObserverRegistry;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import com.alibaba.csp.sentinel.slots.system.SystemRuleManager;
import org.hongxi.jaws.extensions.GovernanceMonitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * What the Sentinel engine is currently doing, published through
 * {@link GovernanceMonitor} so the metrics layer can read it without ever naming a
 * Sentinel type.
 * <p>
 * Circuit states come from Sentinel's own {@link EventObserverRegistry} rather than from
 * polling: the registry reports each breaker as it opens, probes, or closes, which keeps
 * this class free of the package-private breaker lookup the slot chain uses internally.
 * A state is dropped when the breaker closes <em>and</em> when its rule disappears, since
 * removing a rule never produces a closing callback and a stale entry would keep reporting
 * a resource as broken forever.
 * <p>
 * This class touches the rule managers, whose static initializers start background tasks,
 * so it publishes itself only once a rule set is actually loaded — a deployment that never
 * configures governance still pays nothing.
 * <p>
 * Typical scenario: an operator watching a service under load reads the refusal counters
 * per rule type and the per-resource circuit gauge this class feeds, to tell a rate limit
 * being hit from a dependency that has started failing.
 */
final class SentinelStatistics implements GovernanceMonitor.Source {

    private static final Logger log = LoggerFactory.getLogger(SentinelStatistics.class);

    /** Observer name, so a replaced registration never stacks duplicate listeners. */
    private static final String OBSERVER_NAME = "jaws-governance";

    private static final SentinelStatistics SINGLETON = new SentinelStatistics();

    /** resource -> last circuit state reported by the engine. */
    private final ConcurrentMap<String, CircuitBreaker.State> circuits = new ConcurrentHashMap<>();

    private SentinelStatistics() {
    }

    /**
     * Register the circuit-state observer and publish this source on the first call that
     * actually runs against a loaded rule set. Whether that happened is read back from the
     * seam rather than remembered here, so a shutdown that detaches the source is followed
     * by a re-registration instead of a permanently blind metrics layer. Re-registering the
     * observer costs nothing: the engine keys observers by name.
     */
    static void ensurePublished() {
        if (GovernanceMonitor.source() == SINGLETON) {
            return;
        }
        synchronized (SentinelStatistics.class) {
            if (GovernanceMonitor.source() != SINGLETON) {
                EventObserverRegistry.getInstance()
                        .addStateChangeObserver(OBSERVER_NAME, SentinelStatistics::onCircuitStateChange);
                GovernanceMonitor.publish(SINGLETON);
            }
        }
    }

    /**
     * Attribute a refusal to the rule that caused it. The rule object travels with the
     * block exception, so the classification follows what actually matched instead of
     * guessing from the exception class a future Sentinel version might rename.
     *
     * @param rule the rule the block exception carries, may be null
     * @return one of the {@link GovernanceMonitor} rule type names
     */
    static String ruleTypeOf(Rule rule) {
        if (rule instanceof FlowRule) {
            return GovernanceMonitor.RULE_FLOW;
        }
        if (rule instanceof DegradeRule) {
            return GovernanceMonitor.RULE_DEGRADE;
        }
        if (rule instanceof SystemRule) {
            return GovernanceMonitor.RULE_SYSTEM;
        }
        if (rule instanceof AuthorityRule) {
            return GovernanceMonitor.RULE_AUTHORITY;
        }
        return GovernanceMonitor.RULE_OTHER;
    }

    /**
     * Records what the engine reports about its breakers. Package-visible so the tests can
     * drive a state transition without forcing a dependency to fail first; production only
     * ever reaches it through the observer registered above.
     */
    static void onCircuitStateChange(CircuitBreaker.State prevState, CircuitBreaker.State newState,
                                     DegradeRule rule, Double snapshotValue) {
        if (rule == null || rule.getResource() == null) {
            return;
        }
        String resource = rule.getResource();
        if (newState == CircuitBreaker.State.CLOSED) {
            SINGLETON.circuits.remove(resource);
        } else {
            SINGLETON.circuits.put(resource, newState);
        }
        // Low frequency and operationally decisive: this is the line that explains a
        // sudden run of refusals on one resource.
        log.info("Sentinel circuit state changed: resource={}, {} -> {}, trigger={}",
                resource, prevState, newState, snapshotValue);
    }

    @Override
    public Map<String, Long> ruleCounts() {
        Map<String, Long> counts = new HashMap<>(4);
        counts.put(GovernanceMonitor.RULE_FLOW, (long) FlowRuleManager.getRules().size());
        counts.put(GovernanceMonitor.RULE_DEGRADE, (long) DegradeRuleManager.getRules().size());
        counts.put(GovernanceMonitor.RULE_SYSTEM, (long) SystemRuleManager.getRules().size());
        counts.put(GovernanceMonitor.RULE_AUTHORITY, (long) AuthorityRuleManager.getRules().size());
        return counts;
    }

    @Override
    public Set<String> openCircuits() {
        Set<String> open = new HashSet<>(2);
        for (Iterator<Map.Entry<String, CircuitBreaker.State>> it = circuits.entrySet().iterator();
             it.hasNext(); ) {
            Map.Entry<String, CircuitBreaker.State> entry = it.next();
            if (entry.getValue() == CircuitBreaker.State.CLOSED) {
                it.remove();
            } else if (DegradeRuleManager.getRulesOfResource(entry.getKey()).isEmpty()) {
                // The rule was withdrawn, so the breaker it opened is gone with it and
                // no closing callback will ever arrive for it.
                it.remove();
            } else {
                open.add(entry.getKey());
            }
        }
        return open;
    }
}
