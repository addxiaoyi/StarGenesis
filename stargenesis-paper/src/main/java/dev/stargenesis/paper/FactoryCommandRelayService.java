package dev.stargenesis.paper;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Relays eligible member commands to the one server that owns the factory checkpoint. */
final class FactoryCommandRelayService {
    private final JavaPlugin plugin;
    private final ProtocolRelaySettings settings;
    private final boolean relayEnabled;
    private final FactoryService factoryService;
    private final FactoryRelayOutboxStore outbox;
    private final FactoryRelayOutboxService source;
    private final Set<UUID> activeRequests = new HashSet<>();
    private ProtocolNetworkService transport;
    private FactoryRelayOutboxService.Transport outbound;
    private volatile boolean closing;

    FactoryCommandRelayService(JavaPlugin plugin, ProtocolRelaySettings settings,
                               FactoryService factoryService, boolean relayEnabled) throws IOException {
        this.plugin = plugin;
        this.settings = settings;
        this.factoryService = factoryService;
        this.relayEnabled = relayEnabled;
        outbox = new FactoryRelayOutboxStore(plugin.getDataFolder().toPath());
        source = new FactoryRelayOutboxService(outbox, settings,
                work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure));
    }

    boolean enabled() {
        return relayEnabled && settings.enabled();
    }

    List<String> trustedPeers() {
        return enabled() ? settings.trustedServers().stream().sorted().toList() : List.of();
    }

    void attach(ProtocolNetworkService network) {
        transport = network;
        outbound = new FactoryRelayOutboxService.Transport() {
            @Override public boolean forward(String peer, byte[] packet) { return network.forwardTrustedServer(peer, packet); }
            @Override public boolean online(UUID actor) { return network.hasOnlinePlayer(actor); }
            @Override public boolean stillConnected(UUID actor) { return network.isRelayPlayerConnected(actor); }
            @Override public void feedback(UUID actor, String message) { network.feedback(actor, message); }
        };
        if (enabled()) {
            plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin,
                    task -> dispatchPending(), 20, 20);
        }
    }

    void execute(UUID actorId, String targetServer, String[] arguments, Consumer<String> reply) {
        if (!enabled()) {
            reply.accept("跨服工厂命令需要启用 protocol-relay 并配置受信 peer。");
            return;
        }
        if (!settings.trustedServers().contains(targetServer)) {
            reply.accept("目标服务器不在受信 peer 列表中。");
            return;
        }
        final List<String> command;
        try {
            command = FactoryRelayCommandRules.validate(arguments);
        } catch (IllegalArgumentException failure) {
            reply.accept("远程工厂命令无效：" + failure.getMessage());
            return;
        }
        if (actorId == null) {
            reply.accept("跨服工厂命令需要玩家身份。");
            return;
        }
        FactoryRelayPacket request = FactoryRelayPacket.request(settings.serverId(), targetServer,
                UUID.randomUUID(), actorId, command);
        source.save(request, transport.acquireRelaySubmission(actorId), reply, outbound);
    }

    void receive(byte[] encoded) {
        if (closing || !enabled() || !FactoryRelayPacketCodec.isPacket(encoded)) return;
        final AuthenticatedPacket authenticated;
        try {
            authenticated = authenticate(encoded);
        } catch (IllegalArgumentException failure) {
            transport.warnRejectedRelay("Rejected cross-server factory packet: " + failure.getMessage());
            return;
        }
        FactoryRelayPacket packet = authenticated.packet();
        if (packet.kind() == FactoryRelayPacket.Kind.REQUEST) receiveRequest(packet, authenticated.peer());
        else source.receiveResponse(packet, authenticated.peer(), outbound);
    }

    private void receiveRequest(FactoryRelayPacket request, String peer) {
        try {
            FactoryRelayCommandRules.validate(request.arguments().toArray(String[]::new));
        } catch (IllegalArgumentException failure) {
            sendResponse(peer, request, "远程工厂命令无效：" + failure.getMessage());
            return;
        }
        if (!activeRequests.add(request.requestId())) return;
        // Receipt lookup shares the factory worker and admission limit with writes, including cached retries.
        factoryService.executeRelayed(request, result -> completeRequest(request, peer, result));
    }

    private void completeRequest(FactoryRelayPacket request, String peer, String result) {
        activeRequests.remove(request.requestId());
        if (result != null) sendResponse(peer, request, result);
    }

    private void sendResponse(String peer, FactoryRelayPacket request, String message) {
        if (closing || transport == null) return;
        FactoryRelayPacket response = FactoryRelayPacket.response(settings.serverId(), peer,
                request.requestId(), request.actorId(), boundResponse(message));
        transport.forwardTrustedServer(peer,
                FactoryRelayPacketCodec.encode(response, settings.secretFor(peer)));
    }

    private AuthenticatedPacket authenticate(byte[] encoded) {
        for (String peer : settings.trustedServers()) {
            try {
                FactoryRelayPacket packet = FactoryRelayPacketCodec.decode(encoded, settings.secretFor(peer),
                        settings.serverId(), Set.of(peer));
                return new AuthenticatedPacket(peer, packet);
            } catch (IllegalArgumentException rejectedForThisPeer) {
                // The packet must authenticate as exactly one configured server peer.
            }
        }
        throw new IllegalArgumentException("No configured peer authenticated the factory relay packet");
    }

    private void dispatchPending() {
        if (!closing && enabled() && outbound != null) source.dispatch(outbound);
    }

    boolean close() {
        closing = true;
        return source.close();
    }

    static String boundResponse(String response) {
        return PeerRelayResponse.bound(response, FactoryRelayPacket.MAX_RESPONSE_BYTES, "远程工厂操作未返回结果。");
    }

    private record AuthenticatedPacket(String peer, FactoryRelayPacket packet) { }
}
