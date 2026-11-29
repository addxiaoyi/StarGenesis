package dev.stargenesis.paper.communication;

import dev.stargenesis.paper.runtime.PlayerCommandAccess;
import dev.stargenesis.paper.runtime.PlayerCommandQueue.Connection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Radio permission policy over the shared region-owned command authorization mechanism. */
final class RadioPlayerAccess implements RadioRuntime.Authorization {
    static final String PERMISSION = "stargenesis.radio", MANAGE = "stargenesis.radio.manage";
    private final PlayerCommandAccess access;

    private RadioPlayerAccess(PlayerCommandAccess access) { this.access = access; }

    static RadioPlayerAccess capture(Plugin plugin, Player player, Connection connection,
                                     Predicate<Connection> current, boolean manage) {
        return capture(plugin, player, connection, current, manage, Duration.ofSeconds(5), Duration.ofSeconds(30), System::nanoTime);
    }

    static RadioPlayerAccess capture(Plugin plugin, Player player, Connection connection, Predicate<Connection> current,
                                     boolean manage, Duration permissionWait, Duration queueWait, LongSupplier clock) {
        var access = PlayerCommandAccess.capture(plugin, player, connection, current,
                manage ? List.of(PERMISSION, MANAGE) : List.of(PERMISSION), permissionWait, queueWait, clock);
        return access == null ? null : new RadioPlayerAccess(access);
    }

    boolean authorized() { return access.authorized(); }
    boolean mayManage() { return access.authorized(MANAGE); }
    void denied() { access.denied(); }
    void send(List<String> lines) { access.send(lines); }
    @Override public boolean authorize() { return access.authorize(); }
    @Override public void cancel() { access.cancel(); }
    void respond(List<String> lines) { access.respond(lines); }
}
