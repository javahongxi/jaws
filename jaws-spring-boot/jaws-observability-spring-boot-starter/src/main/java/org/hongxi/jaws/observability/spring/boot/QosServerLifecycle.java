package org.hongxi.jaws.observability.spring.boot;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.hongxi.jaws.extensions.qos.QosServer;

/**
 * Ties the QoS management endpoint to the Spring context lifecycle: binds the
 * configured host and port once the beans are ready and releases the socket on
 * shutdown, so the endpoint appears and disappears with the application rather
 * than living on its own schedule.
 * <p>
 * {@link QosServer#start(String, int)} is a per-JVM singleton, so registering a
 * second context in the same process returns the already-running server instead
 * of failing to rebind the port.
 * <p>
 * Typical scenario: created only when {@code jaws.qos.enabled=true}; nothing is
 * bound and no object is instantiated otherwise.
 */
public class QosServerLifecycle {

    private final QosProperties properties;

    public QosServerLifecycle(QosProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    public void start() {
        QosServer.start(properties.getHost(), properties.getPort());
    }

    @PreDestroy
    public void stop() {
        QosServer.stop();
    }
}
