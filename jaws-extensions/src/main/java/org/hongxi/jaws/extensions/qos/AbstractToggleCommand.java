package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.config.ServiceConfig;

import java.util.List;
import java.util.Map;

/**
 * Shared body of the two registration toggles: resolve the selector to the
 * exported services it matches, apply one {@link ServiceConfig} transition to
 * each, and report the per-service state change. Gated as a write command
 * through {@link QosCommand#readOnly()} returning false, so {@link QosServer}
 * refuses it unless the request carries {@code confirm=true}.
 */
abstract class AbstractToggleCommand implements QosCommand {

    @Override
    public boolean readOnly() {
        return false;
    }

    /** Name of the transition, used in the summary line and the per-service report. */
    abstract String verb();

    /** Applies the transition to one exported service. */
    abstract void apply(ServiceConfig<?> config);

    @Override
    public String execute(Map<String, String> params) {
        List<Map.Entry<String, ServiceConfig<?>>> matched = ExportedCommand.select(params.get("service"));
        if (matched.isEmpty()) {
            return ExportedCommand.hasFilter(params)
                    ? "(no exported service matches: " + params.get("service") + ")\n"
                    : "(no exported services to " + verb() + ")\n";
        }

        StringBuilder builder = new StringBuilder(matched.size() * 64);
        for (Map.Entry<String, ServiceConfig<?>> entry : matched) {
            ServiceConfig<?> config = entry.getValue();
            boolean before = config.isOnline();
            apply(config);
            builder.append(verb()).append(' ').append(entry.getKey()).append(": ")
                    .append(before ? "online" : "offline")
                    .append(" -> ")
                    .append(config.isOnline() ? "online" : "offline")
                    .append('\n');
        }
        return builder.toString();
    }
}
