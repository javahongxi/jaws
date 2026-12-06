package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.config.ServiceConfig;
import org.hongxi.jaws.config.ServiceStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the P2 provider-side commands over a real loopback socket with a
 * service actually exported in-JVM: {@code exported} reads the
 * {@link ServiceStore} index, while {@code online}/{@code offline} toggle a live
 * {@link ServiceConfig}'s registration through the confirmed write path.
 */
class QosWriteCommandsTest {

    private QosServer server;
    private HttpClient client;
    private ServiceConfig<Echo> config;

    @BeforeEach
    void setUp() {
        QosServer.stop();
        ServiceStore.clear();
        config = export();
        server = QosServer.start("127.0.0.1", 0);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        QosServer.stop();
        if (config != null) {
            config.unexport();
            config = null;
        }
        ServiceStore.clear();
    }

    @Test
    void exportedListsTheServiceAsOnline() throws Exception {
        String body = get("/exported");
        assertTrue(body.contains(Echo.class.getName()), body);
        assertTrue(body.contains("ONLINE"), body);
        assertTrue(body.contains("app=qos-writer-test"), body);
    }

    @Test
    void exportedHonorsServiceFilter() throws Exception {
        assertTrue(get("/exported?service=Echo").contains(Echo.class.getName()));
        assertTrue(get("/exported?service=NoSuchService").contains("(no exported service matches: NoSuchService)"));
    }

    @Test
    void writeCommandRequiresConfirmation() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder().POST(noBody()), "/offline?service=Echo");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("confirm=true"));
        // Rejected before running: the service is untouched.
        assertTrue(config.isOnline());
    }

    @Test
    void offlineThenOnlineToggleRegistrationState() throws Exception {
        HttpResponse<String> off = send(HttpRequest.newBuilder().POST(noBody()), "/offline?service=Echo&confirm=true");
        assertEquals(200, off.statusCode());
        assertTrue(off.body().contains("offline") && off.body().contains("online -> offline"), off.body());
        assertFalse(config.isOnline());
        assertTrue(get("/exported").contains("OFFLINE"));

        HttpResponse<String> on = send(HttpRequest.newBuilder().POST(noBody()), "/online?service=Echo&confirm=true");
        assertEquals(200, on.statusCode());
        assertTrue(on.body().contains("offline -> online"), on.body());
        assertTrue(config.isOnline());
        assertTrue(get("/exported").contains("ONLINE"));
    }

    @Test
    void toggleWithoutMatchIsHarmless() throws Exception {
        HttpResponse<String> response =
                send(HttpRequest.newBuilder().POST(noBody()), "/offline?service=NoSuchService&confirm=true");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("(no exported service matches: NoSuchService)"));
        assertTrue(config.isOnline(), "a non-matching selector must not touch the live service");
    }

    @Test
    void helpListsTheWriteCommands() throws Exception {
        String body = get("/help");
        assertTrue(body.contains("/exported"), body);
        assertTrue(body.contains("/online"), body);
        assertTrue(body.contains("/offline"), body);
    }

    // ---- fixtures ----

    private ServiceConfig<Echo> export() {
        ServiceConfig<Echo> c = new ServiceConfig<>();
        c.setInterface(Echo.class);
        c.setRef(s -> s);
        c.setApplication("qos-writer-test");
        c.setGroup("qg");
        c.setVersion("1.0");

        ProtocolConfig protocol = new ProtocolConfig();
        protocol.setName(JawsConstants.PROTOCOL_INJVM);
        protocol.setId(JawsConstants.PROTOCOL_INJVM);
        c.setProtocol(protocol);

        RegistryConfig registry = new RegistryConfig();
        registry.setProtocol(JawsConstants.REGISTRY_PROTOCOL_LOCAL);
        registry.setId("qos-writer-registry");
        registry.setAddress("127.0.0.1");
        registry.setPort(0);
        c.setRegistry(registry);

        c.export();
        return c;
    }

    // ---- helpers ----

    private static HttpRequest.BodyPublisher noBody() {
        return HttpRequest.BodyPublishers.noBody();
    }

    private String get(String path) throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder().GET(), path);
        assertEquals(200, response.statusCode(), "unexpected status for " + path + ": " + response.body());
        return response.body();
    }

    private HttpResponse<String> send(HttpRequest.Builder builder, String path) throws Exception {
        return client.send(builder
                        .uri(URI.create("http://127.0.0.1:" + server.getPort() + path))
                        .timeout(Duration.ofSeconds(5))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    interface Echo {
        String echo(String message);
    }
}
