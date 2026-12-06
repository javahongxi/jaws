package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Changes a logger's level at runtime — the whole point of a QoS endpoint being
 * reachable on a live JVM: raise {@code org.hongxi.jaws} to DEBUG to catch a
 * rare failure, then drop it back, with no restart and no reconfiguration of
 * the logging files.
 * <p>
 * This is a write command: {@link QosServer} refuses it unless the request
 * carries {@code confirm=true}, so a monitoring probe scrolling the endpoint can
 * never quietly turn verbose logging on and drown a hot process. Parameters are
 * {@code name} (logger, default {@code root}) and {@code level} (one of
 * TRACE/DEBUG/INFO/WARN/ERROR/OFF/ALL). The change is in-memory only and does
 * not survive a restart; it never touches the data plane.
 * <p>
 * Typical scenario: {@code curl -XPOST 'http://127.0.0.1:22222/logger?name=org.hongxi.jaws.rpc&level=DEBUG&confirm=true'}.
 */
@Extension(value = LoggerCommand.NAME, order = 10, keys = {QosServer.QOS_KEY})
public class LoggerCommand implements QosCommand {

    static final String NAME = "logger";

    private static final Set<String> LEVELS = new HashSet<>(
            Arrays.asList("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF", "ALL"));

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "change a logger level at runtime ?name=<logger>&level=<LEVEL>&confirm=true";
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public String execute(Map<String, String> params) {
        LoggerBackend backend = LoggerSupport.detect();
        if (backend == null) {
            return "(no tunable logging backend on the classpath; only logback can be changed at runtime)\n";
        }

        String logger = params.getOrDefault("name", "root");
        if (logger.isEmpty()) {
            logger = "root";
        }
        String level = params.get("level");
        if (level == null || level.isEmpty()) {
            return "usage: /logger?name=<logger>&level=<TRACE|DEBUG|INFO|WARN|ERROR|OFF|ALL>&confirm=true\n";
        }

        String upper = level.toUpperCase(Locale.ROOT);
        if (!LEVELS.contains(upper)) {
            return "invalid level: " + level + "\nuse one of TRACE, DEBUG, INFO, WARN, ERROR, OFF, ALL\n";
        }

        String before = backend.setLevel(logger, upper);
        return "logger '" + logger + "': " + before + " -> " + upper + "  (via " + backend.name() + ")\n";
    }
}
