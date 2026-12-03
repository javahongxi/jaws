package org.hongxi.jaws.store.client;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.ReferenceConfig;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.store.PutResult;
import org.hongxi.jaws.store.StoreBroker;
import org.hongxi.jaws.store.StoreMessage;
import org.hongxi.jaws.store.StoreService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Thin producer over the jaws reference proxy. The wire call is always
 * async; the three send semantics are client-side sugar:
 * sync = future.get with timeout, async = the future itself, oneway = fire
 * and forget with a failure log.
 *
 * <p>An inflight semaphore caps concurrent wire calls: without it a tight
 * async loop outruns the broker's bounded business pool, whose fail-fast
 * rejections then trip the client-side error fusing. Blocking on a full
 * window is the backpressure RocketMQ's async path gets from its own
 * semaphore-plus-retry machinery, reduced to its simplest form here.
 *
 * <p>Deliberately absent vs RocketMQ producer: autoBatch, compression and
 * MQFaultStrategy — cost-amortization knobs discussed in doc/mq stay
 * article-level knowledge, not code here.
 *
 * <p>Multi-master mode: construct with a registry center instead of a directUrl;
 * the jaws cluster load-balances puts across all registered brokers, on a
 * failfast policy — a put is not idempotent, so the default failover would
 * duplicate a timed-out message on a second broker. Plain
 * sends promise no cross-broker order; for ordered sends pass
 * loadBalance=consistentHash, which pins one (topic, queueId) to one broker
 * via StoreMessage.toString().
 *
 * <p>Ordered sending — within one queue, the offset is handed out inside CommitLog's
 * global putMessageLock, so offset order equals physical append order. That is append
 * order, not send order: concurrent puts race the same lock, so their queue order can
 * differ from the call order — only a single-threaded serial {@link #sendSync} (send the
 * next once the previous returns) makes the two coincide.
 */
public class StoreProducer {

    private static final Logger log = LoggerFactory.getLogger(StoreProducer.class);

    /** Default cap on concurrent wire calls (inflight window). */
    public static final int DEFAULT_MAX_INFLIGHT = 512;

    private final ReferenceConfig<StoreService> referenceConfig;
    private final StoreService storeService;
    private final int requestTimeout;
    private final Semaphore inflight;

    public StoreProducer(String directUrl) {
        this(directUrl, "fastjson2", 3000);
    }

    public StoreProducer(String directUrl, String serialization, int requestTimeout) {
        this(directUrl, serialization, requestTimeout, DEFAULT_MAX_INFLIGHT);
    }

    public StoreProducer(String directUrl, String serialization, int requestTimeout, int maxInflight) {
        this.requestTimeout = requestTimeout;
        this.inflight = new Semaphore(maxInflight);
        referenceConfig = baseReference(serialization, requestTimeout);
        referenceConfig.setDirectUrl(directUrl);
        storeService = referenceConfig.getRef();
    }

    public StoreProducer(RegistryConfig registryConfig) {
        this(registryConfig, "fastjson2", 3000, DEFAULT_MAX_INFLIGHT, null);
    }

    /**
     * Registry mode. check=false lets the producer start before any broker
     * registers; loadBalance may be null (framework default) or e.g.
     * "consistentHash" for ordered sends.
     */
    public StoreProducer(RegistryConfig registryConfig, String serialization,
                         int requestTimeout, int maxInflight, String loadBalance) {
        this.requestTimeout = requestTimeout;
        this.inflight = new Semaphore(maxInflight);
        referenceConfig = baseReference(serialization, requestTimeout);
        referenceConfig.setRegistries(List.of(registryConfig));
        referenceConfig.setCheck(false);
        // Failfast rather than the default failover: a put is not idempotent,
        // so retrying a timeout would duplicate the message on another broker.
        referenceConfig.setRetryPolicy("failfast");
        if (loadBalance != null) {
            referenceConfig.setLoadBalance(loadBalance);
        }
        storeService = referenceConfig.getRef();
    }

    private static ReferenceConfig<StoreService> baseReference(String serialization, int requestTimeout) {
        ProtocolConfig protocolConfig = new ProtocolConfig();
        protocolConfig.setName(JawsConstants.PROTOCOL_JAWS);
        protocolConfig.setId(protocolConfig.getName());
        protocolConfig.setTransportFactory("netty");
        protocolConfig.setSerialization(serialization);

        ReferenceConfig<StoreService> reference = new ReferenceConfig<>();
        reference.setInterface(StoreService.class);
        reference.setApplication("jaws-store-producer");
        reference.setModule("store");
        reference.setGroup(StoreBroker.GROUP);
        reference.setVersion(StoreBroker.VERSION);
        reference.setRequestTimeout(requestTimeout);
        reference.setProtocol(protocolConfig);
        return reference;
    }

    /** Block until the durability barrier completes or the timeout fires. */
    public PutResult sendSync(StoreMessage message) {
        acquireInflight();
        try {
            return storeService.putAsync(message).get(requestTimeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Send interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Send failed: " + e.getMessage(), e);
        } finally {
            inflight.release();
        }
    }

    public CompletableFuture<PutResult> sendAsync(StoreMessage message) {
        acquireInflight();
        try {
            return storeService.putAsync(message).whenComplete((r, t) -> inflight.release());
        } catch (RuntimeException e) {
            inflight.release();
            throw e;
        }
    }

    /**
     * Append a batch under one wire call; blocks until every record clears its
     * durability barrier (or the batch times out). Results come back in input
     * order. The batch consumes a single inflight permit — backpressure is
     * counted per wire call, not per message, matching the RPC it maps to.
     */
    public List<PutResult> sendBatchSync(List<StoreMessage> messages) {
        acquireInflight();
        try {
            return storeService.putBatchAsync(messages).get(requestTimeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Batch send interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Batch send failed: " + e.getMessage(), e);
        } finally {
            inflight.release();
        }
    }

    public CompletableFuture<List<PutResult>> sendBatchAsync(List<StoreMessage> messages) {
        acquireInflight();
        try {
            return storeService.putBatchAsync(messages).whenComplete((r, t) -> inflight.release());
        } catch (RuntimeException e) {
            inflight.release();
            throw e;
        }
    }

    /** Fire and forget; failures are logged, never propagated. */
    public void sendOneway(StoreMessage message) {
        acquireInflight();
        try {
            storeService.putAsync(message).whenComplete((result, ex) -> {
                inflight.release();
                if (ex != null) {
                    log.warn("Oneway send failed", ex);
                } else if (!result.isOk()) {
                    log.warn("Oneway send rejected: {}", result.getStatus());
                }
            });
        } catch (RuntimeException e) {
            inflight.release();
            throw e;
        }
    }

    private void acquireInflight() {
        try {
            inflight.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Send interrupted while waiting for inflight window", e);
        }
    }

    public void shutdown() {
        referenceConfig.destroy();
    }
}