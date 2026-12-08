package dev.stargenesis.paper.textfx;

import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicesManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

final class NodeTextEffectsBridge {
    static final String PLUGIN = "NodeMCTextEffects";
    static final String VERSION = "1.0.0";
    private static final String API = "cc.nodemc.textfx.api.TextEffects";
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");
    private final TextEffectsCommandAccess access;
    private final Server server;
    private final PluginManager plugins;
    private final ServicesManager services;
    private final Plugin plugin;
    private final ClassLoader loader;
    private final Class<?> api;
    private final RegisteredServiceProvider<?> registration;
    private final Object provider;
    private final Method ids;
    private final Method animated;
    private final Method color;

    static NodeTextEffectsBridge discover(TextEffectsCommandAccess access) {
        var server = access.server();
        var plugins = access.read(server::getPluginManager);
        var plugin = access.read(() -> plugins.getPlugin(PLUGIN));
        if (plugin == null) return null;
        try { return new NodeTextEffectsBridge(access, plugins, plugin); }
        catch (ReflectiveOperationException failure) { throw new IllegalStateException("Unsupported text effect API", failure); }
    }

    private NodeTextEffectsBridge(TextEffectsCommandAccess access, PluginManager plugins, Plugin plugin)
            throws ReflectiveOperationException {
        this.access = access;
        this.server = access.server();
        this.plugins = plugins;
        this.plugin = plugin;
        requirePlugin();
        loader = plugin.getClass().getClassLoader();
        api = access.read(() -> loadApi(loader));
        if (!api.isInterface() || !Modifier.isPublic(api.getModifiers()) || api.getClassLoader() != loader)
            throw new IllegalStateException("Unexpected text effect service type");
        ids = method("ids", List.class);
        animated = method("isAnimatedFor", boolean.class, UUID.class);
        color = method("color", Optional.class, String.class, boolean.class);
        method("miniMessage", String.class, String.class, boolean.class);
        method("componentJson", String.class, String.class, UUID.class);
        method("legacy", String.class, String.class, boolean.class);
        services = access.read(server::getServicesManager);
        registration = access.read(() -> services.getRegistration(api));
        if (registration == null) throw new IllegalStateException("Text effect service is not registered");
        provider = access.read(registration::getProvider);
        requireCurrent();
    }

    private static Class<?> loadApi(ClassLoader loader) {
        try { return Class.forName(API, false, loader); }
        catch (ClassNotFoundException failure) { throw new IllegalStateException("Text effect API is missing", failure); }
    }

    private Method method(String name, Class<?> result, Class<?>... parameters) throws NoSuchMethodException {
        Method method = api.getMethod(name, parameters);
        if (method.getReturnType() != result || method.getDeclaringClass() != api || Modifier.isStatic(method.getModifiers()))
            throw new NoSuchMethodException(name);
        return method;
    }

    private void requirePlugin() {
        if (access.read(server::getPluginManager) != plugins
                || access.read(() -> plugins.getPlugin(PLUGIN)) != plugin
                || !access.read(plugin::isEnabled)
                || access.read(plugin::getServer) != server
                || !PLUGIN.equals(access.read(plugin::getName))
                || !VERSION.equals(access.read(() -> plugin.getPluginMeta().getVersion())))
            throw new IllegalStateException("Text effect plugin is unavailable or changed");
    }

    void requireCurrent() {
        requirePlugin();
        if (access.read(server::getServicesManager) != services
                || access.read(() -> services.getRegistration(api)) != registration
                || access.read(registration::getPlugin) != plugin
                || access.read(registration::getService) != api
                || access.read(registration::getProvider) != provider
                || provider == null || !api.isInstance(provider)
                || provider.getClass().getClassLoader() != loader)
            throw new IllegalStateException("Text effect service is unavailable or changed");
        requirePlugin();
    }

    private Object invoke(Method method, Object... arguments) {
        requireCurrent();
        Object result = access.read(() -> {
            try { return method.invoke(provider, arguments); }
            catch (IllegalAccessException failure) { throw new IllegalStateException("Text effect API is inaccessible", failure); }
            catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof Error error && !(error instanceof LinkageError)) throw error;
                throw new IllegalStateException("Text effect provider failed", failure.getCause());
            }
        });
        requireCurrent();
        return result;
    }

    List<String> ids() {
        Object value = invoke(ids);
        if (!(value instanceof List<?> values)) throw new IllegalStateException("Invalid text effect catalog");
        requireCurrent();
        int size = access.read(values::size);
        requireCurrent();
        if (size < 1 || size > 64) throw new IllegalStateException("Invalid text effect catalog size");
        var result = new ArrayList<String>(size);
        var unique = new HashSet<String>();
        for (int index = 0; index < size; index++) {
            int offset = index;
            requireCurrent();
            Object item = access.read(() -> values.get(offset));
            requireCurrent();
            if (!(item instanceof String id) || !validId(id) || !unique.add(id))
                throw new IllegalStateException("Invalid text effect ID");
            result.add(id);
        }
        requireCurrent();
        return List.copyOf(result);
    }

    boolean animated(UUID viewer) {
        if (viewer == null) return false;
        Object result = invoke(animated, viewer);
        if (!(result instanceof Boolean value)) throw new IllegalStateException("Invalid text effect motion state");
        return value;
    }

    String color(String id, boolean motion) {
        if (!validId(id)) throw new IllegalArgumentException("Invalid text effect ID");
        Object result = invoke(color, id, motion);
        if (!(result instanceof Optional<?> value) || value.isEmpty()
                || !(value.orElseThrow() instanceof String hex) || !COLOR.matcher(hex).matches())
            throw new IllegalStateException("Invalid text effect color");
        return hex;
    }

    static boolean validId(String id) { return id != null && ID.matcher(id).matches(); }
}
