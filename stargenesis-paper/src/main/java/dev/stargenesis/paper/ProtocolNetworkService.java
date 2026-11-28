package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.ProtocolDelivery;
import dev.stargenesis.sim.ProtocolMailboxHub;
import dev.stargenesis.sim.ProtocolMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Comparator;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Owns the shared queue on Paper's global scheduler and persists inboxes on each recipient scheduler. */
final class ProtocolNetworkService implements PluginMessageListener {
    private static final String BUNGEE_CHANNEL = ProtocolRelayProxyFrame.BUNGEE_CHANNEL;
    private static final long MESSAGE_TTL_STEPS = 1_200;
    private static final long RELAY_RETRY_MILLIS = 5_000;

    private final JavaPlugin plugin;
    private final ProtocolInboxStore inboxStore;
    private final UUID sessionId = UUID.randomUUID();
    private final ProtocolRelaySettings relaySettings;
    private final ProtocolRelayOutboxStore relayOutbox;
    private final Map<AgentId, Player> onlinePlayers = new HashMap<>();
    private final Set<UUID> connectedRelayPlayers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean stopped;
    private final Map<MessageIdentity, String> senderNames = new HashMap<>();
    private final Set<AgentId> flushing = new HashSet<>();
    private final Map<UUID, Long> lastRelayAttempts = new HashMap<>();
    private final RelayIngressQueue relayIngress = new RelayIngressQueue();
    private final PlayerRequestGate relaySubmissions = new PlayerRequestGate();
    private final ProtocolTaskQueues tasks = new ProtocolTaskQueues();
    private ProtocolMailboxHub hub;
    private BiPredicate<Player, ProtocolRelayPacket> relayReceiver;
    private FactoryCommandRelayService factoryCommandRelay;
    private ArenaCommandRelayService arenaCommandRelay;

    ProtocolNetworkService(JavaPlugin plugin, ProtocolInboxStore inboxStore, ProtocolRelaySettings relaySettings) {
        this.plugin = plugin;
        this.inboxStore = inboxStore;
        this.relaySettings = relaySettings;
        relayOutbox = relaySettings.enabled() ? new ProtocolRelayOutboxStore(plugin.getDataFolder().toPath()) : null;
    }

    void start(BiPredicate<Player, ProtocolRelayPacket> relayReceiver) {
        this.relayReceiver = relayReceiver;
        if (relaySettings.enabled()) {
            plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
            plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, BUNGEE_CHANNEL, this);
            plugin.getLogger().info("Cross-server protocol relay enabled | server=" + relaySettings.serverId()
                    + " | trusted-peers=" + relaySettings.trustedServers().size());
        }
        plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> tick(), 20, 20);
    }

    void stop() {
        stopped = true;
        connectedRelayPlayers.clear();
        relayIngress.close();
        relaySubmissions.close();
        tasks.close();
        if (!relaySettings.enabled()) return;
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, BUNGEE_CHANNEL, this);
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
    }

    void setFactoryCommandRelay(FactoryCommandRelayService relay) {
        factoryCommandRelay = relay;
        relay.attach(this);
    }

    void setArenaCommandRelay(ArenaCommandRelayService relay) {
        arenaCommandRelay = relay;
        relay.attach(this);
    }

    void playerJoined(Player player, ProtocolChipState state) {
        if (stopped) return;
        AgentId participant = new AgentId(player.getUniqueId());
        Set<String> protocols = state.unlockedProtocolIds();
        connectedRelayPlayers.add(player.getUniqueId());
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
            if (stopped || !player.isOnline()) return;
            ProtocolMailboxHub queue = queue();
            onlinePlayers.put(participant, player);
            try {
                queue.register(participant, protocols);
                flush(participant);
            } catch (IllegalArgumentException | IllegalStateException failure) {
                sendTo(participant, "协议服务暂时无法登记玩家：" + failure.getMessage());
            }
        });
    }

    void playerQuit(UUID playerId) {
        // Update at the event, before a potentially delayed global callback can delete an acknowledgement.
        connectedRelayPlayers.remove(playerId);
        if (stopped) return;
        AgentId participant = new AgentId(playerId);
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
            onlinePlayers.remove(participant);
            if (hub != null) hub.retireIfIdle(participant);
        });
    }

    void send(UUID senderId, String senderName, ProtocolChipState senderState,
              Player recipient, Supplier<ProtocolChipState> readRecipient, String protocolId, String payload) {
        if (!senderState.ownerId().equals(senderId))
            throw new IllegalArgumentException("Protocol chip state belongs to another player");
        UUID recipientId = recipient.getUniqueId();
        Runnable unavailable = () -> feedback(senderId, "协议消息未发送：排队过期或目标离线，请重新发送。");
        try {
            if (!tasks.local(senderId, recipientId,
                    (work, retired) -> recipient.getScheduler().execute(plugin, work, retired, 1L), () -> {
                final ProtocolChipState state;
                try {
                    state = readRecipient.get();
                    if (!state.ownerId().equals(recipientId))
                        throw new IllegalArgumentException("Protocol chip state belongs to another player");
                } catch (IllegalArgumentException | IllegalStateException failure) {
                    feedback(senderId, "协议消息未发送：" + failure.getMessage());
                    return null;
                }
                return () -> sendPrepared(senderId, senderName, senderState, recipientId, state, protocolId, payload);
            }, work -> {
                try { plugin.getServer().getGlobalRegionScheduler().execute(plugin, work); }
                catch (org.bukkit.plugin.IllegalPluginAccessException stopped) {
                    throw new java.util.concurrent.RejectedExecutionException(stopped);
                }
            }, unavailable)) feedback(senderId, "协议请求过于频繁或队列繁忙，消息未发送；请稍后重试。");
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            unavailable.run();
        }
    }

    private void sendPrepared(UUID senderId, String senderName, ProtocolChipState senderState,
                              UUID recipientId, ProtocolChipState recipientState, String protocolId, String payload) {
        AgentId senderAgent = new AgentId(senderId);
        AgentId recipientAgent = new AgentId(recipientId);
        Set<String> senderProtocols = senderState.unlockedProtocolIds();
        Set<String> recipientProtocols = recipientState.unlockedProtocolIds();
        ProtocolMailboxHub queue = queue();
        try {
            if (!onlinePlayers.containsKey(senderAgent) || !onlinePlayers.containsKey(recipientAgent)) {
                sendTo(senderAgent, "收件人已离线，请重新发送消息。");
                return;
            }
            queue.register(senderAgent, senderProtocols);
            queue.register(recipientAgent, recipientProtocols);
            ProtocolDelivery delivery = queue.send(senderAgent, recipientAgent, protocolId, payload,
                    MESSAGE_TTL_STEPS);
            if (delivery.status() != ProtocolDelivery.Status.QUEUED) {
                sendTo(senderAgent, "协议消息未发送：" + delivery.reason());
                return;
            }
            senderNames.put(MessageIdentity.of(delivery.message()), senderName);
            sendTo(senderAgent, "消息已排队，等待收件箱保存。");
            flush(recipientAgent);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            sendTo(senderAgent, "协议消息未发送：" + failure.getMessage());
        }
    }

    void sendRelay(UUID senderId, String senderName, ProtocolChipState senderState,
                   UUID recipientId, String targetServer, String protocolId, String payload, Consumer<String> rejected) {
        if (!relaySettings.enabled()) throw new IllegalStateException("Cross-server protocol relay is disabled");
        if (!senderState.ownerId().equals(senderId) || !senderState.equippedProtocolId().equals(protocolId))
            throw new IllegalArgumentException("Equipped protocol chip does not authorize this relay");
        if (!relaySettings.trustedServers().contains(targetServer))
            throw new IllegalArgumentException("Target server is not in the trusted relay list");
        submitRelay(senderId, () -> {
            long now = System.currentTimeMillis();
            UUID messageId = UUID.randomUUID();
            ProtocolRelayPacket packet;
            try {
                packet = new ProtocolRelayPacket(relaySettings.serverId(), targetServer, messageId,
                        senderId, senderName, recipientId, protocolId, payload, now,
                        Math.addExact(now, ProtocolRelayPacketCodec.MAX_LIFETIME_MILLIS));
                relayOutbox.save(messageId, ProtocolRelayPacketCodec.encode(packet, relaySettings.secretFor(targetServer)));
            } catch (IllegalArgumentException | IllegalStateException | IOException failure) {
                sendTo(new AgentId(senderId), RelayStoragePaths.failureMessage("跨服协议消息未能排队：", failure));
                if (failure instanceof RelayStoragePaths.CommitUncertainException)
                    plugin.getLogger().log(java.util.logging.Level.WARNING, "Protocol relay outbox paused", failure);
                return;
            }
            sendTo(new AgentId(senderId), "跨服协议消息已进入持久发件箱，等待目标服务器确认。");
            dispatchPendingRelays();
        }, rejected);
    }

    PlayerRequestGate.Permit acquireRelaySubmission(UUID actor) { return relaySubmissions.tryAcquire(actor); }

    boolean isRelayPlayerConnected(UUID actor) { return !stopped && connectedRelayPlayers.contains(actor); }

    void submitRelay(UUID actor, Runnable operation, Consumer<String> rejected) {
        try {
            if (!relaySubmissions.schedule(actor,
                    work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work), operation,
                    () -> rejected.accept("跨服请求排队已超过 30 秒，未创建发件箱记录；请重新提交。")))
                rejected.accept("跨服请求过于频繁或队列繁忙，未进入发件箱；请稍后重试。");
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            rejected.accept("跨服请求调度不可用，未进入发件箱；请稍后重试。");
        }
    }

    private ProtocolMailboxHub queue() {
        if (hub == null) hub = new ProtocolMailboxHub();
        return hub;
    }

    private void tick() {
        if (hub != null) {
            for (ProtocolDelivery delivery : hub.advance()) {
                senderNames.remove(MessageIdentity.of(delivery.message()));
                sendTo(delivery.message().sender(), "发给 " + delivery.message().recipient().value()
                        + " 的协议消息已过期。");
            }
            for (AgentId recipient : hub.pendingRecipients()) flush(recipient);
            for (AgentId participant : hub.participants()) {
                if (!onlinePlayers.containsKey(participant)) hub.retireIfIdle(participant);
            }
        }
        if (relaySettings.enabled()) dispatchPendingRelays();
    }

    @Override
    public void onPluginMessageReceived(String channel, Player carrier, byte[] message) {
        if (!BUNGEE_CHANNEL.equals(channel) || !relaySettings.enabled()) return;
        try {
            if (!relayIngress.submit(carrier.getUniqueId(), message,
                    task -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, task), this::receiveRelay))
                warnRejectedRelay("Dropped relay frame before scheduling (invalid frame or ingress capacity)");
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            // Admission is released even if shutdown races with scheduling. The source can retry.
        }
    }

    void warnRejectedRelay(String reason) {
        if (relayIngress.shouldWarn()) plugin.getLogger().warning(reason + " (relay rejection warnings limited to one per 10 seconds)");
    }

    private void receiveRelay(byte[] encoded) {
        if (ProtocolRelayAcknowledgementCodec.isAcknowledgement(encoded)) {
            receiveAcknowledgement(encoded);
        } else if (ProtocolRelayPacketCodec.isPacket(encoded)) {
            receivePacket(encoded);
        } else if (FactoryRelayPacketCodec.isPacket(encoded) && factoryCommandRelay != null) {
            factoryCommandRelay.receive(encoded);
        } else if (ArenaRelayPacketCodec.isPacket(encoded) && arenaCommandRelay != null) {
            arenaCommandRelay.receive(encoded);
        } else {
            warnRejectedRelay("Rejected unknown cross-server protocol message frame");
        }
    }

    private void receivePacket(byte[] encoded) {
        final ProtocolRelayPacket packet;
        try {
            packet = decodeFromTrustedPeer(encoded, System.currentTimeMillis());
        } catch (IllegalArgumentException failure) {
            warnRejectedRelay("Rejected cross-server protocol packet: " + failure.getMessage());
            return;
        }
        Player recipient = onlinePlayers.get(new AgentId(packet.recipientId()));
        if (recipient == null || relayReceiver == null) return;
        try {
            if (!tasks.receive(packet.recipientId(),
                    (work, retired) -> recipient.getScheduler().execute(plugin, work, retired, 1L), () -> {
                boolean accepted;
                try {
                    accepted = relayReceiver.test(recipient, packet);
                } catch (RuntimeException failure) {
                    plugin.getLogger().warning("Cross-server protocol inbox rejected a message: "
                            + failure.getClass().getSimpleName());
                    // Storage/processing failure has no definitive outcome. Leave the source
                    // outbox intact so its authenticated retry can reuse the durable receipt.
                    return;
                }
                boolean result = accepted;
                try {
                    plugin.getServer().getGlobalRegionScheduler().execute(plugin, () ->
                            sendAcknowledgement(packet, result));
                } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
                    // The committed receipt remains available for the source's retry after restart.
                }
            })) warnRejectedRelay("Dropped protocol message before recipient scheduling (recipient capacity)");
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            // No terminal ACK when the recipient scheduler is unavailable.
        }
    }

    private ProtocolRelayPacket decodeFromTrustedPeer(byte[] encoded, long nowMillis) {
        for (String peer : relaySettings.trustedServers()) {
            try {
                return ProtocolRelayPacketCodec.decode(encoded, relaySettings.secretFor(peer),
                        relaySettings.serverId(), Set.of(peer), nowMillis);
            } catch (IllegalArgumentException rejectedForThisPeer) {
                // The authenticated packet must match exactly one configured peer key.
            }
        }
        throw new IllegalArgumentException("No configured peer authenticated the relay packet");
    }

    private ProtocolRelayAcknowledgement decodeAcknowledgementFromTrustedPeer(byte[] encoded, long nowMillis) {
        for (String peer : relaySettings.trustedServers()) {
            try {
                return ProtocolRelayAcknowledgementCodec.decode(encoded, relaySettings.secretFor(peer),
                        relaySettings.serverId(), Set.of(peer), nowMillis);
            } catch (IllegalArgumentException rejectedForThisPeer) {
                // The authenticated acknowledgement must match exactly one configured peer key.
            }
        }
        throw new IllegalArgumentException("No configured peer authenticated the relay acknowledgement");
    }

    private void sendAcknowledgement(ProtocolRelayPacket packet, boolean accepted) {
        ProtocolRelayAcknowledgement acknowledgement = new ProtocolRelayAcknowledgement(
                relaySettings.serverId(), packet.sourceServer(), packet.messageId(), accepted,
                System.currentTimeMillis());
        sendForward(packet.sourceServer(), ProtocolRelayAcknowledgementCodec.encode(
                acknowledgement, relaySettings.secretFor(packet.sourceServer())));
    }

    private void receiveAcknowledgement(byte[] encoded) {
        final ProtocolRelayAcknowledgement acknowledgement;
        try {
            acknowledgement = decodeAcknowledgementFromTrustedPeer(encoded, System.currentTimeMillis());
        } catch (IllegalArgumentException failure) {
            warnRejectedRelay("Rejected cross-server protocol acknowledgement: " + failure.getMessage());
            return;
        }
        try {
            ProtocolRelayOutboxStore.PendingRelay pending = relayOutbox.load(acknowledgement.messageId()).orElse(null);
            if (pending == null) return;
            ProtocolRelayPacket packet = decodePending(pending);
            if (!packet.sourceServer().equals(relaySettings.serverId())
                    || !packet.targetServer().equals(acknowledgement.sourceServer())) return;
            try { relayOutbox.remove(acknowledgement.messageId()); }
            catch (RelayStoragePaths.CommitUncertainException failure) {
                sendTo(new AgentId(packet.senderId()), RelayStoragePaths.failureMessage("", failure));
                throw failure;
            }
            lastRelayAttempts.remove(acknowledgement.messageId());
            sendTo(new AgentId(packet.senderId()), acknowledgement.accepted()
                    ? "跨服协议消息已写入目标收件箱。" : "目标服务器拒绝了跨服协议消息。");
        } catch (IOException | IllegalArgumentException failure) {
            plugin.getLogger().warning("Could not acknowledge cross-server protocol packet: " + failure.getMessage());
        }
    }

    private void dispatchPendingRelays() {
        if (relayOutbox.isPaused()) return;
        List<Player> carriers = onlinePlayers.values().stream().filter(Player::isOnline)
                .sorted(Comparator.comparing(player -> player.getUniqueId().toString())).toList();
        if (carriers.isEmpty()) return;
        final List<ProtocolRelayOutboxStore.PendingRelay> pending;
        try {
            pending = relayOutbox.loadAll();
        } catch (IOException failure) {
            plugin.getLogger().warning("Could not read cross-server protocol outbox: " + failure.getMessage());
            return;
        }
        long now = System.currentTimeMillis();
        for (ProtocolRelayOutboxStore.PendingRelay record : pending) {
            if (relayOutbox.isPaused()) return;
            if (now - lastRelayAttempts.getOrDefault(record.messageId(), 0L) < RELAY_RETRY_MILLIS) continue;
            try {
                ProtocolRelayPacket packet = decodePending(record);
                if (sendForward(packet.targetServer(), record.packet(), carriers.get(0)))
                    lastRelayAttempts.put(record.messageId(), now);
            } catch (IllegalArgumentException expiredOrInvalid) {
                try {
                    relayOutbox.remove(record.messageId());
                    lastRelayAttempts.remove(record.messageId());
                } catch (IOException failure) {
                    plugin.getLogger().warning("Could not remove expired relay packet: " + failure.getMessage());
                }
            }
        }
    }

    private ProtocolRelayPacket decodePending(ProtocolRelayOutboxStore.PendingRelay record) {
        for (String target : relaySettings.trustedServers()) {
            try {
                ProtocolRelayPacket packet = ProtocolRelayPacketCodec.decode(record.packet(), relaySettings.secretFor(target),
                        target, Set.of(relaySettings.serverId()), System.currentTimeMillis());
                if (!packet.messageId().equals(record.messageId()))
                    throw new IllegalArgumentException("Outbox identity does not match its signed packet");
                return packet;
            } catch (IllegalArgumentException ignored) {
                // Try the next configured destination. Invalid or expired records are removed if none match.
            }
        }
        throw new IllegalArgumentException("Relay packet is invalid or expired");
    }

    boolean forwardTrustedServer(String targetServer, byte[] payload) {
        if (!relaySettings.enabled() || !relaySettings.trustedServers().contains(targetServer)) return false;
        List<? extends Player> carriers = plugin.getServer().getOnlinePlayers().stream().filter(Player::isOnline)
                .sorted(Comparator.comparing(player -> player.getUniqueId().toString())).toList();
        if (carriers.isEmpty()) return false;
        return sendForward(targetServer, payload, carriers.get(0));
    }

    private void sendForward(String targetServer, byte[] payload) {
        forwardTrustedServer(targetServer, payload);
    }

    private boolean sendForward(String targetServer, byte[] payload, Player carrier) {
        try {
            byte[] forwarding = ProtocolRelayProxyFrame.encodeBungeeForward(targetServer, payload);
            boolean scheduled = tasks.forward(carrier.getUniqueId(),
                    (work, retired) -> carrier.getScheduler().execute(plugin, work, retired, 1L),
                    () -> carrier.sendPluginMessage(plugin, BUNGEE_CHANNEL, forwarding));
            if (!scheduled) warnRejectedRelay("Dropped relay forwarding before carrier scheduling (carrier capacity)");
            return scheduled;
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            return false;
        }
    }

    private void flush(AgentId recipient) {
        Player player = onlinePlayers.get(recipient);
        if (player == null || !flushing.add(recipient)) return;
        List<ProtocolMessage> messages = hub.pendingMessages(recipient);
        if (messages.isEmpty()) {
            flushing.remove(recipient);
            return;
        }
        List<ProtocolInboxEntry> entries = messages.stream().map(message -> new ProtocolInboxEntry(message,
                senderNames.getOrDefault(MessageIdentity.of(message), shortId(message.sender().value())), sessionId)).toList();
        boolean scheduled = player.getScheduler().execute(plugin, () -> {
            try {
                ProtocolInboxCheckpoint current = inboxStore.load(player);
                ProtocolInboxCheckpoint updated = current.append(entries);
                if (!updated.equals(current)) inboxStore.save(player, updated);
                plugin.getServer().getGlobalRegionScheduler().execute(plugin,
                        () -> finishFlush(recipient, messages, null));
            } catch (IllegalArgumentException | IllegalStateException failure) {
                plugin.getServer().getGlobalRegionScheduler().execute(plugin,
                        () -> finishFlush(recipient, List.of(), failure.getMessage()));
            }
        }, () -> plugin.getServer().getGlobalRegionScheduler().execute(plugin,
                () -> finishFlush(recipient, List.of(), null)), 1L);
        if (!scheduled) {
            flushing.remove(recipient);
            onlinePlayers.remove(recipient, player);
        }
    }

    private void finishFlush(AgentId recipient, List<ProtocolMessage> persisted, String failure) {
        flushing.remove(recipient);
        if (failure == null && !persisted.isEmpty()) {
            try {
                hub.acknowledgePersisted(recipient, persisted);
                persisted.forEach(message -> senderNames.remove(MessageIdentity.of(message)));
                sendTo(recipient, "收件箱新增 " + persisted.size() + " 条协议消息。");
            } catch (IllegalArgumentException | IllegalStateException stateFailure) {
                plugin.getLogger().warning("Could not acknowledge persisted protocol messages for "
                        + recipient.value() + ": " + stateFailure.getMessage());
            }
        } else if (failure != null) {
            plugin.getLogger().warning("Could not persist protocol inbox for " + recipient.value() + ": " + failure);
            sendTo(recipient, "收件箱无法保存待投递消息。请清理或修复 /genesis protocol inbox。");
        }
        if (failure == null && onlinePlayers.containsKey(recipient)) flush(recipient);
        else if (hub != null) hub.retireIfIdle(recipient);
    }

    private void sendTo(AgentId recipient, String message) {
        Player player = onlinePlayers.get(recipient);
        if (player == null) return;
        try {
            tasks.notify(recipient.value(),
                    (work, retired) -> player.getScheduler().execute(plugin, work, retired, 1L),
                    () -> player.sendMessage(Component.text(message)));
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            // Feedback is best effort, including during shutdown.
        }
    }

    void feedback(UUID recipientId, String message) {
        feedback(recipientId, message, null);
    }

    void feedback(UUID recipientId, String message, String permission) {
        var scheduledPlayer = new java.util.concurrent.atomic.AtomicReference<Player>();
        try {
            tasks.notify(recipientId, (work, retired) -> {
                plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                    Player player = plugin.getServer().getPlayer(recipientId);
                    if (player == null || !player.isOnline()) { retired.run(); return; }
                    scheduledPlayer.set(player);
                    try {
                        if (!player.getScheduler().execute(plugin, work, retired, 1L)) retired.run();
                    } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
                        retired.run();
                    }
                });
                return true;
            }, () -> {
                Player player = scheduledPlayer.get();
                if (player != null && player.isOnline() && (permission == null || player.hasPermission(permission)))
                    player.sendMessage(Component.text(message));
            });
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            // Scheduling failures release the notification permit.
        }
    }

    boolean hasOnlinePlayer(UUID playerId) {
        Player player = plugin.getServer().getPlayer(playerId);
        return player != null && player.isOnline();
    }

    private static String shortId(UUID uuid) {
        return uuid.toString().substring(0, 8);
    }

    private record MessageIdentity(AgentId sender, long sentAt, long sequence) {
        private static MessageIdentity of(ProtocolMessage message) {
            return new MessageIdentity(message.sender(), message.sentAt(), message.sequence());
        }
    }
}
