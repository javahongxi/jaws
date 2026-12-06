package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRule;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import com.alibaba.csp.sentinel.slots.system.SystemRuleManager;
import org.hongxi.jaws.configcenter.DynamicConfiguration;
import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Loads governance rules from {@link DynamicConfiguration} and pushes them into
 * sentinel-core's rule managers, replacing Sentinel's own datasource modules.
 * <p>
 * Two scopes are watched, both holding a JSON document shaped by
 * {@link SentinelRules}:
 * <ul>
 *   <li>{@link #GLOBAL_RULES_KEY} — rules for any resource</li>
 *   <li>{@link #serviceRulesKey(String)} — rules for one service interface, watched
 *       as soon as a call for that interface passes through the filter</li>
 * </ul>
 * Every scope is read once when it is watched and re-read whenever the config
 * center pushes a change, so a Harbor or Nacos config center hot-updates rules
 * without a restart. All scopes are unioned on every change and pushed as one
 * rule set, because the managers replace their whole rule list on each load.
 * <p>
 * A malformed document is rejected and the previously loaded rules stay in
 * effect: a typo in a pushed document must not silently drop the protection that
 * is currently running. Blank content, in contrast, is an explicit clear.
 * <p>
 * Typical scenario: an operator publishes a flow rule for
 * {@code org.hongxi.jaws.sample.sentinel.GovernanceService:greet} to the config center, and every
 * node running this extension picks it up through its own config listen within one
 * push, with no Sentinel dashboard or transport module in the picture.
 */
public final class SentinelRuleLoader {

    private static final Logger log = LoggerFactory.getLogger(SentinelRuleLoader.class);

    /**
     * Configuration key holding the rules that apply to any resource.
     */
    public static final String GLOBAL_RULES_KEY = "jaws.sentinel.rules";

    private static final ConcurrentMap<String, SentinelRules> SCOPE_RULES = new ConcurrentHashMap<>();
    private static final Set<String> WATCHED_INTERFACES = ConcurrentHashMap.newKeySet();
    private static final Set<String> REGISTERED_KEYS = ConcurrentHashMap.newKeySet();
    private static final ReentrantLock LOCK = new ReentrantLock();

    private static volatile DynamicConfiguration configuration;
    private static volatile boolean rulesPresent;

    /**
     * Whether a manager already holds rules. An empty list must still be pushed to
     * clear a manager that was loaded before, while a manager that never held
     * rules must not be touched at all — its static initializer starts background
     * tasks, and users without governance rules should never pay for that.
     */
    private static boolean flowPushed;
    private static boolean degradePushed;
    private static boolean authorityPushed;
    private static boolean systemPushed;

    private SentinelRuleLoader() {
    }

    /**
     * Build the configuration key holding the rules of one service interface.
     *
     * @param interfaceName the service interface name
     * @return key like "jaws.sentinel.rules.org.hongxi.jaws.sample.sentinel.GovernanceService"
     */
    public static String serviceRulesKey(String interfaceName) {
        return GLOBAL_RULES_KEY + "." + interfaceName;
    }

    /**
     * Whether any rule is currently loaded.
     *
     * @return true once at least one scope contributed a rule
     */
    public static boolean hasRules() {
        return rulesPresent;
    }

    /**
     * Watch the scope of the given interface, once per interface.
     *
     * @param interfaceName the service interface name carried by the request
     */
    static void ensureWatched(String interfaceName) {
        if (interfaceName == null || WATCHED_INTERFACES.contains(interfaceName)) {
            return;
        }
        watch(interfaceName);
    }

    private static void watch(String interfaceName) {
        LOCK.lock();
        try {
            DynamicConfiguration current = DynamicConfigurationUtils.getDynamicConfiguration();
            if (current == null) {
                log.warn("No DynamicConfiguration available, sentinel rules stay unloaded");
                return;
            }
            if (current != configuration) {
                // The config center was installed or replaced after the previous
                // registration: listeners on the old instance would never fire again.
                configuration = current;
                REGISTERED_KEYS.clear();
                register(current, GLOBAL_RULES_KEY);
                for (String watched : WATCHED_INTERFACES) {
                    register(current, serviceRulesKey(watched));
                }
            }
            if (WATCHED_INTERFACES.add(interfaceName)) {
                register(current, serviceRulesKey(interfaceName));
            }
        } finally {
            LOCK.unlock();
        }
    }

    private static void register(DynamicConfiguration config, String key) {
        if (!REGISTERED_KEYS.add(key)) {
            return;
        }
        apply(key, config.getConfig(key));
        config.addListener(key, SentinelRuleLoader::apply);
    }

    private static void apply(String key, String json) {
        SentinelRules parsed = SentinelRules.parse(json);
        if (parsed == null) {
            log.error("Malformed sentinel rules for key={}, keeping the ones already loaded: {}", key, json);
            return;
        }
        SCOPE_RULES.put(key, parsed);
        reload();
    }

    private static void reload() {
        LOCK.lock();
        try {
            List<FlowRule> flow = new ArrayList<>();
            List<DegradeRule> degrade = new ArrayList<>();
            List<AuthorityRule> authority = new ArrayList<>();
            List<SystemRule> system = new ArrayList<>();
            for (SentinelRules rules : SCOPE_RULES.values()) {
                flow.addAll(rules.flow());
                degrade.addAll(rules.degrade());
                authority.addAll(rules.authority());
                system.addAll(rules.system());
            }
            flowPushed = push(FlowRuleManager::loadRules, flow, flowPushed);
            degradePushed = push(DegradeRuleManager::loadRules, degrade, degradePushed);
            authorityPushed = push(AuthorityRuleManager::loadRules, authority, authorityPushed);
            systemPushed = push(SystemRuleManager::loadRules, system, systemPushed);
            // Published only after the managers hold the rules, so a concurrent call
            // never enters Sentinel against a rule set that is not loaded yet.
            rulesPresent = !flow.isEmpty() || !degrade.isEmpty() || !authority.isEmpty() || !system.isEmpty();
            log.info("Sentinel rules reloaded: flow={}, degrade={}, authority={}, system={}",
                    flow.size(), degrade.size(), authority.size(), system.size());
        } finally {
            LOCK.unlock();
        }
    }

    private static <T> boolean push(Consumer<List<T>> loader, List<T> rules, boolean pushed) {
        if (rules.isEmpty() && !pushed) {
            return false;
        }
        loader.accept(rules);
        return !rules.isEmpty();
    }
}
