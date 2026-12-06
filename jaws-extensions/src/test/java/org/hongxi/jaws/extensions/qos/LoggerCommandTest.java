package org.hongxi.jaws.extensions.qos;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the P3 runtime logging commands over a real loopback socket against the
 * logback binding on the test classpath: {@code loggers} reads the effective
 * levels, {@code logger} changes one through the confirmed write path, and the
 * change is verified through the logback API itself — proving the reflection
 * backend actually moved the level rather than only formatting a reply.
 */
class LoggerCommandTest {

    /** A private logger name so the tests never disturb the framework's own levels. */
    private static final String TARGET = "org.hongxi.jaws.qos.LoggerCommandTest";

    private QosServer server;
    private HttpClient client;

    @BeforeEach
    void setUp() {
        QosServer.stop();
        resetTarget();
        server = QosServer.start("127.0.0.1", 0);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        QosServer.stop();
        resetTarget();
    }

    @Test
    void writeCommandRequiresConfirmation() throws Exception {
        HttpResponse<String> response =
                send(HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.noBody()),
                        "/logger?name=" + TARGET + "&level=DEBUG");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("confirm=true"));
        // Rejected before running: the level is untouched.
        assertNull(target().getLevel());
    }

    @Test
    void loggerChangesLevelAndReportsTransition() throws Exception {
        String response = get("/logger?name=" + TARGET + "&level=DEBUG&confirm=true");
        assertTrue(response.contains("-> DEBUG"), response);
        assertEquals(Level.DEBUG, target().getLevel());

        String back = get("/logger?name=" + TARGET + "&level=WARN&confirm=true");
        assertTrue(back.contains("DEBUG -> WARN"), back);
        assertEquals(Level.WARN, target().getLevel());
    }

    @Test
    void loggerAcceptsLowerCaseAndRejectsBogusLevel() throws Exception {
        String lowered = get("/logger?name=" + TARGET + "&level=trace&confirm=true");
        assertTrue(lowered.contains("-> TRACE"), lowered);
        assertEquals(Level.TRACE, target().getLevel());

        String bogus = get("/logger?name=" + TARGET + "&level=BOGUS&confirm=true");
        assertTrue(bogus.contains("invalid level"), bogus);
        assertEquals(Level.TRACE, target().getLevel(), "an invalid level must not change anything");
    }

    @Test
    void loggersListsBackendAndTunedLogger() throws Exception {
        get("/logger?name=" + TARGET + "&level=INFO&confirm=true");

        String all = get("/loggers");
        assertTrue(all.contains("logging backend: logback"), all);
        assertTrue(all.contains("root"), all);
        assertTrue(all.contains(TARGET), all);

        String filtered = get("/loggers?name=" + TARGET);
        assertTrue(filtered.contains(TARGET), filtered);
        assertTrue(get("/loggers?name=no.such.logger")
                .contains("(no logger matches: no.such.logger)"));
    }

    @Test
    void helpListsTheLoggingCommands() throws Exception {
        String body = get("/help");
        assertTrue(body.contains("/loggers"), body);
        assertTrue(body.contains("/logger"), body);
    }

    // ---- helpers ----

    private static Logger target() {
        return (Logger) LoggerFactory.getLogger(TARGET);
    }

    private static void resetTarget() {
        target().setLevel(null);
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
}
