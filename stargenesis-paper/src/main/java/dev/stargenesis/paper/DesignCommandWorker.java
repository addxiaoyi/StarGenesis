package dev.stargenesis.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Bounded shared-design commands. Sender APIs run only on the sender's owning scheduler. */
final class DesignCommandWorker implements Listener {
    static final int MAX_ARGUMENT_CHARS = 4096, MAX_ARGUMENTS = 256;
    static final int MAX_RESPONSE_BYTES = 128 * 1024, MAX_RESPONSE_LINES = 512;
    private static final UUID CONSOLE_ACTOR = new UUID(0, 0);
    private static final String FEATURE = "设计管理";
    private final PlayerStorageWorker worker;
    private final Dispatcher dispatcher;
    private final LongSupplier clock;
    private final BiConsumer<String, Throwable> warning;
    private final Object authorizationLifecycle = new Object();
    private int runningAuthorizations;
    private final long authorizationMillis;
    private final ConcurrentHashMap<UUID, Connection> connections = new ConcurrentHashMap<>();
    private final Set<Authorization> authorizations = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;

    DesignCommandWorker(JavaPlugin plugin) {
        this((sender, work, retired) -> {
            if (sender instanceof Player player) return player.getScheduler().execute(plugin, work, retired, 1L);
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, work);
            return true;
        }, (message, failure) -> plugin.getLogger().log(java.util.logging.Level.WARNING, message, failure),
                System::nanoTime, Duration.ofSeconds(5));
    }

    DesignCommandWorker(Dispatcher dispatcher, BiConsumer<String, Throwable> warning, LongSupplier clock, Duration timeout) {
        this.dispatcher = Objects.requireNonNull(dispatcher);
        this.clock = Objects.requireNonNull(clock);
        this.warning = Objects.requireNonNull(warning);
        authorizationMillis = timeout.toMillis();
        if (authorizationMillis < 1 || authorizationMillis > 5000) throw new IllegalArgumentException("Invalid authorization timeout");
        worker = new PlayerStorageWorker("design-commands", FEATURE, warning, clock);
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) { connected(event.getPlayer()); }
    @EventHandler public void onQuit(PlayerQuitEvent event) { disconnected(event.getPlayer()); }

    void connected(Player player) {
        if (closing) return;
        Connection previous = connections.put(player.getUniqueId(), new Connection(player));
        if (previous != null) retire(previous);
    }

    void disconnected(Player player) {
        connections.computeIfPresent(player.getUniqueId(), (id, connection) -> {
            if (connection.player != player) return connection;
            retire(connection); return null;
        });
    }

    private void retire(Connection connection) {
        connection.active.set(false);
        authorizations.stream().filter(request -> request.connection == connection)
                .forEach(request -> request.result.complete(false));
    }

    /** Validate before copying or closing over command text. No storage access. */
    static String[] capture(String[] arguments) {
        if (arguments == null || arguments.length > MAX_ARGUMENTS)
            throw new IllegalArgumentException("设计命令参数超出长度限制。");
        int total = 0;
        for (String argument : arguments) {
            if (argument == null || argument.length() > MAX_ARGUMENT_CHARS - total)
                throw new IllegalArgumentException("设计命令参数超出长度限制。");
            total += argument.length();
        }
        return arguments.clone();
    }

    void messages(CommandSender sender, String permission, String[] arguments, MessageOperation operation) {
        final String[] captured;
        try { captured = capture(arguments); }
        catch (IllegalArgumentException failure) { sender.sendMessage(Component.text(failure.getMessage())); return; }
        int bytes = 2 * java.util.Arrays.stream(captured).mapToInt(String::length).sum();
        submit(sender, permission, bytes, () -> {
            Responses responses = new Responses();
            operation.execute(captured, responses);
            responses.requireComplete();
            return List.copyOf(responses.messages);
        }, (messages, failure) -> {
            if (failure != null) sender.sendMessage(Component.text("设计命令未完成：" + failure.getMessage()));
            else messages.forEach(sender::sendMessage);
        });
    }

    /** Caller captures only immutable data in operation; completion runs on the owning scheduler. */
    <T> void submit(CommandSender sender, String permission, int capturedBytes, Operation<T> operation,
                    BiConsumer<T, RuntimeException> completion) {
        Objects.requireNonNull(sender); Objects.requireNonNull(permission);
        Objects.requireNonNull(operation); Objects.requireNonNull(completion);
        if (!sender.hasPermission(permission)) { denied(sender, permission); return; }
        if (capturedBytes < 0 || capturedBytes > 2 * MAX_ARGUMENT_CHARS)
            throw new IllegalArgumentException("Command capture exceeds its finite budget");
        Connection connection = sender instanceof Player player ? connections.get(player.getUniqueId()) : null;
        if (sender instanceof Player && (connection == null || connection.player != sender)) return;
        UUID actor = connection == null ? CONSOLE_ACTOR : connection.player.getUniqueId();
        long admitted = clock.getAsLong();
        int reservation = capturedBytes + MAX_RESPONSE_BYTES;
        if (!worker.submit(actor, () -> live(connection), reservation,
                () -> new PlayerStorageWorker.Prepared<>(reservation, () -> {
                    authorize(sender, permission, connection, admitted);
                    try { return operation.execute(); }
                    catch (IOException failure) { throw new IllegalStateException(failure.getMessage(), failure); }
                }), (work, retired) -> dispatcher.execute(sender, work, retired),
                value -> complete(sender, permission, () -> completion.accept(value, null)),
                failure -> complete(sender, permission, () -> completion.accept(null, failure)), () -> {}))
            sender.sendMessage(Component.text(worker.rejectionMessage()));
    }

    /** Capture the original player connection for authorization on another service's worker. */
    Runnable authorization(Player player, String permission) {
        Objects.requireNonNull(player); Objects.requireNonNull(permission);
        Connection connection = connections.get(player.getUniqueId());
        long admitted = clock.getAsLong();
        return () -> {
            if (connection == null || connection.player != player)
                throw new SecurityException("竞技请求的原玩家会话已结束。");
            authorize(player, permission, connection, admitted, "竞技请求", "竞技请求");
        };
    }

    private void authorize(CommandSender sender, String permission, Connection connection, long admitted) {
        authorize(sender, permission, connection, admitted, FEATURE, "设计命令");
    }

    private void authorize(CommandSender sender, String permission, Connection connection, long admitted,
                           String feature, String description) {
        Authorization request = new Authorization(connection);
        authorizations.add(request);
        try {
            if (!live(connection)) throw new IllegalStateException(description + "连接已结束。");
            boolean scheduled = dispatcher.execute(sender, () -> checkPermission(request, sender, permission),
                    () -> request.result.complete(false));
            if (!scheduled) request.result.complete(false);
            if (!request.result.get(authorizationMillis, TimeUnit.MILLISECONDS))
                throw new SecurityException("StarGenesis: permission denied (" + permission + ")");
            if (!live(connection)) throw new IllegalStateException(description + "连接已结束。");
            if (clock.getAsLong() - admitted >= PlayerRequestGate.MAX_QUEUE_NANOS)
                throw new IllegalStateException(PlayerStorageWorker.expired(feature));
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException failure) {
            throw new IllegalStateException(description + "权限检查未能调度，请重试。", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt(); throw new IllegalStateException(description + "权限检查已中断。", failure);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException(description + "权限检查未完成，请重试。", failure);
        } finally {
            request.result.cancel(false); authorizations.remove(request);
        }
    }

    private void checkPermission(Authorization request, CommandSender sender, String permission) {
        synchronized (authorizationLifecycle) {
            if (closing || request.result.isDone()) return;
            runningAuthorizations++;
        }
        try { request.result.complete(live(request.connection) && sender.hasPermission(permission)); }
        catch (RuntimeException failure) { request.result.completeExceptionally(failure); }
        finally {
            synchronized (authorizationLifecycle) {
                runningAuthorizations--; authorizationLifecycle.notifyAll();
            }
        }
    }

    private boolean live(Connection connection) { return !closing && (connection == null || connection.active.get()); }

    private static void complete(CommandSender sender, String permission, Runnable response) {
        if (!sender.hasPermission(permission)) denied(sender, permission);
        else response.run();
    }

    private static void denied(CommandSender sender, String permission) {
        sender.sendMessage(Component.text("StarGenesis: permission denied (" + permission + ")"));
    }

    boolean close() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        synchronized (authorizationLifecycle) { closing = true; }
        connections.values().forEach(connection -> connection.active.set(false)); connections.clear();
        authorizations.forEach(request -> request.result.complete(false));
        boolean stopped = worker.close();
        try {
            synchronized (authorizationLifecycle) {
                while (runningAuthorizations != 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) break;
                    TimeUnit.NANOSECONDS.timedWait(authorizationLifecycle, remaining);
                }
                if (runningAuthorizations == 0) return stopped;
            }
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
        try { warning.accept("Design command authorization callback exit was not confirmed", null); }
        catch (RuntimeException ignored) { /* Shutdown result remains authoritative if diagnostics fail. */ }
        return false;
    }

    private static final class Connection {
        final Player player;
        final AtomicBoolean active = new AtomicBoolean(true);
        Connection(Player player) { this.player = player; }
    }
    private static final class Authorization {
        final Connection connection;
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        Authorization(Connection connection) { this.connection = connection; }
    }
    private static final class Responses implements Consumer<Component> {
        final List<Component> messages = new ArrayList<>();
        int bytes;
        boolean overflow;
        void requireComplete() {
            if (overflow) throw new IllegalArgumentException("设计命令响应超出长度限制。");
        }
        @Override public void accept(Component message) {
            requireComplete();
            int size = Math.multiplyExact(2, GsonComponentSerializer.gson().serialize(message).length());
            if (messages.size() == MAX_RESPONSE_LINES || size > MAX_RESPONSE_BYTES - bytes) {
                overflow = true; requireComplete();
            }
            bytes += size; messages.add(message);
        }
    }
    @FunctionalInterface interface Dispatcher { boolean execute(CommandSender sender, Runnable work, Runnable retired); }
    @FunctionalInterface interface Operation<T> { T execute() throws IOException; }
    @FunctionalInterface interface MessageOperation { void execute(String[] arguments, Consumer<Component> output) throws IOException; }
}
