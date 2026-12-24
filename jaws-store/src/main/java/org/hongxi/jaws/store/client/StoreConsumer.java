package org.hongxi.jaws.store.client;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.ReferenceConfig;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.rpc.Reference;
import org.hongxi.jaws.exception.JawsAbstractException;
import org.hongxi.jaws.store.BrokerInfo;
import org.hongxi.jaws.store.LeaseResult;
import org.hongxi.jaws.store.MessageView;
import org.hongxi.jaws.store.OffsetResult;
import org.hongxi.jaws.store.PullResult;
import org.hongxi.jaws.store.StoreBroker;
import org.hongxi.jaws.store.StoreService;
import org.hongxi.jaws.store.TagCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thin push-style consumer built on a self-driving pull pump: each pull's
 * callback re-arms the next pull (pullInterval=0), so consumption speed
 * adaptively catches up with production speed and long polling keeps idle
 * cost near zero.
 *
 * <p>Multi-master mode: one connection and one pump per (broker, queue).
 * Brokers come either from a comma-separated directUrl list or from registry
 * discovery (refreshed every 5s); each broker reports its stable brokerName
 * via brokerInfoAsync and keeps its own group@topic@queueId progress, so the
 * same queue name on different brokers never shares an offset. A broker going
 * away stops its pumps; its offsets stay on that broker for its return.
 *
 * <p>Two consumption modes, one code path. By default the consumer is a
 * RocketMQ-style CLUSTERING consumer: instances divide the group's queues among
 * themselves with no coordinator, and a queue is read by whoever the local split
 * names for it. This is at-least-once — during a rebalance convergence window two
 * instances whose views disagree can both read one queue, exactly as RocketMQ's
 * client tolerates, and the broker happily serves both. No lease is claimed, renewed
 * or released, and pulls and commits carry {@code exclusive=false} so the broker
 * skips its fence; the price of the shape is that the server enforces no single
 * reader, only the (eventually consistent) client split does.
 *
 * <p>{@link #setOrderly(boolean) orderly} turns on the second mode: the Pulsar-style
 * Exclusive shape, enforced on the broker rather than left to convention. Each
 * instance claims a lease on the queues its assignment gives it, and a queue already
 * held by another live consumer is refused — pulls and commits then carry
 * {@code exclusive=true} and the broker answers a non-holder with {@code NOT_LEASED},
 * so an ordered consumer never receives a duplicate stream and a partitioned zombie
 * can never advance the group after handover. The claim is kept alive by a renew
 * ticker (every third of the lease) and handed back on shutdown; a crashed or
 * partitioned instance stops renewing, and once its lease lapses another can claim it.
 *
 * <p>Which queues each instance takes is decided locally by {@code StoreAssignor} and
 * reconciled on a timer in both modes: the group's live members (listed by
 * {@code PeerDirectory}) and the full {@code brokerName/topic/queueId} set are sorted,
 * so every instance computes the same disjoint split without anyone handing it out.
 * {@link #rebalance()} re-runs that split on the pump executor, takes what it gives
 * this instance and does not yet hold, and gives up what it took away, so the group
 * converges when an instance joins or leaves with no coordinator. What a crashed
 * member costs differs by mode, and it is the reason the lease is opt-in: on the
 * concurrent path a dead member's queues go unowned only until the roster notices its
 * departure and one reconcile pass names a new owner (no lease to wait out), whereas
 * the ordered path adds the still-running lease on top — at the defaults (30s lease,
 * 5s ticks) on the order of half a minute before another can claim, because a denial
 * carries no deadline to retry against and shortening the window means shortening the
 * lease rather than polling harder. A graceful {@link #shutdown()} on the ordered path
 * pays none of it, since it lands its tail and hands the queues back in one round trip.
 *
 * <p>Two prerequisites the caller owns, both because there is no coordinator to notice a
 * violation: every instance of a group must declare exactly the same {@code (topic, queueId)}
 * subscriptions (each builds its own {@code mqAll}, and a split over two different queue sets
 * is not one split), and every instance must set the same {@code orderly} — a concurrent member
 * carries {@code exclusive=false} and so bypasses the very fence that keeps its ordered peers'
 * queues single-read, collapsing the ordering guarantee for the whole group. RocketMQ's 4.x
 * client states the first rule; nothing here enforces either.
 *
 * <p>Progress lives on the broker, not here. On attach the consumer reads the
 * group's stored offset from that broker and treats it as authoritative; every
 * successful batch commits it back with increaseOnly. A graceful {@link #shutdown()} drains
 * whatever the listener has already seen before handing the leases back, since the broker
 * fences a commit from a caller outside the lease and would otherwise drop that tail silently.
 * Nothing is persisted
 * locally: {@code subscription.pullOffset} is the only in-process copy, so a
 * restart, a rebuilt container or a fresh process all start from the same
 * server-side position. RocketMQ's client does keep an offset table in memory
 * because its commits are batched every 5s; this consumer commits per batch, so
 * a local copy would only be a second answer to "where is this group".
 *
 * <p>A queue the group has never committed to starts at the broker's tail
 * (maxOffsetAsync), the way RocketMQ's CONSUME_FROM_LAST_OFFSET skips a new
 * group's backlog; there is no first-offset or timestamp reset here. An offset
 * that cannot be read leaves the broker unattached — retried on a later discovery
 * round — rather than starting from a guessed position.
 *
 * <p>Flow control: when dispatched-but-unconsumed messages reach
 * pullThresholdForQueue the pump pauses briefly — the consumer's own
 * backpressure gate, so broker speed never floods the listener.
 *
 * <p>Ordering: one queue keeps at most a single pull in flight (the next is armed only
 * after the current result is handled), so batches enter the listener-dispatch pool in
 * offset order. Under the default multi-thread pool those batches can still run
 * concurrently and land out of order; {@link #setOrderly(boolean) orderly} both pins the
 * pool to one thread — so a queue's batches are delivered to the listener in offset
 * order — and turns on the broker-side lease that guarantees only this instance reads
 * that queue, which is what makes per-instance order the group's order. A concurrent
 * consumer keeps the in-order single-pull shape per owner but may share a queue with a
 * peer during convergence, so it makes no global ordering promise. Either way this is
 * delivery order only — a throwing listener is logged, not retried in place, so there is
 * no delivery-on-success ordering (RocketMQ's MessageListenerOrderly).
 *
 * <p>Deliberately absent vs RocketMQ consumer: ProcessQueue sliding-window reorder,
 * retry topic/DLQ, and the stop-everything pause of an Eager rebalance — a reconcile pass
 * touches only the queues whose ownership actually moved, the rest keep pumping.
 */
public class StoreConsumer {

    private static final Logger log = LoggerFactory.getLogger(StoreConsumer.class);

    /**
     * Interval between the ticks that keep this instance's view of the group current: broker
     * discovery, member discovery, and the reconcile pass that reads both. One cadence for all
     * three because a pass costs nothing while nothing moved — it asks no RPC for a queue this
     * instance already holds — so a shorter one would only add round trips to a settled group.
     */
    private static final long DISCOVERY_REFRESH_INTERVAL_SECONDS = 5;

    /**
     * Hold requested from the broker on an empty pull, mirroring RocketMQ's
     * BROKER_SUSPEND_MAX_TIME_MILLIS (15s). RocketMQ lets the client pick this;
     * the broker honors the requested value as-is.
     */
    private static final long BROKER_SUSPEND_MAX_TIME_MILLIS = 15_000;

    /**
     * RPC budget for a held pull, mirroring RocketMQ's
     * CONSUMER_TIMEOUT_MILLIS_WHEN_SUSPEND (30s, exactly 2x the hold).
     */
    private static final long CONSUMER_TIMEOUT_MILLIS_WHEN_SUSPEND = 30_000;

    /**
     * Round gap used only in short-polling mode (suspendTimeoutMillis <= 0) after an
     * empty pull. Mirrors RocketMQ's PULL_TIME_DELAY_MILLS_WHEN_SUSPEND (1s): the next
     * pump is scheduled on the pump executor, never a blocking Thread.sleep.
     */
    private static final long SHORT_POLLING_INTERVAL_MILLIS = 1_000;

    /** Default size of the listener-dispatch pool. */
    private static final int DEFAULT_CONSUME_THREADS = 2;

    /**
     * Budget for each offset query issued before a broker's pumps start. A round
     * goes out concurrently, so this bounds one round trip rather than one per
     * queue; on expiry the broker is left unattached instead of starting from a
     * guessed position.
     */
    private static final long OFFSET_QUERY_TIMEOUT_MILLIS = 3_000;

    /**
     * Budget for the trailing offset commit a graceful shutdown still owes the broker.
     * Same order as the lease hand-back's own wait, because both bound one round trip on a
     * reachable local broker; expiry is reported, never retried forever.
     */
    private static final long OFFSET_COMMIT_DRAIN_TIMEOUT_MILLIS = 2_000;

    private final String directUrls;
    private final RegistryConfig registryConfig;
    private final String serialization;
    private final String consumerGroup;
    private final Map<String, Template> templates = new ConcurrentHashMap<>();
    private final Map<String, BrokerConnection> brokers = new ConcurrentHashMap<>();
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();

    /** This instance's identity in the group; the lease is granted to it. Distinct
     * per process by default, overridable so an operator can name a consumer. */
    private volatile String consumerId = defaultConsumerId();

    /**
     * Membership channel of the group, present only in registry mode: it publishes
     * this instance and lists the live peers. In direct mode there is no registry to
     * ask, so the group stays one instance and {@link #currentMembers()} answers with
     * this consumer alone.
     */
    private PeerDirectory peerDirectory;

    /** This instance's view of the group's live consumer ids, refreshed by {@link #refreshPeers()}. */
    private volatile List<String> cidAll = List.of();

    /** How long a claimed lease lasts before it must be renewed; the renew ticker
     * runs at a third of this so three ticks can be missed before the queue frees. */
    private long consumerLeaseMillis = 30_000;

    private int pullBatchSize = 32;
    private int pullThresholdForQueue = 1000;
    private long suspendTimeoutMillis = BROKER_SUSPEND_MAX_TIME_MILLIS;
    private long shortPollingIntervalMillis = SHORT_POLLING_INTERVAL_MILLIS;
    private int consumeThreadCount = DEFAULT_CONSUME_THREADS;
    /** Ordered consumption: when true the listener-dispatch pool is pinned to a single
     * thread, so one queue's batches reach the listener in offset order (see class doc). */
    private boolean orderly;

    private ReferenceConfig<StoreService> discoveryReference;
    private ScheduledExecutorService pumpExecutor;
    private ExecutorService consumeExecutor;
    private volatile boolean stopped;

    /** A subscription as declared by the user, expanded per broker at runtime. */
    private record Template(String topic, int queueId, MessageListener listener,
                           long[] tagsCodes, Set<String> tags) {
    }

    /** A parsed subscription expression: match-all when both are null. */
    private record SubscriptionFilter(long[] tagsCodes, Set<String> tags) {
    }

    private record BrokerConnection(String address, ReferenceConfig<StoreService> referenceConfig,
                                    StoreService storeService, String brokerName) {
    }

    private static class Subscription {
        final BrokerConnection broker;
        final String topic;
        final int queueId;
        final MessageListener listener;
        /** Broker coarse-filter set pushed on each pull; null = match-all. */
        final long[] tagsCodes;
        /** Original tag text for the consumer's precise match; null = match-all. */
        final Set<String> tags;
        volatile long pullOffset;
        /**
         * Highest queue offset already handed to the listener — the progress a graceful stop
         * owes the broker. Kept apart from {@code pullOffset} on purpose: that one runs ahead as
         * soon as a pull is answered, so committing it would skip batches the listener never saw
         * (and a listener that threw deliberately leaves its offset where it was).
         */
        volatile long deliveredOffset = -1L;
        /** Offset the broker last acknowledged, taken from its answer rather than from what was asked. */
        volatile long committedOffset = -1L;
        volatile boolean active = true;
        final AtomicInteger cachedCount = new AtomicInteger(0);

        Subscription(BrokerConnection broker, Template template) {
            this.broker = broker;
            this.topic = template.topic();
            this.queueId = template.queueId();
            this.listener = template.listener();
            this.tagsCodes = template.tagsCodes();
            this.tags = template.tags();
        }
    }

    public StoreConsumer(String directUrl, String consumerGroup) {
        this(directUrl, consumerGroup, "fastjson2");
    }

    /** Direct mode; directUrl may list several brokers comma-separated. */
    public StoreConsumer(String directUrl, String consumerGroup, String serialization) {
        this.directUrls = directUrl;
        this.registryConfig = null;
        this.serialization = serialization;
        this.consumerGroup = consumerGroup;
    }

    public StoreConsumer(RegistryConfig registryConfig, String consumerGroup) {
        this(registryConfig, consumerGroup, "fastjson2");
    }

    /** Registry mode: one registry center; brokers are discovered and tracked dynamically. */
    public StoreConsumer(RegistryConfig registryConfig, String consumerGroup, String serialization) {
        this.directUrls = null;
        this.registryConfig = registryConfig;
        this.serialization = serialization;
        this.consumerGroup = consumerGroup;
    }

    /** Static subscription; call before {@link #start()}. Applies to every broker. Matches all tags. */
    public void subscribe(String topic, int queueId, MessageListener listener) {
        subscribe(topic, queueId, "*", listener);
    }

    /**
     * Subscribe with a tag expression: {@code "*"} matches everything, otherwise a
     * {@code ||}-separated set ({@code "orderA||orderB"}) matched against each message's
     * single tag. The set is hashed once here into a {@code tagsCode} array the broker
     * coarse-filters on, and kept as text for this consumer's precise match — mirroring
     * RocketMQ's two-stage filter. Messages carrying no tag match only {@code "*"}.
     */
    public void subscribe(String topic, int queueId, String subExpression, MessageListener listener) {
        SubscriptionFilter filter = parseFilter(topic, subExpression);
        templates.put(topic + "@" + queueId,
                new Template(topic, queueId, listener, filter.tagsCodes(), filter.tags()));
    }

    private static SubscriptionFilter parseFilter(String topic, String subExpression) {
        if (subExpression == null || subExpression.trim().isEmpty() || "*".equals(subExpression.trim())) {
            return new SubscriptionFilter(null, null);
        }
        Set<String> tags = new HashSet<>();
        for (String part : subExpression.split("\\|\\|")) {
            String tag = part.trim();
            if (!tag.isEmpty()) {
                tags.add(tag);
            }
        }
        if (tags.isEmpty()) {
            return new SubscriptionFilter(null, null);
        }
        long[] codes = new long[tags.size()];
        int i = 0;
        for (String tag : tags) {
            codes[i++] = TagCode.of(topic, tag);
        }
        return new SubscriptionFilter(codes, tags);
    }

    /**
     * Consumer-side precise match (RocketMQ's second filter stage): the broker returned
     * these on hash match, so re-check each message's original tag against the
     * subscription's text set to drop the rare hash collisions.
     */
    private static List<MessageView> preciseFilter(List<MessageView> messages, Set<String> tags) {
        List<MessageView> matched = new ArrayList<>(messages.size());
        for (MessageView view : messages) {
            if (view.getTags() != null && tags.contains(view.getTags())) {
                matched.add(view);
            }
        }
        return matched;
    }

    public void start() {
        ThreadFactory pumpFactory = r -> {
            Thread t = new Thread(r, "StoreConsumerPump");
            t.setDaemon(true);
            return t;
        };
        ThreadFactory consumeFactory = r -> {
            Thread t = new Thread(r, "StoreConsumerWorker");
            t.setDaemon(true);
            return t;
        };
        pumpExecutor = Executors.newScheduledThreadPool(1, pumpFactory);
        int consumeThreads = orderly ? 1 : Math.max(1, consumeThreadCount);
        consumeExecutor = Executors.newFixedThreadPool(consumeThreads, consumeFactory);
        if (registryConfig == null) {
            for (String address : directUrls.split(",")) {
                addBroker(address.trim());
            }
        } else {
            discoveryReference = baseReference();
            discoveryReference.setRegistries(List.of(registryConfig));
            discoveryReference.setCheck(false);
            // init the directory; the proxy itself is never called — pulls go
            // through the per-broker direct references
            discoveryReference.getRef();
            // Publish this instance and keep its view of the group current on the same
            // tick as broker discovery; both feed the rebalance decision, which runs on
            // this single-threaded executor and therefore needs no locking against pumps.
            peerDirectory = new PeerDirectory(registryConfig, consumerGroup, consumerId);
            // Push leg: a member join/leave from the center schedules a refresh immediately,
            // so the roster moves without waiting out the 5s tick, collapsing the member-change
            // segment of the crash-takeover window. The callback runs on the center's push
            // thread, so it only hands off to the pump executor: refreshPeers keeps its
            // "serialized with the pumps" invariant (store.md §7.4) and the tick stays as the
            // fallback for any event the center drops.
            peerDirectory.start(this::onPeersPushed);
            refreshPeers();
            pumpExecutor.scheduleAtFixedRate(this::refreshBrokers, 0,
                    DISCOVERY_REFRESH_INTERVAL_SECONDS, TimeUnit.SECONDS);
            pumpExecutor.scheduleAtFixedRate(this::refreshPeers, DISCOVERY_REFRESH_INTERVAL_SECONDS,
                    DISCOVERY_REFRESH_INTERVAL_SECONDS, TimeUnit.SECONDS);
            // Reconcile on the same cadence as the two views it reads. A member coming or
            // going triggers a pass outright (see refreshPeers), so the tick is left to cover
            // what no event announces: a crashed peer's lease lapsing quietly.
            pumpExecutor.scheduleAtFixedRate(this::rebalance, DISCOVERY_REFRESH_INTERVAL_SECONDS,
                    DISCOVERY_REFRESH_INTERVAL_SECONDS, TimeUnit.SECONDS);
        }
        // Keep every claimed lease alive — ordered consumption only. A concurrent
        // consumer claims nothing, so it has nothing to renew and this ticker would
        // only cost round trips. Dispatched on the pump executor like the pumps
        // themselves, and non-blocking (fire-and-forget), so it never stalls a re-arm;
        // a renewal that lands after the lease lapsed simply reports denial and the
        // next pull drives the real re-claim-or-stand-down decision.
        if (orderly) {
            long renewInterval = Math.max(1000, consumerLeaseMillis / 3);
            pumpExecutor.scheduleAtFixedRate(this::renewLeases, renewInterval, renewInterval, TimeUnit.MILLISECONDS);
        }
        log.info("StoreConsumer started (consumerId={}, consumeThreads={}), {} template(s), mode={}",
                consumerId, consumeThreads, templates.size(), registryConfig == null ? "direct" : "registry");
    }

    private ReferenceConfig<StoreService> baseReference() {
        ProtocolConfig protocolConfig = new ProtocolConfig();
        protocolConfig.setName(JawsConstants.PROTOCOL_JAWS);
        protocolConfig.setId(protocolConfig.getName());
        protocolConfig.setTransportFactory("netty");
        protocolConfig.setSerialization(serialization);

        ReferenceConfig<StoreService> reference = new ReferenceConfig<>();
        reference.setInterface(StoreService.class);
        reference.setApplication("jaws-store-consumer");
        reference.setModule("store");
        reference.setGroup(StoreBroker.GROUP);
        reference.setVersion(StoreBroker.VERSION);
        // The RPC timeout must outlive the broker-side hold (plus its periodic
        // scan fallback), otherwise every idle long poll surfaces as a client
        // timeout. RocketMQ keeps these as a fixed 15s/30s pair; keep the same
        // 2x margin for a raised hold so the pair can never invert.
        reference.setRequestTimeout((int) Math.max(CONSUMER_TIMEOUT_MILLIS_WHEN_SUSPEND,
                suspendTimeoutMillis * 2));
        reference.setProtocol(protocolConfig);
        return reference;
    }

    /**
     * This instance's slice of every queue on the given brokers. Sorting is the whole
     * protocol (see {@code StoreAssignor}), so the answer turns only on which brokers this
     * instance can see and which members it lists. With no membership channel the group is
     * this instance alone, so the answer is every queue — the pre-rebalance shape.
     */
    private Set<StoreAssignor.QueueRef> allocateOver(Collection<BrokerConnection> visible) {
        List<StoreAssignor.QueueRef> mqAll = new ArrayList<>();
        for (BrokerConnection broker : visible) {
            expandOnto(mqAll, broker.brokerName());
        }
        return StoreAssignor.allocate(consumerId, mqAll, currentMembers());
    }

    /** The templates behind an assignment, narrowed to one broker. */
    private List<Template> templatesOn(Set<StoreAssignor.QueueRef> owned, String brokerName) {
        List<Template> mine = new ArrayList<>();
        for (StoreAssignor.QueueRef queue : owned) {
            if (!queue.brokerName().equals(brokerName)) {
                continue;
            }
            Template template = templates.get(queue.topic() + "@" + queue.queueId());
            if (template != null) {
                mine.add(template);
            }
        }
        return mine;
    }

    /**
     * The queues to take on a broker that is attaching. The split is computed with that
     * broker already among the visible ones, so an attach never hands a peer a queue this
     * instance cannot see, and it never depends on which broker happened to attach first:
     * {@code StoreAssignor}'s answer depends only on the queue and member sets. Joining a
     * broker does extend its topics' flat lists and can move range boundaries; every
     * instance sees the same set and the next reconcile tick settles the reshuffle.
     */
    private List<Template> ownedTemplates(BrokerConnection attaching) {
        List<BrokerConnection> visible = new ArrayList<>(brokers.values());
        visible.add(attaching);
        return templatesOn(allocateOver(visible), attaching.brokerName());
    }

    /** Every subscribed queue of one broker, added to the candidate list. */
    private void expandOnto(List<StoreAssignor.QueueRef> mqAll, String brokerName) {
        for (Template template : templates.values()) {
            mqAll.add(new StoreAssignor.QueueRef(brokerName, template.topic(), template.queueId()));
        }
    }

    /** The key a queue's pump is registered under — the same name its offset lives under. */
    private static String subscriptionKey(String brokerName, String topic, int queueId) {
        return brokerName + "@" + topic + "@" + queueId;
    }

    /** Connect one broker, learn its identity, then take only the queues named for this instance. */
    private void addBroker(String address) {
        if (stopped || brokers.containsKey(address)) {
            return;
        }
        ReferenceConfig<StoreService> reference = baseReference();
        reference.setDirectUrl(address);
        StoreService storeService = reference.getRef();
        String brokerName;
        try {
            BrokerInfo info = storeService.brokerInfoAsync().get(5, TimeUnit.SECONDS);
            brokerName = info.getBrokerName();
        } catch (Exception e) {
            reference.destroy();
            throw new IllegalStateException("Failed to fetch broker identity from " + address, e);
        }
        for (BrokerConnection existing : brokers.values()) {
            if (existing.brokerName().equals(brokerName)) {
                reference.destroy();
                throw new IllegalStateException("Duplicate brokerName '" + brokerName + "' at " + address
                        + " and " + existing.address() + "; multi-master needs distinct names");
            }
        }
        BrokerConnection connection = new BrokerConnection(address, reference, storeService, brokerName);
        List<Template> owned = ownedTemplates(connection);
        Map<String, Long> starts;
        List<Template> claimed;
        try {
            starts = startOffsets(connection, owned);
            // Positions are settled before any pump runs, and only for this instance's
            // share: a queue the assignment gave to a peer is not ours to start anywhere.
            claimed = claimLeases(connection, owned);
        } catch (RuntimeException e) {
            // Half attaching is worse than not attaching: a subscription without a
            // decided position would have to guess one.
            reference.destroy();
            throw e;
        }
        brokers.put(address, connection);
        for (Template template : claimed) {
            Subscription subscription = new Subscription(connection, template);
            subscription.pullOffset = starts.get(template.topic() + "@" + template.queueId());
            subscriptions.put(subscriptionKey(brokerName, template.topic(), template.queueId()), subscription);
            pumpExecutor.execute(() -> pump(subscription));
        }
        if (claimed.isEmpty() && !owned.isEmpty()) {
            // The assignment gave this instance queues here and the broker answered that
            // every one of them is taken: the two views disagree, and a member that
            // silently consumes nothing is the failure this path has to make audible.
            log.warn("Broker {} attached with nothing claimed: all {} assigned queue(s) of group {} are held elsewhere",
                    brokerName, owned.size(), consumerGroup);
        } else {
            log.info("Broker attached: {} ({}), {} of {} assigned queue(s) claimed by this instance",
                    brokerName, address, claimed.size(), owned.size());
        }
    }

    /**
     * Decide where the queues this instance is about to take on one broker start,
     * before any pump runs. Each round goes out in full before any answer is awaited,
     * so a broker costs a round trip per round rather than per queue.
     *
     * <p>A stored offset wins outright — that is where the group stands, whoever
     * wrote it. A queue the group has never committed to is a new group on this
     * broker, and starts at the queue's tail: like RocketMQ's
     * CONSUME_FROM_LAST_OFFSET, it skips a backlog nobody asked it to process
     * rather than replaying history the first time it is seen.
     *
     * @throws IllegalStateException when an answer cannot be read, so the caller
     *         leaves the broker unattached and a later discovery round retries it
     */
    private Map<String, Long> startOffsets(BrokerConnection connection, List<Template> owned) {
        if (owned.isEmpty()) {
            return Map.of();
        }
        Map<String, CompletableFuture<OffsetResult>> queries = new HashMap<>();
        for (Template template : owned) {
            queries.put(template.topic() + "@" + template.queueId(),
                    connection.storeService().queryOffsetAsync(consumerGroup, template.topic(), template.queueId()));
        }
        Map<String, Long> starts = new HashMap<>();
        List<String> fresh = new ArrayList<>();
        for (Map.Entry<String, CompletableFuture<OffsetResult>> entry : queries.entrySet()) {
            OffsetResult result = await(entry.getValue(), "offset query", connection.brokerName(), entry.getKey());
            if (result == null) {
                throw new IllegalStateException("Empty offset answer for " + entry.getKey()
                        + " on " + connection.brokerName());
            }
            if (result.isFound()) {
                starts.put(entry.getKey(), result.getOffset());
            } else {
                fresh.add(entry.getKey());
            }
        }
        if (fresh.isEmpty()) {
            return starts;
        }
        Map<String, CompletableFuture<Long>> tails = new HashMap<>();
        for (String key : fresh) {
            Template template = templates.get(key);
            tails.put(key, connection.storeService().maxOffsetAsync(template.topic(), template.queueId()));
        }
        Map<String, Long> bootstrapped = new HashMap<>();
        for (Map.Entry<String, CompletableFuture<Long>> entry : tails.entrySet()) {
            Long tail = await(entry.getValue(), "max offset query", connection.brokerName(), entry.getKey());
            if (tail == null) {
                throw new IllegalStateException("Empty max offset answer for " + entry.getKey()
                        + " on " + connection.brokerName());
            }
            starts.put(entry.getKey(), tail);
            bootstrapped.put(entry.getKey(), tail);
        }
        log.info("Group {} is new on {}, starting {} queue(s) at the tail: {}",
                consumerGroup, connection.brokerName(), bootstrapped.size(), bootstrapped);
        return starts;
    }

    /** One bounded answer, or an exception naming the queue it belongs to. */
    private <T> T await(CompletableFuture<T> future, String what, String brokerName, String key) {
        try {
            return future.get(OFFSET_QUERY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted on " + what + " for " + key + " on " + brokerName, e);
        } catch (Exception e) {
            throw new IllegalStateException(what + " failed for " + key + " on " + brokerName, e);
        }
    }

    /**
     * Take this broker's lease for the queues the group's assignment names this
     * instance for, and only those — the ordered path's claim step. A concurrent
     * consumer takes every candidate without asking (no lease, no fence), so this
     * method returns them unchanged. Re-claiming a queue this same consumerId already
     * holds is granted (idempotent), so a registry re-attach of a surviving instance
     * does not fight itself.
     *
     * <p>A denial is an ordinary answer where a member list exists to explain it: the
     * queue is a peer's, either rightly (the assignment made it so) or because that
     * peer's view of the group is one refresh behind. This instance skips it and keeps
     * everything it did win, leaving the broker partially attached — the skipped queues
     * are what a later reconcile revisits. Rolling the whole attach back instead would
     * let one contested queue cost the group every queue this instance legitimately
     * holds.
     *
     * <p>With no member list (direct mode) there is nothing to explain a denial by: this
     * instance was assigned every queue, so the holder is an unmanaged second instance,
     * which is precisely what the lease exists to surface. Everything claimed so far is
     * handed back and the broker stays unattached, as it did before any of this.
     *
     * @return the templates whose lease was granted, in claim order
     * @throws IllegalStateException in direct mode when a queue is held elsewhere, or in
     *         either mode when a claim cannot be answered at all — an unreachable broker
     *         leaves nothing decided, and a pump started on a guessed position is worse
     *         than one started a round later
     */
    private List<Template> claimLeases(BrokerConnection connection, List<Template> candidates) {
        if (!orderly) {
            // Concurrent consumption claims nothing: exclusivity is not a server-side
            // invariant off the ordered path, so every queue the assignment gave this
            // instance on this broker is taken at once. A peer that disagrees during a
            // convergence window reads the same queue too — at-least-once, by design.
            return candidates;
        }
        List<Template> claimed = new ArrayList<>();
        for (Template template : candidates) {
            LeaseResult result;
            try {
                result = connection.storeService().claimLeaseAsync(consumerGroup, template.topic(), template.queueId(),
                        consumerId, consumerLeaseMillis).get(OFFSET_QUERY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                releaseLeases(connection, claimed);
                throw new IllegalStateException("Interrupted claiming lease for " + template.topic() + "@"
                        + template.queueId() + " on " + connection.brokerName(), e);
            } catch (Exception e) {
                releaseLeases(connection, claimed);
                throw new IllegalStateException("Lease claim failed for " + template.topic() + "@"
                        + template.queueId() + " on " + connection.brokerName(), e);
            }
            if (!result.isGranted()) {
                if (peerDirectory == null) {
                    releaseLeases(connection, claimed);
                    throw new IllegalStateException("Queue " + template.topic() + "@" + template.queueId() + " on "
                            + connection.brokerName() + " is held by another consumer of group " + consumerGroup
                            + (result.getHolder() == null ? "" : " (" + result.getHolder() + ")"));
                }
                // Skipped, not rolled back: whatever this instance already won stays won.
                // Naming whether the holder is on the roster is what makes the line readable:
                // a listed member means the two views merely differ, an unlisted one means a
                // lease nobody in the group is renewing, which the next round cannot take either.
                log.info("Skipping {}@{} on {}: held by {}{}",
                        template.topic(), template.queueId(), connection.brokerName(), result.getHolder(),
                        currentMembers().contains(result.getHolder())
                                ? ", a member of group " + consumerGroup : " (not a listed member)");
                continue;
            }
            claimed.add(template);
        }
        return claimed;
    }

    /**
     * Renew every live lease. Fire-and-forget on the pump executor: a renewal failure
     * is not acted on here — the next pull either re-claims (if the lapse was a stall
     * and nobody took the queue) or stands the pump down (if another consumer won it).
     */
    private void renewLeases() {
        if (stopped || !orderly) {
            return;
        }
        for (Subscription subscription : subscriptions.values()) {
            if (!subscription.active) {
                continue;
            }
            subscription.broker.storeService().renewLeaseAsync(consumerGroup, subscription.topic,
                            subscription.queueId, consumerId)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.warn("Lease renew failed for {}@{}@{}",
                                    subscription.broker.brokerName(), subscription.topic, subscription.queueId, ex);
                        } else if (!result.isGranted()) {
                            log.warn("Lease renew rejected for {}@{}@{}, a pull will re-claim or stand down",
                                    subscription.broker.brokerName(), subscription.topic, subscription.queueId);
                        }
                    });
        }
    }

    /** Give back the queues this instance claimed on one broker (attach rollback, shutdown). */
    private void releaseLeases(BrokerConnection connection, List<Template> templatesToRelease) {
        for (Template template : templatesToRelease) {
            try {
                connection.storeService().releaseLeaseAsync(consumerGroup, template.topic(), template.queueId(), consumerId)
                        .get(2, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("Lease release failed for {}@{}@{} on {}",
                        connection.brokerName(), template.topic(), template.queueId(), consumerId, e);
            }
        }
    }

    /** Distinct-per-process default identity: hostname plus a random suffix. */
    private static String defaultConsumerId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown-host";
        }
        return host + "-" + UUID.randomUUID();
    }

    /**
     * Whether a failed lease hand-back on shutdown means the broker simply could not
     * be reached, rather than rejecting the call. A live broker answers this
     * value-returning RPC without throwing, so any throwable here is a delivery
     * failure: no live reference to route to, a broken/unconnectable socket, or a
     * reply that never arrived. Those all leave the broker's in-memory lease to lapse
     * on its own, so the hand-back is harmless and should not warn.
     */
    private static boolean isBrokerUnreachable(Throwable e) {
        Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;
        return cause instanceof TimeoutException
                || cause instanceof java.io.IOException
                || cause instanceof JawsAbstractException;
    }

    /**
     * Mirror progress onto the broker that owns the queue. Fire-and-forget: the
     * pump already moved ahead in memory, so a failed commit costs a server-side
     * gap that the next successful commit closes — and, if the process dies
     * inside that window, a replay of the difference.
     *
     * <p>Commits from concurrent batches may reach the broker out of order;
     * increaseOnly makes that harmless, since the highest offset always wins.
     */
    private void commitOffset(Subscription subscription, long offset, boolean increaseOnly) {
        if (!subscription.active) {
            return;
        }
        subscription.broker.storeService().commitOffsetAsync(consumerGroup, consumerId, subscription.topic,
                        subscription.queueId, offset, increaseOnly, orderly)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.warn("Offset commit failed for {}@{}@{} = {}",
                                subscription.broker.brokerName, subscription.topic, subscription.queueId, offset, ex);
                        return;
                    }
                    // The answer carries the authoritative offset, so a write that was refused
                    // (fenced, or merged upward) is recorded as what actually stands rather than
                    // as what this instance asked for — that is what drainDeliveredOffsets compares.
                    if (result != null && result.isFound()) {
                        subscription.committedOffset = result.getOffset();
                    }
                });
    }

    /**
     * Bring the broker up to what the listener has already seen, before the leases are handed
     * back. Ordering is the whole of it: the per-batch commit is fire-and-forget, and the broker
     * refuses a commit from a caller outside the lease by answering with the offset that currently
     * stands instead of failing — so a release that overtakes the trailing commit turns that commit
     * into a loss nobody can see. Draining first makes the stop deterministic rather than lucky.
     *
     * <p>Re-sending the delivered offset is idempotent (increaseOnly merges to the max), so a run
     * whose commits all landed costs one map comparison per subscription and no round trip at all.
     * Anything still short afterwards is logged: a refusal that leaves the group behind is exactly
     * the case the silent fence branch used to hide.
     */
    private void drainDeliveredOffsets() {
        for (Subscription subscription : subscriptions.values()) {
            if (subscription.active) {
                drainDeliveredOffsets(subscription);
            }
        }
    }

    /**
     * Land one subscription's delivered progress. Consults no {@code active} flag on
     * purpose: a queue being handed back on rebalance still owes the broker its tail, and
     * skipping an inactive subscription there is exactly how that tail would go missing.
     * The shutdown path keeps its own filter, where inactive means the lease is already
     * gone to another consumer and a commit would be fenced anyway.
     */
    private void drainDeliveredOffsets(Subscription subscription) {
        if (subscription.deliveredOffset <= subscription.committedOffset) {
            return;
        }
        long target = subscription.deliveredOffset;
        OffsetResult result;
        try {
            result = subscription.broker.storeService().commitOffsetAsync(consumerGroup, consumerId,
                            subscription.topic, subscription.queueId, target, true, orderly)
                    .get(OFFSET_COMMIT_DRAIN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // A broker that is simply gone loses the tail either way, and its server-side
            // state dies with the process — the same quiet skip the lease hand-back uses.
            // A connection that answered nothing inside the budget is a different thing: the
            // write may or may not have landed, and swallowing that is what this method exists
            // to stop.
            if (e instanceof TimeoutException) {
                log.warn("Trailing offset commit for {}@{}@{} = {} got no answer within the budget",
                        subscription.broker.brokerName(), subscription.topic, subscription.queueId, target);
            } else if (isBrokerUnreachable(e)) {
                log.debug("Skipping the trailing offset commit for {}@{}@{}: broker unreachable",
                        subscription.broker.brokerName(), subscription.topic, subscription.queueId);
            } else {
                log.warn("Trailing offset commit failed for {}@{}@{} = {}",
                        subscription.broker.brokerName(), subscription.topic, subscription.queueId, target, e);
            }
            return;
        }
        if (result == null || !result.isFound()) {
            log.warn("Trailing offset commit for {}@{}@{} = {} got no answer",
                    subscription.broker.brokerName(), subscription.topic, subscription.queueId, target);
        } else if (result.getOffset() < target) {
            log.warn("Trailing offset commit for {}@{}@{} was refused: the group stands at {}, "
                            + "the listener had reached {} — a replay of that gap follows",
                    subscription.broker.brokerName(), subscription.topic, subscription.queueId,
                    result.getOffset(), target);
        } else {
            subscription.committedOffset = result.getOffset();
        }
    }

    /** Drop one broker's pumps and connection; its offsets stay for its return. */
    private void removeBroker(String address) {
        BrokerConnection connection = brokers.remove(address);
        if (connection == null) {
            return;
        }
        for (Map.Entry<String, Subscription> entry : subscriptions.entrySet()) {
            if (entry.getValue().broker == connection) {
                entry.getValue().active = false;
                subscriptions.remove(entry.getKey());
            }
        }
        connection.referenceConfig().destroy();
        log.info("Broker detached: {} ({})", connection.brokerName(), address);
    }

    /**
     * Diff the registry's current provider list against the attached brokers.
     * Runs on the single-threaded pump executor, serialized with pump re-arms;
     * exceptions are caught so a transient failure never kills the schedule.
     */
    private void refreshBrokers() {
        if (stopped) {
            return;
        }
        try {
            Set<String> discovered = new HashSet<>();
            for (Reference<StoreService> reference : discoveryReference.getConsumerCoordinators()
                    .get(0).getCluster().getReferences()) {
                discovered.add(reference.getServiceUrl().getHostPort());
            }
            for (String address : discovered) {
                if (!brokers.containsKey(address)) {
                    try {
                        addBroker(address);
                    } catch (Exception e) {
                        log.warn("Failed to attach broker {}, retry next refresh", address, e);
                    }
                }
            }
            for (String address : brokers.keySet()) {
                if (!discovered.contains(address)) {
                    removeBroker(address);
                }
            }
        } catch (Exception e) {
            log.warn("Broker discovery refresh failed, retry next interval", e);
        }
    }

    /**
     * Push entry point wired into {@link PeerDirectory}'s registry subscription. Runs on
     * the center's notify thread, so it does nothing but hand off to the pump executor —
     * every roster read stays serialized with the pumps, and the actual refresh is the same
     * {@link #refreshPeers()} the 5s tick drives (re-poll, diff, trigger rebalance on change).
     * A stopped consumer drops the event; the tick would have too, and shutdown has no further
     * use for it. A rejected task means the executor is already draining, same outcome.
     */
    private void onPeersPushed() {
        if (stopped) {
            return;
        }
        try {
            pumpExecutor.execute(this::refreshPeers);
        } catch (RejectedExecutionException e) {
            log.debug("Dropping a pushed peer refresh: the pump executor is shutting down");
        }
    }

    /**
     * Refresh the group's live member list. Runs on the single-threaded pump executor
     * next to {@link #refreshBrokers()}, so the two views a rebalance compares are
     * never updated concurrently. PeerDirectory already tolerates an unreachable leg,
     * so the only thing to swallow here is an unexpected runtime failure — killing the
     * schedule would freeze membership for the rest of the process' life.
     */
    private void refreshPeers() {
        if (stopped || peerDirectory == null) {
            return;
        }
        try {
            List<String> fresh = peerDirectory.members();
            if (!fresh.equals(cidAll)) {
                cidAll = fresh;
                log.info("Group {} members: {}", consumerGroup, fresh);
                // A member coming or going is the one change that moves queues between
                // owners: reconcile now instead of waiting out the rest of this tick.
                pumpExecutor.execute(this::rebalance);
            }
        } catch (Exception e) {
            log.warn("Peer refresh failed, keeping the last known members", e);
        }
    }

    /**
     * This instance's view of the group's live consumer ids, self included. Feeds
     * {@code StoreAssignor}; in direct mode it is always exactly this consumer.
     */
    List<String> currentMembers() {
        if (cidAll.isEmpty()) {
            return List.of(consumerId);
        }
        return cidAll;
    }

    /**
     * Whether this instance currently runs a pump for one queue of the group: the live
     * {@code subscriptions} entry, present from the moment an attach or {@link #adopt} has
     * decided the queue's start position and armed its pump, and dropped on a hand-back.
     * Package-private read-only view so a test can watch the concurrent path converge on the
     * split — unlike the ordered path there is no lease on the broker to observe, so the owned
     * set on the client is the only place the split is visible.
     */
    boolean runsQueue(String brokerName, String topic, int queueId) {
        return subscriptions.containsKey(subscriptionKey(brokerName, topic, queueId));
    }

    /**
     * Converge on the assignment: take the queues it names for this instance and does not
     * have yet, give back the ones it no longer names. Runs on the single-threaded pump
     * executor beside {@link #refreshBrokers()} and {@link #refreshPeers()}, so it never
     * reads a member list or a broker set mid-update.
     *
     * <p>Every pass recomputes the split from what is currently visible rather than
     * diffing against a remembered intent. That is what makes a refusal self-healing: a
     * queue assigned here but refused — a peer still holding it, a lease that has not
     * lapsed — is still missing next pass and gets asked for again, so no retry list,
     * backoff schedule or pending set is needed, and a pass that failed halfway costs one
     * interval rather than a repair. It is also what makes the pass idempotent, which
     * matters because a membership event and the tick can land back to back.
     *
     * <p>Nothing pauses the group: only the queues whose ownership actually moved are
     * touched, and the pumps of every other queue keep running.
     */
    private void rebalance() {
        if (stopped || peerDirectory == null) {
            // Direct mode has no member list to allocate against, so one instance takes the
            // whole broker. Exclusivity is still measured per queue — the lease key is
            // group@topic@queueId, never a count of how many instances a group runs.
            return;
        }
        try {
            Set<StoreAssignor.QueueRef> owned = allocateOver(brokers.values());
            Map<String, BrokerConnection> byName = new HashMap<>();
            for (BrokerConnection broker : brokers.values()) {
                byName.put(broker.brokerName(), broker);
            }
            // Give up first, then take: freeing what the split moved elsewhere inside this
            // pass means whoever gained it can win it on its very next round instead of one
            // more interval later.
            List<String> dropped = new ArrayList<>();
            for (Map.Entry<String, Subscription> entry : subscriptions.entrySet()) {
                Subscription subscription = entry.getValue();
                if (!subscription.active) {
                    // A pump that already stood down on a lost lease. Dropping the entry is
                    // what lets a later pass take the queue back: the split can name it
                    // again, and a dead entry here would read as "held".
                    dropped.add(entry.getKey());
                    continue;
                }
                StoreAssignor.QueueRef queue = new StoreAssignor.QueueRef(
                        subscription.broker.brokerName(), subscription.topic, subscription.queueId);
                if (!owned.contains(queue)) {
                    handBack(subscription);
                    dropped.add(entry.getKey());
                }
            }
            for (String key : dropped) {
                subscriptions.remove(key);
            }
            for (StoreAssignor.QueueRef queue : owned) {
                if (subscriptions.containsKey(subscriptionKey(queue.brokerName(), queue.topic(), queue.queueId()))) {
                    continue;
                }
                BrokerConnection broker = byName.get(queue.brokerName());
                Template template = templates.get(queue.topic() + "@" + queue.queueId());
                if (broker != null && template != null) {
                    adopt(broker, template);
                }
            }
        } catch (Exception e) {
            log.warn("Rebalance pass failed, retrying next interval", e);
        }
    }

    /**
     * Take one queue the split names for this instance: claim it, decide where it starts,
     * arm its pump.
     *
     * <p>Claiming comes before the position queries {@link #addBroker} also makes, because
     * a reconcile pass is usually asking for a queue somebody else has not released yet.
     * Refusing after reading two offsets would pay those round trips every single interval
     * while waiting out a crashed peer's lease; asked this way, a refusal costs exactly the
     * one round trip it needs.
     *
     * <p>A queue won whose position cannot be read is handed straight back: a pump started
     * at a guessed offset is worse than one started a round later, the same rule that keeps
     * a broker from being half attached.
     */
    private void adopt(BrokerConnection connection, Template template) {
        String key = subscriptionKey(connection.brokerName(), template.topic(), template.queueId());
        if (orderly) {
            // The lease is asked before the position queries because a reconcile pass is
            // usually reaching for a queue somebody else has not released yet; on the
            // concurrent path there is no lease to win, so the queue is simply taken.
            LeaseResult result;
            try {
                result = connection.storeService().claimLeaseAsync(consumerGroup, template.topic(), template.queueId(),
                        consumerId, consumerLeaseMillis).get(OFFSET_QUERY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("Rebalance could not ask for {}, retrying next pass", key, e);
                return;
            }
            if (!result.isGranted()) {
                String holder = result.getHolder();
                if (holder != null && !currentMembers().contains(holder)) {
                    // Nothing in the group is renewing that lease, so the queue will free itself —
                    // but only when it lapses, and no event announces the lapse. Say it at a level
                    // an operator reads, because waiting here is bounded by a lease rather than by
                    // the next peer's graceful hand-back.
                    log.warn("Rebalance cannot take {}: held by {}, which no member of group {} lists, "
                            + "retrying until that lease lapses", key, holder, consumerGroup);
                } else {
                    // Still held by a live peer that has not yielded yet. Waiting costs nothing
                    // beyond this question.
                    log.debug("Queue {} is still held by {}, retrying next rebalance pass", key, holder);
                }
                return;
            }
        }
        Map<String, Long> starts;
        try {
            starts = startOffsets(connection, List.of(template));
        } catch (RuntimeException e) {
            if (orderly) {
                releaseLeases(connection, List.of(template));
            }
            log.warn("Rebalance won {} but could not read where it starts, handing it back", key, e);
            return;
        }
        Subscription subscription = new Subscription(connection, template);
        subscription.pullOffset = starts.get(template.topic() + "@" + template.queueId());
        subscriptions.put(key, subscription);
        pumpExecutor.execute(() -> pump(subscription));
        log.info("Rebalance adopted {} at offset {}", key, subscription.pullOffset);
    }

    /**
     * Hand one queue back to the group because the split no longer names this instance for
     * it. The order is the one {@link #shutdown()} uses for the same reason, and it cannot
     * be rearranged: stop the pump, land what the listener has already seen, then release.
     * Releasing first would have the broker answer the trailing commit from outside the
     * lease with the offset that currently stands — a loss nobody sees, since the commit
     * does not fail. Pulling after stopping is the other half: those messages belong to
     * whoever gains the queue, and the group's position would move under them.
     *
     * <p>The caller drops the entry from {@code subscriptions} afterwards, so a queue
     * cannot be handed back twice, and the broker's own lease fencing stays untouched: an
     * instance that gives a queue up mid-flight is fenced like any other latecomer.
     *
     * <p>Both waits are blocking on the single-threaded pump executor, so a hand-back stalls
     * every pump of this instance for the budget of at most two round trips. That is accepted
     * deliberately: the order cannot be inverted and neither step can be fire-and-forget, since
     * the next owner reads the position this one owes and then asks for the lease.
     *
     * <p>{@code handBack} rather than {@code yield}: that has been a restricted identifier
     * since Java 14, so a method under it cannot even be called plain.
     */
    private void handBack(Subscription subscription) {
        String key = subscriptionKey(subscription.broker.brokerName(), subscription.topic, subscription.queueId);
        subscription.active = false;
        drainDeliveredOffsets(subscription);
        if (orderly) {
            try {
                subscription.broker.storeService().releaseLeaseAsync(consumerGroup, subscription.topic,
                                subscription.queueId, consumerId)
                        .get(OFFSET_COMMIT_DRAIN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                if (isBrokerUnreachable(e)) {
                    log.debug("Skipping the lease hand-back for {}: broker unreachable", key);
                } else {
                    log.warn("Lease release on rebalance failed for {}, the queue stays blocked until it lapses", key, e);
                }
            }
            log.info("Rebalance handed {} back to the group", key);
        } else {
            // Concurrent path holds no lease, so there is nothing to hand back; the pump
            // has already stood down and any peer that the split now names for this queue
            // will pick it up on its next pass without waiting on a release or an expiry.
            log.info("Rebalance released {} (no lease; concurrent)", key);
        }
    }

    private void pump(Subscription subscription) {
        if (stopped || !subscription.active) {
            return;
        }
        if (subscription.cachedCount.get() >= pullThresholdForQueue) {
            pumpExecutor.schedule(() -> pump(subscription), 50, TimeUnit.MILLISECONDS);
            return;
        }
        subscription.broker.storeService().pullAsync(consumerGroup, consumerId, subscription.topic,
                        subscription.queueId, subscription.pullOffset,
                        pullBatchSize, suspendTimeoutMillis, orderly, subscription.tagsCodes)
                .whenComplete((result, ex) -> onPullResult(subscription, result, ex));
    }

    private void onPullResult(Subscription subscription, PullResult result, Throwable ex) {
        if (stopped || !subscription.active) {
            return;
        }
        String brokerName = subscription.broker.brokerName();
        if (ex != null) {
            log.warn("Pull failed for {}@{}@{}, retry in 1s", brokerName, subscription.topic, subscription.queueId, ex);
            pumpExecutor.schedule(() -> pump(subscription), 1000, TimeUnit.MILLISECONDS);
            return;
        }
        boolean emptyShortPoll = false;
        switch (result.getStatus()) {
            case FOUND -> {
                long nextOffset = result.getNextBeginOffset();
                subscription.pullOffset = nextOffset;
                List<MessageView> raw = result.getMessages();
                // Broker answers on hash match only; re-match on the original tag text to
                // absorb collisions. match-all (tags null) keeps every message as-is.
                List<MessageView> messages = subscription.tags == null
                        ? raw : preciseFilter(raw, subscription.tags);
                subscription.cachedCount.addAndGet(raw.size());
                consumeExecutor.execute(() -> {
                    try {
                        if (!messages.isEmpty()) {
                            subscription.listener.onMessage(messages);
                        }
                    } catch (Throwable t) {
                        log.error("Listener failed for {}@{}@{}, offset not advanced",
                                brokerName, subscription.topic, subscription.queueId, t);
                        return;
                    }
                    subscription.cachedCount.addAndGet(-raw.size());
                    subscription.deliveredOffset = nextOffset;
                    commitOffset(subscription, nextOffset, true);
                });
            }
            case NO_NEW_MSG -> {
                subscription.pullOffset = result.getNextBeginOffset();
                // Short polling: an empty read returns instantly, so flag the tail to
                // back off. Long polling blocks the round-trip up to the hold window,
                // which is itself the throttle, so no backoff is needed there.
                emptyShortPoll = suspendTimeoutMillis <= 0;
            }
            case NO_MATCHED_MSG -> {
                // New units existed but this subscription's tags excluded them all. Advance
                // past the scanned region (the broker already moved nextBeginOffset) and land
                // that progress — these belong to other tags, so the group owns the skip; not
                // committing would rescan them forever. Long polling blocks, so no backoff.
                subscription.pullOffset = result.getNextBeginOffset();
                subscription.deliveredOffset = result.getNextBeginOffset();
                commitOffset(subscription, result.getNextBeginOffset(), true);
                emptyShortPoll = suspendTimeoutMillis <= 0;
            }
            case OFFSET_ILLEGAL -> {
                log.warn("Offset reset for {}@{}@{}: {} -> {}", brokerName, subscription.topic, subscription.queueId,
                        subscription.pullOffset, result.getNextBeginOffset());
                subscription.pullOffset = result.getNextBeginOffset();
                // A reset says the queue no longer stands where this instance thought it had
                // got to, so the delivered marker has to move with it: leaving a larger stale
                // value behind would have shutdown's drain push it back over the reset.
                subscription.deliveredOffset = result.getNextBeginOffset();
                // A reset may move backwards (the requested offset was already
                // cleaned), so this one must overwrite rather than merge upward.
                commitOffset(subscription, result.getNextBeginOffset(), false);
            }
            case NOT_LEASED -> {
                // This instance no longer holds the queue. Try to reclaim: if the lapse
                // was a local stall and nobody took the queue, the claim is granted and
                // the pump resumes; if another consumer holds it, the claim is denied and
                // this pump stands down for good — exclusivity means one reader per queue.
                LeaseResult reclaim;
                try {
                    reclaim = subscription.broker.storeService().claimLeaseAsync(consumerGroup, subscription.topic,
                            subscription.queueId, consumerId, consumerLeaseMillis)
                            .get(OFFSET_QUERY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    reclaim = null;
                }
                if (reclaim != null && reclaim.isGranted()) {
                    log.info("Reclaimed lease for {}@{}@{}, resuming pump", brokerName,
                            subscription.topic, subscription.queueId);
                    pumpExecutor.execute(() -> pump(subscription));
                } else {
                    subscription.active = false;
                    log.error("Lost lease for {}@{}@{}: consumer {} is not the holder{}, pump stopped",
                            brokerName, subscription.topic, subscription.queueId, consumerId,
                            reclaim == null ? " (reclaim unreachable)" : " (held by " + reclaim.getHolder() + ")");
                    // The queue is known gone, so drop the dead entry now rather than up to a
                    // tick later: the reconcile pass owns that map, hence the dispatch.
                    pumpExecutor.execute(this::rebalance);
                }
                return;
            }
        }
        // Re-arm the pump. In long-polling mode the round-trip already blocked on the
        // broker, so an immediate re-pump is correct. Only a short-polling empty read
        // backs off -- scheduled on the pump executor (like RocketMQ's
        // executePullRequestLater), never a blocking Thread.sleep.
        if (emptyShortPoll) {
            pumpExecutor.schedule(() -> pump(subscription), shortPollingIntervalMillis, TimeUnit.MILLISECONDS);
        } else {
            pumpExecutor.execute(() -> pump(subscription));
        }
    }

    /**
     * Stop like a killed process rather than a stopped one. Package-private so a test can put one
     * member of a group through the failure a coordinator-free group has to survive: {@link
     * #shutdown()} gives every queue back and lands its tail first, so nothing about lease lapse,
     * takeover delay, or an unaccounted batch is observable on that path.
     *
     * <p>What a kill does take with it: the pumps, the renew ticker, the sockets, and this
     * instance's entry on the roster — the last of those by calling it here, because a real
     * registry drops a dead member on its own (a ZooKeeper session closes, a Nacos ephemeral
     * instance times out) while the in-process {@code LocalRegistry} expires nothing. A dead member
     * left on the roster would keep its share of the split, and the queues in it would have no
     * owner for as long as the listing stood.
     *
     * <p>What it deliberately leaves behind: the delivered-tail drain and the lease hand-back.
     * Those are the polite half of a stop, and their absence is the whole cost being modelled —
     * the queues stay granted to a consumer that no longer exists until their deadline passes,
     * and any batch whose progress was not yet written is replayed to whoever takes the queue.
     *
     * <p>Idempotent, so a test can call it from a cleanup block whether or not the kill it came to
     * observe has already happened.
     */
    void crash() {
        if (stopped) {
            return;
        }
        stopped = true;
        // Nothing this instance has in flight may report progress after the kill: a batch still
        // inside a listener callback that a shutdown interrupt releases would otherwise commit
        // the very offset the new owner is meant to replay.
        for (Subscription subscription : subscriptions.values()) {
            subscription.active = false;
        }
        if (pumpExecutor != null) {
            pumpExecutor.shutdownNow();
        }
        if (consumeExecutor != null) {
            consumeExecutor.shutdownNow();
        }
        if (peerDirectory != null) {
            peerDirectory.close();
        }
        for (BrokerConnection connection : brokers.values()) {
            connection.referenceConfig().destroy();
        }
        if (discoveryReference != null) {
            discoveryReference.destroy();
        }
        brokers.clear();
        log.warn("Consumer {} crashed: {} queue(s) left granted until their deadline, no drain, no release",
                consumerId, subscriptions.size());
        subscriptions.clear();
    }

    public void shutdown() {
        stopped = true;
        // Withdraw from the roster before anything else, so peers learn of the
        // departure while this instance still holds its leases and can plan the
        // handover; the leases themselves are handed back below.
        if (peerDirectory != null) {
            peerDirectory.close();
        }
        if (pumpExecutor != null) {
            pumpExecutor.shutdownNow();
        }
        if (consumeExecutor != null) {
            consumeExecutor.shutdown();
            try {
                if (!consumeExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    consumeExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                consumeExecutor.shutdownNow();
            }
        }
        // Land the delivered progress while this instance still holds the leases, so the tail of
        // a batch cannot be refused by the hand-back below; see drainDeliveredOffsets.
        drainDeliveredOffsets();
        // Hand the queues back before the connections go — but only ordered
        // consumption holds a lease to give up. A clean stop on the concurrent path
        // has nothing to release, and the next instance takes over on its next
        // reconcile pass rather than waiting out a lease. Best-effort when a lease is
        // held: when the broker is already gone the hand-back cannot land, and its
        // in-memory lease dies with it — the expected path, not a fault, so it is
        // skipped quietly (debug, no stack) rather than alarming on every shutdown.
        if (orderly) {
            for (Subscription subscription : subscriptions.values()) {
                if (!subscription.active) {
                    continue;
                }
                try {
                    subscription.broker.storeService().releaseLeaseAsync(consumerGroup, subscription.topic,
                            subscription.queueId, consumerId).get(2, TimeUnit.SECONDS);
                } catch (Exception e) {
                    if (isBrokerUnreachable(e)) {
                        log.debug("Skipping lease hand-back for {}@{}@{}: broker unreachable",
                                subscription.broker.brokerName(), subscription.topic, subscription.queueId);
                    } else {
                        log.warn("Lease release on shutdown failed for {}@{}@{}",
                                subscription.broker.brokerName(), subscription.topic, subscription.queueId, e);
                    }
                }
            }
        }
        for (BrokerConnection connection : brokers.values()) {
            connection.referenceConfig().destroy();
        }
        brokers.clear();
        subscriptions.clear();
        if (discoveryReference != null) {
            discoveryReference.destroy();
        }
        log.info("StoreConsumer stopped");
    }

    public void setPullBatchSize(int pullBatchSize) {
        this.pullBatchSize = pullBatchSize;
    }

    public void setPullThresholdForQueue(int pullThresholdForQueue) {
        this.pullThresholdForQueue = pullThresholdForQueue;
    }

    public void setSuspendTimeoutMillis(long suspendTimeoutMillis) {
        this.suspendTimeoutMillis = suspendTimeoutMillis;
    }

    /** Round gap applied only in short-polling mode; ignored while a hold is requested. */
    public void setShortPollingIntervalMillis(long shortPollingIntervalMillis) {
        this.shortPollingIntervalMillis = shortPollingIntervalMillis;
    }

    /** This instance's identity in the group; set before start to name a consumer. */
    public void setConsumerId(String consumerId) {
        this.consumerId = consumerId;
    }

    public String getConsumerId() {
        return consumerId;
    }

    /**
     * Lease duration claimed per queue, applied at start and used only under
     * {@link #setOrderly(boolean) orderly} — a concurrent consumer claims no lease and
     * this value is inert. Must exceed the round trip it must survive; the renew
     * ticker runs at a third of it. Set short in tests to watch a lapse hand the queue
     * over without waiting on a real crash.
     */
    public void setConsumerLeaseMillis(long consumerLeaseMillis) {
        this.consumerLeaseMillis = Math.max(1000, consumerLeaseMillis);
    }

    public long getConsumerLeaseMillis() {
        return consumerLeaseMillis;
    }

    /**
     * Size of the listener-dispatch pool ({@code consumeExecutor}); set before
     * {@link #start()}. Ignored (forced to 1) when {@link #setOrderly(boolean) orderly}
     * is set. Default 2 — one more than the pull scheduler, purely to keep a slow
     * listener off the re-arm path.
     */
    public void setConsumeThreadCount(int consumeThreadCount) {
        this.consumeThreadCount = Math.max(1, consumeThreadCount);
    }

    public int getConsumeThreadCount() {
        return orderly ? 1 : consumeThreadCount;
    }

    /**
     * Ordered consumption. When true the dispatch pool is pinned to a single thread, so
     * a queue's batches — already pulled one-in-flight and submitted in offset order —
     * reach the listener in offset order. The price is that all queues then share one
     * listener thread. This orders delivery only: a listener that throws is still just
     * logged, with no per-queue suspend/retry, so it is not RocketMQ's
     * delivery-on-success {@code MessageListenerOrderly}.
     */
    public void setOrderly(boolean orderly) {
        this.orderly = orderly;
    }

    public boolean isOrderly() {
        return orderly;
    }
}