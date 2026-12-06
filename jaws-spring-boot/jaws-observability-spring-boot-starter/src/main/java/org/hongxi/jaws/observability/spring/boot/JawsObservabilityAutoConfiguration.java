package org.hongxi.jaws.observability.spring.boot;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.hongxi.jaws.extensions.GovernanceMetrics;
import org.hongxi.jaws.extensions.MetricsFilter;
import org.hongxi.jaws.extensions.TracingFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;

/**
 * Auto-Configuration for Jaws observability filters.
 * <p>
 * Automatically wires Micrometer MeterRegistry and Tracer instances
 * into the respective filters when the corresponding libraries are on the classpath.
 * <p>
 * Cross-service trace context propagation uses {@link Propagator} to inject
 * and extract trace context via request attachments, supporting W3C Trace Context
 * and other formats transparently.
 * <p>
 * Traffic governance meters bind only when a governance engine is present: meters that
 * would read zero forever are worse than no meters at all.
 */
@AutoConfiguration
public class JawsObservabilityAutoConfiguration {

    @Configuration
    @ConditionalOnClass(MeterRegistry.class)
    static class MetricsConfiguration {

        private final ObjectProvider<MeterRegistry> meterRegistry;

        MetricsConfiguration(ObjectProvider<MeterRegistry> meterRegistry) {
            this.meterRegistry = meterRegistry;
        }

        @PostConstruct
        public void init() {
            MeterRegistry registry = meterRegistry.getIfAvailable();
            if (registry != null) {
                MetricsFilter.setMeterRegistry(registry);
            }
        }
    }

    @Configuration
    @ConditionalOnClass({Tracer.class, Propagator.class})
    static class TracingConfiguration {

        private final Tracer tracer;
        private final Propagator propagator;

        TracingConfiguration(Tracer tracer, Propagator propagator) {
            this.tracer = tracer;
            this.propagator = propagator;
        }

        @PostConstruct
        public void init() {
            TracingFilter.setTracer(tracer);
            TracingFilter.setPropagator(propagator);
        }
    }

    /**
     * QoS management endpoint. Bound only when {@code jaws.qos.enabled=true}:
     * the socket stays closed and nothing is instantiated otherwise, matching the
     * endpoint's own off-by-default contract. {@code host} and {@code port} come
     * from {@link QosProperties}.
     * <p>
     * Typical scenario: an operator sets {@code jaws.qos.enabled=true} in a
     * provider deployment and reaches {@code /help}, {@code /exported},
     * {@code /logger} etc. over HTTP without touching application code.
     */
    @Configuration
    @EnableConfigurationProperties(QosProperties.class)
    @ConditionalOnProperty(prefix = QosProperties.PREFIX, name = "enabled", havingValue = "true")
    static class QosConfiguration {

        @Bean
        QosServerLifecycle qosServerLifecycle(QosProperties properties) {
            return new QosServerLifecycle(properties);
        }
    }

    /**
     * Governance meters on the actuator registry: refusal counts per rule type, per-resource
     * circuit state, and how many rules each scope currently holds.
     * <p>
     * Guarded on sentinel-core by name rather than by class, so an application that ships this
     * starter without the governance engine never loads the meters at all. Set
     * {@code jaws.observability.governance.enabled=false} to keep the engine for its rule
     * enforcement while publishing no governance meters.
     */
    @Configuration
    @ConditionalOnClass(name = {"com.alibaba.csp.sentinel.SphU", "io.micrometer.core.instrument.MeterRegistry"})
    @ConditionalOnProperty(prefix = "jaws.observability.governance", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    static class GovernanceConfiguration {

        private final ObjectProvider<MeterRegistry> meterRegistry;

        GovernanceConfiguration(ObjectProvider<MeterRegistry> meterRegistry) {
            this.meterRegistry = meterRegistry;
        }

        @PostConstruct
        public void init() {
            MeterRegistry registry = meterRegistry.getIfAvailable();
            if (registry != null) {
                GovernanceMetrics.bind(registry);
            }
        }
    }
}
