package org.hongxi.jaws.harbor;

import org.hongxi.jaws.harbor.model.Instance;
import org.hongxi.jaws.harbor.model.ServiceInfo;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The read cache is written back after a snapshot is assembled. A change landing in
 * that window must not resurrect the pre-change list: the stale entry would then be
 * served to every later read and every deferred push, and a nacos-client drops such
 * a push by timestamp — so the wrong list would never heal on its own.
 *
 * @author shenhongxi
 */
class ServiceStorageCacheTest {

    private static final String CONNECTION = "conn-1";
    private static final String SERVICE = "cache-race";

    @Test
    void aSnapshotAssembledBeforeAChangeIsNotCached() throws Exception {
        ConnectionManager connections = new ConnectionManager();
        connections.putClientSession(CONNECTION, new ClientSession(CONNECTION, true));
        CountDownLatch assembled = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        ServiceStorage storage = new ServiceStorage(connections, key -> { }) {
            @Override
            void beforeCacheWrite() {
                assembled.countDown();
                try {
                    proceed.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        storage.registerInstance("public", "DEFAULT_GROUP", SERVICE, instance(9931), CONNECTION);

        Thread reader = new Thread(
                () -> storage.buildServiceInfo("public", "DEFAULT_GROUP", SERVICE));
        reader.start();
        assertTrue(assembled.await(5, TimeUnit.SECONDS), "build never reached the cache write");

        // One instance lands while the snapshot that saw only the other is in flight.
        storage.registerInstance("public", "DEFAULT_GROUP", SERVICE, instance(9932), CONNECTION);
        proceed.countDown();
        reader.join(5_000);

        ServiceInfo after = storage.buildServiceInfo("public", "DEFAULT_GROUP", SERVICE);
        assertEquals(2, after.getHosts().size(),
                "a snapshot assembled before the change was written back to the cache");
    }

    @Test
    void everyReadStampsTheSnapshotItHandsOut() throws Exception {
        ConnectionManager connections = new ConnectionManager();
        connections.putClientSession(CONNECTION, new ClientSession(CONNECTION, true));
        ServiceStorage storage = new ServiceStorage(connections, key -> { });
        storage.registerInstance("public", "DEFAULT_GROUP", SERVICE, instance(9941), CONNECTION);

        long first = storage.buildServiceInfo("public", "DEFAULT_GROUP", SERVICE).getLastRefTime();
        Thread.sleep(5);
        long second = storage.buildServiceInfo("public", "DEFAULT_GROUP", SERVICE).getLastRefTime();

        assertTrue(second > first,
                "a cached copy handed out its build-time stamp; nacos-client drops"
                        + " anything older than what it already holds");
    }

    private static Instance instance(int listenPort) {
        Instance instance = new Instance();
        instance.setIp("127.0.0.1");
        instance.setPort(listenPort);
        instance.setWeight(1.0);
        instance.setEphemeral(true);
        return instance;
    }
}
