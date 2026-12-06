package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.config.ServiceConfig;
import org.hongxi.jaws.config.ServiceStore;
import org.hongxi.jaws.rpc.Exporter;
import org.hongxi.jaws.rpc.URL;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Lists the provider side of this process: every service currently exported
 * through {@link ServiceConfig}, its application, the protocol and address each
 * of its exporters listens on, and whether it is presently registered with the
 * registries (online) or taken out of rotation by {@link OfflineCommand}.
 * <p>
 * An optional {@code service} parameter keeps only the entries whose service
 * key or interface name contains the given substring.
 */
@Extension(value = ExportedCommand.NAME, order = 6, keys = {QosServer.QOS_KEY})
public class ExportedCommand implements QosCommand {

    static final String NAME = "exported";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "list exported services and their registration state [?service=fragment]";
    }

    @Override
    public String execute(Map<String, String> params) {
        List<Map.Entry<String, ServiceConfig<?>>> matched = select(params.get("service"));
        if (matched.isEmpty()) {
            return hasFilter(params)
                    ? "(no exported service matches: " + params.get("service") + ")\n"
                    : "(no exported services yet)\n";
        }

        StringBuilder builder = new StringBuilder(matched.size() * 96);
        for (Map.Entry<String, ServiceConfig<?>> entry : matched) {
            ServiceConfig<?> config = entry.getValue();
            builder.append(entry.getKey())
                    .append("  app=").append(config.getApplication())
                    .append("  ").append(config.isOnline() ? "ONLINE" : "OFFLINE").append('\n');
            for (Exporter<?> exporter : config.getExporters()) {
                URL url = exporter.getUrl();
                builder.append("    -> ").append(url.getProtocol()).append("://")
                        .append(url.getHostPort()).append(url.getPath()).append('\n');
            }
        }
        return builder.toString();
    }

    static boolean hasFilter(Map<String, String> params) {
        String filter = params.get("service");
        return filter != null && !filter.isEmpty();
    }

    /**
     * Selects exported services by an optional substring over the service key or
     * interface name; no filter means every service. Shared with the write
     * commands so listing and toggling always agree on what a selector matches.
     */
    static List<Map.Entry<String, ServiceConfig<?>>> select(String filter) {
        Map<String, ServiceConfig<?>> index = ServiceStore.snapshot();
        List<Map.Entry<String, ServiceConfig<?>>> result = new ArrayList<>();
        for (Map.Entry<String, ServiceConfig<?>> entry : index.entrySet()) {
            if (filter == null || filter.isEmpty() || matches(entry, filter)) {
                result.add(entry);
            }
        }
        result.sort(Map.Entry.comparingByKey());
        return result;
    }

    private static boolean matches(Map.Entry<String, ServiceConfig<?>> entry, String filter) {
        if (entry.getKey().contains(filter)) {
            return true;
        }
        Class<?> iface = entry.getValue().getInterface();
        return iface != null && iface.getName().contains(filter);
    }
}
