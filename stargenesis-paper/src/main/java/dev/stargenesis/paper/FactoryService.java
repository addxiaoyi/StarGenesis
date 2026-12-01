package dev.stargenesis.paper;

import dev.stargenesis.sim.FactoryCheckpointCodec;
import dev.stargenesis.sim.FactorySettings;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Serializes factory storage on one worker and returns replies through the global scheduler. */
final class FactoryService {
    private static final UUID CONSOLE_ACTOR = new UUID(0, 0);
    private static final String BUSY = "工厂请求过于频繁或队列繁忙，请稍后重试。";
    private static final String EXPIRED = "工厂请求在队列中已过期，请查询当前状态后重试。";
    private final Consumer<Runnable> scheduler;
    private final Consumer<Runnable> callbacks;
    private final java.util.concurrent.ThreadPoolExecutor worker;
    private final java.util.Set<PlayerRequestGate.Permit> pending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object lifecycle = new Object();
    private final Supplier<List<OnlineMember>> onlineMembers;
    private final Consumer<String> warning;
    private final PlayerRequestGate requests;
    private final FactoryStorage storage;
    private final FactoryCheckpointStore store;
    private final FactoryOrganizationStore organizationStore;
    private final FactoryRelayReceiptStore relayReceipts;
    private final FactoryRelayTransactionStore relayTransactions;
    private FactorySession session;
    private FactoryOrganizationSession organization;
    private volatile boolean closing;
    private volatile boolean failed;
    private int runningCallbacks;

    FactoryService(JavaPlugin plugin) throws IOException {
        this(plugin.getDataFolder().toPath(), work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                () -> plugin.getServer().getOnlinePlayers().stream()
                        .map(player -> new OnlineMember(player.getUniqueId(), player.getName()))
                        .sorted(Comparator.comparing(OnlineMember::name, String.CASE_INSENSITIVE_ORDER)
                                .thenComparing(member -> member.id().toString()))
                        .toList(), plugin.getLogger()::warning, new PlayerRequestGate());
    }

    FactoryService(Path dataDirectory, Consumer<Runnable> scheduler, Supplier<List<OnlineMember>> onlineMembers,
                   Consumer<String> warning, PlayerRequestGate requests) throws IOException {
        this(new FactoryStorage(dataDirectory), scheduler, onlineMembers, warning, requests);
    }

    FactoryService(FactoryStorage storage, Consumer<Runnable> scheduler, Supplier<List<OnlineMember>> onlineMembers,
                   Consumer<String> warning, PlayerRequestGate requests) throws IOException {
        this(storage, null, scheduler, onlineMembers, warning, requests);
    }

    /** Separate dispatchers allow deterministic admission checks without a running server. */
    FactoryService(FactoryStorage storage, Consumer<Runnable> workDispatcher, Consumer<Runnable> callbacks,
                   Supplier<List<OnlineMember>> onlineMembers, Consumer<String> warning,
                   PlayerRequestGate requests) throws IOException {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.onlineMembers = Objects.requireNonNull(onlineMembers, "onlineMembers");
        this.warning = Objects.requireNonNull(warning, "warning");
        this.requests = Objects.requireNonNull(requests, "requests");
        store = new FactoryCheckpointStore(storage);
        organizationStore = new FactoryOrganizationStore(storage);
        relayReceipts = new FactoryRelayReceiptStore(storage);
        relayTransactions = new FactoryRelayTransactionStore(storage);
        Optional<FactoryRelayTransactionStore.RecoveryResult> recovered =
                relayTransactions.recoverAndEncode(store, relayReceipts);
        if (recovered.isPresent()) {
            var result = recovered.orElseThrow();
            session = FactorySession.restore(result.checkpoint(), result.encodedCheckpoint());
        } else {
            Optional<FactoryCheckpointCodec.DecodedCheckpoint> checkpoint = store.loadForEncoding();
            session = checkpoint.map(decoded -> FactorySession.restore(decoded.checkpoint(), decoded.encode()))
                    .orElse(null);
        }
        organization = organizationStore.load().map(FactoryOrganizationSession::restore).orElse(null);
        worker = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(PlayerRequestGate.MAX_PENDING),
                Thread.ofPlatform().daemon().name("StarGenesis-factory-storage").factory(),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        scheduler = workDispatcher == null ? worker::execute : workDispatcher;
    }

    void execute(UUID actorId, String[] arguments, Consumer<String> reply) {
        Objects.requireNonNull(reply, "reply");
        String[] copiedArguments = Arrays.copyOf(arguments, arguments.length);
        schedule(actorId, () -> {
            String message;
            try {
                recoverRelayTransaction();
                message = apply(actorId, copiedArguments);
            } catch (IOException failure) {
                warning.accept((failure instanceof FactoryStorage.CommitUncertainException
                        ? "Factory storage paused: " : "Factory state was not committed: ") + failure.getMessage());
                message = FactoryStorage.failureMessage(failure);
            } catch (IllegalArgumentException | IllegalStateException | SecurityException | ArithmeticException failure) {
                message = "工厂操作未完成：" + failure.getMessage();
            }
            String completed = message;
            return () -> reply.accept(completed);
        }, reply);
    }

    FactoryRelayReceiptStore relayReceipts() {
        return relayReceipts;
    }

    void executeRelayed(FactoryRelayPacket request, Consumer<String> reply) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(reply, "reply");
        schedule(request.actorId(), () -> {
            String message = applyRelayed(request);
            return () -> reply.accept(message);
        }, ignored -> reply.accept(null));
    }

    private String applyRelayed(FactoryRelayPacket request) {
        try {
            recoverRelayTransaction();
            String requestDigest = FactoryRelayPacketCodec.fingerprint(request);
            FactoryRelayReceiptStore.Receipt previous = relayReceipts.find(request.requestId()).orElse(null);
            if (previous != null) {
                if (!previous.digest().equals(requestDigest)) {
                    return "远程请求 ID 已绑定到另一组命令。";
                } else if (previous.state() == FactoryRelayReceiptStore.State.DONE) {
                    return previous.response();
                } else {
                    return "此请求的旧版回执未完成，需要管理员核查后处理，requestId=" + request.requestId();
                }
            }
            if (relayReceipts.size() >= FactoryRelayReceiptStore.MAX_RECEIPTS) {
                return "工厂远程请求回执容量已满，请联系服务器管理员。";
            }
            String message;
            FactorySession staged = session;
            byte[] stagedEncoding = null;
            try {
                if (session == null || !session.containsMember(request.actorId()))
                    throw new SecurityException("玩家不属于此服务器的工厂四人名册。");
                String[] arguments = request.arguments().toArray(String[]::new);
                FactoryRelayCommandRules.validate(arguments);
                FactorySession.CommandResult result = session.command(request.actorId(), arguments);
                staged = result.session();
                stagedEncoding = result.encodedCheckpoint();
                message = result.message();
            } catch (IllegalArgumentException | IllegalStateException | SecurityException | ArithmeticException failure) {
                message = "工厂操作未完成：" + failure.getMessage();
            }
            message = FactoryCommandRelayService.boundResponse(message);
            if (staged == session) {
                relayReceipts.completeNew(request.requestId(), requestDigest, message);
            } else {
                relayTransactions.prepare(session.checkpoint(), staged.checkpoint(),
                        request.requestId(), requestDigest, message, stagedEncoding);
                recoverRelayTransaction();
            }
            return message;
        } catch (IOException failure) {
            warning.accept("Relayed factory operation requires retry or recovery: " + failure.getMessage());
            return null;
        }
    }

    private void recoverRelayTransaction() throws IOException {
        Optional<FactoryRelayTransactionStore.RecoveryResult> recovered =
                relayTransactions.recoverAndEncode(store, relayReceipts);
        if (recovered.isPresent()) {
            var result = recovered.orElseThrow();
            session = FactorySession.restore(result.checkpoint(), result.encodedCheckpoint());
        }
    }

    void inspectOrganization(UUID actorId, Consumer<OrganizationView> reply, Consumer<String> rejected) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(reply, "reply");
        Objects.requireNonNull(rejected, "rejected");
        schedule(actorId, () -> {
            try { storage.requireAvailable(); }
            catch (IOException failure) { return () -> rejected.accept(FactoryStorage.failureMessage(failure)); }
            FactoryOrganization snapshot = organization == null ? null : organization.organization();
            boolean started = session != null;
            // Online players are server state; collect them only when delivering the immutable factory snapshot.
            return () -> reply.accept(new OrganizationView(snapshot, started, onlineMembers.get()));
        }, rejected);
    }

    boolean close() {
        synchronized (lifecycle) {
            closing = true;
            requests.close();
            worker.shutdown();
            pending.forEach(this::release);
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        try {
            if (worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                synchronized (lifecycle) {
                    while (runningCallbacks != 0) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0) break;
                        java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
                    }
                    if (runningCallbacks == 0) return true;
                }
            }
            warning.accept("Factory storage worker or callback exit was not confirmed; inspect checkpoints before restart");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            warning.accept("Interrupted while waiting for factory storage to stop");
        }
        return false;
    }

    private void schedule(UUID actorId, Supplier<Runnable> work, Consumer<String> rejected) {
        PlayerRequestGate.Permit permit = requests.tryAcquire(actorId == null ? CONSOLE_ACTOR : actorId);
        if (permit == null) { rejected.accept(BUSY); return; }
        pending.add(permit);
        try {
            scheduler.accept(() -> {
                boolean dispatched = false;
                try {
                    if (closing) return;
                    Runnable completion;
                    try {
                        completion = !permit.current() ? () -> rejected.accept(EXPIRED)
                                : failed ? () -> rejected.accept("工厂服务已暂停，请检查存档并重启后查询状态。") : work.get();
                    } catch (RuntimeException | LinkageError failure) {
                        failed = true;
                        warning.accept("Factory worker failed; restart and inspect checkpoints: " + failure);
                        completion = () -> rejected.accept("工厂服务发生内部错误；请检查存档并重启后查询状态。");
                    }
                    callback(completion, permit);
                    dispatched = true;
                } finally { if (!dispatched) release(permit); }
            });
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException failure) {
            release(permit);
            rejected.accept(BUSY);
        }
    }

    private void release(PlayerRequestGate.Permit permit) {
        permit.close();
        pending.remove(permit);
    }

    private void callback(Runnable work, PlayerRequestGate.Permit permit) {
        boolean scheduled = false;
        try {
            if (!closing) {
                callbacks.accept(() -> {
                    synchronized (lifecycle) {
                        if (closing) { release(permit); return; }
                        runningCallbacks++;
                    }
                    try { work.run(); }
                    finally {
                        release(permit);
                        synchronized (lifecycle) { runningCallbacks--; lifecycle.notifyAll(); }
                    }
                });
                scheduled = true;
            }
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException ignored) {
            // A stopped scheduler cannot deliver a result, but must still release the actor's quota.
        } finally { if (!scheduled) release(permit); }
    }

    private String apply(UUID actorId, String[] arguments) throws IOException {
        if (arguments.length > 0 && arguments[0].equalsIgnoreCase("org"))
            return applyOrganization(actorId, arguments);
        if (arguments.length > 0 && arguments[0].equalsIgnoreCase("create"))
            return createFactory(actorId, arguments);

        if (session == null) {
            if (arguments.length > 0 && arguments[0].equalsIgnoreCase("status")) {
                return organization == null
                        ? "此服务器还没有虚拟工厂。使用 /genesis factory org create <name> 创建组织名册。"
                        : "组织名册已准备 " + organization.organization().members().size() + "/4，所有者可用 /genesis factory create 开始工厂。";
            }
            throw new IllegalStateException("此服务器还没有虚拟工厂。");
        }

        FactorySession.CommandResult result = session.command(actorId, arguments);
        if (result.changed()) {
            store.saveEncoded(result.encodedCheckpoint());
            session = result.session();
        }
        return result.message();
    }

    private String applyOrganization(UUID actorId, String[] arguments) throws IOException {
        if (arguments.length < 2) {
            throw new IllegalArgumentException("组织命令：org status | org create <name> | org add <uuid> | org remove <uuid>");
        }
        String operation = arguments[1].toLowerCase(java.util.Locale.ROOT);
        if (operation.equals("create")) {
            if (arguments.length != 3) throw new IllegalArgumentException("Usage: /genesis factory org create <name>");
            if (organization != null) throw new IllegalStateException("此服务器的组织名册已创建。");
            FactoryOrganizationSession.CommandResult created = FactoryOrganizationSession.create(
                    actorId, arguments[2], session != null);
            organizationStore.save(created.session().organization());
            organization = created.session();
            return created.message();
        }
        if (organization == null) {
            if (operation.equals("status") && arguments.length == 2) return "此服务器还没有工厂组织名册。";
            throw new IllegalStateException("此服务器还没有工厂组织名册。");
        }
        FactoryOrganizationSession.CommandResult result = organization.command(actorId,
                Arrays.copyOfRange(arguments, 1, arguments.length), session != null);
        if (result.changed()) {
            organizationStore.save(result.session().organization());
            organization = result.session();
        }
        return result.message();
    }

    private String createFactory(UUID actorId, String[] arguments) throws IOException {
        if (session != null) throw new IllegalStateException("此服务器的虚拟工厂已创建，不能覆盖现有检查点。");
        List<UUID> members;
        if (arguments.length == 1) {
            if (organization == null) {
                throw new IllegalArgumentException("先创建四人组织名册，或使用四 UUID 建厂命令。");
            }
            members = organization.factoryMembers(actorId);
        } else if (arguments.length == FactorySettings.MEMBER_COUNT + 1 && organization == null) {
            members = Arrays.stream(arguments, 1, arguments.length).map(FactoryService::parseUuid).toList();
            if (members.stream().distinct().count() != FactorySettings.MEMBER_COUNT) {
                throw new IllegalArgumentException("工厂名册必须包含四个不同的 UUID。");
            }
            if (actorId != null && members.stream().noneMatch(actorId::equals)) {
                throw new SecurityException("创建者必须包含在工厂四人名册中。");
            }
        } else {
            throw new IllegalArgumentException("Usage: /genesis factory create [uuid-1 uuid-2 uuid-3 uuid-4]");
        }
        FactorySession.StartResult staged = FactorySession.startAndEncode(members);
        store.saveEncoded(staged.encodedCheckpoint());
        session = staged.session();
        return "四人虚拟工厂已创建并保存。使用 /genesis factory status 查看名册。";
    }

    private static UUID parseUuid(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
            throw new IllegalArgumentException("工厂成员必须使用完整 UUID。");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("工厂成员必须使用完整 UUID。", failure);
        }
    }

    record OrganizationView(FactoryOrganization organization, boolean factoryStarted, List<OnlineMember> onlineMembers) {
        OrganizationView {
            onlineMembers = List.copyOf(onlineMembers);
        }
    }

    record OnlineMember(UUID id, String name) {
        OnlineMember {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }
}
