package org.hongxi.jaws.observability.spring.boot;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Binding properties for the QoS management endpoint. Off unless
 * {@code jaws.qos.enabled=true}, so an application that ships the observability
 * starter opens no extra socket until it asks for one. The keys mirror the
 * {@code jaws.qos.*} system properties the standalone {@code QosServer}
 * auto-start reads, giving Spring Boot and plain bootstraps one vocabulary.
 * <p>
 * Example YAML:
 * <pre>
 * jaws:
 *   qos:
 *     enabled: true
 *     host: 127.0.0.1
 *     port: 22222
 * </pre>
 * <p>
 * Typical scenario: an operator turns on {@code jaws.qos.enabled} in a provider
 * deployment so {@code curl http://host:22222/help} works without any code.
 */
@ConfigurationProperties(prefix = QosProperties.PREFIX)
public class QosProperties {

    public static final String PREFIX = "jaws.qos";

    /** Whether to start the QoS endpoint at all. */
    private boolean enabled = false;

    /** Bind address; loopback is the safe default for a management port. */
    private String host = "127.0.0.1";

    /** Listen port; {@code 0} binds an ephemeral port. */
    private int port = 22222;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }
}
