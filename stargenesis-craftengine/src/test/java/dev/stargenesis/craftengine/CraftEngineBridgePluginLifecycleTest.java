package dev.stargenesis.craftengine;

import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.UnsafeValues;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.PluginCommandYamlParser;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** Actual JavaPlugin construction/enable/disable with bounded server and services doubles. */
@ResourceLock("Bukkit.server")
public class CraftEngineBridgePluginLifecycleTest {
    @TempDir Path directory;

    @Test void startsRegistersAndClosesActualOwnedBridge() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled());
            assertEquals(2, f.published.size()); assertFalse(f.created.isEmpty());
            assertDoesNotThrow(() -> f.plugin.setEnabled(false)); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
        }
    }

    @Test void serviceUnregistrationFailureDoesNotBypassOwnedCleanup() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); f.failUnregister = true;
            assertDoesNotThrow(() -> f.plugin.setEnabled(false)); f.assertClosed();
            assertEquals(1, f.unregisters);
            f.failUnregister = false; assertDoesNotThrow(f.plugin::onDisable);
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
        }
    }

    @Test void registrationFailureAfterPublicationRollsBackAndDisables() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failRegisterAt = 1;
            assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled());
            assertEquals(1, f.published.size()); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty()); assertEquals(1, f.disables);
        }
    }

    @Test void listenerRegistrationFailureClosesTheConstructedBridge() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failEvents = true;
            assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled());
            f.assertClosed(); assertTrue(f.published.isEmpty());
        }
    }

    @Test void linkageFailureDuringListenerRegistrationAlsoRollsBack() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failEvents = true; f.linkageFailure = true;
            assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled()); f.assertClosed();
        }
    }

    @Test void unsupportedPlatformIsDisabledBeforeRegistration() throws Exception {
        try (var f = new Fixture(directory)) {
            f.platform = "Folia"; f.enable(); assertFalse(f.plugin.isEnabled());
            assertTrue(f.created.isEmpty()); assertTrue(f.published.isEmpty());
        }
    }

    @Test void failedPlatformDisableStillClearsTheEnabledState() throws Exception {
        try (var f = new Fixture(directory)) {
            f.platform = "Folia"; f.failDisable = true;
            assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled());
            assertTrue(f.created.isEmpty()); assertTrue(f.published.isEmpty());
        }
    }

    @Test void providerDisableFailureStillCleansOwnedBridge() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); f.failDisable = true;
            var provider = proxy(Plugin.class, (name, args) -> switch (name) {
                case "getName" -> "CraftEngine";
                default -> throw new AssertionError(name);
            });
            f.plugin.getClass().getMethod("onProviderDisabled", PluginDisableEvent.class)
                    .invoke(f.plugin, new PluginDisableEvent(provider));
            assertFalse(f.plugin.isEnabled()); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
        }
    }

    @Test void providerDisableClosesBridgeAndUnregistersServices() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable();
            var provider = proxy(Plugin.class, (name, args) -> switch (name) {
                case "getName" -> "CraftEngine";
                default -> throw new AssertionError(name);
            });
            f.plugin.getClass().getMethod("onProviderDisabled", PluginDisableEvent.class)
                    .invoke(f.plugin, new PluginDisableEvent(provider));
            assertFalse(f.plugin.isEnabled()); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
        }
    }

    @Test void repeatedDisableIsHarmlessAfterSuccessfulCleanup() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); f.plugin.setEnabled(false);
            assertDoesNotThrow(f.plugin::onDisable); f.assertClosed();
        }
    }

    @Test void failedCloseRemainsAvailableForCleanupRetry() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); Object bridge = f.created.getFirst(); f.primary = false;
            assertDoesNotThrow(() -> f.plugin.setEnabled(false));
            assertSame(bridge, field(f.plugin, "bridge"));
            f.primary = true; assertDoesNotThrow(f.plugin::onDisable); f.assertClosed();
        }
    }

    @Test void secondServiceFailureUnregistersBothPublishedInterfaces() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failRegisterAt = 2; assertDoesNotThrow(f::enable);
            assertFalse(f.plugin.isEnabled()); assertEquals(2, f.published.size());
            f.assertClosed(); assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
        }
    }

    interface Call { Object invoke(String method, Object[] args) throws Throwable; }
    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, Call call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                case "equals" -> self == args[0];
                case "hashCode" -> System.identityHashCode(self);
                case "toString" -> type.getSimpleName() + " fixture";
                default -> throw new AssertionError(method.getName());
            };
            return call.invoke(method.getName(), args == null ? new Object[0] : args);
        });
    }
    static Object field(Object owner, String name) throws ReflectiveOperationException {
        Field field = owner.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(owner);
    }

    static final class Fixture implements AutoCloseable {
        final Path directory;
        final Logger logger = Logger.getAnonymousLogger();
        final Server server;
        final SimpleServicesManager services;
        final List<Object> created = new ArrayList<>(), published = new ArrayList<>();
        final Field serverField;
        final Object previousServer;
        final Loader loader;
        JavaPlugin plugin;
        PluginCommand command;
        String platform = "Paper";
        boolean failEvents, linkageFailure, failUnregister, failDisable, primary = true, missingCommand;
        int failRegisterAt, registrations, unregisters, disables;

        Fixture(Path directory) throws Exception {
            this.directory = directory; logger.setUseParentHandlers(false);
            var manager = proxy(PluginManager.class, (name, args) -> switch (name) {
                case "registerEvents" -> {
                    Object owned = field(plugin, "bridge");
                    if (owned != null && !created.contains(owned)) created.add(owned);
                    if (failEvents) {
                        if (linkageFailure) throw new NoClassDefFoundError("listener registration");
                        throw new IllegalStateException("listener registration");
                    }
                    yield null;
                }
                case "disablePlugin" -> {
                    disables++; if (failDisable) throw new IllegalStateException("platform disable");
                    ((JavaPlugin) args[0]).setEnabled(false); yield null;
                }
                case "callEvent" -> null;
                default -> throw new AssertionError("PluginManager." + name);
            });
            services = new SimpleServicesManager() {
                @Override public <T> void register(Class<T> type, T provider, Plugin owner, ServicePriority priority) {
                    super.register(type, provider, owner, priority); published.add(provider);
                    if (++registrations == failRegisterAt) throw new IllegalStateException("registration after publication");
                }
                @Override public void unregisterAll(Plugin owner) {
                    unregisters++; if (failUnregister) throw new IllegalStateException("unregister"); super.unregisterAll(owner);
                }
            };
            var lifecycle = proxy(LifecycleEventManager.class, (name, args) -> { throw new AssertionError(name); });
            var unsafe = proxy(UnsafeValues.class, (name, args) -> {
                assertEquals("createPluginLifecycleEventManager", name); return lifecycle;
            });
            server = proxy(Server.class, (name, args) -> switch (name) {
                case "getUnsafe" -> unsafe;
                case "getPluginManager" -> manager;
                case "getServicesManager" -> services;
                case "getName" -> platform;
                case "getMinecraftVersion" -> "1.21.11";
                case "getVersion" -> "1.21.11-test";
                case "getLogger" -> logger;
                case "getPluginCommand" -> missingCommand ? null : command;
                case "isPrimaryThread" -> primary;
                default -> throw new AssertionError("Server." + name);
            });
            serverField = Bukkit.class.getDeclaredField("server"); serverField.setAccessible(true);
            previousServer = serverField.get(null); serverField.set(null, server);
            loader = new Loader(this);
            try {
                plugin = (JavaPlugin) loader.loadClass("dev.stargenesis.craftengine.CraftEngineBridgePlugin").getConstructor().newInstance();
                var commands = PluginCommandYamlParser.parse(plugin);
                if (!commands.isEmpty()) command = (PluginCommand) commands.getFirst();
            } catch (Throwable failure) {
                loader.close(); serverField.set(null, previousServer); throw failure;
            }
        }
        void enable() { plugin.setEnabled(true); }
        void assertClosed() throws Exception {
            assertFalse(created.isEmpty(), "Fixture must observe an actual constructed bridge");
            for (Object owned : created) {
                var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> owned.getClass().getMethod("loadedItems").invoke(owned));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertTrue(failure.getCause().getMessage().contains("closed"), failure.getCause().toString());
            }
        }
        @Override public void close() throws Exception {
            failUnregister = false; failDisable = false; primary = true;
            try { if (plugin != null) { plugin.setEnabled(false); plugin.onDisable(); } }
            finally { try { loader.close(); } finally { serverField.set(null, previousServer); } }
        }
    }

    static final class Loader extends URLClassLoader implements ConfiguredPluginClassLoader {
        final Fixture fixture;
        final PluginDescriptionFile description;
        JavaPlugin plugin;
        Loader(Fixture fixture) throws Exception {
            super(new URL[]{CraftEngineBridgePlugin.class.getProtectionDomain().getCodeSource().getLocation()}, CraftEngineBridgePlugin.class.getClassLoader());
            this.fixture = fixture;
            try (var stream = findResource("plugin.yml").openStream()) { description = new PluginDescriptionFile(stream); }
        }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (name.startsWith("dev.stargenesis.craftengine.")) {
                    Class<?> type = findLoadedClass(name); if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type); return type;
                }
                return super.loadClass(name, resolve);
            }
        }
        @Override public PluginMeta getConfiguration() { return description; }
        @Override public Class<?> loadClass(String name, boolean resolve, boolean checkGlobal, boolean checkLibraries) throws ClassNotFoundException { return loadClass(name, resolve); }
        @Override public void init(JavaPlugin plugin) {
            this.plugin = plugin;
            plugin.init(fixture.server, description, fixture.directory.toFile(), fixture.directory.resolve("plugin.jar").toFile(), this, description, fixture.logger);
        }
        @Override public JavaPlugin getPlugin() { return plugin; }
        @Override public PluginClassLoaderGroup getGroup() { return null; }
    }

    /** Test resources only; not packaged with the production plugin. */
    public static final class LoaderService implements org.bukkit.plugin.PluginLoader {
        public LoaderService() { }
        @Override public Plugin loadPlugin(java.io.File file) { throw new UnsupportedOperationException(); }
        @Override public PluginDescriptionFile getPluginDescription(java.io.File file) { throw new UnsupportedOperationException(); }
        @Override public java.util.regex.Pattern[] getPluginFileFilters() { throw new UnsupportedOperationException(); }
        @Override public java.util.Map<Class<? extends org.bukkit.event.Event>, java.util.Set<org.bukkit.plugin.RegisteredListener>>
                createRegisteredListeners(Listener listener, Plugin plugin) { throw new UnsupportedOperationException(); }
        @Override public void enablePlugin(Plugin plugin) { throw new UnsupportedOperationException(); }
        @Override public void disablePlugin(Plugin plugin) { throw new UnsupportedOperationException(); }
    }
}
