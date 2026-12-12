package org.hongxi.jaws.sample.benchmark;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.threadpool.ThreadPool;
import org.hongxi.jaws.common.threadpool.AbortPolicyWithStats;
import org.hongxi.jaws.common.threadpool.DefaultThreadFactory;
import org.hongxi.jaws.common.threadpool.EagerThreadPoolExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Runs the dubbo provider's business pool on the jaws {@link EagerThreadPoolExecutor},
 * registered as the {@code jaws} extension of dubbo's {@code threadpool} SPI so a
 * benchmark can select it with {@code -Dthreadpool=jaws}.
 *
 * <p>Both pools expand threads before queueing, but they differ in admission:
 * dubbo's own {@code eager} pool hands off through a bounded {@code TaskQueue}
 * (capacity 1 when {@code queues} is 0) and rejects once that queue fills, while
 * the jaws pool queues into an unbounded queue and gates on the number of
 * submitted tasks instead ({@code maxSubmittedTasks = max + queueCapacity}).
 *
 * <p>URL parameters reuse dubbo's keys: {@code threads} (max), {@code corethreads}
 * (min, defaults to jaws' 20), {@code queues} (queue capacity) and
 * {@code threadname}.
 */
public class JawsThreadPool implements ThreadPool {

    private static final String THREAD_NAME_KEY = "threadname";
    private static final String CORE_THREADS_KEY = "corethreads";
    private static final String THREADS_KEY = "threads";
    private static final String QUEUES_KEY = "queues";

    @Override
    public Executor getExecutor(URL url) {
        String name = url.getParameter(THREAD_NAME_KEY, "Dubbo");
        int cores = url.getParameter(CORE_THREADS_KEY, EagerThreadPoolExecutor.DEFAULT_MIN_THREADS);
        int threads = url.getParameter(THREADS_KEY, EagerThreadPoolExecutor.DEFAULT_MAX_THREADS);
        int queues = url.getParameter(QUEUES_KEY, 0);

        EagerThreadPoolExecutor executor = new EagerThreadPoolExecutor(
                cores,
                threads,
                EagerThreadPoolExecutor.DEFAULT_KEEPALIVE_MILLIS,
                TimeUnit.MILLISECONDS,
                queues,
                new DefaultThreadFactory(name, true),
                new AbortPolicyWithStats(name));
        executor.prestartAllCoreThreads();
        return executor;
    }
}
