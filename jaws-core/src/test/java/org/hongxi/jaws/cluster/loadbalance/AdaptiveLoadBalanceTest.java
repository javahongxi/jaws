package org.hongxi.jaws.cluster.loadbalance;

import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.rpc.Request;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for AdaptiveLoadBalance
 */
class AdaptiveLoadBalanceTest {

    private AdaptiveLoadBalance<String> lb;
    private Request request;

    @BeforeEach
    void setUp() {
        lb = new AdaptiveLoadBalance<>();
        request = mockRequest();
    }

    @Test
    void selectShouldReachAllReferences() {
        lb.onRefresh(createRefs("A", "B", "C"));

        Set<String> hit = new HashSet<>();
        for (int i = 0; i < 500; i++) {
            Reference<String> selected = lb.select(request);
            assertTrue(selected.isAvailable());
            hit.add(((TestReference) selected).getName());
        }
        assertEquals(3, hit.size(), "with equal estimated load, all references should be hit by weight/random");
    }

    @Test
    void selectShouldSkipUnavailableReference() {
        TestReference offline = new TestReference("offline");
        offline.setAvailable(false);
        List<Reference<String>> refs = new ArrayList<>();
        refs.add(offline);
        refs.add(new TestReference("B"));
        refs.add(new TestReference("C"));
        lb.onRefresh(refs);

        for (int i = 0; i < 200; i++) {
            assertNotEquals("offline", ((TestReference) lb.select(request)).getName());
        }
    }

    @Test
    void selectShouldPreferLessLoadedReference() {
        TestReference busy = new TestReference("busy", 100);
        TestReference idle = new TestReference("idle", 0);
        List<Reference<String>> refs = new ArrayList<>();
        refs.add(busy);
        refs.add(idle);
        lb.onRefresh(refs);

        int idleHits = 0;
        for (int i = 0; i < 200; i++) {
            if ("idle".equals(((TestReference) lb.select(request)).getName())) {
                idleHits++;
            }
        }
        assertEquals(200, idleHits, "with two candidates, P2C must always pick the less loaded reference");
    }

    /**
     * The failover retry path: with the busier references excluded, every
     * attempt must land on the least loaded one still eligible.
     */
    @Test
    void selectWithExcludedShouldPreferTheLeastLoadedRemainingReference() {
        TestReference high = new TestReference("high", 30);
        TestReference mid = new TestReference("mid", 20);
        TestReference low = new TestReference("low", 10);
        lb.onRefresh(new ArrayList<>(List.of(high, mid, low)));

        assertEquals("high", ((TestReference) lb.select(request, Set.of(low, mid))).getName(),
                "excluding two of three leaves the only eligible reference");
        assertEquals("mid", ((TestReference) lb.select(request, Set.of(high, low))).getName());
        // P2C on the remaining pair still steers to the less loaded one
        for (int i = 0; i < 50; i++) {
            assertEquals("low", ((TestReference) lb.select(request, Set.of(high))).getName());
        }
        // excluding everything falls back to the full list; P2C never returns
        // the heaviest reference (it always loses its comparison), so the two
        // lighter ones are what the fallback should cover
        Set<String> fallback = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            fallback.add(((TestReference) lb.select(request, Set.of(high, mid, low))).getName());
        }
        assertEquals(Set.of("mid", "low"), fallback,
                "a fully excluded list must fall back to the full list");
    }

    @Test
    void onRefreshShouldDiscardStaleEstimators() throws Exception {
        lb.onRefresh(createRefs("A", "B"));
        for (int i = 0; i < 50; i++) {
            lb.select(request);
        }
        assertEquals(Set.of("A", "B"), estimatorNames());

        lb.onRefresh(createRefs("A", "C"));
        for (int i = 0; i < 50; i++) {
            lb.select(request);
        }
        assertEquals(Set.of("A", "C"), estimatorNames(),
                "refresh should discard statistics of removed references and keep existing ones");
    }

    private Set<String> estimatorNames() throws Exception {
        Field field = AbstractLoadBalance.class.getDeclaredField("estimators");
        field.setAccessible(true);
        Set<String> names = new HashSet<>();
        for (Object key : ((Map<?, ?>) field.get(lb)).keySet()) {
            names.add(((TestReference) key).getName());
        }
        return names;
    }

    private List<Reference<String>> createRefs(String... names) {
        List<Reference<String>> list = new ArrayList<>();
        for (String name : names) {
            list.add(new TestReference(name));
        }
        return list;
    }

    private Request mockRequest() {
        return new Request() {
            @Override public String getInterfaceName() { return "TestService"; }
            @Override public String getMethodName() { return "test"; }
            @Override public String getParamDesc() { return ""; }
            @Override public Object[] getArguments() { return null; }
            @Override public java.util.Map<String, String> getAttachments() { return null; }
            @Override public void setAttachment(String name, String value) {}
            @Override public long getRequestId() { return 0; }
            @Override public int getRetries() { return 0; }
            @Override public byte getSerializationNumber() { return 0; }
            @Override public void setSerializationNumber(byte number) {}
        };
    }
}
