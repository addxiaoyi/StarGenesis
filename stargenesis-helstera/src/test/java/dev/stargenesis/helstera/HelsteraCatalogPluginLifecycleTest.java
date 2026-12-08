package dev.stargenesis.helstera;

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
public class HelsteraCatalogPluginLifecycleTest {
    @TempDir Path directory;

    @Test void startsRegistersAndClosesActualOwnedBridge() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled());
            assertEquals(1, f.published.size()); assertFalse(f.created.isEmpty());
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

    @Test void providerDisableFailureStillCleansOwnedBridges() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.enable(); f.failDisable = true;
            var provider = proxy(Plugin.class, (name, args) -> switch (name) {
                case "getName" -> "helsteraMobs";
                default -> throw new AssertionError(name);
            });
            f.plugin.getClass().getMethod("onProviderDisabled", PluginDisableEvent.class)
                    .invoke(f.plugin, new PluginDisableEvent(provider));
            assertFalse(f.plugin.isEnabled()); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
            assertEquals(1, f.cancels);
        }
    }

    @Test void providerDisableClosesBridgeAndUnregistersServices() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable();
            var provider = proxy(Plugin.class, (name, args) -> switch (name) {
                case "getName" -> "helsteraMobs";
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

    @Test void missingProjectionCommandRejectsStartupAndClosesCatalog() throws Exception {
        try (var f = new Fixture(directory)) {
            f.missingCommand = true; assertDoesNotThrow(f::enable);
            assertFalse(f.plugin.isEnabled()); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
        }
    }


    @Test void projectionStartsSchedulesAndStops() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.enable(); assertTrue(f.plugin.isEnabled());
            assertEquals(2, f.published.size()); assertEquals(1, f.schedules);
            assertNotNull(f.services.load(dev.stargenesis.integrations.EntityProjection.class));
            var executor = f.command.getExecutor(); var completer = f.command.getTabCompleter();
            f.plugin.setEnabled(false); assertEquals(1, f.cancels); f.assertClosed();
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
            assertNotSame(executor, f.command.getExecutor()); assertNotSame(completer, f.command.getTabCompleter());
        }
    }

    @Test void projectionWithoutCleanupCapabilityKeepsOnlyCatalog() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(false); f.enable(); assertTrue(f.plugin.isEnabled());
            assertEquals(1, f.published.size()); assertEquals(0, f.schedules);
            assertNull(f.services.load(dev.stargenesis.integrations.EntityProjection.class));
        }
    }

    @Test void projectionFallbackCallbacksAreRemovedOnDisable() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(false); f.enable();
            var executor = f.command.getExecutor(); var completer = f.command.getTabCompleter();
            assertNotNull(executor); assertNotNull(completer);
            f.plugin.setEnabled(false);
            assertNotSame(executor, f.command.getExecutor());
            assertNotSame(completer, f.command.getTabCompleter());
        }
    }

    @Test void fallbackCallbackReplacementsSurviveDisable() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(false); f.enable();
            org.bukkit.command.CommandExecutor replacementExecutor = (sender, command, label, args) -> true;
            org.bukkit.command.TabCompleter replacementCompleter = (sender, command, label, args) -> List.of("replacement");
            f.command.setExecutor(replacementExecutor); f.command.setTabCompleter(replacementCompleter);
            f.plugin.setEnabled(false);
            assertSame(replacementExecutor, f.command.getExecutor());
            assertSame(replacementCompleter, f.command.getTabCompleter());
            assertNull(field(f.plugin, "unavailableCommand"));
            assertNull(field(f.plugin, "unavailableExecutor"));
            assertNull(field(f.plugin, "unavailableTabCompleter"));
        }
    }

    @Test void projectionCallbackReplacementsSurviveDisableAndReleaseControllerReferences() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.enable();
            Object controller = field(f.plugin, "projections"); assertNotNull(controller);
            org.bukkit.command.CommandExecutor replacementExecutor = (sender, command, label, args) -> true;
            org.bukkit.command.TabCompleter replacementCompleter = (sender, command, label, args) -> List.of("replacement");
            f.command.setExecutor(replacementExecutor); f.command.setTabCompleter(replacementCompleter);
            f.plugin.setEnabled(false);
            assertSame(replacementExecutor, f.command.getExecutor());
            assertSame(replacementCompleter, f.command.getTabCompleter());
            assertNull(field(controller, "command"));
            assertNull(field(controller, "installedExecutor"));
            assertNull(field(controller, "installedTabCompleter"));
            assertNull(field(f.plugin, "projections"));
        }
    }

    @Test void failedProjectionScheduleFallbackCallbacksAreRemovedOnDisable() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.failSchedule = true; f.enable();
            assertTrue(f.plugin.isEnabled());
            assertNull(f.services.load(dev.stargenesis.integrations.EntityProjection.class));
            var fallbackExecutor = f.command.getExecutor(); var fallbackCompleter = f.command.getTabCompleter();
            assertNotNull(fallbackExecutor); assertNotNull(fallbackCompleter);
            assertNotSame(f.installedCompleter, fallbackCompleter);
            f.plugin.setEnabled(false);
            assertNotSame(fallbackExecutor, f.command.getExecutor());
            assertNotSame(fallbackCompleter, f.command.getTabCompleter());
            assertNull(field(f.plugin, "unavailableCommand"));
            assertNull(field(f.plugin, "unavailableExecutor"));
            assertNull(field(f.plugin, "unavailableTabCompleter"));
        }
    }

    @Test void reenableInstallsFreshProjectionCallbacksAndKeepsOldCompleterInert() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.enable();
            var oldExecutor = f.command.getExecutor(); var oldCompleter = f.command.getTabCompleter();
            Object oldController = field(f.plugin, "projections");
            assertEquals(List.of("start", "stop", "status"), oldCompleter.onTabComplete(f.console, f.command,
                    "genesisprojection", new String[]{""}));
            f.plugin.setEnabled(false); f.enable();
            assertTrue(f.plugin.isEnabled());
            assertEquals(2, f.schedules); assertEquals(1, f.cancels);
            assertNotSame(oldExecutor, f.command.getExecutor());
            assertNotSame(oldCompleter, f.command.getTabCompleter());
            assertNotSame(oldController, field(f.plugin, "projections"));
            assertEquals(List.of(), oldCompleter.onTabComplete(f.console, f.command, "genesisprojection", new String[]{""}));
            assertEquals(List.of("start", "stop", "status"), f.command.getTabCompleter().onTabComplete(f.console,
                    f.command, "genesisprojection", new String[]{""}));
        }
    }

    @Test void failedProjectionScheduleInvalidatesInstalledCommandCallbacks() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.failSchedule = true; f.enable();
            assertTrue(f.plugin.isEnabled()); assertEquals(1, f.schedules);
            assertNull(f.services.load(dev.stargenesis.integrations.EntityProjection.class));
            assertNotNull(f.installedCompleter);
            assertEquals(List.of(), f.installedCompleter.onTabComplete(f.console, f.command, "genesisprojection", new String[]{""}));
        }
    }

    @Test void failedProjectionPublicationClosesTimerAndUnregistersOnlyProjection() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.failRegisterAt = 2; f.enable();
            assertTrue(f.plugin.isEnabled()); assertEquals(1, f.cancels);
            assertNull(f.services.load(dev.stargenesis.integrations.EntityProjection.class));
            assertNotNull(f.services.load(dev.stargenesis.integrations.ModelCatalog.class));
            assertEquals(List.of(), f.installedCompleter.onTabComplete(f.console, f.command, "genesisprojection", new String[]{""}));
            assertEquals(true, field(f.published.getLast(), "closed"));
        }
    }

    @Test void projectionStartupCleanupFailureDisablesPluginAndRetriesOnShutdown() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.failRegisterAt = 2; f.failCancel = true; f.enable();
            assertFalse(f.plugin.isEnabled()); assertEquals(3, f.cancels);
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
            f.assertClosed();
            assertNotNull(field(f.plugin, "projections"));
            assertEquals(List.of(), f.installedCompleter.onTabComplete(f.console, f.command, "genesisprojection", new String[]{""}));
            f.failCancel = false; assertDoesNotThrow(f.plugin::onDisable);
            assertEquals(4, f.cancels); assertNull(field(f.plugin, "projections"));
        }
    }

    @Test void failedProjectionListenerRegistrationInvalidatesCapturedCommand() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.failProjectionEvents = true; f.enable();
            assertTrue(f.plugin.isEnabled()); assertEquals(0, f.schedules);
            assertNull(f.services.load(dev.stargenesis.integrations.EntityProjection.class));
            assertNotNull(f.installedCompleter);
            assertEquals(List.of(), f.installedCompleter.onTabComplete(f.console, f.command, "genesisprojection", new String[]{""}));
        }
    }

    @Test void projectionCancelFailureStillClosesCatalogAndCanRetry() throws Exception {
        try (var f = new Fixture(directory)) {
            f.projectionApi(true); f.enable(); f.failCancel = true;
            assertDoesNotThrow(() -> f.plugin.setEnabled(false)); f.assertClosed();
            assertEquals(1, f.cancels); assertNotNull(field(f.plugin, "projections"));
            assertTrue(f.services.getRegistrations(f.plugin).isEmpty());
            f.failCancel = false; assertDoesNotThrow(f.plugin::onDisable);
            assertEquals(2, f.cancels); assertNull(field(f.plugin, "projections"));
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
        org.bukkit.command.ConsoleCommandSender console;
        org.bukkit.command.TabCompleter installedCompleter;
        dev.helstera.api.Helstera previousApi;
        boolean failSchedule, failCancel, failProjectionEvents;
        int schedules, cancels;
        String platform = "Paper";
        boolean failEvents, linkageFailure, failUnregister, failDisable, primary = true, missingCommand;
        int failRegisterAt, registrations, unregisters, disables;

        Fixture(Path directory) throws Exception {
            this.directory = directory; logger.setUseParentHandlers(false);
            previousApi = dev.helstera.api.HelsteraApi.isAvailable() ? dev.helstera.api.HelsteraApi.get() : null;
            dev.helstera.api.HelsteraApi.unregister();
            var manager = proxy(PluginManager.class, (name, args) -> switch (name) {
                case "registerEvents" -> {
                    Object owned = field(plugin, "catalog");
                    if (owned != null && !created.contains(owned)) created.add(owned);
                    if (args[0].getClass().getSimpleName().equals("HelsteraProjectionController")) {
                        installedCompleter = command.getTabCompleter();
                        if (failProjectionEvents) throw new IllegalStateException("projection listener");
                    }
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
            var task = proxy(org.bukkit.scheduler.BukkitTask.class, (name, args) -> {
                assertEquals("cancel", name); cancels++; if (failCancel) throw new IllegalStateException("cancel"); return null;
            });
            var scheduler = proxy(org.bukkit.scheduler.BukkitScheduler.class, (name, args) -> {
                assertEquals("runTaskTimer", name); schedules++; installedCompleter = command.getTabCompleter();
                if (failSchedule) throw new IllegalStateException("schedule"); return task;
            });
            server = proxy(Server.class, (name, args) -> switch (name) {
                case "getUnsafe" -> unsafe;
                case "getPluginManager" -> manager;
                case "getServicesManager" -> services;
                case "getScheduler" -> scheduler;
                case "getName" -> platform;
                case "getMinecraftVersion" -> "1.21.11";
                case "getVersion" -> "1.21.11-test";
                case "getLogger" -> logger;
                case "getPluginCommand" -> missingCommand ? null : command;
                case "isPrimaryThread" -> primary;
                default -> throw new AssertionError("Server." + name);
            });
            console = proxy(org.bukkit.command.ConsoleCommandSender.class, (name, args) -> switch (name) {
                case "getServer" -> server;
                case "hasPermission" -> true;
                case "sendMessage" -> null;
                default -> throw new AssertionError("Console." + name);
            });
            serverField = Bukkit.class.getDeclaredField("server"); serverField.setAccessible(true);
            previousServer = serverField.get(null); serverField.set(null, server);
            loader = new Loader(this);
            try {
                plugin = (JavaPlugin) loader.loadClass("dev.stargenesis.helstera.HelsteraCatalogPlugin").getConstructor().newInstance();
                var commands = PluginCommandYamlParser.parse(plugin);
                if (!commands.isEmpty()) command = (PluginCommand) commands.getFirst();
            } catch (Throwable failure) {
                loader.close(); serverField.set(null, previousServer); restoreApi(); throw failure;
            }
        }
        void projectionApi(boolean cleanup) {
            var manager = proxy(dev.helstera.api.instance.InstanceManager.class, (name, args) -> {
                assertEquals("supportsOwnedVisualCleanup", name); return cleanup;
            });
            dev.helstera.api.HelsteraApi.register(proxy(dev.helstera.api.Helstera.class, (name, args) -> {
                assertEquals("getInstanceManager", name); return manager;
            }));
        }
        void restoreApi() {
            if (previousApi == null) dev.helstera.api.HelsteraApi.unregister();
            else dev.helstera.api.HelsteraApi.register(previousApi);
        }
        void enable() { plugin.setEnabled(true); }
        void assertClosed() throws Exception {
            assertFalse(created.isEmpty(), "Fixture must observe an actual constructed bridge");
            for (Object owned : created) {
                var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> owned.getClass().getMethod("loadedModels").invoke(owned));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertTrue(failure.getCause().getMessage().contains("closed"), failure.getCause().toString());
            }
        }
        @Override public void close() throws Exception {
            failUnregister = false; failDisable = false; primary = true; failCancel = false;
            try { if (plugin != null) { plugin.setEnabled(false); plugin.onDisable(); } }
            finally { try { loader.close(); } finally { serverField.set(null, previousServer); restoreApi(); } }
        }
    }

    static final class Loader extends URLClassLoader implements ConfiguredPluginClassLoader {
        final Fixture fixture;
        final PluginDescriptionFile description;
        JavaPlugin plugin;
        Loader(Fixture fixture) throws Exception {
            super(new URL[]{HelsteraCatalogPlugin.class.getProtectionDomain().getCodeSource().getLocation()}, HelsteraCatalogPlugin.class.getClassLoader());
            this.fixture = fixture;
            try (var stream = findResource("plugin.yml").openStream()) { description = new PluginDescriptionFile(stream); }
        }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (name.startsWith("dev.stargenesis.helstera.")) {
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
