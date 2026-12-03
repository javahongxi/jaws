package org.hongxi.jaws.cluster.loadbalance;

import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared exclusion contract of {@link AbstractLoadBalance#select(Request, Set)}:
 * every strategy must honor the excluded set — return an available reference
 * outside it whenever one exists, and fall back to the full list when the
 * exclusions consume it (the retry path of FailoverCluster relies on these
 * two guarantees instead of the old candidate-list track).
 */
class ExcludedSelectTest {

    private static List<Reference<String>> refs(String... names) {
        List<Reference<String>> list = new ArrayList<>();
        for (String name : names) {
            list.add(new TestReference(name));
        }
        return list;
    }

    private static Request mockRequest() {
        return new Request() {
            @Override public String getInterfaceName() { return "TestService"; }
            @Override public String getMethodName() { return "test"; }
            @Override public String getParamDesc() { return ""; }
            @Override public Object[] getArguments() { return new Object[]{"arg"}; }
            @Override public java.util.Map<String, String> getAttachments() { return null; }
            @Override public void setAttachment(String name, String value) {}
            @Override public long getRequestId() { return 0; }
            @Override public int getRetries() { return 0; }
            @Override public byte getSerializationNumber() { return 0; }
            @Override public void setSerializationNumber(byte number) {}
        };
    }

    /**
     * With one reference excluded, no strategy may ever return it while
     * alternatives remain available.
     */
    @Test
    void excludedReferenceShouldNeverBeReturnedWhileAlternativesRemain() {
        List<AbstractLoadBalance<String>> balances = List.of(
                new RandomLoadBalance<>(),
                new RoundRobinLoadBalance<>(),
                new ConsistentHashLoadBalance<>(),
                new LeastActiveLoadBalance<>(),
                new LeastLoadLoadBalance<>(),
                new AdaptiveLoadBalance<>());
        Request request = mockRequest();

        for (AbstractLoadBalance<String> lb : balances) {
            List<Reference<String>> all = refs("A", "B", "C");
            // capture the excluded ref before onRefresh: the base class shuffles
            // the list in place, so positions mean nothing after the refresh
            Reference<String> excluded = all.get(0);
            lb.onRefresh(all);

            Set<String> expected = new HashSet<>(List.of("A", "B", "C"));
            expected.remove(((TestReference) excluded).getName());
            Set<String> hit = new HashSet<>();
            for (int i = 0; i < 300; i++) {
                Reference<String> selected = lb.select(request, Set.of(excluded));
                assertTrue(selected.isAvailable());
                assertTrue(selected != excluded,
                        lb.getClass().getSimpleName() + " returned a reference the caller already tried");
                hit.add(((TestReference) selected).getName());
            }
            if (lb instanceof ConsistentHashLoadBalance) {
                // affinity is the strategy: one argument maps to exactly one of
                // the two eligible references, deterministically re-picked
                assertEquals(1, hit.size(),
                        "consistent hash must pin one argument to one reference");
                assertTrue(expected.containsAll(hit));
            } else {
                assertEquals(expected, hit,
                        lb.getClass().getSimpleName() + " should reach every non-excluded reference");
            }
        }
    }

    /**
     * Excluding every available reference falls back to the full list — the
     * caller may repeat an attempt but must not be stalled by the exclusion.
     */
    @Test
    void fullyExcludedListShouldFallBackToTheFullList() {
        List<AbstractLoadBalance<String>> balances = List.of(
                new RandomLoadBalance<>(),
                new RoundRobinLoadBalance<>(),
                new ConsistentHashLoadBalance<>(),
                new LeastActiveLoadBalance<>(),
                new LeastLoadLoadBalance<>(),
                new AdaptiveLoadBalance<>());
        Request request = mockRequest();

        for (AbstractLoadBalance<String> lb : balances) {
            List<Reference<String>> all = refs("A", "B");
            lb.onRefresh(all);

            for (int i = 0; i < 50; i++) {
                Reference<String> selected = lb.select(request, Set.copyOf(all));
                assertTrue(all.contains(selected),
                        lb.getClass().getSimpleName() + " fell outside the full list on fallback");
            }
        }
    }

    /**
     * No available reference at all — exclusion changes nothing about the
     * failure: select must still throw rather than return a dead reference.
     */
    @Test
    void allUnavailableShouldThrowRegardlessOfExclusion() {
        Request request = mockRequest();
        List<Reference<String>> all = refs("A", "B");
        for (Reference<String> ref : all) {
            ((TestReference) ref).setAvailable(false);
        }

        AbstractLoadBalance<String> lb = new RandomLoadBalance<>();
        lb.onRefresh(new ArrayList<>(all));
        assertThrows(org.hongxi.jaws.exception.JawsServiceException.class,
                () -> lb.select(request, Set.of(all.get(0))));
        assertThrows(org.hongxi.jaws.exception.JawsServiceException.class,
                () -> lb.select(request));
    }
}
