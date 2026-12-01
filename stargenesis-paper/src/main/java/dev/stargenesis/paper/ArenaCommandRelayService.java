package dev.stargenesis.paper;

import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Routes bounded, expiring commands to the sole server that owns the requested room. */
final class ArenaCommandRelayService {
    private static final int MAX_DISPATCH_PER_TICK = 32;
    private final JavaPlugin plugin;
    private final ProtocolRelaySettings settings;
    private final ArenaMatchService matches;
    private final boolean enabled;
    private final ArenaNetworkPolicy networkPolicy;
    private final PeerCommandOutboxStore outbox;
    private final ArenaRelayOutboxService source;
    private ArenaRelayOutboxService.Transport outbound;
    private volatile boolean closing;
    private final Map<UUID, Route> routes = new HashMap<>();
    private final Map<String, ReceiveWindow> receiveWindows = new HashMap<>();
    private ProtocolNetworkService transport;

    ArenaCommandRelayService(JavaPlugin plugin, ProtocolRelaySettings settings,
                             ArenaMatchService matches, boolean enabled, ArenaNetworkPolicy networkPolicy) {
        this.plugin = plugin;
        this.settings = settings;
        this.matches = matches;
        this.enabled = enabled && settings.enabled();
        this.networkPolicy = networkPolicy;
        outbox = new PeerCommandOutboxStore(plugin.getDataFolder().toPath(), "arena-relay",
                ArenaRelayPacketCodec.MAX_PACKET_BYTES);
        source = new ArenaRelayOutboxService(outbox, settings, networkPolicy,
                work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure));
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
        outbound = new ArenaRelayOutboxService.Transport() {
            @Override public boolean forward(String peer, byte[] packet) { return network.forwardTrustedServer(peer, packet); }
            @Override public boolean online(UUID actor) { return network.hasOnlinePlayer(actor); }
            @Override public boolean stillConnected(UUID actor) { return network.isRelayPlayerConnected(actor); }
            @Override public void feedback(UUID actor, String message) { network.feedback(actor, message, "stargenesis.arena"); }
            @Override public void local(UUID actor, ArenaRelayCommand command, long expiresAt, Consumer<String> reply) {
                matches.executeRelayed(actor, command, expiresAt, reply);
            }
            @Override public void local(ArenaCommandActor actor, ArenaRelayCommand command, long expiresAt, Consumer<String> reply) {
                matches.executeRelayed(actor, command, expiresAt, reply);
            }
        };
        if (enabled) plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin,
                task -> dispatchPending(), 20, 20);
    }

    void execute(UUID actor, String targetServer, String[] arguments, Consumer<String> reply) {
        execute(ArenaCommandActor.trusted(actor), targetServer, arguments, reply);
    }

    void execute(ArenaCommandActor actor, String targetServer, String[] arguments, Consumer<String> reply) {
        if (closing || !enabled) { reply.accept("跨服竞技需要启用 arena-relay 和 protocol-relay。"); return; }
        if (!networkPolicy.clustered() && !settings.trustedServers().contains(targetServer)) {
            reply.accept("目标服务器不在受信 peer 列表中。"); return;
        }
        final ArenaRelayCommand command;
        try {
            networkPolicy.requireTarget(targetServer);
            command = ArenaRelayCommand.parse(List.of(arguments));
        }
        catch (IllegalArgumentException failure) { reply.accept("远程竞技命令无效：" + failure.getMessage()); return; }
        source.execute(actor, targetServer, command, transport.acquireRelaySubmission(actor.id()), reply, outbound);
    }

    boolean close() { closing = true; return source.close(); }

    void receive(byte[] encoded) {
        if (closing || !enabled || !ArenaRelayPacketCodec.isPacket(encoded)) return;
        final ArenaRelayPacket packet;
        try { packet = RelayPacketAuthentication.arenaIncoming(encoded, settings); }
        catch (IllegalArgumentException rejected) {
            transport.warnRejectedRelay("Rejected unauthenticated arena relay packet"); return;
        }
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
            if (!routes.containsKey(request.actorId()) && routes.size() >= 4096)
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
        if (closing || !enabled || route == null || route.expiresAt() <= now || transport.hasOnlinePlayer(player)) return;
        ArenaRelayPacket notice = networkPolicy.coordinate(new ArenaRelayPacket(ArenaRelayPacket.Kind.NOTICE, settings.serverId(), route.peer(),
                UUID.randomUUID(), player, List.of(), PeerRelayResponse.bound(message, ArenaRelayPacket.MAX_RESPONSE_BYTES, "远程竞技操作未返回结果。"),
                now, now + ArenaRelayPacket.MAX_LIFETIME_MILLIS));
        transport.forwardTrustedServer(route.peer(), ArenaRelayPacketCodec.encode(notice, settings.secretFor(route.peer())));
    }

    private void respond(ArenaRelayPacket request, String response) {
        ArenaRelayPacket packet = ArenaRelayPacket.response(request,
                PeerRelayResponse.bound(response, ArenaRelayPacket.MAX_RESPONSE_BYTES, "远程竞技操作未返回结果。"));
        transport.forwardTrustedServer(request.sourceServer(),
                ArenaRelayPacketCodec.encode(packet, settings.secretFor(request.sourceServer())));
    }

    private void receiveResponse(ArenaRelayPacket response) { source.receiveResponse(response, outbound); }

    private void dispatchPending() { if (!closing && enabled) source.dispatch(outbound); }

    private record Route(String peer, long expiresAt) { }
    private static final class ReceiveWindow { private long started; private int count; }
}
