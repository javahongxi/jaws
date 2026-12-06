package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;

import java.util.List;
import java.util.Map;

/**
 * Read-only view of the running log levels: the root logger plus every logger
 * the backend knows, each with its effective level. Lets an operator see the
 * current state before raising or lowering a package, and confirm a
 * {@link LoggerCommand} change actually landed.
 * <p>
 * An optional {@code name} parameter keeps only loggers whose name contains the
 * given fragment. When the logging implementation cannot be tuned at runtime the
 * command says so rather than showing a misleading empty list.
 * <p>
 * Typical scenario: {@code curl http://127.0.0.1:22222/loggers?name=jaws} during
 * an incident to check which Jaws packages are already above INFO.
 */
@Extension(value = LoggersCommand.NAME, order = 9, keys = {QosServer.QOS_KEY})
public class LoggersCommand implements QosCommand {

    static final String NAME = "loggers";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "list current log levels [?name=fragment]";
    }

    @Override
    public String execute(Map<String, String> params) {
        LoggerBackend backend = LoggerSupport.detect();
        if (backend == null) {
            return "(no tunable logging backend on the classpath; only logback can be changed at runtime)\n";
        }

        String filter = params.get("name");
        StringBuilder body = new StringBuilder();
        appendIfMatch(body, "root", backend.getLevel("root"), filter);
        List<LoggerBackend.LoggerLevel> loggers = backend.list();
        for (LoggerBackend.LoggerLevel logger : loggers) {
            appendIfMatch(body, logger.name(), logger.level(), filter);
        }

        if (body.length() == 0) {
            return filter != null && !filter.isEmpty()
                    ? "(no logger matches: " + filter + ")\n"
                    : "(no loggers configured)\n";
        }
        return "logging backend: " + backend.name() + "\n" + body;
    }

    private static void appendIfMatch(StringBuilder body, String name, String level, String filter) {
        if (filter != null && !filter.isEmpty() && !name.contains(filter)) {
            return;
        }
        body.append("  ").append(name)
                .append(" ".repeat(Math.max(1, 40 - name.length())))
                .append(level).append('\n');
    }
}
