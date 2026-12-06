package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.extensions.GovernanceMonitor;

import java.util.Map;

/**
 * Shows what the governance layer currently holds: loaded rule counts per
 * rule type and the resources whose circuit is open. Reads through the neutral
 * {@link GovernanceMonitor.Source} seam, so the command stays free of any
 * sentinel type — with sentinel-core absent, or no rules ever loaded, no
 * source is published and the command says so.
 */
@Extension(value = GovernanceCommand.NAME, order = 4, keys = {QosServer.QOS_KEY})
public class GovernanceCommand implements QosCommand {

    static final String NAME = "governance";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "show loaded governance rules and open circuits";
    }

    @Override
    public String execute(Map<String, String> params) {
        GovernanceMonitor.Source source = GovernanceMonitor.source();
        if (source == null) {
            return "(no governance source published: sentinel-core absent or no governed call yet)\n";
        }

        StringBuilder builder = new StringBuilder();
        builder.append("rules:\n");
        Map<String, Long> counts = source.ruleCounts();
        if (counts.isEmpty()) {
            builder.append("  (none loaded)\n");
        } else {
            counts.forEach((type, count) ->
                    builder.append("  ").append(type).append("=").append(count).append('\n'));
        }

        builder.append("open circuits:\n");
        var open = source.openCircuits();
        if (open.isEmpty()) {
            builder.append("  (none)\n");
        } else {
            open.forEach(resource -> builder.append("  ").append(resource).append('\n'));
        }
        return builder.toString();
    }
}
