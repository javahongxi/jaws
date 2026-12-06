package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.config.ServiceConfig;

/**
 * Returns exported services to traffic rotation by re-registering them with
 * their registries — the inverse of {@link OfflineCommand}. Only meaningful
 * for a service previously taken offline; a service already online is reported
 * unchanged. Requires {@code confirm=true}.
 */
@Extension(value = OnlineCommand.NAME, order = 7, keys = {QosServer.QOS_KEY})
public class OnlineCommand extends AbstractToggleCommand {

    static final String NAME = "online";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "re-register services with registries [?service=fragment&confirm=true]";
    }

    @Override
    String verb() {
        return "online";
    }

    @Override
    void apply(ServiceConfig<?> config) {
        config.online();
    }
}
