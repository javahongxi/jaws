package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.config.ServiceConfig;

/**
 * Takes exported services out of traffic rotation by deregistering them from
 * their registries, so consumers stop routing to them while their ports stay
 * open and point-to-point calls still work — a graceful, reversible drain
 * short of a full {@code unexport}. Reversible via {@link OnlineCommand}.
 * Requires {@code confirm=true}.
 */
@Extension(value = OfflineCommand.NAME, order = 8, keys = {QosServer.QOS_KEY})
public class OfflineCommand extends AbstractToggleCommand {

    static final String NAME = "offline";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "deregister services from registries [?service=fragment&confirm=true]";
    }

    @Override
    String verb() {
        return "offline";
    }

    @Override
    void apply(ServiceConfig<?> config) {
        config.offline();
    }
}
