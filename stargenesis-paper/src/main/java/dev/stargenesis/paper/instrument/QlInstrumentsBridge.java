package dev.stargenesis.paper.instrument;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicesManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

final class QlInstrumentsBridge implements AutoCloseable {
    static final String NAME = "QLInstruments";
    static final String VERSION = "0.2.0-rc.3";
    static final String SOURCE = "15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b";
    private static final String API = "net.ydxc.qlinstruments.api.InstrumentsAPI";
    private final Plugin owner;
    private final String apiName;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadLocal<Boolean> busy = new ThreadLocal<>();

    enum Operation { STATUS, OPEN, PLAY, PLAYING, PAUSE, SEEK, STOP }

    private record Binding(Server server, PluginManager plugins, ServicesManager services, Plugin plugin,
                           Class<?> api, Object provider, RegisteredServiceProvider<?> registration) { }

    QlInstrumentsBridge(Plugin owner) { this(owner, API); }

    QlInstrumentsBridge(Plugin owner, String apiName) {
        this.owner = Objects.requireNonNull(owner);
        this.apiName = Objects.requireNonNull(apiName);
    }

    Object execute(Operation operation, Player player, UUID playerId, String part, int measure,
                   Runnable access, Runnable context) {
        if (Boolean.TRUE.equals(busy.get())) throw new IllegalStateException("Reentrant instrument access");
        busy.set(true);
        try {
            requireOpen(access);
            Binding binding = bind(access, context);
            Method open = method(binding.api(), "openHeld", void.class, Player.class);
            Method play = method(binding.api(), "playHeld", void.class, Player.class);
            Method playPart = method(binding.api(), "playHeld", void.class, Player.class, String.class);
            Method playing = method(binding.api(), "playing", boolean.class, UUID.class);
            Method pause = method(binding.api(), "pause", void.class, UUID.class);
            Method seek = method(binding.api(), "seek", void.class, UUID.class, int.class);
            Method stop = method(binding.api(), "stop", void.class, UUID.class);
            requireCurrent(binding, access, context);
            Object result = switch (operation) {
                case STATUS -> VERSION;
                case OPEN -> invoke(open, binding.provider(), player);
                case PLAY -> part.isEmpty() ? invoke(play, binding.provider(), player)
                        : invoke(playPart, binding.provider(), player, part);
                case PLAYING -> invoke(playing, binding.provider(), playerId);
                case PAUSE -> invoke(pause, binding.provider(), playerId);
                case SEEK -> invoke(seek, binding.provider(), playerId, measure);
                case STOP -> invoke(stop, binding.provider(), playerId);
            };
            requireCurrent(binding, access, context);
            return result;
        } finally { busy.remove(); }
    }

    private Binding bind(Runnable access, Runnable context) {
        Server server = read(owner::getServer, access);
        PluginManager plugins = read(server::getPluginManager, access);
        ServicesManager services = read(server::getServicesManager, access);
        Plugin plugin = read(() -> plugins.getPlugin(NAME), access);
        requireProvider(plugin, server, access);
        ClassLoader loader = plugin.getClass().getClassLoader();
        Class<?> api;
        try { api = Class.forName(apiName, false, loader); }
        catch (ClassNotFoundException unavailable) { throw new IllegalStateException("Instrument API is unavailable", unavailable); }
        if (api.getClassLoader() != loader || !Modifier.isPublic(api.getModifiers())
                || !Modifier.isFinal(api.getModifiers()))
            throw new IllegalStateException("Instrument API class identity differs");
        RegisteredServiceProvider<?> registration = read(() -> registration(services, api), access);
        if (registration == null || registration.getService() != api || registration.getPlugin() != plugin)
            throw new IllegalStateException("Instrument API service owner differs");
        Object provider = read(registration::getProvider, access);
        if (provider == null || provider.getClass() != api)
            throw new IllegalStateException("Instrument API instance differs");
        Binding binding = new Binding(server, plugins, services, plugin, api, provider, registration);
        requireCurrent(binding, access, context);
        return binding;
    }

    private void requireProvider(Plugin plugin, Server server, Runnable access) {
        if (plugin == null || !read(plugin::isEnabled, access) || read(plugin::getServer, access) != server
                || !NAME.equals(read(plugin::getName, access))
                || !VERSION.equals(read(() -> plugin.getPluginMeta().getVersion(), access))
                || !read(plugin::isEnabled, access))
            throw new IllegalStateException("QLInstruments is missing, disabled or not audited");
    }

    private void requireCurrent(Binding binding, Runnable access, Runnable context) {
        if (read(owner::getServer, access) != binding.server()
                || read(binding.server()::getPluginManager, access) != binding.plugins()
                || read(binding.server()::getServicesManager, access) != binding.services()
                || read(() -> binding.plugins().getPlugin(NAME), access) != binding.plugin())
            throw new IllegalStateException("Instrument provider changed");
        requireProvider(binding.plugin(), binding.server(), access);
        RegisteredServiceProvider<?> current = read(() -> registration(binding.services(), binding.api()), access);
        if (current != binding.registration() || current.getService() != binding.api()
                || current.getPlugin() != binding.plugin() || current.getProvider() != binding.provider())
            throw new IllegalStateException("Instrument service changed");
        requireOpen(access);
        requireCapturedProvider(binding);
        context.run();
    }

    private void requireCapturedProvider(Binding binding) {
        Plugin plugin = binding.plugin();
        if (closed.get() || !owner.isEnabled() || owner.getServer() != binding.server()
                || binding.server().getPluginManager() != binding.plugins()
                || binding.server().getServicesManager() != binding.services()
                || binding.plugins().getPlugin(NAME) != plugin || !plugin.isEnabled()
                || plugin.getServer() != binding.server() || !NAME.equals(plugin.getName())
                || !VERSION.equals(plugin.getPluginMeta().getVersion()))
            throw new IllegalStateException("Instrument provider changed after authorization");
        RegisteredServiceProvider<?> current = registration(binding.services(), binding.api());
        if (current != binding.registration() || current.getService() != binding.api()
                || current.getPlugin() != plugin || current.getProvider() != binding.provider()
                || closed.get() || !owner.isEnabled())
            throw new IllegalStateException("Instrument service changed after authorization");
    }

    private void requireOpen(Runnable access) {
        if (closed.get()) throw new IllegalStateException("Instrument bridge is closed");
        access.run();
        if (closed.get() || !owner.isEnabled()) throw new IllegalStateException("Instrument bridge is closed");
    }

    private <T> T read(Supplier<T> action, Runnable access) {
        requireOpen(access);
        T result = action.get();
        requireOpen(access);
        return result;
    }

    private static RegisteredServiceProvider<?> registration(ServicesManager services, Class<?> api) {
        return services.getRegistration(api);
    }

    private static Method method(Class<?> api, String name, Class<?> result, Class<?>... arguments) {
        try {
            Method method = api.getMethod(name, arguments);
            if (method.getDeclaringClass() != api || method.getReturnType() != result
                    || !Modifier.isPublic(method.getModifiers()) || Modifier.isStatic(method.getModifiers()))
                throw new IllegalStateException("Instrument API signature differs");
            return method;
        } catch (NoSuchMethodException unavailable) {
            throw new IllegalStateException("Instrument API signature is unavailable", unavailable);
        }
    }

    private static Object invoke(Method method, Object provider, Object... arguments) {
        try { return method.invoke(provider, arguments); }
        catch (InvocationTargetException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Instrument API operation failed", cause);
        } catch (ReflectiveOperationException failed) {
            throw new IllegalStateException("Instrument API operation is unavailable", failed);
        }
    }

    @Override public void close() { closed.set(true); }
}
