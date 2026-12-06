package org.hongxi.jaws.config;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.registry.AbstractRegistry;
import org.hongxi.jaws.registry.AbstractRegistryFactory;
import org.hongxi.jaws.registry.LocalRegistry;
import org.hongxi.jaws.registry.Registry;
import org.hongxi.jaws.rpc.URL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the provider-side service index and the online/offline registration
 * toggle through a real in-JVM export: an {@code injvm} service registered with
 * the {@code local} registry, so the assertions observe both the
 * {@link ServiceStore} bookkeeping and the actual registry membership a
 * consumer would see.
 */
class ServiceStoreTest {

    private ServiceConfig<Greeter> config;

    @AfterEach
    void tearDown() {
        if (config != null) {
            config.unexport();
            config = null;
        }
        ServiceStore.clear();
    }

    @Test
    void exportPublishesServiceIntoIndex() {
        config = export();

        String key = config.getServiceKey();
        assertSame(config, ServiceStore.get(key), "the exported config must be indexed under its service key");
        assertTrue(key.contains(Greeter.class.getName()), "key carries the interface: " + key);
        assertTrue(key.contains("qos"), "key carries the group: " + key);
        assertSame(config, ServiceStore.snapshot().get(key));
        assertTrue(config.isOnline(), "a fresh export is online");
    }

    @Test
    void offlineDropsRegistryEntryOnlineRestoresIt() {
        config = export();

        assertTrue(greeterIsRegistered(), "export must land the service in the local registry");

        config.offline();
        assertFalse(config.isOnline());
        assertFalse(greeterIsRegistered(), "offline must withdraw the service from rotation");

        // Offline while already offline is a no-op, not an error.
        config.offline();
        assertFalse(config.isOnline());

        config.online();
        assertTrue(config.isOnline());
        assertTrue(greeterIsRegistered(), "online must re-land the exact service URL");

        // Online while already online is likewise idempotent.
        config.online();
        assertTrue(config.isOnline());
        assertEquals(1L, registeredGreeterCount(), "toggling must not accumulate registry entries");
    }

    @Test
    void unexportRemovesServiceFromIndex() {
        config = export();
        String key = config.getServiceKey();
        assertTrue(ServiceStore.snapshot().containsKey(key));

        config.unexport();
        assertFalse(ServiceStore.snapshot().containsKey(key), "unexport must withdraw the index entry");
        assertFalse(config.isOnline());

        // Keep tearDown from double-unexporting an already closed config.
        config = null;
    }

    // ---- fixtures ----

    private ServiceConfig<Greeter> export() {
        ServiceConfig<Greeter> c = new ServiceConfig<>();
        c.setInterface(Greeter.class);
        c.setRef(name -> "hi " + name);
        c.setApplication("qos-store-test");
        c.setGroup("qos");
        c.setVersion("1.0");

        ProtocolConfig protocol = new ProtocolConfig();
        protocol.setName(JawsConstants.PROTOCOL_INJVM);
        protocol.setId(JawsConstants.PROTOCOL_INJVM);
        c.setProtocol(protocol);

        RegistryConfig registry = new RegistryConfig();
        registry.setProtocol(JawsConstants.REGISTRY_PROTOCOL_LOCAL);
        registry.setId("qos-local-registry");
        registry.setAddress("127.0.0.1");
        registry.setPort(0);
        c.setRegistry(registry);

        c.export();
        return c;
    }

    private boolean greeterIsRegistered() {
        return registeredGreeterCount() > 0;
    }

    private long registeredGreeterCount() {
        long count = 0;
        for (Registry registry : AbstractRegistryFactory.getRegistries()) {
            if (!(registry instanceof LocalRegistry)) {
                continue;
            }
            for (URL url : ((AbstractRegistry) registry).getRegistered()) {
                if (Greeter.class.getName().equals(url.getPath())) {
                    count++;
                }
            }
        }
        return count;
    }

    interface Greeter {
        String hello(String name);
    }
}
