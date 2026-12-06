package org.hongxi.jaws.common.util;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression check: {@link NetUtils} host / address validation and port probing.
 * Only the pure, environment-independent helpers are covered (no local-address
 * discovery, which depends on the host network stack).
 */
class NetUtilsTest {

    @Test
    void invalidLocalHostsAreRecognized() {
        assertTrue(NetUtils.isInvalidLocalHost(null));
        assertTrue(NetUtils.isInvalidLocalHost(""));
        assertTrue(NetUtils.isInvalidLocalHost("localhost"));
        assertTrue(NetUtils.isInvalidLocalHost("LOCALHOST"));
        assertTrue(NetUtils.isInvalidLocalHost(NetUtils.ANY_HOST));
        assertTrue(NetUtils.isInvalidLocalHost("127.0.0.1"));
    }

    @Test
    void realHostsAreValidLocalHostCandidates() {
        assertTrue(NetUtils.isValidLocalHost("10.0.0.1"));
        assertTrue(NetUtils.isValidLocalHost("example.com"));
    }

    @Test
    void loopbackAndWildcardAddressesAreInvalid() throws Exception {
        assertFalse(NetUtils.isValidAddress(null));
        assertFalse(NetUtils.isValidAddress(InetAddress.getByName("127.0.0.1")));
        assertFalse(NetUtils.isValidAddress(InetAddress.getByName("0.0.0.0")));
    }

    @Test
    void nonLoopbackIpv4AddressIsValid() throws Exception {
        assertTrue(NetUtils.isValidAddress(InetAddress.getByName("10.0.0.1")));
    }

    @Test
    void getHostNameReturnsLiteralAddress() throws Exception {
        assertNull(NetUtils.getHostName(null));
        assertEquals("10.0.0.1", NetUtils.getHostName(new InetSocketAddress("10.0.0.1", 20880)));
    }

    @Test
    void outOfRangePortsAreNeverAvailable() {
        assertFalse(NetUtils.isPortAvailable(0));
        assertFalse(NetUtils.isPortAvailable(-1));
        assertFalse(NetUtils.isPortAvailable(65536));
    }

    @Test
    void occupiedEphemeralPortIsReportedUnavailable() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            int port = socket.getLocalPort();

            // port is held by the open socket above
            assertFalse(NetUtils.isPortAvailable(port));
        }
    }
}
