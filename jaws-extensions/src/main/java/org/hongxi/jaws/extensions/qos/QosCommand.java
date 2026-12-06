package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Spi;

import java.util.Map;

/**
 * A read-only operational command served by the {@link QosServer} HTTP
 * endpoint: one class per command, collected through the SPI file and routed
 * by {@link #name()} at {@code GET /<name>}.
 * <p>
 * Implementations carry an {@link org.hongxi.jaws.common.extension.Extension}
 * annotation whose {@code value} matches {@link #name()} and whose
 * {@code keys = "qos"} marks them for the QoS activation key; {@code order}
 * controls only the listing sequence of the help page. {@link #execute(Map)}
 * runs on the QoS worker thread, never on an event loop, and returns the
 * response body as plain text; a thrown exception answers as HTTP 500.
 * <p>
 * Commands must stay side-effect free in the P1 scope: they read framework
 * state (reference indexes, thread pools, governance view, dynamic
 * configuration) and format it. State-changing commands such as online/offline
 * are a separate, deliberately gated design.
 * <p>
 * Typical scenario: an operator or a probe curls
 * {@code http://127.0.0.1:22222/providers?service=DemoService} against a
 * running JVM to see which provider addresses the consumer directory holds.
 *
 * @author shenhongxi
 */
@Spi
public interface QosCommand {

    /**
     * @return the command name, the URL path segment it is routed by
     */
    String name();

    /**
     * @return one-line description shown on the help page
     */
    String summary();

    /**
     * Runs the command.
     *
     * @param params decoded query parameters, empty map when the request carried none
     * @return the plain-text response body
     */
    String execute(Map<String, String> params);
}
