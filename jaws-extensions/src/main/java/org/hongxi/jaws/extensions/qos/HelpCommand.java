package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;

import java.util.Map;

/**
 * Lists every command the QoS endpoint currently routes, in help order.
 * Doubles as the root-path response so a bare {@code curl host:port/} is
 * self-explanatory.
 */
@Extension(value = HelpCommand.NAME, order = 0, keys = {QosServer.QOS_KEY})
public class HelpCommand implements QosCommand {

    static final String NAME = "help";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "list all registered QoS commands";
    }

    @Override
    public String execute(Map<String, String> params) {
        Map<String, QosCommand> commands = QosServer.registeredCommands();
        if (commands.isEmpty()) {
            return "(no commands registered)\n";
        }

        StringBuilder builder = new StringBuilder(commands.size() * 64);
        builder.append("Jaws QoS commands:\n");
        for (QosCommand command : commands.values()) {
            builder.append("  /").append(command.name());
            int padding = Math.max(1, 14 - command.name().length() - 1);
            builder.append(" ".repeat(padding)).append(command.summary()).append('\n');
        }
        builder.append("\nUsage: curl http://<host>:<port>/<command>[?key=value&...]\n");
        return builder.toString();
    }
}
