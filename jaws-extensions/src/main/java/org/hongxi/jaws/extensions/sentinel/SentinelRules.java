package org.hongxi.jaws.extensions.sentinel;

import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.authority.AuthorityRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.system.SystemRule;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Governance rules of one configuration scope, parsed from a JSON document and
 * converted into the rule types sentinel-core evaluates.
 * <p>
 * The document carries four optional arrays, each entry mapping onto one
 * sentinel-core rule:
 * <pre>
 * {
 *   "flow": [
 *     { "resource": "org.hongxi.jaws.sample.sentinel.GovernanceService:greet",
 *       "grade": "QPS", "count": 100, "controlBehavior": "WARM_UP", "warmUpPeriodSec": 10 }
 *   ],
 *   "degrade": [
 *     { "resource": "org.hongxi.jaws.sample.sentinel.GovernanceService:fail",
 *       "grade": "EXCEPTION_RATIO", "count": 0.5, "timeWindow": 10 }
 *   ],
 *   "system": [ { "qps": 2000, "maxThread": 500, "highestCpuUsage": 0.8 } ],
 *   "authority": [
 *     { "resource": "org.hongxi.jaws.sample.sentinel.GovernanceService:greet",
 *       "limitApp": "sample-sentinel-consumer", "strategy": "WHITE" }
 *   ]
 * }
 * </pre>
 * Enum-valued fields accept either the name or the sentinel-core constant.
 * Thresholds that a rule cannot work without ({@code count}, {@code timeWindow},
 * {@code slowRatioThreshold} in slow-request mode) must be present; the other
 * fields keep the sentinel-core defaults, so a warm-up period or a queueing
 * budget may be omitted (10 seconds and 500 milliseconds respectively) while a
 * non-positive value stated on purpose is dropped, since it would shape nothing.
 * A rule that fails validation is dropped with a warning instead of failing the
 * whole document, so one typo cannot silently disable every other rule in the
 * same scope.
 */
final class SentinelRules {

    private static final Logger log = LoggerFactory.getLogger(SentinelRules.class);

    private static final int INVALID = -1;

    private static final SentinelRules EMPTY =
            new SentinelRules(List.of(), List.of(), List.of(), List.of());

    private final List<FlowRule> flow;
    private final List<DegradeRule> degrade;
    private final List<SystemRule> system;
    private final List<AuthorityRule> authority;

    private SentinelRules(List<FlowRule> flow, List<DegradeRule> degrade,
                          List<SystemRule> system, List<AuthorityRule> authority) {
        this.flow = flow;
        this.degrade = degrade;
        this.system = system;
        this.authority = authority;
    }

    /**
     * Parse one scope's document.
     *
     * @param json the raw configuration value, may be null or blank
     * @return the parsed rules, {@link #EMPTY} for a blank value, or null when the
     *         value is not a JSON object — the caller then keeps what is loaded
     */
    static SentinelRules parse(String json) {
        if (StringUtils.isBlank(json)) {
            return EMPTY;
        }
        JSONObject root;
        try {
            root = JSON.parseObject(json);
        } catch (Exception e) {
            return null;
        }
        if (root == null) {
            return EMPTY;
        }
        return new SentinelRules(
                readFlowRules(root.getJSONArray("flow")),
                readDegradeRules(root.getJSONArray("degrade")),
                readSystemRules(root.getJSONArray("system")),
                readAuthorityRules(root.getJSONArray("authority")));
    }

    List<FlowRule> flow() {
        return flow;
    }

    List<DegradeRule> degrade() {
        return degrade;
    }

    List<SystemRule> system() {
        return system;
    }

    List<AuthorityRule> authority() {
        return authority;
    }

    // ==================== flow ====================

    private static List<FlowRule> readFlowRules(JSONArray array) {
        if (array == null || array.isEmpty()) {
            return List.of();
        }
        List<FlowRule> rules = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JSONObject o = array.getJSONObject(i);
            FlowRule rule = o == null ? null : toFlowRule(o);
            if (rule != null) {
                rules.add(rule);
            }
        }
        return rules;
    }

    private static FlowRule toFlowRule(JSONObject o) {
        String resource = o.getString("resource");
        Double count = o.getDouble("count");
        if (StringUtils.isBlank(resource) || count == null) {
            log.warn("Ignoring flow rule without resource or count: {}", o);
            return null;
        }
        int grade = flowGrade(o.getString("grade"));
        int controlBehavior = controlBehavior(o.getString("controlBehavior"));
        int strategy = flowStrategy(o.getString("strategy"));
        if (grade == INVALID || controlBehavior == INVALID || strategy == INVALID) {
            log.warn("Ignoring flow rule with unknown grade, controlBehavior or strategy: {}", o);
            return null;
        }
        if (o.getBooleanValue("clusterMode")) {
            log.warn("Ignoring cluster flow rule, cluster mode needs the sentinel-cluster module: {}", o);
            return null;
        }

        FlowRule rule = new FlowRule();
        rule.setResource(resource);
        rule.setLimitApp(limitAppOrDefault(o.getString("limitApp")));
        rule.setGrade(grade);
        rule.setCount(count);
        rule.setStrategy(strategy);
        rule.setControlBehavior(controlBehavior);
        Integer warmUpPeriodSec = o.getInteger("warmUpPeriodSec");
        if (warmUpPeriodSec != null) {
            rule.setWarmUpPeriodSec(warmUpPeriodSec);
        }
        Integer maxQueueingTimeMs = o.getInteger("maxQueueingTimeMs");
        if (maxQueueingTimeMs != null) {
            rule.setMaxQueueingTimeMs(maxQueueingTimeMs);
        }
        Boolean regex = o.getBoolean("regex");
        if (regex != null) {
            rule.setRegex(regex);
        }
        if (strategy != RuleConstant.STRATEGY_DIRECT) {
            String refResource = o.getString("refResource");
            if (StringUtils.isBlank(refResource)) {
                log.warn("Ignoring flow rule with strategy {} but no refResource: {}", strategy, o);
                return null;
            }
            rule.setRefResource(refResource);
        }
        if (count < 0) {
            log.warn("Ignoring flow rule with a negative count: {}", o);
            return null;
        }
        if (warmsUp(controlBehavior) && rule.getWarmUpPeriodSec() <= 0) {
            log.warn("Ignoring warm-up flow rule without a positive warmUpPeriodSec: {}", o);
            return null;
        }
        if (queues(controlBehavior) && rule.getMaxQueueingTimeMs() <= 0) {
            log.warn("Ignoring rate-limiting flow rule without a positive maxQueueingTimeMs: {}", o);
            return null;
        }
        return rule;
    }

    // ==================== degrade ====================

    private static List<DegradeRule> readDegradeRules(JSONArray array) {
        if (array == null || array.isEmpty()) {
            return List.of();
        }
        List<DegradeRule> rules = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JSONObject o = array.getJSONObject(i);
            DegradeRule rule = o == null ? null : toDegradeRule(o);
            if (rule != null) {
                rules.add(rule);
            }
        }
        return rules;
    }

    private static DegradeRule toDegradeRule(JSONObject o) {
        String resource = o.getString("resource");
        Double count = o.getDouble("count");
        Integer timeWindow = o.getInteger("timeWindow");
        if (StringUtils.isBlank(resource) || count == null || timeWindow == null) {
            log.warn("Ignoring degrade rule without resource, count or timeWindow: {}", o);
            return null;
        }
        int grade = degradeGrade(o.getString("grade"));
        if (grade == INVALID) {
            log.warn("Ignoring degrade rule with unknown or missing grade: {}", o);
            return null;
        }
        Double slowRatioThreshold = o.getDouble("slowRatioThreshold");
        if (grade == RuleConstant.DEGRADE_GRADE_RT && slowRatioThreshold == null) {
            // The default ratio of 1.0 can never trip, so a rule without an
            // explicit threshold would look configured while protecting nothing.
            log.warn("Ignoring slow-request-ratio degrade rule without slowRatioThreshold: {}", o);
            return null;
        }

        DegradeRule rule = new DegradeRule();
        rule.setResource(resource);
        rule.setLimitApp(limitAppOrDefault(o.getString("limitApp")));
        rule.setGrade(grade);
        rule.setCount(count);
        rule.setTimeWindow(timeWindow);
        if (slowRatioThreshold != null) {
            rule.setSlowRatioThreshold(slowRatioThreshold);
        }
        Integer minRequestAmount = o.getInteger("minRequestAmount");
        if (minRequestAmount != null) {
            rule.setMinRequestAmount(minRequestAmount);
        }
        Integer statIntervalMs = o.getInteger("statIntervalMs");
        if (statIntervalMs != null) {
            rule.setStatIntervalMs(statIntervalMs);
        }
        Boolean regex = o.getBoolean("regex");
        if (regex != null) {
            rule.setRegex(regex);
        }
        if (!DegradeRuleManager.isValidRule(rule)) {
            log.warn("Ignoring invalid degrade rule: {}", o);
            return null;
        }
        return rule;
    }

    // ==================== system ====================

    private static List<SystemRule> readSystemRules(JSONArray array) {
        if (array == null || array.isEmpty()) {
            return List.of();
        }
        List<SystemRule> rules = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JSONObject o = array.getJSONObject(i);
            SystemRule rule = o == null ? null : toSystemRule(o);
            if (rule != null) {
                rules.add(rule);
            }
        }
        return rules;
    }

    private static SystemRule toSystemRule(JSONObject o) {
        SystemRule rule = new SystemRule();
        Double qps = o.getDouble("qps");
        if (qps != null) {
            rule.setQps(qps);
        }
        Long avgRt = o.getLong("avgRt");
        if (avgRt != null) {
            rule.setAvgRt(avgRt);
        }
        Long maxThread = o.getLong("maxThread");
        if (maxThread != null) {
            rule.setMaxThread(maxThread);
        }
        Double highestSystemLoad = o.getDouble("highestSystemLoad");
        if (highestSystemLoad != null) {
            rule.setHighestSystemLoad(highestSystemLoad);
        }
        Double highestCpuUsage = o.getDouble("highestCpuUsage");
        if (highestCpuUsage != null) {
            rule.setHighestCpuUsage(highestCpuUsage);
        }
        if (rule.getQps() < 0 && rule.getAvgRt() < 0 && rule.getMaxThread() < 0
                && rule.getHighestSystemLoad() < 0 && rule.getHighestCpuUsage() < 0) {
            log.warn("Ignoring system rule without any threshold: {}", o);
            return null;
        }
        return rule;
    }

    // ==================== authority ====================

    private static List<AuthorityRule> readAuthorityRules(JSONArray array) {
        if (array == null || array.isEmpty()) {
            return List.of();
        }
        List<AuthorityRule> rules = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JSONObject o = array.getJSONObject(i);
            AuthorityRule rule = o == null ? null : toAuthorityRule(o);
            if (rule != null) {
                rules.add(rule);
            }
        }
        return rules;
    }

    private static AuthorityRule toAuthorityRule(JSONObject o) {
        String resource = o.getString("resource");
        String limitApp = o.getString("limitApp");
        if (StringUtils.isBlank(resource) || StringUtils.isBlank(limitApp)) {
            log.warn("Ignoring authority rule without resource or limitApp: {}", o);
            return null;
        }
        int strategy = authorityStrategy(o.getString("strategy"));
        if (strategy == INVALID) {
            log.warn("Ignoring authority rule with unknown strategy: {}", o);
            return null;
        }
        AuthorityRule rule = new AuthorityRule();
        rule.setResource(resource);
        rule.setLimitApp(limitApp);
        rule.setStrategy(strategy);
        Boolean regex = o.getBoolean("regex");
        if (regex != null) {
            rule.setRegex(regex);
        }
        return rule;
    }

    // ==================== enum mapping ====================

    private static int flowGrade(String value) {
        if (StringUtils.isBlank(value)) {
            return RuleConstant.FLOW_GRADE_QPS;
        }
        String name = value.trim().toUpperCase();
        if ("QPS".equals(name)) {
            return RuleConstant.FLOW_GRADE_QPS;
        }
        if ("THREAD".equals(name)) {
            return RuleConstant.FLOW_GRADE_THREAD;
        }
        return numeric(name, RuleConstant.FLOW_GRADE_QPS, RuleConstant.FLOW_GRADE_THREAD);
    }

    private static int controlBehavior(String value) {
        if (StringUtils.isBlank(value)) {
            return RuleConstant.CONTROL_BEHAVIOR_DEFAULT;
        }
        String name = value.trim().toUpperCase();
        if ("DEFAULT".equals(name)) {
            return RuleConstant.CONTROL_BEHAVIOR_DEFAULT;
        }
        if ("WARM_UP".equals(name)) {
            return RuleConstant.CONTROL_BEHAVIOR_WARM_UP;
        }
        if ("RATE_LIMITER".equals(name)) {
            return RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER;
        }
        if ("WARM_UP_RATE_LIMITER".equals(name)) {
            return RuleConstant.CONTROL_BEHAVIOR_WARM_UP_RATE_LIMITER;
        }
        return numeric(name, RuleConstant.CONTROL_BEHAVIOR_DEFAULT, RuleConstant.CONTROL_BEHAVIOR_WARM_UP,
                RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER, RuleConstant.CONTROL_BEHAVIOR_WARM_UP_RATE_LIMITER);
    }

    private static int flowStrategy(String value) {
        if (StringUtils.isBlank(value)) {
            return RuleConstant.STRATEGY_DIRECT;
        }
        String name = value.trim().toUpperCase();
        if ("DIRECT".equals(name)) {
            return RuleConstant.STRATEGY_DIRECT;
        }
        if ("RELATE".equals(name)) {
            return RuleConstant.STRATEGY_RELATE;
        }
        if ("CHAIN".equals(name)) {
            return RuleConstant.STRATEGY_CHAIN;
        }
        return numeric(name, RuleConstant.STRATEGY_DIRECT, RuleConstant.STRATEGY_RELATE,
                RuleConstant.STRATEGY_CHAIN);
    }

    private static int degradeGrade(String value) {
        if (StringUtils.isBlank(value)) {
            return INVALID;
        }
        String name = value.trim().toUpperCase();
        if ("SLOW_REQUEST_RATIO".equals(name) || "RT".equals(name)) {
            return RuleConstant.DEGRADE_GRADE_RT;
        }
        if ("EXCEPTION_RATIO".equals(name)) {
            return RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO;
        }
        if ("EXCEPTION_COUNT".equals(name)) {
            return RuleConstant.DEGRADE_GRADE_EXCEPTION_COUNT;
        }
        return numeric(name, RuleConstant.DEGRADE_GRADE_RT, RuleConstant.DEGRADE_GRADE_EXCEPTION_RATIO,
                RuleConstant.DEGRADE_GRADE_EXCEPTION_COUNT);
    }

    private static int authorityStrategy(String value) {
        if (StringUtils.isBlank(value)) {
            return RuleConstant.AUTHORITY_WHITE;
        }
        String name = value.trim().toUpperCase();
        if ("WHITE".equals(name)) {
            return RuleConstant.AUTHORITY_WHITE;
        }
        if ("BLACK".equals(name)) {
            return RuleConstant.AUTHORITY_BLACK;
        }
        return numeric(name, RuleConstant.AUTHORITY_WHITE, RuleConstant.AUTHORITY_BLACK);
    }

    private static int numeric(String value, int... allowed) {
        try {
            int parsed = Integer.parseInt(value.trim());
            for (int candidate : allowed) {
                if (candidate == parsed) {
                    return parsed;
                }
            }
        } catch (NumberFormatException e) {
            // fall through to the invalid marker
        }
        return INVALID;
    }

    private static boolean warmsUp(int controlBehavior) {
        return controlBehavior == RuleConstant.CONTROL_BEHAVIOR_WARM_UP
                || controlBehavior == RuleConstant.CONTROL_BEHAVIOR_WARM_UP_RATE_LIMITER;
    }

    private static boolean queues(int controlBehavior) {
        return controlBehavior == RuleConstant.CONTROL_BEHAVIOR_RATE_LIMITER
                || controlBehavior == RuleConstant.CONTROL_BEHAVIOR_WARM_UP_RATE_LIMITER;
    }

    private static String limitAppOrDefault(String limitApp) {
        return StringUtils.isBlank(limitApp) ? RuleConstant.LIMIT_APP_DEFAULT : limitApp;
    }
}
