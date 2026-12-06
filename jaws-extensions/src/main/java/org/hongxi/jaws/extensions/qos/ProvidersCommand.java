package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.cluster.Cluster;
import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.config.ReferenceConfig;
import org.hongxi.jaws.rpc.Reference;

import java.util.List;
import java.util.Map;

/**
 * Lists the consumer side of this process: every referenced service key, its
 * clusters and the provider addresses each cluster directory currently holds,
 * as registered by {@link ReferenceConfig} at refer time.
 * <p>
 * An optional {@code service} parameter keeps only the entries whose line
 * contains the given substring — typically an interface name fragment.
 */
@Extension(value = ProvidersCommand.NAME, order = 2, keys = {QosServer.QOS_KEY})
public class ProvidersCommand implements QosCommand {

    static final String NAME = "providers";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "list referenced services and their provider addresses [?service=fragment]";
    }

    @Override
    public String execute(Map<String, String> params) {
        Map<String, List<Cluster<?>>> index = ReferenceConfig.referencedClusters();
        if (index.isEmpty()) {
            return "(no referenced services yet)\n";
        }

        String filter = params.get("service");
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, List<Cluster<?>>> entry : index.entrySet()) {
            if (filter != null && !filter.isEmpty() && !entry.getKey().contains(filter)) {
                continue;
            }
            builder.append(entry.getKey()).append('\n');
            for (Cluster<?> cluster : entry.getValue()) {
                builder.append("  [").append(cluster.desc()).append("] ")
                        .append(cluster.getInterface().getName()).append('\n');
                for (Reference<?> reference : cluster.getReferences()) {
                    builder.append("    -> ").append(reference.getUrl().getUri())
                            .append(" active=").append(reference.activeCallCount()).append('\n');
                }
            }
        }
        if (builder.length() == 0) {
            return "(no referenced service matches: " + filter + ")\n";
        }
        return builder.toString();
    }
}
