package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.common.extension.ExtensionLoader;
import org.hongxi.jaws.configcenter.DynamicConfigurationKeys;
import org.hongxi.jaws.configcenter.DynamicConfigurationUtils;
import org.hongxi.jaws.filter.Filter;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Reads the dynamic configuration plane: with a {@code key} parameter it
 * returns that key's current value, without one it lists the runtime
 * {@code jaws.filter.<name>.enabled} toggles of every auto-activated filter —
 * the switches {@code FilterChainBuilder} wrappers consult per call — plus
 * the QoS endpoint's own startup properties.
 */
@Extension(value = ConfigCommand.NAME, order = 5, keys = {QosServer.QOS_KEY})
public class ConfigCommand implements QosCommand {

    static final String NAME = "config";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "read a dynamic config key [?key=...] or list filter toggles";
    }

    @Override
    public String execute(Map<String, String> params) {
        String key = params.get("key");
        if (key != null && !key.isEmpty()) {
            String value = DynamicConfigurationUtils.getConfig(key);
            return key + " = " + (value != null ? value : "(unset)") + '\n';
        }

        StringBuilder builder = new StringBuilder();
        builder.append("filter toggles (dynamic key -> effective state):\n");
        Set<String> names = new LinkedHashSet<>(
                ExtensionLoader.getExtensionLoader(Filter.class).getExtensionNames(
                        JawsConstants.ENDPOINT_TYPE_SERVICE));
        names.addAll(ExtensionLoader.getExtensionLoader(Filter.class).getExtensionNames(
                JawsConstants.ENDPOINT_TYPE_REFERENCE));
        if (names.isEmpty()) {
            builder.append("  (no filters registered)\n");
        }
        for (String name : names) {
            String toggle = DynamicConfigurationUtils.getConfig(DynamicConfigurationKeys.filterEnabled(name));
            builder.append("  ").append(DynamicConfigurationKeys.filterEnabled(name))
                    .append(" = ").append(toggle != null ? toggle : "true (default)")
                    .append('\n');
        }

        builder.append("qos:\n")
                .append("  ").append(QosServer.QOS_HOST_PROPERTY).append(" = ")
                .append(System.getProperty(QosServer.QOS_HOST_PROPERTY, QosServer.DEFAULT_HOST)).append('\n')
                .append("  ").append(QosServer.QOS_PORT_PROPERTY).append(" = ")
                .append(System.getProperty(QosServer.QOS_PORT_PROPERTY, "(unset)")).append('\n');
        return builder.toString();
    }
}
