package dev.stargenesis.paper;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Routes shared ecology command execution through Paper/Folia's global scheduler. */
final class SharedEcologyService {
    private static final String BUSY = "共享生态请求过于频繁或队列繁忙，请稍后重试。";
    private static final String EXPIRED = "共享生态请求在队列中已过期，请查看最新状态后重试。";
    private final Consumer<Runnable> scheduler;
    private final Supplier<List<OnlineMember>> onlineMembers;
    private final Consumer<String> warning;
    private final PlayerRequestGate requests;
    private final SharedEcologyCommands commands;

    SharedEcologyService(JavaPlugin plugin) throws IOException {
        this(plugin.getDataFolder().toPath(), work -> plugin.getServer().getGlobalRegionScheduler().execute(plugin, work),
                () -> plugin.getServer().getOnlinePlayers().stream()
                        .map(player -> new OnlineMember(player.getUniqueId(), player.getName()))
                        .sorted(Comparator.comparing(OnlineMember::name, String.CASE_INSENSITIVE_ORDER)
                                .thenComparing(member -> member.id().toString()))
                        .toList(), plugin.getLogger()::warning, new PlayerRequestGate());
    }

    SharedEcologyService(Path dataDirectory, Consumer<Runnable> scheduler, Supplier<List<OnlineMember>> onlineMembers,
                        Consumer<String> warning, PlayerRequestGate requests) throws IOException {
        this(new EcologyGroupStore(dataDirectory), scheduler, onlineMembers, warning, requests);
    }

    SharedEcologyService(EcologyGroupStore store, Consumer<Runnable> scheduler, Supplier<List<OnlineMember>> onlineMembers,
                        Consumer<String> warning, PlayerRequestGate requests) throws IOException {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.onlineMembers = Objects.requireNonNull(onlineMembers, "onlineMembers");
        this.warning = Objects.requireNonNull(warning, "warning");
        this.requests = Objects.requireNonNull(requests, "requests");
        commands = new SharedEcologyCommands(store);
    }

    void execute(UUID actorId, String[] arguments, Consumer<String> reply) {
        if (actorId == null) throw new IllegalArgumentException("Shared ecology commands require a player");
        String[] copiedArguments = Arrays.copyOf(arguments, arguments.length);
        Objects.requireNonNull(reply, "reply");
        schedule(actorId, () -> {
            String message;
            try {
                message = commands.execute(actorId, copiedArguments);
            } catch (IOException failure) {
                warning.accept((failure instanceof EcologyGroupStore.CommitUncertainException
                        ? "Shared ecology storage paused: " : "Shared ecology state was not committed: ") + failure.getMessage());
                message = EcologyGroupStore.failureMessage(failure);
            } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
                message = "共享生态操作未完成：" + failure.getMessage();
            }
            reply.accept(message);
        }, reply);
    }

    void inspect(UUID actorId, Consumer<View> reply, Consumer<String> rejected) {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(reply, "reply");
        Objects.requireNonNull(rejected, "rejected");
        schedule(actorId, () -> {
            final List<EcologyGroupRecord> groups;
            try { groups = commands.groupsFor(actorId); }
            catch (IOException failure) { rejected.accept(EcologyGroupStore.failureMessage(failure)); return; }
            reply.accept(new View(groups, onlineMembers.get()));
        }, rejected);
    }

    void close() {
        requests.close();
    }

    void requireAvailable() throws EcologyGroupStore.CommitUncertainException { commands.requireAvailable(); }

    private void schedule(UUID actorId, Runnable work, Consumer<String> rejected) {
        try {
            if (!requests.schedule(actorId, scheduler, work, () -> rejected.accept(EXPIRED))) rejected.accept(BUSY);
        } catch (java.util.concurrent.RejectedExecutionException | org.bukkit.plugin.IllegalPluginAccessException failure) {
            rejected.accept(BUSY);
        }
    }

    record OnlineMember(UUID id, String name) {
        OnlineMember {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    record View(List<EcologyGroupRecord> groups, List<OnlineMember> onlineMembers) {
        View {
            groups = List.copyOf(groups);
            onlineMembers = List.copyOf(onlineMembers);
        }
    }
}
