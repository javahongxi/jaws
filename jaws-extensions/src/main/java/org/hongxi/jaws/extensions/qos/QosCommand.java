package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Spi;

import java.util.Map;

/**
 * An operational command served by the {@link QosServer} HTTP endpoint: one
 * class per command, collected through the SPI file and routed by
 * {@link #name()} at {@code GET /<name>}.
 * <p>
 * Implementations carry an {@link org.hongxi.jaws.common.extension.Extension}
 * annotation whose {@code value} matches {@link #name()} and whose
 * {@code keys = "qos"} marks them for the QoS activation key; {@code order}
 * controls only the listing sequence of the help page. {@link #execute(Map)}
 * runs on the QoS worker thread, never on an event loop, and returns the
 * response body as plain text; a thrown exception answers as HTTP 500.
 * <p>
 * A command is either a read-only view (the default) or, when
 * {@link #readOnly()} is false, one that mutates framework state. Write
 * commands are gated by {@link QosServer}: the endpoint refuses them unless
 * the request carries {@code confirm=true}, so a stray GET from a monitoring
 * probe can never change traffic. Examples are the online/offline registration
 * toggles; they still never touch data-plane correctness, only operational
 * knobs.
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
     * Whether this command only reads framework state. A command returning
     * false changes it and is therefore required to be confirmed
     * ({@code confirm=true}) by {@link QosServer} before it runs.
     *
     * @return true for a pure view, false for a state-changing command
     */
    default boolean readOnly() {
        return true;
    }

    /**
     * Runs the command.
     *
     * @param params decoded query parameters, empty map when the request carried none
     * @return the plain-text response body
     */
    String execute(Map<String, String> params);
}
