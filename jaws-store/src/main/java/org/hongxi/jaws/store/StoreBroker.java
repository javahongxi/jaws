package org.hongxi.jaws.store;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.config.ServiceConfig;
import org.hongxi.jaws.serialization.FastJson2Serialization;
import org.hongxi.jaws.serialization.ObjectInput;
import org.hongxi.jaws.serialization.ObjectOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Assembles the storage engine and exposes it over the jaws protocol —
 * the store's broker side. Two deployment shapes:
 * direct-connect (no registry, single instance) or registry-registered
 * multi-master sharding — each instance owns an independent CommitLog and
 * a stable brokerName; there is no replication between instances.
 *
 * <p>Alongside the log it hosts {@link ConsumerOffsetStore} and
 * {@link ConsumerLeaseStore}: a group's consumption progress and its exclusive
 * per-queue consumer lease both live on the broker that owns the queue rather
 * than inside one client instance. The lease is what enforces Exclusive — a pull
 * or commit from a consumer that does not hold it is refused (see
 * {@link StoreService#pullAsync}).
 *
 * <p>Threading: puts run inline on the shared RPC dispatch pool — jaws-store keeps a
 * single pool rather than splitting read from write. RocketMQ does split them (a
 * dedicated {@code sendMessageThreadPool} apart from {@code pullMessageThreadPool}, among
 * ~14 request-type pools) so a write burst cannot park the threads that serve reads; at
 * this module's single-master demo scale that isolation buys no throughput, so it is
 * documented rather than implemented.
 *
 * <p>Typical scenario: embedded in a demo main or a test to run a real
 * broker on a local port, with StoreProducer/StoreConsumer on the other end.
 */
public class StoreBroker {

    private static final Logger log = LoggerFactory.getLogger(StoreBroker.class);

    public static final String GROUP = "store";
    public static final String VERSION = "1.0";

    private final MessageStore messageStore;
    private final ConsumerOffsetStore offsetStore;
    private final ConsumerLeaseStore leaseStore;
    private final ServiceConfig<StoreService> serviceConfig;
    private final String serialization;
    private final String brokerName;
    private final int port;

    public StoreBroker(StoreConfig storeConfig, int port) {
        this(storeConfig, port, "fastjson2");
    }

    public StoreBroker(StoreConfig storeConfig, int port, String serialization) {
        this(storeConfig, port, serialization, null);
    }

    /** Registry mode: export and register to the given registry center. */
    public StoreBroker(StoreConfig storeConfig, int port, String serialization, RegistryConfig registryConfig) {
        this.messageStore = new MessageStore(storeConfig);
        this.offsetStore = new ConsumerOffsetStore(storeConfig);
        this.leaseStore = new ConsumerLeaseStore(storeConfig);
        this.serialization = serialization;
        this.brokerName = storeConfig.getBrokerName();
        this.port = port;

        ProtocolConfig protocolConfig = new ProtocolConfig();
        protocolConfig.setName(JawsConstants.PROTOCOL_JAWS);
        protocolConfig.setId(protocolConfig.getName());
        protocolConfig.setTransportFactory("netty");
        protocolConfig.setSerialization(serialization);
        protocolConfig.setPort(port);
        // A storage broker lives on bursts, so the dispatch pool is pre-started to its full
        // size (min=max=200): the first wave lands on existing threads instead of paying
        // thread-spawn cost mid-burst — the cold-start fix documented in store.md §8.
        // workerQueueSize is an admission allowance here, not a queue length: the eager pool
        // queues into an unbounded LinkedTransferQueue and gates on the number of submitted
        // tasks (maxSubmittedTasks = maxWorkerThreads + workerQueueSize), so this line buys a
        // 2000 in-flight budget. Size it against the sum of the callers' inflight windows
        // (StoreProducer defaults to 512 per reference, so ~4 references fit), not against
        // RocketMQ's sendThreadPoolQueueCapacity=10000 — RocketMQ affords that depth only with
        // separate send/pull pools plus a queue-head wait-time reject (BrokerFastFailure,
        // 200ms); jaws-store shares one pool and has no such sweep, so a deeper gate would
        // mostly trade fast 40002s for reads queued behind a write burst. A/B measured in
        // store-benchmark.md §12. Puts run inline here; see the class Javadoc for why
        // jaws-store keeps one shared pool instead of RocketMQ's read/write split.
        protocolConfig.setWorkerQueueSize(1800);
        protocolConfig.setMinWorkerThreads(200);
        // The provider-side async guard (DefaultProvider's orTimeout) defaults
        // to 1000ms, far below the long-poll hold (15s) and its 5s scan
        // fallback, so every suspended pull would surface as a 40003 provider
        // timeout. Bound it above the worst-case hold yet below the consumer's
        // 30s RPC budget: a genuinely stuck pull then reports a clean provider
        // timeout instead of racing the client's own deadline.
        protocolConfig.setParameter(UrlParam.Transport.REQUEST_TIMEOUT.getName(), "25000");

        serviceConfig = new ServiceConfig<>();
        serviceConfig.setRef(new StoreServiceImpl());
        serviceConfig.setApplication("jaws-store");
        serviceConfig.setModule("store");
        serviceConfig.setInterface(StoreService.class);
        serviceConfig.setGroup(GROUP);
        serviceConfig.setVersion(VERSION);
        serviceConfig.setProtocol(protocolConfig);
        if (registryConfig != null) {
            serviceConfig.setRegistries(List.of(registryConfig));
        }
    }

    public void start() throws IOException {
        messageStore.start();
        offsetStore.start();
        leaseStore.start();
        warmUpSerialization();
        serviceConfig.export();
        log.info("StoreBroker listening on port {}", port);
    }

    /**
     * Round-trip every wire POJO once before accepting traffic. The first
     * JSONB call triggers fastjson2's static initialization plus reader and
     * writer construction; under a cold burst all business threads pile up
     * on that class-init monitor at once and the pool exhausts before a
     * single request completes. Paying that cost here keeps it single-threaded.
     */
    private void warmUpSerialization() throws IOException {
        if (!"fastjson2".equals(serialization)) {
            return;
        }
        FastJson2Serialization codec = new FastJson2Serialization();
        Object[] samples = {
                StoreMessage.of("warmup", 0, "warmup"),
                new PutResult(PutStatus.PUT_OK, 0, 0),
                new PullResult(PullStatus.FOUND, 0, 0, 0),
                new MessageView(),
                new BrokerInfo("warmup"),
                OffsetResult.found(0),
                LeaseResult.granted()
        };
        for (Object sample : samples) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutput output = codec.serialize(bytes)) {
                output.writeObject(sample);
            }
            try (ObjectInput input = codec.deserialize(new ByteArrayInputStream(bytes.toByteArray()))) {
                input.readObject(sample.getClass());
            } catch (ClassNotFoundException e) {
                throw new IOException("Serialization warm-up failed for " + sample.getClass(), e);
            }
        }
        log.info("Serialization warmed up for {} wire types", samples.length);
    }

    public void shutdown() {
        // Release suspended long polls before the graceful drain: a held pull
        // outlives its client by design (up to the 15s hold window) and a closed
        // channel never completes it server-side, so without this the drain in
        // unexport always burns its full 10s timeout waiting on a request whose
        // peer is long gone.
        messageStore.releaseHeldPulls();
        serviceConfig.unexport();
        leaseStore.shutdown();
        offsetStore.shutdown();
        messageStore.shutdown();
    }

    public MessageStore getMessageStore() {
        return messageStore;
    }

    public ConsumerOffsetStore getOffsetStore() {
        return offsetStore;
    }

    public ConsumerLeaseStore getLeaseStore() {
        return leaseStore;
    }

    public int getPort() {
        return port;
    }

    private class StoreServiceImpl implements StoreService {

        @Override
        public CompletableFuture<PutResult> putAsync(StoreMessage message) {
            // Runs inline on the dispatch worker: the append is a lock-serialized memcpy and
            // the engine already returns a future (SYNC_FLUSH completes it on the flush thread),
            // so a second pool hop would add latency without adding throughput. See the
            // class-level note on why jaws-store does not split read/write pools as RocketMQ does.
            return messageStore.putMessageAsync(message);
        }

        @Override
        public CompletableFuture<List<PutResult>> putBatchAsync(List<StoreMessage> messages) {
            return messageStore.putMessagesAsync(messages);
        }

        @Override
        public CompletableFuture<PullResult> pullAsync(String group, String consumerId, String topic, int queueId,
                                                       long offset, int maxCount, long suspendTimeoutMillis,
                                                       boolean exclusive, long[] tagsCodes) {
            // Lease fence ahead of the log walk, and only for ordered consumption:
            // an exclusive caller that does not hold this queue (never attached, or
            // superseded) is turned away with NOT_LEASED, and the request is never
            // suspended, so a rejected pump costs nothing. A concurrent caller
            // (exclusive clear) skips the fence entirely — served like RocketMQ's
            // concurrent consumption, where no server-side owner gates the read.
            if (exclusive && !leaseStore.isHeld(group, topic, queueId, consumerId)) {
                return CompletableFuture.completedFuture(new PullResult(PullStatus.NOT_LEASED, offset, 0, 0));
            }
            // tagsCodes is the pushed-down subscription filter (null = match-all);
            // the engine coarse-filters at the ConsumeQueue layer, never on tag text.
            return messageStore.getMessageAsync(topic, queueId, offset, maxCount, suspendTimeoutMillis, tagsCodes);
        }

        @Override
        public CompletableFuture<LeaseResult> claimLeaseAsync(String group, String topic, int queueId,
                                                             String consumerId, long leaseMillis) {
            return CompletableFuture.completedFuture(leaseStore.claim(group, topic, queueId, consumerId, leaseMillis));
        }

        @Override
        public CompletableFuture<LeaseResult> renewLeaseAsync(String group, String topic, int queueId, String consumerId) {
            return CompletableFuture.completedFuture(leaseStore.renew(group, topic, queueId, consumerId));
        }

        @Override
        public CompletableFuture<Boolean> releaseLeaseAsync(String group, String topic, int queueId, String consumerId) {
            return CompletableFuture.completedFuture(leaseStore.release(group, topic, queueId, consumerId));
        }

        @Override
        public CompletableFuture<BrokerInfo> brokerInfoAsync() {
            return CompletableFuture.completedFuture(new BrokerInfo(brokerName));
        }

        @Override
        public CompletableFuture<OffsetResult> queryOffsetAsync(String group, String topic, int queueId) {
            // One map read, no log walk: answer inline rather than park a worker.
            Long offset = offsetStore.queryOffset(group, topic, queueId);
            return CompletableFuture.completedFuture(offset == null
                    ? OffsetResult.notFound() : OffsetResult.found(offset));
        }

        @Override
        public CompletableFuture<OffsetResult> commitOffsetAsync(String group, String consumerId, String topic,
                                                                int queueId, long offset, boolean increaseOnly,
                                                                boolean exclusive) {
            // Lease fence, and only for ordered consumption: an exclusive caller
            // outside the lease cannot move the group, so report the authoritative
            // offset unchanged and a superseded holder never advances past where the
            // current one stands; absence stays absence. A concurrent caller
            // (exclusive clear) commits freely — the offset stays monotonic through
            // increaseOnly, and at-least-once reads make a shared progress the group
            // as a whole reached, not one holder's private position.
            if (exclusive && !leaseStore.isHeld(group, topic, queueId, consumerId)) {
                Long current = offsetStore.queryOffset(group, topic, queueId);
                return CompletableFuture.completedFuture(
                        current == null ? OffsetResult.notFound() : OffsetResult.found(current));
            }
            long authoritative = offsetStore.updateOffset(group, topic, queueId, offset, increaseOnly);
            return CompletableFuture.completedFuture(OffsetResult.found(authoritative));
        }

        @Override
        public CompletableFuture<Long> maxOffsetAsync(String topic, int queueId) {
            // One concurrent-map read plus a volatile position; like the offset
            // queries it never touches the commit log, so it answers inline.
            return CompletableFuture.completedFuture(messageStore.getMaxOffsetInQueue(topic, queueId));
        }
    }
}