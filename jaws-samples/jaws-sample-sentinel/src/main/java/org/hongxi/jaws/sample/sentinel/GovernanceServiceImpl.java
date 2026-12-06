package org.hongxi.jaws.sample.sentinel;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Provider-side implementation of {@link GovernanceService} that counts how many
 * times the business method actually ran.
 * <p>
 * The counters are what prove a refusal was not retried: a governance refusal
 * never reaches the business method, so the invocation count stays equal to the
 * number of calls that were let through, however many retries the consumer is
 * configured with.
 *
 * <p>Typical scenario: the demo reads these counters after a burst of throttled
 * calls to show that failover spent no extra attempt on a refusal.
 */
public class GovernanceServiceImpl implements GovernanceService {

    private final AtomicInteger greetCount = new AtomicInteger();
    private final AtomicInteger failCount = new AtomicInteger();

    @Override
    public String greet(String name) {
        greetCount.incrementAndGet();
        return "hello " + name;
    }

    @Override
    public String fail() {
        failCount.incrementAndGet();
        throw new IllegalStateException("governance demo failure");
    }

    public int greetCount() {
        return greetCount.get();
    }

    public int failCount() {
        return failCount.get();
    }
}
