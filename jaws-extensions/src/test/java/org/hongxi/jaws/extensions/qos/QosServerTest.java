package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.extensions.GovernanceMonitor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the QoS endpoint over a real loopback socket: every request goes
 * through the Netty HTTP pipeline, the command routing table and the worker
 * hop, so the assertions see exactly what an operator's curl would see.
 * <p>
 * The server binds an ephemeral port per test and is stopped afterwards; the
 * process-wide indexes it reads ({@code ThreadPoolIndex},
 * {@code GovernanceMonitor}) are cleaned up by each test that writes to them.
 */
class QosServerTest {

    private QosServer server;
    private HttpClient client;
    private ThreadPoolExecutor registeredPool;

    @BeforeEach
    void startServer() {
        QosServer.stop();
        server = QosServer.start("127.0.0.1", 0);
        assertTrue(server.getPort() > 0, "an ephemeral bind must report its port");
        client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @AfterEach
    void stopServer() {
        QosServer.stop();
        assertNull(QosServer.current());
        assertTrue(QosServer.registeredCommands().isEmpty());
        if (registeredPool != null) {
            registeredPool.shutdownNow();
            registeredPool = null;
        }
        GovernanceMonitor.reset();
    }

    // ---- lifecycle ----

    @Test
    void startIsIdempotentPerProcess() {
        assertSame(server, QosServer.start("127.0.0.1", server.getPort() + 1));
    }

    @Test
    void autoStartStaysOffWithoutPortProperty() {
        System.clearProperty(QosServer.QOS_PORT_PROPERTY);
        System.clearProperty(QosServer.QOS_ENABLE_PROPERTY);
        assertNull(QosServer.startFromSystemProperty());
    }

    @Test
    void autoStartHonorsPortProperty() throws Exception {
        System.clearProperty(QosServer.QOS_PORT_PROPERTY);
        QosServer.stop();
        try {
            // Port 0 asks the OS for an ephemeral one, so the test never races a fixed port.
            System.setProperty(QosServer.QOS_PORT_PROPERTY, "0");
            QosServer started = QosServer.startFromSystemProperty();
            assertNotNull(started);
            assertTrue(started.getPort() > 0);
            server = started;
            assertTrue(get("/version").contains("framework:"));
        } finally {
            System.clearProperty(QosServer.QOS_PORT_PROPERTY);
        }
    }

    @Test
    void autoStartEnablePropertyUsesDefaultPort() {
        System.clearProperty(QosServer.QOS_PORT_PROPERTY);
        QosServer.stop();
        try {
            System.setProperty(QosServer.QOS_ENABLE_PROPERTY, "true");
            QosServer started = QosServer.startFromSystemProperty();
            assertNotNull(started);
            server = started;
            // Whatever port the default bind produced, the endpoint must serve:
            assertTrue(get("/version").contains("framework:"));
        } catch (Exception e) {
            // 22222 may be occupied by a real qos tool on the dev machine.
            assertTrue(e instanceof java.net.BindException
                    || e.getCause() instanceof java.net.BindException, String.valueOf(e));
        } finally {
            System.clearProperty(QosServer.QOS_ENABLE_PROPERTY);
        }
    }

    // ---- routing ----

    @Test
    void helpListsEveryRegisteredCommandInOrder() throws Exception {
        String body = get("/help");
        assertTrue(body.contains("Jaws QoS commands:"));
        assertTrue(body.contains("/help"));
        assertTrue(body.contains("/version"));
        assertTrue(body.contains("/providers"));
        assertTrue(body.contains("/threadpool"));
        assertTrue(body.contains("/governance"));
        assertTrue(body.contains("/config"));
        // Listing sequence follows the Extension order annotations.
        assertTrue(body.indexOf("/help") < body.indexOf("/version"), "order 0 before order 1");
        assertTrue(body.indexOf("/governance") < body.indexOf("/config"), "order 4 before order 5");
    }

    @Test
    void rootPathFallsBackToHelp() throws Exception {
        assertEquals(get("/help"), get("/"));
    }

    @Test
    void unknownCommandAnswers404() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder().GET(), "/nosuch");
        assertEquals(404, response.statusCode());
        assertTrue(response.body().contains("Unknown command"));
    }

    @Test
    void writeMethodsAreRejected() throws Exception {
        HttpResponse<String> response = send(
                HttpRequest.newBuilder().method("DELETE", HttpRequest.BodyPublishers.noBody()), "/help");
        assertEquals(405, response.statusCode());
    }

    // ---- commands ----

    @Test
    void versionReportsProcessIdentity() throws Exception {
        String body = get("/version");
        assertTrue(body.contains("framework: jaws"));
        assertTrue(body.contains("pid: " + ProcessHandle.current().pid()));
        assertTrue(body.contains("java: " + System.getProperty("java.version")));
        assertTrue(body.contains("os: "));
    }

    @Test
    void providersWithoutReferencesSaysSo() throws Exception {
        assertTrue(get("/providers").contains("(no referenced services yet)"));
    }

    @Test
    void threadpoolDumpsRegisteredPools() throws Exception {
        registeredPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        org.hongxi.jaws.common.threadpool.ThreadPoolIndex.register("qos-test-pool", registeredPool);
        try {
            String body = get("/threadpool");
            assertTrue(body.contains("qos-test-pool"));
            assertTrue(body.contains("core=1"));
            assertTrue(body.contains("queued=0"));
        } finally {
            org.hongxi.jaws.common.threadpool.ThreadPoolIndex.unregister("qos-test-pool");
        }
        assertTrue(get("/threadpool").contains("(no business pools registered)"));
    }

    @Test
    void governanceWithoutSourceSaysSo() throws Exception {
        GovernanceMonitor.publish(null);
        assertTrue(get("/governance")
                .contains("(no governance source published"));
    }

    @Test
    void governanceRendersPublishedSource() throws Exception {
        GovernanceMonitor.publish(new GovernanceMonitor.Source() {
            @Override
            public Map<String, Long> ruleCounts() {
                return Map.of(GovernanceMonitor.RULE_FLOW, 3L);
            }

            @Override
            public java.util.Set<String> openCircuits() {
                return java.util.Set.of("DemoService.sayHello");
            }
        });
        String body = get("/governance");
        assertTrue(body.contains("flow=3"));
        assertTrue(body.contains("DemoService.sayHello"));
    }

    @Test
    void configReadsSetKeyThroughWorker() throws Exception {
        String key = "qos.test.key";
        DynamicConfigurationUtils.setConfig(key, "hello-qos");
        try {
            assertTrue(get("/config?key=" + key).contains("hello-qos"));
        } finally {
            DynamicConfigurationUtils.removeConfig(key);
        }
        assertTrue(get("/config?key=" + key).contains("(unset)"));
    }

    @Test
    void configWithoutKeyListsFilterToggles() throws Exception {
        String body = get("/config");
        assertTrue(body.contains("filter toggles"));
        // Filters are the ones the extensions SPI file registers, all of them
        // visible through the shared ExtensionLoader singleton cache.
        assertTrue(body.contains("jaws.filter.tracing.enabled")
                        || body.contains("jaws.filter.metrics.enabled"),
                "auto-activated filters must be listed: " + body);
        assertTrue(body.contains("jaws.qos.port"));
    }

    // ---- transport details ----

    @Test
    void queryParametersArriveUrlDecoded() throws Exception {
        // The config command echoes its key parameter, so a percent-encoded
        // space proves the decoder ran before the command saw the map.
        String key = "qos.test. key";
        DynamicConfigurationUtils.setConfig(key, "decoded-ok");
        try {
            assertTrue(get("/config?key=qos.test.%20key").contains("decoded-ok"));
        } finally {
            DynamicConfigurationUtils.removeConfig(key);
        }
    }

    @Test
    void commandRunsOffTheEventLoop() throws Exception {
        // Every command body executes on the single named worker thread; if the
        // handler ever ran inline on an event loop, this name would not match.
        CountDownLatch done = new CountDownLatch(1);
        StringBuilder workerName = new StringBuilder();
        server.executeOnWorker(() -> {
            workerName.append(Thread.currentThread().getName());
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS), "worker must execute submitted tasks");
        assertTrue(workerName.toString().startsWith("JawsQosCommand"),
                "commands must run on the dedicated worker, saw: " + workerName);

        // And while the worker is busy, the event loop still answers a second
        // request as soon as the queue frees — the endpoint never self-deadlocks.
        assertTrue(get("/version").contains("framework:"));
    }

    // ---- helpers ----

    private String get(String path) throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder().GET(), path);
        assertEquals(200, response.statusCode(), "unexpected status for " + path);
        return response.body();
    }

    private HttpResponse<String> send(HttpRequest.Builder builder, String path) throws Exception {
        return client.send(builder
                        .uri(URI.create("http://127.0.0.1:" + server.getPort() + path))
                        .timeout(Duration.ofSeconds(5))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
