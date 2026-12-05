package org.hongxi.jaws.store.client;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.config.ProtocolConfig;
import org.hongxi.jaws.config.ReferenceConfig;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.store.ConsumeQueue;
import org.hongxi.jaws.store.MessageView;
import org.hongxi.jaws.store.OffsetResult;
import org.hongxi.jaws.store.PutStatus;
import org.hongxi.jaws.store.StoreBroker;
import org.hongxi.jaws.store.StoreConfig;
import org.hongxi.jaws.store.StoreMessage;
import org.hongxi.jaws.store.StoreService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Unit tests for the assignment a consumer applies to a broker: only the queues named for
 * this instance are taken, and the ones it was refused or has not asked for yet are revisited
 * until the group reaches the split {@code StoreAssignor} describes.
 *
 * <p>Every case but the last runs an {@code orderly} member: exclusivity is a server-side lease
 * only on the ordered path, so these are the tests that watch a queue move holder by holder — a
 * refusal arrives for a reason the instance can see (a lease the broker still reports held
 * elsewhere) and then for a reason it can act on (the holder letting go). What is pinned down is
 * that a refusal costs only the queue it names (the rest of the slice is claimed, the refused
 * queue is never pulled, the live holder is untouched), that a refused queue is taken once its
 * holder releases it, and that a member joining or leaving moves exactly the queues the new split
 * reassigns, with no message reaching two consumers and none going missing across the handover.
 *
 * <p>Brokers are discovered rather than addressed directly, so an attach runs on the discovery
 * tick and a reconcile on the five-second cadence the consumer keeps for the group. The waits
 * that stand in for those ticks are bounded by a condition and set well above the cadence, so a
 * passing run is not a race against the timer. The two fixed sleeps each name what they exclude:
 * a batch still in flight, and one reconcile pass against a lease that must survive it.
 *
 * <p>The third case kills an ordered member instead of stopping it, and reports what that costs:
 * the wait is measured in two named parts rather than asserted away behind one generous bound.
 * The fourth case kills the same shape of member on the concurrent path, where there is no lease
 * to lapse, and shows the takeover collapses to a single reconcile tick.
 */
class StoreConsumerAssignmentTest {

    private static final Logger log = LoggerFactory.getLogger(StoreConsumerAssignmentTest.class);

    /** Lease the crashing member claims in that case, short enough for its lapse to be measured. */
    private static final long CONSUMER_LEASE_MILLIS = 3_000;

    /** Renew cadence the consumer derives from a lease: a third of it, floored at one second. */
    private static final long RENEW_INTERVAL_MILLIS = 1_000;

    /** Cadence of the discovery, member and reconcile ticks a takeover has to wait for. */
    private static final long REBALANCE_TICK_MILLIS = 5_000;

    @TempDir
    Path tempDir;

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static RegistryConfig localRegistry() {
        RegistryConfig registryConfig = new RegistryConfig();
        registryConfig.setId("storeAssign");
        registryConfig.setProtocol(JawsConstants.REGISTRY_PROTOCOL_LOCAL);
        registryConfig.setAddress("127.0.0.1:0");
        return registryConfig;
    }

    private StoreConfig config(String name) {
        StoreConfig config = new StoreConfig();
        config.setStorePath(tempDir.resolve(name).toString());
        config.setBrokerName(name);
        config.setMappedFileSizeCommitLog(4096);
        config.setMappedFileSizeConsumeQueue(100 * ConsumeQueue.CQ_STORE_UNIT_SIZE);
        config.setMaxMessageSize(4096);
        config.setHoldScanIntervalMillis(50);
        return config;
    }

    /** A broker that registers itself, so registry-mode consumers can find it. */
    private StoreBroker registeredBroker(String name) throws IOException {
        StoreBroker broker = new StoreBroker(config(name), freePort(), "fastjson2", localRegistry());
        broker.start();
        return broker;
    }

    private static ReferenceConfig<StoreService> storeReference(String directUrl) {
        ProtocolConfig protocolConfig = new ProtocolConfig();
        protocolConfig.setName(JawsConstants.PROTOCOL_JAWS);
        protocolConfig.setId(protocolConfig.getName());
        protocolConfig.setTransportFactory("netty");
        protocolConfig.setSerialization("fastjson2");

        ReferenceConfig<StoreService> reference = new ReferenceConfig<>();
        reference.setInterface(StoreService.class);
        reference.setApplication("jaws-store-assign-client");
        reference.setModule("store");
        reference.setGroup(StoreBroker.GROUP);
        reference.setVersion(StoreBroker.VERSION);
        reference.setRequestTimeout(3000);
        reference.setDirectUrl(directUrl);
        reference.setProtocol(protocolConfig);
        return reference;
    }

    /**
     * Wait out a schedule this test does not drive: an attach happens on the discovery tick,
     * a reconcile on the rebalance tick, and a roster change is learned at the next refresh.
     * Bounded well past that cadence, and on expiry it names the condition rather than
     * reporting an opaque timeout.
     */
    private static void awaitUntil(BooleanSupplier condition, String what) throws InterruptedException {
        for (int i = 0; i < 250 && !condition.getAsBoolean(); i++) {
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    /** The position the broker holds for one queue of the group, or -1 if it never had one. */
    private static long storedOffset(StoreService service, String group, String topic, int queueId)
            throws Exception {
        OffsetResult result = service.queryOffsetAsync(group, topic, queueId).get(5, TimeUnit.SECONDS);
        return result.isFound() ? result.getOffset() : -1L;
    }

    private static void send(StoreProducer producer, String topic, int queueId, String body) {
        assertEquals(PutStatus.PUT_OK, producer.sendSync(StoreMessage.of(topic, queueId, body)).getStatus(),
                "the test's own message must reach the queue it names");
    }

    /**
     * Whether one queue of the group stands at a given position. A condition poll, so a round trip
     * that cannot be answered fails the test naming the queue rather than ending the wait early.
     */
    private static boolean storedAt(StoreService service, String group, String topic, int queueId, long expected) {
        try {
            return storedOffset(service, group, topic, queueId) == expected;
        } catch (Exception e) {
            throw new IllegalStateException("Offset poll for " + topic + "@" + queueId + " failed", e);
        }
    }

    /**
     * Four queues, two of them leased to a holder that is not on this instance's roster: the
     * assignment hands over all four, two claims come back denied, and the attach goes through
     * with the two it won. A pass that runs while that holder still holds them changes nothing.
     * Then the holder lets go, and the reconcile pass — which asks again for whatever the split
     * names and the instance lacks — picks the pair up. Before the assignment existed the first
     * half was the all-or-nothing case; before reconciliation the second half never happened at
     * all, and those two queues stayed blocked for the rest of the process' life.
     */
    @Test
    void aRefusedQueueIsRetakenOnceItsHolderLetsGo() throws Exception {
        StoreBroker broker = registeredBroker("partial");
        String group = "assign-partial";
        ReferenceConfig<StoreService> ref = storeReference("127.0.0.1:" + broker.getPort());
        StoreService service = ref.getRef();
        StoreProducer producer = new StoreProducer("127.0.0.1:" + broker.getPort());
        StoreConsumer consumer = new StoreConsumer(localRegistry(), group);
        consumer.setConsumerId("claimer");
        consumer.setOrderly(true);
        Map<Integer, Set<String>> received = new ConcurrentHashMap<>();
        Set<String> groupSeen = ConcurrentHashMap.newKeySet();
        AtomicInteger duplicates = new AtomicInteger();
        try {
            // Long enough that no part of this test can be passing on a lapse rather than on a
            // release: the queue frees because its holder handed it back, not because it expired.
            for (int queueId = 0; queueId <= 1; queueId++) {
                assertTrue(service.claimLeaseAsync(group, "part", queueId, "stale-holder", 60_000)
                        .get(5, TimeUnit.SECONDS).isGranted(), "the stale holder must win an unheld queue");
            }
            for (int queueId = 0; queueId < 4; queueId++) {
                consumer.subscribe("part", queueId, messages -> record(received, messages, groupSeen, duplicates));
            }
            consumer.start();

            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "part", 2, "claimer")
                            && broker.getLeaseStore().isHeld(group, "part", 3, "claimer"),
                    "the queues nobody held should be claimed even though two were refused");
            assertTrue(broker.getLeaseStore().isHeld(group, "part", 0, "stale-holder"),
                    "a refusal must not evict the holder it names");
            assertFalse(broker.getLeaseStore().isHeld(group, "part", 0, "claimer"), "refused means not taken");
            assertFalse(broker.getLeaseStore().isHeld(group, "part", 1, "claimer"));

            for (int queueId = 0; queueId < 4; queueId++) {
                send(producer, "part", queueId, "early-" + queueId);
            }
            awaitUntil(() -> has(received, 2, "early-2") && has(received, 3, "early-3"),
                    "the claimed queues must pump");
            Thread.sleep(500);
            assertFalse(has(received, 0, "early-0"), "a refused queue is not pulled by the instance refused");
            assertFalse(has(received, 1, "early-1"));

            // Let a full reconcile tick pass while those two leases are still held, so the
            // retry-and-refuse path actually runs — and so a pass is shown not to take a queue
            // from a holder that still holds it, which is the exclusivity the split assumes.
            Thread.sleep(6_000);
            assertFalse(broker.getLeaseStore().isHeld(group, "part", 0, "claimer"),
                    "reconciling must not evict a live holder, only wait it out");

            for (int queueId = 0; queueId <= 1; queueId++) {
                assertTrue(service.releaseLeaseAsync(group, "part", queueId, "stale-holder")
                        .get(5, TimeUnit.SECONDS), "the holder must be able to give its queue up");
            }
            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "part", 0, "claimer")
                            && broker.getLeaseStore().isHeld(group, "part", 1, "claimer"),
                    "a refused queue must be asked for again once its holder lets go");

            for (int queueId = 0; queueId <= 1; queueId++) {
                send(producer, "part", queueId, "late-" + queueId);
            }
            awaitUntil(() -> has(received, 0, "late-0") && has(received, 1, "late-1"),
                    "a queue picked up on reconcile must pump like one claimed at attach");
            // The retried queue starts where the group stands, and the group never had a
            // position here: so the message sent while this instance was refused stays
            // behind the tail, exactly as on a first attach to a broker it has not read.
            assertEquals(Set.of("late-0"), received.get(0), "a retried queue starts at its tail");
            assertEquals(Set.of("late-1"), received.get(1));
            assertEquals(Set.of("early-2"), received.get(2));
            assertEquals(0, duplicates.get(), "no message may reach two consumers of the group");
        } finally {
            consumer.shutdown();
            producer.shutdown();
            ref.destroy();
            broker.shutdown();
        }
    }

    /**
     * One broker, two queues, two live instances of one group. The first, alone on the roster,
     * holds both. The second joins, and the split over the pair now names queue 1 for it, so the
     * group has to move that one queue: the holder hands it back and the newcomer picks it up.
     * When the newcomer then stops, the queue comes back the same way. Across both moves no
     * message reaches two consumers and none goes unread — which is the claim the hand-back order
     * exists to keep: land the delivered tail, then release, never the reverse.
     */
    @Test
    void aGroupConvergesWhenAMemberJoinsAndLeaves() throws Exception {
        StoreBroker broker = registeredBroker("pair");
        String group = "assign-pair";
        ReferenceConfig<StoreService> ref = storeReference("127.0.0.1:" + broker.getPort());
        StoreService service = ref.getRef();
        StoreProducer producer = new StoreProducer("127.0.0.1:" + broker.getPort());
        StoreConsumer holder = new StoreConsumer(localRegistry(), group);
        StoreConsumer joiner = new StoreConsumer(localRegistry(), group);
        holder.setConsumerId("peer-1");
        joiner.setConsumerId("peer-2");
        holder.setOrderly(true);
        joiner.setOrderly(true);
        Map<Integer, Set<String>> holderGot = new ConcurrentHashMap<>();
        Map<Integer, Set<String>> joinerGot = new ConcurrentHashMap<>();
        Set<String> groupSeen = ConcurrentHashMap.newKeySet();
        AtomicInteger duplicates = new AtomicInteger();
        try {
            holder.subscribe("pair", 0, messages -> record(holderGot, messages, groupSeen, duplicates));
            holder.subscribe("pair", 1, messages -> record(holderGot, messages, groupSeen, duplicates));
            joiner.subscribe("pair", 0, messages -> record(joinerGot, messages, groupSeen, duplicates));
            joiner.subscribe("pair", 1, messages -> record(joinerGot, messages, groupSeen, duplicates));
            holder.start();
            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "pair", 0, "peer-1")
                            && broker.getLeaseStore().isHeld(group, "pair", 1, "peer-1"),
                    "the only member of the group should hold every queue");

            send(producer, "pair", 0, "solo-0");
            send(producer, "pair", 1, "solo-1");
            awaitUntil(() -> has(holderGot, 0, "solo-0") && has(holderGot, 1, "solo-1"),
                    "a lone member must consume the queues it holds");

            joiner.start();
            // Nothing moves at the newcomer's attach: it is refused queue 1 and keeps nothing.
            // The move is the reconcile pass — peer-1 learns the roster grew and gives the queue
            // up, the newcomer asks again on its next pass and is now granted.
            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "pair", 1, "peer-2"),
                    "a queue the split moved to a newcomer must be handed over, not held");
            assertTrue(broker.getLeaseStore().isHeld(group, "pair", 0, "peer-1"),
                    "only the queue that actually moved may leave its holder");
            assertEquals(1L, storedOffset(service, group, "pair", 1),
                    "the tail the yielding instance had delivered must stand on the broker by the "
                            + "time it frees the lease, or the group silently loses it");

            send(producer, "pair", 0, "split-0");
            send(producer, "pair", 1, "split-1");
            awaitUntil(() -> has(holderGot, 0, "split-0") && has(joinerGot, 1, "split-1"),
                    "each instance must consume the share the split gave it");
            assertFalse(has(joinerGot, 1, "solo-1"), "a new owner starts where the group stands");
            assertFalse(has(holderGot, 1, "split-1"), "a handed back queue must stop being pulled");

            // Scale back down. The departure is learned on a roster refresh and the graceful stop
            // freed the lease, so the survivor takes the queue without waiting for anything to lapse.
            joiner.shutdown();
            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "pair", 1, "peer-1"),
                    "a queue a departing member held must come back to the group");
            send(producer, "pair", 1, "last-1");
            awaitUntil(() -> has(holderGot, 1, "last-1"), "the survivor must resume the returned queue");
            assertFalse(has(holderGot, 1, "split-1"), "what the departed instance consumed stays consumed");
            assertEquals(0, duplicates.get(), "no message may reach two consumers of the group");
        } finally {
            holder.shutdown();
            producer.shutdown();
            ref.destroy();
            broker.shutdown();
        }
    }

    /**
     * What a member dying without goodbye costs the group, measured rather than bounded away. Two
     * instances split two queues; the owner of queue 1 is killed inside a listener callback — pumps
     * gone, leases still granted, nothing drained, which is exactly what {@code shutdown()} never
     * lets one observe. Queue 1 then sits blocked until the dead holder's lease passes its deadline
     * and a reconcile pass asks for it again.
     *
     * <p>The wait has two parts and the test times them separately: the lease still running at the
     * moment of the kill, and the polls that had to pass before anyone noticed it had stopped. A
     * real registry adds a third part in front of both — a dead member has to leave the roster
     * before the split can hand its share on, which an ephemeral node does at its session or
     * health-check timeout; here that part is what {@code crash()} performs by unpublishing.
     *
     * <p>Across the gap the group neither replays what the broker has accounted for nor loses what
     * it has not: the killed member's committed message stays consumed, the batch that reached its
     * listener without ever being committed is handed to the new owner as well, and the messages
     * written while nobody held the queue are read from the stored position. At-least-once with one
     * named duplicate — not exactly-once, and not a hole.
     */
    @Test
    void aDeadMembersQueueIsTakenOverWhenItsLeaseLapses() throws Exception {
        StoreBroker broker = registeredBroker("crash");
        String group = "assign-crash";
        ReferenceConfig<StoreService> ref = storeReference("127.0.0.1:" + broker.getPort());
        StoreService service = ref.getRef();
        StoreProducer producer = new StoreProducer("127.0.0.1:" + broker.getPort());
        StoreConsumer survivor = member("survivor", group);
        StoreConsumer victim = member("victim", group);
        Map<Integer, Set<String>> survivorGot = new ConcurrentHashMap<>();
        Map<Integer, Set<String>> victimGot = new ConcurrentHashMap<>();
        Set<String> groupSeen = ConcurrentHashMap.newKeySet();
        AtomicInteger duplicates = new AtomicInteger();
        AtomicBoolean holdInCallback = new AtomicBoolean();
        CountDownLatch released = new CountDownLatch(1);
        try {
            survivor.subscribe("crash", 0, messages -> record(survivorGot, messages, groupSeen, duplicates));
            survivor.subscribe("crash", 1, messages -> record(survivorGot, messages, groupSeen, duplicates));
            victim.subscribe("crash", 0, messages -> record(victimGot, messages, groupSeen, duplicates));
            victim.subscribe("crash", 1,
                    messages -> holdInCallback(victimGot, messages, groupSeen, duplicates, holdInCallback, released));
            survivor.start();
            victim.start();
            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "crash", 0, "survivor")
                            && broker.getLeaseStore().isHeld(group, "crash", 1, "victim"),
                    "two members of the group must split the two queues between them");

            // Give the queue an acknowledged position first, so the handover below has something
            // to resume from and "no loss" is a claim about offsets rather than about luck.
            send(producer, "crash", 1, "settled-1");
            awaitUntil(() -> has(victimGot, 1, "settled-1") && storedAt(service, group, "crash", 1, 1L),
                    "the victim must have consumed a message whose position the broker has written");

            // Then a batch that reaches the listener and never gets accounted for — a consumer
            // sitting inside its callback at the moment the process is killed.
            holdInCallback.set(true);
            send(producer, "crash", 1, "inflight-1");
            awaitUntil(() -> has(victimGot, 1, "inflight-1"),
                    "the in-flight batch must reach the listener before the kill");
            assertEquals(1L, storedOffset(service, group, "crash", 1),
                    "and its position must still be unaccounted while the listener is inside");

            long crashAt = System.currentTimeMillis();
            victim.crash();
            send(producer, "crash", 0, "live-0");
            send(producer, "crash", 1, "window-1");
            awaitUntil(() -> has(survivorGot, 0, "live-0"),
                    "losing a peer must not stall the queues this instance still owns");
            assertTrue(broker.getLeaseStore().isHeld(group, "crash", 1, "victim"),
                    "the kill leaves the grant standing — a lease is a deadline, not a socket");
            assertFalse(broker.getLeaseStore().isHeld(group, "crash", 1, "survivor"),
                    "and while it stands the member the split names cannot take the queue");

            // Nothing the kill does frees the queue, however surely the split names its new owner.
            // That is the exclusivity the whole scheme rests on, and the reason a crash costs a wait
            // that a graceful stop does not.
            long lapseAt = awaitLapse(broker, group, "crash", 1, "victim");
            long leaseLeft = lapseAt - crashAt;
            assertTrue(leaseLeft >= CONSUMER_LEASE_MILLIS - 2 * RENEW_INTERVAL_MILLIS,
                    "the queue stayed blocked for about the whole lease rather than until the "
                            + "connection dropped — measured " + leaseLeft + "ms of a "
                            + CONSUMER_LEASE_MILLIS + "ms lease");
            assertTrue(leaseLeft <= CONSUMER_LEASE_MILLIS + 1_000,
                    "the lease ran no longer than it was granted — measured " + leaseLeft + "ms");

            awaitUntil(() -> broker.getLeaseStore().isHeld(group, "crash", 1, "survivor"),
                    "the member the split names must take the queue once the dead lease has lapsed");
            long gap = System.currentTimeMillis() - crashAt;
            long pollSlack = System.currentTimeMillis() - lapseAt;
            log.info("Crash takeover of {}@{}@1 measured: {}ms of lease still running at the kill, "
                            + "{}ms more until a reconcile pass won it, {}ms in total against a {}ms lease "
                            + "and a {}ms tick", group, "crash", leaseLeft, pollSlack, gap,
                    CONSUMER_LEASE_MILLIS, REBALANCE_TICK_MILLIS);
            assertTrue(gap <= CONSUMER_LEASE_MILLIS + 2 * REBALANCE_TICK_MILLIS + 2_000,
                    "the gap is the remaining lease plus at most one roster tick and one reconcile "
                            + "tick — measured " + gap + "ms");

            awaitUntil(() -> has(survivorGot, 1, "inflight-1") && has(survivorGot, 1, "window-1"),
                    "the new owner resumes at the stored position, so neither the unaccounted batch "
                            + "nor anything written during the gap is skipped");
            assertFalse(has(survivorGot, 1, "settled-1"), "a message whose progress landed is not replayed");
            assertFalse(has(victimGot, 1, "window-1"), "nothing is delivered twice to the dead member");
            assertEquals(1, duplicates.get(),
                    "the one duplicate is the batch the killed member reached but never accounted for");
            awaitUntil(() -> storedAt(service, group, "crash", 1, 3L),
                    "the handover leaves the group at the queue tail, with no hole behind it");
        } finally {
            released.countDown();
            survivor.shutdown();
            victim.crash();
            producer.shutdown();
            ref.destroy();
            broker.shutdown();
        }
    }

    /**
     * The same crash on the concurrent path, where no lease stands between a dead member's
     * queue and its new owner. Two members split two queues and claim nothing — the broker's
     * lease table stays empty the whole time — then the owner of queue 1 is killed. The only
     * thing the survivor waits for is the roster to drop the dead member and one reconcile
     * pass to run; there is no deadline to lapse. The gap is therefore bounded by the two
     * ticks, not by the lease the ordered path would have had to wait out, which is the
     * shortened crash-takeover window this change is about. Messages the departed member had
     * already delivered stay consumed (the group's position is server-side), and the survivor
     * resumes queue 1 from where the group stands.
     */
    @Test
    void aDeadMembersQueueIsTakenOverWithoutWaitingOnALeaseWhenConcurrent() throws Exception {
        StoreBroker broker = registeredBroker("ccrash");
        String group = "assign-ccrash";
        ReferenceConfig<StoreService> ref = storeReference("127.0.0.1:" + broker.getPort());
        StoreService service = ref.getRef();
        StoreProducer producer = new StoreProducer("127.0.0.1:" + broker.getPort());
        StoreConsumer survivor = concurrentMember("csurvivor", group);
        StoreConsumer victim = concurrentMember("cvictim", group);
        Map<Integer, Set<String>> survivorGot = new ConcurrentHashMap<>();
        Map<Integer, Set<String>> victimGot = new ConcurrentHashMap<>();
        Set<String> groupSeen = ConcurrentHashMap.newKeySet();
        AtomicInteger duplicates = new AtomicInteger();
        try {
            survivor.subscribe("ccrash", 0, messages -> record(survivorGot, messages, groupSeen, duplicates));
            survivor.subscribe("ccrash", 1, messages -> record(survivorGot, messages, groupSeen, duplicates));
            victim.subscribe("ccrash", 0, messages -> record(victimGot, messages, groupSeen, duplicates));
            victim.subscribe("ccrash", 1, messages -> record(victimGot, messages, groupSeen, duplicates));
            survivor.start();
            victim.start();

            // A fresh group starts at each queue's tail, so a message written before a member's
            // pump has attached is skipped for good rather than caught up later. Gate the write
            // on the split having settled on both clients — the concurrent path's stand-in for
            // the lease the ordered cases watch — so each solo message lands only once its
            // assigned owner is already running that queue from the (still empty) tail.
            awaitUntil(() -> survivor.runsQueue("ccrash", "ccrash", 0)
                            && !survivor.runsQueue("ccrash", "ccrash", 1)
                            && victim.runsQueue("ccrash", "ccrash", 1)
                            && !victim.runsQueue("ccrash", "ccrash", 0),
                    "two concurrent members must split the two queues between them before the test writes");

            send(producer, "ccrash", 0, "solo-0");
            send(producer, "ccrash", 1, "solo-1");
            awaitUntil(() -> has(survivorGot, 0, "solo-0") && has(victimGot, 1, "solo-1"),
                    "each member must consume the queue the split gave it");
            assertEquals(0, broker.getLeaseStore().size(),
                    "consumption claims no lease, so the broker's lease table stays empty");

            // Give queue 1 an acknowledged position so the resume below is a claim about offsets.
            awaitUntil(() -> storedAt(service, group, "ccrash", 1, 1L),
                    "the victim's delivered progress must reach the broker before the kill");

            long crashAt = System.currentTimeMillis();
            victim.crash();
            send(producer, "ccrash", 0, "live-0");
            send(producer, "ccrash", 1, "after-1");
            awaitUntil(() -> has(survivorGot, 0, "live-0"),
                    "losing a peer must not stall the queues this instance already runs");
            awaitUntil(() -> has(survivorGot, 1, "after-1"),
                    "the survivor must take the orphaned queue and consume from where the group stands");
            // The takeover lands the queue's progress back on the broker. No assertion is made
            // that the survivor never saw queue 1 before the handover: on the concurrent path the
            // two members may overlap on a queue during the initial convergence window, and that
            // duplicate is exactly the trade for not waiting out a lease — at-least-once, by design.
            awaitUntil(() -> storedAt(service, group, "ccrash", 1, 2L),
                    "the surviving owner advances the group to the queue tail after the takeover");
            assertEquals(0, broker.getLeaseStore().size(),
                    "the takeover wins the queue without ever claiming a lease");

            long gap = System.currentTimeMillis() - crashAt;
            log.info("Concurrent crash takeover of {}@{}@1 measured: {}ms against a {}ms tick, with no "
                            + "{}ms lease to wait out", group, "ccrash", gap, REBALANCE_TICK_MILLIS, CONSUMER_LEASE_MILLIS);
            // Roster-drop plus at most one reconcile pass, with slack — never the lease the
            // ordered path would have imposed on the same crash.
            assertTrue(gap <= 2 * REBALANCE_TICK_MILLIS + 2_000,
                    "the gap is a roster tick plus at most one reconcile tick — measured " + gap + "ms");
        } finally {
            survivor.shutdown();
            victim.crash();
            producer.shutdown();
            ref.destroy();
            broker.shutdown();
        }
    }

    /**
     * Record what an instance delivered, under the queue it came from, and flag any body the
     * group has already seen — the duplicate stream the lease exists to prevent. Flagged rather
     * than asserted because this runs on the listener pool, where a thrown error only reaches the
     * consumer's log; each test reads the counter from the thread that can fail on it.
     */
    private static void record(Map<Integer, Set<String>> byQueue, List<MessageView> messages,
                               Set<String> groupSeen, AtomicInteger duplicates) {
        messages.forEach(m -> {
            byQueue.computeIfAbsent(m.getQueueId(), q -> ConcurrentHashMap.newKeySet()).add(m.bodyAsString());
            if (!groupSeen.add(m.bodyAsString())) {
                duplicates.incrementAndGet();
            }
        });
    }

    /** Whether one instance has already delivered one body of one queue. */
    private static boolean has(Map<Integer, Set<String>> byQueue, int queueId, String body) {
        Set<String> bodies = byQueue.get(queueId);
        return bodies != null && bodies.contains(body);
    }

    /** A registry-mode member of the group, named so the split is predictable and leased short. */
    private StoreConsumer member(String consumerId, String group) {
        StoreConsumer consumer = new StoreConsumer(localRegistry(), group);
        consumer.setConsumerId(consumerId);
        consumer.setConsumerLeaseMillis(CONSUMER_LEASE_MILLIS);
        consumer.setOrderly(true);
        return consumer;
    }

    /** A registry-mode concurrent member: same split, but it claims no lease and renews nothing. */
    private StoreConsumer concurrentMember(String consumerId, String group) {
        StoreConsumer consumer = new StoreConsumer(localRegistry(), group);
        consumer.setConsumerId(consumerId);
        consumer.setOrderly(false);
        return consumer;
    }

    /**
     * Stand inside the callback the way a slow consumer does: the batch is counted as seen, and
     * the progress that would follow it is withheld until the test lets the thread go.
     */
    private static void holdInCallback(Map<Integer, Set<String>> byQueue, List<MessageView> messages,
                                       Set<String> groupSeen, AtomicInteger duplicates,
                                       AtomicBoolean hold, CountDownLatch released) {
        record(byQueue, messages, groupSeen, duplicates);
        if (hold.get()) {
            try {
                released.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // The kill interrupts the pooled thread; the batch stays unaccounted either way,
                // which is the state the caller arranged on purpose.
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The moment one member's lease stops counting. Sampled finely, because it is a deadline and
     * the interval between that and the first reconcile pass is the part of the takeover gap this
     * test cannot remove by waiting more patiently.
     */
    private static long awaitLapse(StoreBroker broker, String group, String topic, int queueId,
                                   String holder) throws InterruptedException {
        for (int i = 0; i < 400; i++) {
            if (!broker.getLeaseStore().isHeld(group, topic, queueId, holder)) {
                return System.currentTimeMillis();
            }
            Thread.sleep(25);
        }
        return fail("the dead member's lease never lapsed, so its queue has no owner for ever");
    }
}
