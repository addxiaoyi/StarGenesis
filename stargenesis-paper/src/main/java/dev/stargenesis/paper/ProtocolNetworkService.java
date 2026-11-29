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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Comparator;
import java.util.function.Consumer;

/** Owns the shared queue on the global scheduler; personal storage uses its serial worker. */
final class ProtocolNetworkService implements PluginMessageListener {
    private static final String BUNGEE_CHANNEL = ProtocolRelayProxyFrame.BUNGEE_CHANNEL;
    private static final long MESSAGE_TTL_STEPS = 1_200;

    private final JavaPlugin plugin;
    private final ProtocolPlayerStore playerStore;
    private final UUID sessionId = UUID.randomUUID();
    private final ProtocolRelaySettings relaySettings;
    private final ProtocolRelayOutboxStore relayOutbox;
    private final ProtocolRelayOutboxService source;
    private final ProtocolRelayOutboxService.Transport outbound;
    private final Map<AgentId, Player> onlinePlayers = new HashMap<>();
    private final Map<UUID, Player> connectedRelayPlayers = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean stopped;
    private final Map<MessageIdentity, String> senderNames = new HashMap<>();
    private final ProtocolDeliveryTracker flushing = new ProtocolDeliveryTracker();
    private final RelayIngressQueue relayIngress = new RelayIngressQueue();
    private final PlayerRequestGate relaySubmissions = new PlayerRequestGate();
    private final ProtocolTaskQueues tasks = new ProtocolTaskQueues();
    private ProtocolMailboxHub hub;
    private RelayReceiver relayReceiver;
    private FactoryCommandRelayService factoryCommandRelay;
    private ArenaCommandRelayService arenaCommandRelay;

    ProtocolNetworkService(JavaPlugin plugin, ProtocolPlayerStore playerStore, ProtocolRelaySettings relaySettings) {
        this.plugin = plugin;
        this.playerStore = playerStore;
        this.relaySettings = relaySettings;
        relayOutbox = relaySettings.enabled() ? new ProtocolRelayOutboxStore(plugin.getDataFolder().toPath()) : null;
        source = relayOutbox == null ? null : new ProtocolRelayOutboxService(relayOutbox, relaySettings,
                work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure));
        outbound = new ProtocolRelayOutboxService.Transport() {
            @Override public boolean available() { return onlinePlayers.values().stream().anyMatch(Player::isOnline); }
            @Override public boolean forward(String target, byte[] packet) { return forwardTrustedServer(target, packet); }
            @Override public void feedback(UUID actor, String message) { sendTo(new AgentId(actor), message); }
        };
    }

    void start(RelayReceiver relayReceiver) {
        this.relayReceiver = relayReceiver;
        if (relaySettings.enabled()) {
            plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
            plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, BUNGEE_CHANNEL, this);
            plugin.getLogger().info("Cross-server protocol relay enabled | server=" + relaySettings.serverId()
                    + " | trusted-peers=" + relaySettings.trustedServers().size());
        }
        plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> tick(), 20, 20);
    }

    boolean stop() {
        stopped = true;
        connectedRelayPlayers.clear();
        relayIngress.close();
        relaySubmissions.close();
        tasks.close();
        if (!relaySettings.enabled()) return true;
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, BUNGEE_CHANNEL, this);
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
        return source.close();
    }

    void setFactoryCommandRelay(FactoryCommandRelayService relay) {
        factoryCommandRelay = relay;
        relay.attach(this);
    }

    void setArenaCommandRelay(ArenaCommandRelayService relay) {
        arenaCommandRelay = relay;
        relay.attach(this);
    }

    void playerConnected(Player player) {
        if (stopped) return;
        UUID id = player.getUniqueId();
        connectedRelayPlayers.put(id, player);
        scheduleGlobal(() -> {
            if (!stopped && connectedRelayPlayers.get(id) == player) onlinePlayers.put(new AgentId(id), player);
        });
    }

    void playerJoined(Player player, ProtocolChipState state) {
        if (stopped) return;
        AgentId participant = new AgentId(player.getUniqueId());
        Set<String> protocols = state.unlockedProtocolIds();
        scheduleGlobal(() -> {
            if (stopped || connectedRelayPlayers.get(participant.value()) != player) return;
            ProtocolMailboxHub queue = queue();
            try {
                queue.register(participant, protocols);
                flush(participant);
            } catch (IllegalArgumentException | IllegalStateException failure) {
                sendTo(participant, "协议服务暂时无法登记玩家：" + failure.getMessage());
            }
        });
    }

    void playerQuit(Player player) {
        UUID id = player.getUniqueId();
        // Exact connection identity prevents a late quit from removing a subsequent login.
        removeConnection(connectedRelayPlayers, id, player);
        if (stopped) return;
        AgentId participant = new AgentId(id);
        scheduleGlobal(() -> {
            removeConnection(onlinePlayers, participant, player);
            if (hub != null && !onlinePlayers.containsKey(participant) && !flushing.contains(participant)) hub.retireIfIdle(participant);
        });
    }

    void send(Player sender, Player recipient, String protocolId, String payload) {
        UUID senderId = sender.getUniqueId(), recipientId = recipient.getUniqueId();
        String senderName = sender.getName();
        PlayerRequestGate.Permit sourcePermit = tasks.acquireSubmission(senderId);
        if (sourcePermit == null) { feedback(senderId, "协议请求过于频繁或队列繁忙，消息未发送；请稍后重试。"); return; }
        Runnable unavailable = () -> { sourcePermit.close(); feedback(senderId, "协议消息未发送：排队过期或目标离线，请重新发送。"); };
        playerStore.loadChip(sender, sourcePermit::current, (senderState, failure) -> {
            if (failure != null || !sender.hasPermission("stargenesis.protocol")
                    || !senderState.equippedProtocolId().equals(protocolId)) {
                sourcePermit.close();
                feedback(senderId, failure == null ? "请先在 /genesis protocol 中解锁并装备入门芯片。" : "协议消息未发送：" + failure.getMessage());
                return;
            }
            if (!sourcePermit.current()) { unavailable.run(); return; }
            try {
                if (!tasks.localAsync(sourcePermit, recipientId,
                        (work, retired) -> recipient.getScheduler().execute(plugin, work, retired, 1L), ready -> {
                    if (!recipient.hasPermission("stargenesis.protocol")) {
                        feedback(senderId, "协议消息未发送：目标玩家没有接收协议消息的权限。");
                        ready.accept(null); return;
                    }
                    playerStore.loadChip(recipient, sourcePermit::current, (state, problem) -> {
                        if (problem != null || !recipient.hasPermission("stargenesis.protocol")
                                || !state.equippedProtocolId().equals(protocolId)) {
                            feedback(senderId, "协议消息未发送：" + (problem == null ? "目标玩家尚未装备兼容的协议芯片。" : problem.getMessage()));
                            ready.accept(null); return;
                        }
                        ready.accept(() -> {
                            if (connectedRelayPlayers.get(senderId) != sender || connectedRelayPlayers.get(recipientId) != recipient) {
                                unavailable.run(); return;
                            }
                            sendPrepared(senderId, senderName, senderState, recipientId, state, protocolId, payload);
                        });
                    }, () -> { ready.accept(null); unavailable.run(); });
                }, work -> {
                    if (!scheduleGlobal(work)) throw new java.util.concurrent.RejectedExecutionException();
                }, unavailable)) feedback(senderId, "协议请求过于频繁或队列繁忙，消息未发送；请稍后重试。");
            } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
                unavailable.run();
            }
        }, unavailable);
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

    void sendRelay(Player sender, UUID recipientId, String targetServer, String protocolId, String payload) {
        if (!relaySettings.enabled()) throw new IllegalStateException("Cross-server protocol relay is disabled");
        if (!relaySettings.trustedServers().contains(targetServer))
            throw new IllegalArgumentException("Target server is not in the trusted relay list");
        UUID senderId = sender.getUniqueId();
        String senderName = sender.getName();
        PlayerRequestGate.Permit permit = relaySubmissions.tryAcquire(senderId);
        Consumer<String> rejected = message -> feedback(senderId, message, "stargenesis.protocol");
        if (permit == null) { rejected.accept("跨服请求过于频繁或队列繁忙，未进入发件箱；请稍后重试。"); return; }
        playerStore.loadChip(sender, permit::current, (state, failure) -> {
            if (failure != null || !sender.hasPermission("stargenesis.protocol")
                    || !state.equippedProtocolId().equals(protocolId)) {
                permit.close();
                rejected.accept(failure == null ? "请先在 /genesis protocol 中解锁并装备入门芯片。" : "跨服协议消息无效：" + failure.getMessage());
                return;
            }
            source.save(new ProtocolRelayOutboxService.Submission(UUID.randomUUID(), senderId, senderName,
                    recipientId, targetServer, protocolId, payload), permit, rejected, outbound);
        }, permit::close);
    }

    /** Also accepts an already captured immutable chip, without reading player storage on this thread. */
    void sendRelay(UUID senderId, String senderName, ProtocolChipState senderState,
                   UUID recipientId, String targetServer, String protocolId, String payload, Consumer<String> rejected) {
        if (!relaySettings.enabled()) throw new IllegalStateException("Cross-server protocol relay is disabled");
        if (!senderState.ownerId().equals(senderId) || !senderState.equippedProtocolId().equals(protocolId))
            throw new IllegalArgumentException("Equipped protocol chip does not authorize this relay");
        if (!relaySettings.trustedServers().contains(targetServer))
            throw new IllegalArgumentException("Target server is not in the trusted relay list");
        source.save(new ProtocolRelayOutboxService.Submission(UUID.randomUUID(), senderId, senderName,
                recipientId, targetServer, protocolId, payload), relaySubmissions.tryAcquire(senderId), rejected, outbound);
    }

    PlayerRequestGate.Permit acquireRelaySubmission(UUID actor) { return relaySubmissions.tryAcquire(actor); }

    boolean isRelayPlayerConnected(UUID actor) { return !stopped && connectedRelayPlayers.containsKey(actor); }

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
        if (stopped) return;
        if (hub != null) {
            for (ProtocolDeliveryTracker.Expiry expired : flushing.advance(hub)) reportExpiry(expired);
            for (AgentId recipient : hub.pendingRecipients()) flush(recipient);
            for (AgentId participant : hub.participants()) {
                if (!onlinePlayers.containsKey(participant) && !flushing.contains(participant)) hub.retireIfIdle(participant);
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
            if (!tasks.receiveAsyncChecked(packet.recipientId(),
                    (work, retired) -> recipient.getScheduler().execute(plugin, work, retired, 1L), (admitted, done) -> {
                var answered = new java.util.concurrent.atomic.AtomicBoolean();
                Consumer<Boolean> result = accepted -> {
                    if (!answered.compareAndSet(false, true)) return;
                    if (accepted == null) {
                        if (!stopped) plugin.getLogger().warning("Cross-server protocol inbox rejected a message: storage unavailable, expired or busy");
                        done.run(); return;
                    }
                    if (!scheduleGlobal(() -> {
                        try { if (!stopped) sendAcknowledgement(packet, accepted); }
                        finally { done.run(); }
                    })) done.run();
                };
                try { relayReceiver.receive(recipient, packet, admitted, result); }
                catch (RuntimeException failure) {
                    plugin.getLogger().warning("Cross-server protocol inbox could not process a message: " + failure.getClass().getSimpleName());
                    result.accept(null);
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
                relaySettings.serverId(), packet.sourceServer(), packet.messageId(), ProtocolRelayPacketCodec.requestDigest(packet), accepted,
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
        source.receiveAcknowledgement(acknowledgement, outbound);
    }

    private void dispatchPendingRelays() { if (!stopped && source != null) source.dispatch(outbound); }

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
        if (stopped) return;
        Player player = onlinePlayers.get(recipient);
        if (player == null || flushing.contains(recipient)) return;
        List<ProtocolMessage> messages = hub.pendingMessages(recipient);
        if (messages.isEmpty()) return;
        List<ProtocolInboxEntry> entries = messages.stream().map(message -> new ProtocolInboxEntry(message,
                senderNames.getOrDefault(MessageIdentity.of(message), shortId(message.sender().value())), sessionId)).toList();
        ProtocolDeliveryTracker.Batch batch = flushing.begin(recipient, entries, hub.tick());
        Runnable abandoned = () -> scheduleGlobal(() -> finishFlush(recipient, batch, false, null));
        try {
            boolean scheduled = player.getScheduler().execute(plugin, () ->
                    playerStore.append(player, batch::admit, (checkpoint, failure) ->
                            scheduleGlobal(() -> finishFlush(recipient, batch, failure == null,
                                    failure == null ? null : failure.getMessage())), abandoned), abandoned, 1L);
            if (!scheduled) { removeConnection(onlinePlayers, recipient, player); finishFlush(recipient, batch, false, null); }
        } catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) {
            finishFlush(recipient, batch, false, null);
        }
    }

    private boolean scheduleGlobal(Runnable operation) {
        if (stopped) return false;
        try { plugin.getServer().getGlobalRegionScheduler().execute(plugin, operation); return true; }
        catch (org.bukkit.plugin.IllegalPluginAccessException | java.util.concurrent.RejectedExecutionException stopped) { return false; }
    }

    private void finishFlush(AgentId recipient, ProtocolDeliveryTracker.Batch batch, boolean committed, String failure) {
        if (stopped) return;
        final ProtocolDeliveryTracker.Completion completion;
        try { completion = flushing.finish(hub, recipient, batch, committed); }
        catch (IllegalArgumentException | IllegalStateException stateFailure) {
            plugin.getLogger().warning("Could not acknowledge persisted protocol messages for "
                    + recipient.value() + ": " + stateFailure.getMessage());
            return;
        }
        if (completion == null) return;
        List<ProtocolMessage> persisted = completion.persisted();
        completion.expired().forEach(this::reportExpiry);
        if (failure == null && !persisted.isEmpty()) {
            persisted.forEach(message -> senderNames.remove(MessageIdentity.of(message)));
            sendTo(recipient, "收件箱新增 " + persisted.size() + " 条协议消息。");
        } else if (failure != null) {
            plugin.getLogger().warning("Could not persist protocol inbox for " + recipient.value() + ": " + failure);
            sendTo(recipient, "收件箱无法保存待投递消息。请清理或修复 /genesis protocol inbox。");
        }
        if (failure == null && !persisted.isEmpty() && onlinePlayers.containsKey(recipient)) flush(recipient);
        else if (hub != null) hub.retireIfIdle(recipient);
    }

    private void reportExpiry(ProtocolDeliveryTracker.Expiry expired) {
        ProtocolMessage message = expired.message();
        senderNames.remove(MessageIdentity.of(message));
        sendTo(message.sender(), "发给 " + message.recipient().value() + (expired.uncertain()
                ? " 的协议消息投递结果待确认，请核对收件箱并联系管理员检查存储。"
                : " 的协议消息已过期。"));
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

    /** Bukkit players compare equal by UUID even across different logins. */
    static <K> void removeConnection(Map<K, Player> players, K id, Player expected) {
        players.computeIfPresent(id, (key, current) -> current == expected ? null : current);
    }

    @FunctionalInterface interface RelayReceiver {
        void receive(Player player, ProtocolRelayPacket packet, java.util.function.BooleanSupplier admitted, Consumer<Boolean> result);
    }

    private record MessageIdentity(AgentId sender, long sentAt, long sequence) {
        private static MessageIdentity of(ProtocolMessage message) {
            return new MessageIdentity(message.sender(), message.sentAt(), message.sequence());
        }
    }
}
