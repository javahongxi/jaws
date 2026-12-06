package org.hongxi.jaws.sample.sentinel;

/**
 * The service the governance demo publishes and calls.
 * <p>
 * Two methods, one per failure shape the demo needs: {@link #greet(String)} is a
 * normal call that a flow rule throttles, and {@link #fail()} always throws so an
 * exception-ratio circuit breaker has something to count.
 *
 * <p>Typical scenario: a sample service used to show that a governance refusal
 * reaches the caller with its own error code and is never retried.
 */
public interface GovernanceService {

    String greet(String name);

    String fail();
}
