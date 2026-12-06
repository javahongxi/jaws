package org.hongxi.jaws.sample.sentinel;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.ReferenceConfig;
import org.hongxi.jaws.config.ServiceConfig;
import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.exception.JawsAbstractException;
import org.hongxi.jaws.exception.JawsErrorCode;
import org.hongxi.jaws.extensions.GovernanceMetrics;
import org.hongxi.jaws.extensions.sentinel.SentinelRuleLoader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * Traffic governance demo: a provider and a consumer in one JVM, governed by
 * rules published through {@code DynamicConfiguration} and enforced by the
 * Sentinel filter in jaws-extensions.
 * <p>
 * Four scenarios run in sequence, each publishing its own rule document to the
 * config center key {@link SentinelRuleLoader#GLOBAL_RULES_KEY}:
 * <ol>
 *   <li>a QPS flow rule throttles a burst of calls</li>
 *   <li>an exception-ratio degrade rule opens a circuit breaker</li>
 *   <li>a blank document clears the rules, so the same process is unprotected again</li>
 *   <li>an authority rule allows or turns away the caller by application name</li>
 * </ol>
 * Each scenario ends by printing the governance meters a scraper would read, so
 * what the rules did and what they report are shown side by side. A Spring Boot
 * application gets that binding from the observability starter; this demo does it
 * by hand against a {@link SimpleMeterRegistry}.
 * <p>
 * Both sides share one Sentinel rule set and one statistic here because they
 * live in the same JVM; in production the provider and the consumer are separate
 * processes, each loading the same document from the config center and counting
 * on its own.
 *
 * <p>Typical scenario: run this demo to see a governance refusal arrive with
 * error code {@link JawsErrorCode#SERVICE_GOVERNANCE_REJECT}, to confirm a
 * failover cluster spends no retry on it, and to see which rule type shed the
 * traffic and which resource is broken in the published meters.
 */
public class SentinelDemo {

    private static final int PORT = Integer.parseInt(System.getProperty("port", "10010"));
    private static final String SERIALIZATION = System.getProperty("serialization", "fastjson2");
    private static final int RETRIES = 2;
    /** Only the governance meters are printed here; the RPC ones are another demo's subject. */
    private static final String GOVERNANCE_PREFIX = "jaws.rpc.governance.";

    /** Bound once up front, so refusals from every scenario land in the same registry. */
    private static final MeterRegistry METERS = new SimpleMeterRegistry();

    public static void main(String[] args) {
        GovernanceServiceImpl impl = new GovernanceServiceImpl();
        export(impl);
        GovernanceService service = refer();
        // What the observability starter does with the actuator registry.
        GovernanceMetrics.bind(METERS);
        System.out.println("Provider and consumer are up on port " + PORT
                + ", consumer retries=" + RETRIES + "\n");

        flowRuleDemo(service, impl);
        degradeRuleDemo(service, impl);
        hotUpdateDemo(service, impl);
        callerRuleDemo(service, impl);

        // The exported provider keeps non-daemon Netty threads alive, so the demo
        // ends the JVM itself once the four scenarios have run.
        System.exit(0);
    }

    private static void flowRuleDemo(GovernanceService service, GovernanceServiceImpl impl) {
        String resource = resource("greet");
        publish("""
                { "flow": [ { "resource": "%s", "grade": "QPS", "count": 2 } ] }
                """.formatted(resource));
        System.out.println("--- 1. flow rule: QPS=2 on " + resource + " ---");

        Tally tally = new Tally();
        for (int i = 1; i <= 10; i++) {
            String label = "call " + i;
            tally.record(label, () -> service.greet("lily"));
        }
        System.out.printf("passed=%d, refused by governance=%d, business method ran %d times%n",
                tally.passed, tally.refused, impl.greetCount());
        System.out.println("The business method ran exactly as often as a call was let through:");
        System.out.println("retries=" + RETRIES + " is configured, yet a refusal is never retried.");
        printGovernanceMeters();
    }

    private static void degradeRuleDemo(GovernanceService service, GovernanceServiceImpl impl) {
        String resource = resource("fail");
        publish("""
                { "degrade": [ { "resource": "%s", "grade": "EXCEPTION_RATIO", "count": 0.5,
                                 "timeWindow": 5, "minRequestAmount": 4, "statIntervalMs": 1000 } ] }
                """.formatted(resource));
        System.out.println("--- 2. degrade rule: exception ratio above 0.5 on " + resource + " ---");

        Tally tally = new Tally();
        for (int i = 1; i <= 12; i++) {
            String label = "call " + i;
            tally.record(label, service::fail);
        }
        System.out.printf("business failures=%d, refused by governance=%d, business method ran %d times%n",
                tally.failed, tally.refused, impl.failCount());
        System.out.println("Once the ratio trips, the breaker sheds the calls and they come back with");
        System.out.println("the governance error code instead of a business exception.");
        printGovernanceMeters();
    }

    private static void hotUpdateDemo(GovernanceService service, GovernanceServiceImpl impl) {
        publish("");
        System.out.println("--- 3. rules cleared through the config center ---");

        Tally tally = new Tally();
        for (int i = 1; i <= 3; i++) {
            String label = "call " + i;
            tally.record(label, () -> service.greet("lily"));
        }
        System.out.printf("passed=%d, refused by governance=%d, business method ran %d times in total%n",
                tally.passed, tally.refused, impl.greetCount());
        System.out.println("A blank document is an explicit clear, so the running process is unprotected again.");
        System.out.println("The rule gauges fall to zero while the refusal counters keep their history,");
        System.out.println("because a counter accumulates and a gauge reports what is held right now.");
        printGovernanceMeters();
    }

    /**
     * Governance aimed at one caller rather than at the resource: the consumer's application
     * name rides on the request as an attachment, so a rule can name it. This is the part that
     * crosses the wire, since only the provider side sees the caller.
     */
    private static void callerRuleDemo(GovernanceService service, GovernanceServiceImpl impl) {
        String resource = resource("greet");
        publish("""
                { "authority": [ { "resource": "%s", "limitApp": "some-other-app", "strategy": "WHITE" } ] }
                """.formatted(resource));
        System.out.println("--- 4. authority rule: whitelist that does not name this caller ---");

        Tally tally = new Tally();
        for (int i = 1; i <= 3; i++) {
            String label = "call " + i;
            tally.record(label, () -> service.greet("lily"));
        }
        System.out.printf("passed=%d, refused by governance=%d, business method ran %d times in total%n",
                tally.passed, tally.refused, impl.greetCount());
        System.out.println("The caller is sample-sentinel-consumer, which the list does not carry, so");
        System.out.println("the provider turns every call away before the business method sees it.");
        printGovernanceMeters();

        publish("""
                { "authority": [ { "resource": "%s", "limitApp": "sample-sentinel-consumer", "strategy": "WHITE" } ] }
                """.formatted(resource));
        System.out.println("--- 4b. the same rule, now naming that caller ---");

        tally = new Tally();
        for (int i = 1; i <= 3; i++) {
            String label = "call " + i;
            tally.record(label, () -> service.greet("lily"));
        }
        System.out.printf("passed=%d, refused by governance=%d, business method ran %d times in total%n",
                tally.passed, tally.refused, impl.greetCount());
        System.out.println("Same resource, same rule type, only the name differs: the identity that");
        System.out.println("arrived over the wire is what the rule was matched against.");
        printGovernanceMeters();
    }

    /**
     * Print every governance meter the registry holds, name and tags first. This is what a
     * scraper would read, not what the demo tallied locally, so the two can be compared.
     */
    private static void printGovernanceMeters() {
        List<String> lines = new ArrayList<>();
        for (Meter meter : METERS.getMeters()) {
            if (!meter.getId().getName().startsWith(GOVERNANCE_PREFIX)) {
                continue;
            }
            lines.add("  " + meter.getId().getName() + tags(meter.getId().getTags())
                    + " = " + String.format("%.0f", value(meter)));
        }
        Collections.sort(lines);
        System.out.println("governance meters:");
        lines.forEach(System.out::println);
        System.out.println();
    }

    private static String tags(List<Tag> tags) {
        List<String> parts = new ArrayList<>(tags.size());
        for (Tag tag : tags) {
            parts.add(tag.getKey() + "=" + tag.getValue());
        }
        return "{" + String.join(",", parts) + "}";
    }

    private static double value(Meter meter) {
        if (meter instanceof Counter counter) {
            return counter.count();
        }
        if (meter instanceof Gauge gauge) {
            return gauge.value();
        }
        return Double.NaN;
    }

    /**
     * Publish a rule document the way a config center pushes one: the loader
     * listens on this key and reloads every scope on each change.
     *
     * @param json the document shaped by {@code SentinelRules}, blank to clear
     */
    private static void publish(String json) {
        DynamicConfigurationUtils.setConfig(SentinelRuleLoader.GLOBAL_RULES_KEY, json);
    }

    private static String resource(String methodName) {
        return GovernanceService.class.getName() + ":" + methodName;
    }

    private static void export(GovernanceService impl) {
        ServiceConfig<GovernanceService> config = new ServiceConfig<>();
        config.setRef(impl);
        config.setApplication("sample-sentinel-provider");
        config.setModule("sample-sentinel");
        config.setCheck(true);
        config.setInterface(GovernanceService.class);
        config.setGroup("test");
        config.setVersion("2.0");
        config.setProtocol(createProtocolConfig());
        config.export();
    }

    private static GovernanceService refer() {
        ReferenceConfig<GovernanceService> config = new ReferenceConfig<>();
        config.setInterface(GovernanceService.class);
        config.setApplication("sample-sentinel-consumer");
        config.setModule("sample-sentinel");
        config.setGroup("test");
        config.setVersion("2.0");
        config.setRequestTimeout(2000);
        config.setRetries(RETRIES);
        config.setProtocol(createProtocolConfig());
        config.setDirectUrl("127.0.0.1:" + PORT);
        return config.getRef();
    }

    private static ProtocolConfig createProtocolConfig() {
        ProtocolConfig protocolConfig = new ProtocolConfig();
        protocolConfig.setName(JawsConstants.PROTOCOL_JAWS);
        protocolConfig.setId(protocolConfig.getName());
        protocolConfig.setTransportFactory("netty");
        protocolConfig.setSerialization(SERIALIZATION);
        protocolConfig.setPort(PORT);
        return protocolConfig;
    }

    /**
     * Read the jaws error code out of a failure, looking through the wrappers
     * the call path puts around it.
     *
     * @param throwable the failure the caller caught
     * @return the error code, or -1 when the failure carries none
     */
    private static int errorCodeOf(Throwable throwable) {
        Throwable t = throwable;
        while (t != null) {
            if (t instanceof JawsAbstractException jae) {
                return jae.getErrorCode();
            }
            t = t.getCause() == t ? null : t.getCause();
        }
        return -1;
    }

    /**
     * Counts what each call produced, and prints one line per call so the
     * transition from let-through to refused is visible.
     */
    private static final class Tally {

        private int passed;
        private int refused;
        private int failed;

        private void record(String label, Supplier<String> call) {
            try {
                System.out.printf("%s => %s%n", label, call.get());
                passed++;
            } catch (RuntimeException e) {
                int errorCode = errorCodeOf(e);
                if (errorCode == JawsErrorCode.SERVICE_GOVERNANCE_REJECT) {
                    refused++;
                    System.out.printf("%s => refused by governance, error_code=%d%n", label, errorCode);
                } else {
                    failed++;
                    System.out.printf("%s => business failure, error_code=%d%n", label, errorCode);
                }
            }
        }
    }
}
