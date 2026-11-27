package dev.stargenesis.paper;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Routes bounded, expiring commands to the sole server that owns the requested room. */
final class ArenaCommandRelayService {
    private static final long RETRY_MILLIS = 1_000;
    private static final int MAX_DISPATCH_PER_TICK = 32;
    private final JavaPlugin plugin;
    private final ProtocolRelaySettings settings;
    private final ArenaMatchService matches;
    private final boolean enabled;
    private final ArenaNetworkPolicy networkPolicy;
    private final PeerCommandOutboxStore outbox;
    private final Set<UUID> localDispatches = new java.util.HashSet<>();
    private final Map<UUID, Long> lastDispatch = new HashMap<>();
    private final Map<UUID, Long> nextCommandAt = new HashMap<>();
    private final Map<UUID, Route> routes = new HashMap<>();
    private final Map<String, ReceiveWindow> receiveWindows = new HashMap<>();
    private ProtocolNetworkService transport;
    private long dispatchWindow;
    private int dispatchedInWindow;

    ArenaCommandRelayService(JavaPlugin plugin, ProtocolRelaySettings settings,
                             ArenaMatchService matches, boolean enabled, ArenaNetworkPolicy networkPolicy) {
        this.plugin = plugin;
        this.settings = settings;
        this.matches = matches;
        this.enabled = enabled && settings.enabled();
        this.networkPolicy = networkPolicy;
        outbox = new PeerCommandOutboxStore(plugin.getDataFolder().toPath(), "arena-relay",
                ArenaRelayPacketCodec.MAX_PACKET_BYTES);
    }

    List<String> trustedPeers() {
        if (enabled && networkPolicy.clustered()) return java.util.stream.Stream.concat(java.util.stream.Stream.of("auto"),
                settings.trustedServers().stream().filter(networkPolicy::member).sorted()).toList();
        return enabled ? settings.trustedServers().stream()
                .filter(peer -> networkPolicy.authorityServer().isEmpty() || networkPolicy.authorityServer().equals(peer))
                .sorted().toList() : List.of();
    }

    void attach(ProtocolNetworkService network) {
        transport = network;
        if (enabled) plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin,
                task -> dispatchPending(), 20, 20);
    }

    void execute(UUID actor, String targetServer, String[] arguments, Consumer<String> reply) {
        if (!enabled) { reply.accept("跨服竞技需要启用 arena-relay 和 protocol-relay。"); return; }
        if (!networkPolicy.clustered() && !settings.trustedServers().contains(targetServer)) {
            reply.accept("目标服务器不在受信 peer 列表中。"); return;
        }
        final ArenaRelayCommand command;
        try {
            networkPolicy.requireTarget(targetServer);
            command = ArenaRelayCommand.parse(List.of(arguments));
        }
        catch (IllegalArgumentException failure) { reply.accept("远程竞技命令无效：" + failure.getMessage()); return; }
        transport.submitRelay(actor, () -> {
            long now = System.currentTimeMillis();
            if (nextCommandAt.getOrDefault(actor, 0L) > now) {
                reply.accept("请间隔一秒提交远程竞技命令。");
                return;
            }
            nextCommandAt.entrySet().removeIf(entry -> entry.getValue() <= now);
            if (nextCommandAt.size() >= 4096) { reply.accept("远程竞技请求繁忙，请稍后再试。"); return; }
            nextCommandAt.put(actor, now + 1_000);
            String destination = networkPolicy.clustered() ? networkPolicy.currentOwner() : targetServer;
            if (destination.isEmpty()) { reply.accept("竞技集群正在恢复，请稍后重试。"); return; }
            if (destination.equals(settings.serverId())) {
                matches.executeRelayed(actor, command, now + ArenaRelayPacket.MAX_LIFETIME_MILLIS,
                        result -> reply.accept(result == null ? "竞技集群结果待复核，请稍后查询。" : result));
                return;
            }
            UUID requestId = UUID.randomUUID();
            ArenaRelayPacket packet = networkPolicy.coordinate(ArenaRelayPacket.request(settings.serverId(), destination, requestId,
                    actor, command.arguments(), now, now + ArenaRelayPacket.MAX_LIFETIME_MILLIS));
            try {
                outbox.save(requestId, ArenaRelayPacketCodec.encode(packet, settings.secretFor(destination)));
            } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
                reply.accept(RelayStoragePaths.failureMessage("跨服竞技请求未能排队：", failure));
                if (failure instanceof RelayStoragePaths.CommitUncertainException)
                    plugin.getLogger().log(java.util.logging.Level.WARNING, "Arena relay outbox paused", failure);
                return;
            }
            reply.accept("跨服竞技请求已持久排队，requestId=" + requestId + "。有效期 30 秒。");
            dispatchPending();
        }, reply);
    }

    void receive(byte[] encoded) {
        if (!enabled || !ArenaRelayPacketCodec.isPacket(encoded)) return;
        ArenaRelayPacket packet = null;
        for (String peer : settings.trustedServers()) {
            try {
                packet = ArenaRelayPacketCodec.decode(encoded, settings.secretFor(peer), settings.serverId(), Set.of(peer));
                break;
            } catch (IllegalArgumentException ignored) { }
        }
        if (packet == null) { transport.warnRejectedRelay("Rejected unauthenticated arena relay packet"); return; }
        if (packet.kind() != ArenaRelayPacket.Kind.REQUEST) {
            try { networkPolicy.requirePacket(packet); }
            catch (IllegalArgumentException | IllegalStateException ignored) { return; }
        }
        if (packet.kind() == ArenaRelayPacket.Kind.RESPONSE) { receiveResponse(packet); return; }
        if (packet.kind() == ArenaRelayPacket.Kind.NOTICE) {
            if (!packet.expired(System.currentTimeMillis()))
                transport.feedback(packet.actorId(), packet.response(), "stargenesis.arena");
            return;
        }
        ArenaRelayPacket request = packet;
        // A former owner cannot terminate a still-valid request with a role error; let the outbox discover its successor.
        if (networkPolicy.clustered() && !networkPolicy.hostsRooms()) return;
        long now = System.currentTimeMillis();
        ReceiveWindow window = receiveWindows.computeIfAbsent(request.sourceServer(), ignored -> new ReceiveWindow());
        if (now - window.started >= 1_000 || now < window.started) { window.started = now; window.count = 0; }
        if (window.count >= MAX_DISPATCH_PER_TICK) return;
        window.count++;
        if (request.expired(System.currentTimeMillis())) {
            respond(request, "远程竞技请求已过期；请查询房间当前状态后再决定是否提交新操作。");
            return;
        }
        try {
            networkPolicy.requirePacket(request);
            ArenaRelayCommand command = ArenaRelayCommand.parse(request.arguments());
            routes.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
            if (routes.size() < 4096 || routes.containsKey(request.actorId()))
                routes.put(request.actorId(), new Route(request.sourceServer(), now + 300_000));
            matches.executeRelayed(request.actorId(), command, request.expiresAtMillis(),
                    response -> { if (response != null) respond(request, response); });
        } catch (IllegalArgumentException | IllegalStateException failure) {
            respond(request, "远程竞技命令无效：" + failure.getMessage());
        }
    }

    void notifyParticipant(UUID player, String message) {
        Route route = routes.get(player);
        long now = System.currentTimeMillis();
        if (!enabled || route == null || route.expiresAt() <= now || transport.hasOnlinePlayer(player)) return;
        ArenaRelayPacket notice = networkPolicy.coordinate(new ArenaRelayPacket(ArenaRelayPacket.Kind.NOTICE, settings.serverId(), route.peer(),
                UUID.randomUUID(), player, List.of(), PeerRelayResponse.bound(message, ArenaRelayPacket.MAX_RESPONSE_BYTES, "远程竞技操作未返回结果。"),
                now, now + ArenaRelayPacket.MAX_LIFETIME_MILLIS));
        transport.forwardTrustedServer(route.peer(), ArenaRelayPacketCodec.encode(notice, settings.secretFor(route.peer())));
    }

    private void respond(ArenaRelayPacket request, String response) {
        ArenaRelayPacket packet = ArenaRelayPacket.response(settings.serverId(), request.sourceServer(),
                request.requestId(), request.actorId(), PeerRelayResponse.bound(response, ArenaRelayPacket.MAX_RESPONSE_BYTES, "远程竞技操作未返回结果。"),
                request.createdAtMillis(), request.expiresAtMillis());
        packet = request.clustered() ? packet.inCluster(request.authorityServer()) : packet.coordinatedBy(request.authorityServer());
        transport.forwardTrustedServer(request.sourceServer(),
                ArenaRelayPacketCodec.encode(packet, settings.secretFor(request.sourceServer())));
    }

    private void receiveResponse(ArenaRelayPacket response) {
        try {
            PeerCommandOutboxStore.PendingRequest stored = outbox.load(response.requestId()).orElse(null);
            if (stored == null) return;
            ArenaRelayPacket request = decodePending(stored);
            if (!(request.clustered() ? networkPolicy.member(response.sourceServer()) : request.targetServer().equals(response.sourceServer()))
                    || request.clustered() != response.clustered() || !request.actorId().equals(response.actorId())
                    || request.createdAtMillis() != response.createdAtMillis()
                    || request.expiresAtMillis() != response.expiresAtMillis()
                    || !request.authorityServer().equals(response.authorityServer())
                    || !transport.hasOnlinePlayer(response.actorId())) return;
            removeOutbox(response.requestId(), response.actorId());
            lastDispatch.remove(response.requestId());
            transport.feedback(response.actorId(), "远程竞技结果 | " + response.response(), "stargenesis.arena");
        } catch (IOException | IllegalArgumentException failure) {
            plugin.getLogger().warning("Could not commit arena relay response: " + failure.getMessage());
        }
    }

    private void dispatchPending() {
        if (outbox.isPaused()) return;
        try {
            long now = System.currentTimeMillis();
            if (now - dispatchWindow >= 1_000 || now < dispatchWindow) {
                dispatchWindow = now;
                dispatchedInWindow = 0;
            }
            for (PeerCommandOutboxStore.PendingRequest stored : outbox.loadAll()) {
                if (outbox.isPaused()) return;
                ArenaRelayPacket request;
                try { request = decodePending(stored); }
                catch (IllegalArgumentException failure) {
                    plugin.getLogger().warning("Retained invalid arena relay request " + stored.requestId());
                    continue;
                }
                if (request.expired(now)) {
                    removeOutbox(request.requestId(), request.actorId());
                    lastDispatch.remove(request.requestId());
                    transport.feedback(request.actorId(), "远程竞技请求超时，结果未知；请查询房间当前状态后再提交新操作。", "stargenesis.arena");
                } else if (dispatchedInWindow < MAX_DISPATCH_PER_TICK
                        && now - lastDispatch.getOrDefault(request.requestId(), 0L) >= RETRY_MILLIS) {
                    String destination = request.clustered() ? networkPolicy.currentOwner() : request.targetServer();
                    if (destination.isEmpty()) continue;
                    if (destination.equals(settings.serverId())) {
                        if (localDispatches.add(request.requestId())) {
                            lastDispatch.put(request.requestId(), now); dispatchedInWindow++;
                            ArenaRelayPacket local = request;
                            matches.executeRelayed(local.actorId(), ArenaRelayCommand.parse(local.arguments()), local.expiresAtMillis(), result -> {
                                localDispatches.remove(local.requestId());
                                if (result == null || !transport.hasOnlinePlayer(local.actorId())) return;
                                try {
                                    if (removeOutbox(local.requestId(), local.actorId())) {
                                        lastDispatch.remove(local.requestId());
                                        transport.feedback(local.actorId(), "远程竞技结果 | " + result, "stargenesis.arena");
                                    }
                                } catch (IOException failure) { plugin.getLogger().warning("Could not commit local arena relay result"); }
                            });
                        }
                        continue;
                    }
                    byte[] routed = request.clustered()
                            ? ArenaRelayPacketCodec.encode(request.retarget(destination), settings.secretFor(destination)) : stored.packet();
                    if (transport.forwardTrustedServer(destination, routed)) {
                        lastDispatch.put(request.requestId(), now);
                        dispatchedInWindow++;
                    }
                }
            }
        } catch (IOException failure) { plugin.getLogger().warning("Could not read arena relay outbox: " + failure.getMessage()); }
    }

    private boolean removeOutbox(UUID requestId, UUID actorId) throws IOException {
        try { return outbox.remove(requestId); }
        catch (RelayStoragePaths.CommitUncertainException failure) {
            transport.feedback(actorId, RelayStoragePaths.failureMessage("", failure), "stargenesis.arena");
            throw failure;
        }
    }

    private ArenaRelayPacket decodePending(PeerCommandOutboxStore.PendingRequest stored) {
        for (String peer : settings.trustedServers()) {
            try {
                ArenaRelayPacket packet = ArenaRelayPacketCodec.decode(stored.packet(), settings.secretFor(peer),
                        peer, Set.of(settings.serverId()));
                if (!packet.requestId().equals(stored.requestId()) || packet.kind() != ArenaRelayPacket.Kind.REQUEST)
                    throw new IllegalArgumentException("Arena relay outbox identity mismatch");
                if (packet.clustered() != networkPolicy.clustered() || !packet.authorityServer().equals(networkPolicy.authorityServer()))
                    throw new IllegalArgumentException("Arena relay outbox authority differs from current configuration");
                networkPolicy.requireTarget(peer);
                return packet;
            } catch (IllegalArgumentException ignored) { }
        }
        throw new IllegalArgumentException("No configured peer authenticates this arena request");
    }

    private record Route(String peer, long expiresAt) { }
    private static final class ReceiveWindow { private long started; private int count; }
}
