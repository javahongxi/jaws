package org.hongxi.jaws.store.client;

import org.hongxi.jaws.common.JawsConstants;
import org.hongxi.jaws.common.UrlParam;
import org.hongxi.jaws.common.extension.ExtensionLoader;
import org.hongxi.jaws.common.lifecycle.Closeable;
import org.hongxi.jaws.common.util.NetUtils;
import org.hongxi.jaws.common.util.UrlUtils;
import org.hongxi.jaws.config.RegistryConfig;
import org.hongxi.jaws.exception.JawsFrameworkException;
import org.hongxi.jaws.registry.NotifyListener;
import org.hongxi.jaws.registry.Registry;
import org.hongxi.jaws.registry.RegistryFactory;
import org.hongxi.jaws.registry.RegistryService;
import org.hongxi.jaws.rpc.URL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Registry-backed membership channel for one consumer group: publishes this
 * instance as an ephemeral member and answers who else in the group is live.
 * That answer ({@code cidAll}) is the single input a coordinator-free rebalance
 * is missing — allocation itself is a pure function every instance can run
 * once it agrees on the member set.
 *
 * <p>Members list themselves under a service name of their own
 * ({@link #PEER_SERVICE}) with the consumer group as the registry group, so no
 * member of another group, and no broker, ever appears in the same listing. The
 * remote registry keys a service by (group, path) and carries URL parameters
 * through, so the {@code consumerId} the listing is built from survives the
 * round trip. The in-process {@code LocalRegistry} is the exception: its service
 * key is (path, endpointType) and ignores the group, so {@link #members()}
 * additionally filters entries on the {@code group} parameter — which every
 * registry preserves — to restore the same isolation there.
 *
 * <p>The identity port is a held loopback socket, not an invented number:
 * registries key instances by ip:port, so two consumers on one host that
 * happened to advertise the same port would collapse into a single member and
 * the survivor would silently never own a queue. Binding and keeping the socket
 * guarantees the port stays ours while the membership lives; nothing connects to
 * it. A host that cannot even bind a loopback socket degrades to sole-membership
 * rather than failing the consumer.
 *
 * <p>Publication and unpublishing are best-effort against the one center: a
 * registry that cannot be reached is logged and skipped, because a consumer that
 * only ever sees itself keeps working exactly as it did before membership
 * existed, and the broker's lease table — not this listing — remains the
 * authority on who may pull a queue. {@link #members()} answers with the last
 * good list when the center fails to answer, since a stale list still agrees
 * across instances while a shrunken
 * one would make each believe it is alone; {@code consumerId} is always included,
 * so a registry that momentarily drops our own entry cannot talk this instance
 * out of the queues it holds.
 *
 * <p>Typical scenario: a {@code StoreConsumer} in registry mode starts one
 * alongside its pumps and polls {@link #members()} on the 5s discovery tick to
 * fill {@code cidAll} for {@code StoreAssignor}; direct mode never creates one,
 * which is what keeps the one-instance-per-group rule there.
 */
final class PeerDirectory implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(PeerDirectory.class);

    /** Service name (URL path) group members list themselves under. */
    static final String PEER_SERVICE = StoreConsumer.class.getName();

    /** URL parameter carrying the member identity a listing is built from. */
    static final String PARAM_CONSUMER_ID = "consumerId";

    /** Application name reported for consumer members, distinct from any provider's. */
    private static final String APPLICATION = "jaws-store-consumer";

    private final RegistryConfig registryConfig;
    private final String group;
    private final String consumerId;

    /** The registry this instance published to; absent when none was configured or publishing threw. */
    private Registry memberRegistry;

    /**
     * Listener handed to the center so a member join/leave arrives as a push rather than
     * only on the next discovery poll; {@code null} when push was not wired (no callback
     * given, or no registry). Kept so {@link #close()} can unsubscribe it. Its callback
     * runs on the center's push thread, never this class's — the caller owns marshalling.
     */
    private NotifyListener memberListener;

    /** Held open so the advertised ip:port stays unique to this member. */
    private ServerSocket identitySocket;
    private URL memberUrl;

    /** Last good member list, self included; the fallback while the center fails to answer. */
    private volatile List<String> members = List.of();

    PeerDirectory(RegistryConfig registryConfig, String group, String consumerId) {
        this.registryConfig = registryConfig;
        this.group = group;
        this.consumerId = consumerId;
    }

    /**
     * Bind the identity port and publish this member to the registry center.
     * Never throws: an instance that cannot publish still consumes as the group's
     * only member, which is the pre-rebalance behaviour, not a failure.
     */
    void start() {
        start(null);
    }

    /**
     * Bind the identity port and publish this member to the registry center.
     * Never throws: an instance that cannot publish still consumes as the group's
     * only member, which is the pre-rebalance behaviour, not a failure.
     *
     * <p>When {@code onMembersChanged} is non-null this instance also subscribes to the
     * center, so a peer joining or leaving is delivered as an event instead of surfacing
     * only on the next discovery tick — the push leg that closes the {@code ≤1 tick}
     * member-change window (store.md §11 "成员变化推送"). The callback runs on the center's
     * push thread; the caller is responsible for handing it to its own serial point.
     * Subscribing is best-effort: a center that refuses it still yields the roster on the
     * poll, so push is an optimization layered over the unchanged polling fallback.
     */
    void start(Runnable onMembersChanged) {
        int port;
        try {
            identitySocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            port = identitySocket.getLocalPort();
        } catch (IOException e) {
            log.warn("Cannot hold a member identity port for group {}, consuming as sole member", group, e);
            return;
        }
        memberUrl = buildMemberUrl(port);
        if (registryConfig != null) {
            URL registryUrl = registryUrl(registryConfig);
            if (registryUrl != null) {
                try {
                    Registry registry = getRegistry(registryUrl);
                    registry.register(memberUrl);
                    memberRegistry = registry;
                    // Subscribe after publishing so this instance is already in its own
                    // listing: centers that support it (Harbor's bidirectional stream,
                    // Nacos/ZK watchers, and the in-process LocalRegistry) then notify once
                    // with the current roster immediately, so the first list arrives without
                    // a poll, and every later change arrives as a push.
                    if (onMembersChanged != null) {
                        try {
                            memberListener = (centerUrl, urls) -> onMembersChanged.run();
                            registry.subscribe(memberUrl, memberListener);
                        } catch (Throwable e) {
                            log.warn("Failed to subscribe member changes of group {} on {},"
                                    + " falling back to the discovery poll", group, registryUrl, e);
                        }
                    }
                } catch (Throwable e) {
                    log.warn("Failed to publish member of group {} to {}, peers will not see this instance",
                            group, registryUrl, e);
                }
            }
        }
        log.info("PeerDirectory published {} to the registry of group {}",
                memberUrl.getIdentity(), group);
    }

    /**
     * The group's live member ids, sorted and always containing {@code consumerId}.
     *
     * <p>A clustered center is still a single registry: {@code UrlUtils.parseURL}
     * folds the comma-separated nodes into the first URL's {@code backup}
     * parameter, and the registry factory connects to all of them. When the
     * center fails to answer, the last good list stands (see class doc), and
     * with no published registry at all the answer is just this instance.
     */
    List<String> members() {
        if (memberRegistry == null) {
            return List.of(consumerId);
        }
        Set<String> found = new TreeSet<>();
        try {
            for (URL url : memberRegistry.discover(memberUrl)) {
                // Only this group's entries belong on this roster, even on a
                // registry whose service key does not carry the group; see class doc.
                if (!group.equals(url.getGroup())) {
                    continue;
                }
                String id = url.getParameter(PARAM_CONSUMER_ID);
                if (id != null && !id.isEmpty()) {
                    found.add(id);
                }
            }
        } catch (Throwable e) {
            log.warn("Member refresh failed against {}, keeping the last known list", memberRegistry.getUrl(), e);
            return members.isEmpty() ? List.of(consumerId) : members;
        }
        // Self is a member by definition: a listing that lost our own entry (a
        // registry blip, a re-registered session) must not stand this instance
        // down from the queues it is holding.
        found.add(consumerId);
        members = List.copyOf(found);
        return members;
    }

    @Override
    public void close() {
        if (memberRegistry != null && memberUrl != null) {
            // Unsubscribe before unpublishing so the withdrawal itself is not delivered to
            // a listener this instance is about to retire; a center that is already gone
            // throws, which is harmless here — its session drops the ephemeral entry anyway.
            if (memberListener != null) {
                try {
                    memberRegistry.unsubscribe(memberUrl, memberListener);
                } catch (Throwable e) {
                    log.debug("Skipping member unsubscribe on {}: unreachable", memberRegistry.getUrl(), e);
                }
                memberListener = null;
            }
            try {
                memberRegistry.unregister(memberUrl);
            } catch (Throwable e) {
                // A center that is gone has already forgotten the member (ephemeral
                // entries die with the session); only a reachable one would answer.
                log.debug("Skipping member unpublish on {}: unreachable", memberRegistry.getUrl(), e);
            }
            memberRegistry = null;
        }
        if (identitySocket != null) {
            try {
                identitySocket.close();
            } catch (IOException e) {
                log.debug("Failed to close the member identity socket", e);
            }
            identitySocket = null;
        }
    }

    /** Identity URL of this member; package-private so a test can assert its shape. */
    URL getMemberUrl() {
        return memberUrl;
    }

    private URL buildMemberUrl(int port) {
        Map<String, String> params = new HashMap<>();
        params.put(UrlParam.Identity.ENDPOINT_TYPE.getName(), JawsConstants.ENDPOINT_TYPE_REFERENCE);
        params.put(UrlParam.Identity.GROUP.getName(), group);
        params.put(UrlParam.Identity.VERSION.getName(), UrlParam.Identity.VERSION.value());
        params.put(UrlParam.Identity.APPLICATION.getName(), APPLICATION);
        params.put(PARAM_CONSUMER_ID, consumerId);
        return new URL(JawsConstants.PROTOCOL_JAWS, localHost(), port, PEER_SERVICE, params);
    }

    /**
     * The single registry URL for one {@link RegistryConfig}, mirroring
     * {@code InterfaceConfig#loadRegistryUrls} so the resulting URI matches the one
     * a {@code ReferenceConfig} already holds for the same address — the registry
     * factory caches per URI, so this reuses that connection instead of opening a
     * second one to the same center. The store binds to exactly one center, so a
     * multi-URL address (semicolon-separated, which {@code parseURLs} would split)
     * is not a shape this channel adopts; its first URL is what gets used.
     */
    private URL registryUrl(RegistryConfig registryConfig) {
        String address = registryConfig.getAddress();
        if (address == null || address.isEmpty()) {
            address = NetUtils.LOCALHOST + ":0";
        }
        String protocol;
        if (address.contains(JawsConstants.PROTOCOL_SEPARATOR)) {
            protocol = address.substring(0, address.indexOf(JawsConstants.PROTOCOL_SEPARATOR));
        } else if (registryConfig.getProtocol() != null && !registryConfig.getProtocol().isEmpty()) {
            protocol = registryConfig.getProtocol();
        } else {
            protocol = JawsConstants.REGISTRY_PROTOCOL_LOCAL;
        }
        Map<String, String> defaults = new HashMap<>();
        defaults.put(UrlParam.Identity.APPLICATION.getName(), APPLICATION);
        defaults.put(UrlParam.Identity.PATH.getName(), RegistryService.class.getName());
        defaults.put(UrlParam.Transport.PROTOCOL.getName(), protocol);

        List<URL> urls = UrlUtils.parseURLs(address, defaults);
        if (urls == null || urls.isEmpty() || urls.get(0) == null) {
            return null;
        }
        // Protocol now lives in the URL structure, not in the parameters.
        URL url = urls.get(0);
        url.removeParameter(UrlParam.Transport.PROTOCOL.getName());
        return url;
    }

    private Registry getRegistry(URL url) {
        RegistryFactory factory = ExtensionLoader.getExtensionLoader(RegistryFactory.class)
                .getExtension(url.getProtocol());
        if (factory == null) {
            throw new JawsFrameworkException(String.format(
                    "No RegistryFactory found for registry protocol [%s], "
                    + "please make sure the corresponding registry module is in the classpath.",
                    url.getProtocol()));
        }
        return factory.getRegistry(url);
    }

    private static String localHost() {
        InetAddress address = NetUtils.getLocalAddress(null);
        if (address != null) {
            return address.getHostAddress();
        }
        return NetUtils.LOCALHOST;
    }
}
