package org.hongxi.jaws.extensions.qos;

import org.hongxi.jaws.common.extension.Extension;
import org.hongxi.jaws.common.threadpool.ThreadPoolIndex;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Dumps every live business thread pool published through {@link ThreadPoolIndex}
 * — the sizes, the queue backlog and the task counters — the numbers behind an
 * {@code AbortPolicyWithStats} rejection in the service log.
 */
@Extension(value = ThreadPoolCommand.NAME, order = 3, keys = {QosServer.QOS_KEY})
public class ThreadPoolCommand implements QosCommand {

    static final String NAME = "threadpool";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String summary() {
        return "dump live business thread pools";
    }

    @Override
    public String execute(Map<String, String> params) {
        Map<String, ThreadPoolExecutor> pools = ThreadPoolIndex.snapshot();
        if (pools.isEmpty()) {
            return "(no business pools registered)\n";
        }

        StringBuilder builder = new StringBuilder(pools.size() * 128);
        for (String name : names(pools)) {
            ThreadPoolExecutor pool = pools.get(name);
            builder.append(name).append('\n')
                    .append("  pool=").append(pool.getPoolSize())
                    .append(" active=").append(pool.getActiveCount())
                    .append(" core=").append(pool.getCorePoolSize())
                    .append(" max=").append(pool.getMaximumPoolSize())
                    .append(" largest=").append(pool.getLargestPoolSize()).append('\n')
                    .append("  queued=").append(pool.getQueue().size())
                    .append(" completed=").append(pool.getCompletedTaskCount())
                    .append(" tasks=").append(pool.getTaskCount())
                    .append(" shutdown=").append(pool.isShutdown()).append('\n');
        }
        return builder.toString();
    }

    private static List<String> names(Map<String, ThreadPoolExecutor> pools) {
        // Sorted so consecutive dumps stay diffable.
        List<String> names = new ArrayList<>(pools.keySet());
        names.sort(null);
        return names;
    }
}
