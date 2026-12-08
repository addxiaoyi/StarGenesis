package dev.stargenesis.paper;

import dev.stargenesis.integrations.CulinaryCatalog;
import dev.stargenesis.integrations.LabProjectionSource;
import dev.stargenesis.paper.integration.CulinaryCatalogController;
import dev.stargenesis.paper.runtime.PersistentWorker;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.UnsafeValues;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.PluginCommandYamlParser;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.SimpleServicesManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.stargenesis.paper.GenesisCommandsTest.proxy;
import static org.junit.jupiter.api.Assertions.*;

/** Uses Paper's actual JavaPlugin constructor/init/setEnabled, with a controlled loader and server. */
@ResourceLock("Bukkit.server")
public class StarGenesisPluginLifecycleTest {
    @TempDir Path directory;

    @Test void realPluginBootsItsDefaultControllersAndReleasesTheirDirectories() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled(), f.logs());
            assertNotNull(f.services.load(LabProjectionSource.class)); assertEquals(8, f.listeners.size());
            var culinary = f.services.load(CulinaryCatalog.class);
            assertNotNull(culinary); assertTrue(culinary.sources().isEmpty());
            assertNotSame(f.plugin, f.command.getExecutor()); assertSame(f.command.getExecutor(), f.command.getTabCompleter());
            assertTrue(f.command.execute(f.console, "genesis", new String[]{"status"}));
            assertTrue(f.messages.stream().anyMatch(s -> s.contains("real-settlement=disabled")));
            assertTrue(f.services.load(LabProjectionSource.class).snapshot(new UUID(0, 1)).isEmpty());
            assertThrows(IOException.class, () -> PersistentWorker.commands("contender", directory.resolve("labs/lab"), 1));
            f.plugin.setEnabled(false); assertNull(f.services.load(LabProjectionSource.class)); f.assertLocksReleased();
            assertNull(f.services.load(CulinaryCatalog.class)); assertThrows(IllegalStateException.class, culinary::sources);
            assertTrue(f.logs().contains("stopped cleanly")); assertEquals(1, f.cancelledTicks);
        }
    }
    @Test void culinaryRootCommandUsesThePublishedSharedCatalogWithoutOptionalProviders() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled(), f.logs());
            var culinary = f.services.load(CulinaryCatalog.class); assertNotNull(culinary);
            f.culinaryCommands(culinary);
            f.messages.clear();
            assertTrue(f.command.execute(f.console, "genesis", new String[]{"culinary", "sources"}));
            assertEquals(List.of("共享料理目录 · sources=0 · detached metadata"), f.messages);
            assertEquals(List.of("sources", "groups", "list", "inspect"),
                    f.command.getTabCompleter().onTabComplete(f.console, f.command, "genesis", new String[]{"culinary", ""}));
        }
    }
    @Test void fractionalConfigurationVersionCannotSilentlySelectVersionOne() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("config-version: 1", "config-version: 1.5"); f.enable();
            assertFalse(f.plugin.isEnabled()); assertTrue(f.listeners.isEmpty()); f.assertLocksReleased();
        }
    }
    @Test void fractionalStepDurationCannotBeSilentlyTruncated() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("step-duration-millis: 100", "step-duration-millis: 100.5"); f.enable();
            assertFalse(f.plugin.isEnabled()); assertTrue(f.listeners.isEmpty()); f.assertLocksReleased();
        }
    }
    @Test void overflowingAgentBudgetCannotWrapIntoAnAcceptedValue() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("max-agents: 16", "max-agents: 4294967312"); f.enable();
            assertFalse(f.plugin.isEnabled()); assertTrue(f.listeners.isEmpty()); f.assertLocksReleased();
        }
    }
    @Test void malformedYamlCannotFallBackToBundledDefaultsAndStart() throws Exception {
        try (var f = new Fixture(directory)) {
            Files.createDirectories(directory); Files.writeString(directory.resolve("config.yml"), "simulation: [unfinished\n");
            f.enable(); assertFalse(f.plugin.isEnabled()); assertTrue(f.listeners.isEmpty()); f.assertLocksReleased();
        }
    }
    @Test void malformedYamlReloadCannotReplaceAValidRuntimeConfiguration() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled()); var before = f.plugin.getConfig();
            Files.writeString(directory.resolve("config.yml"), "simulation: [unfinished\n");
            assertThrows(IllegalStateException.class, f.plugin::reloadConfig);
            assertSame(before, f.plugin.getConfig());
        }
    }
    @Test void rejectedStartupClearsEnabledFlagEvenWhenPlatformDisableThrows() throws Exception {
        try (var f = new Fixture(directory)) {
            f.missingCommand = true; f.failDisable = true;
            assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled());
            assertEquals(1, f.disables); f.assertLocksReleased();
        }
    }
    @Test void failedListenerRegistrationAtEveryStageReleasesAllAcquiredWorkers() throws Exception {
        for (String listener : List.of("LabController", "BlueprintController", "ProgramController", "EcologyController",
                "FactoryController", "ArenaController", "RadioController", "GenesisPlayerNames")) {
            try (var f = new Fixture(directory.resolve(listener))) {
                f.failListener = listener; assertDoesNotThrow(f::enable, listener);
                assertFalse(f.plugin.isEnabled(), listener); assertEquals(1, f.disables);
                assertTrue(f.listeners.stream().anyMatch(l -> l.getClass().getSimpleName().equals(listener)));
                assertNull(f.services.load(LabProjectionSource.class)); f.assertLocksReleased();
                assertSame(f.plugin, f.command.getExecutor());
            }
        }
    }
    @Test void serviceRegistrationFailureAfterPublicationRollsBackThePublishedSource() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failRegister = true; f.enable(); assertFalse(f.plugin.isEnabled());
            assertNull(f.services.load(LabProjectionSource.class)); assertEquals(1, f.listeners.size()); f.assertLocksReleased();
        }
    }
    @Test void culinaryRegistrationFailureRollsBackBothPublishedServicesAndInvalidatesBorrowedCatalog() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failRegisterType = CulinaryCatalog.class; f.enable(); assertFalse(f.plugin.isEnabled());
            assertNull(f.services.load(LabProjectionSource.class)); assertNull(f.services.load(CulinaryCatalog.class));
            assertNotNull(f.publishedCulinary); assertThrows(IllegalStateException.class, f.publishedCulinary::sources);
            assertEquals(1, f.listeners.size()); f.assertLocksReleased();
        }
    }
    @Test void missingRootCommandClosesEveryAlreadyConstructedController() throws Exception {
        try (var f = new Fixture(directory)) {
            f.missingCommand = true; f.enable(); assertFalse(f.plugin.isEnabled());
            assertEquals(8, f.listeners.size()); assertEquals(1, f.cancelledTicks); f.assertLocksReleased();
            assertNull(f.services.load(LabProjectionSource.class)); assertFalse(f.logs().contains("StarGenesis ready"));
        }
    }
    @Test void periodicSchedulerFailureClosesRadioAndAllEarlierControllers() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failSchedule = true; assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled());
            assertTrue(f.listeners.stream().anyMatch(l -> l.getClass().getSimpleName().equals("RadioController")));
            f.assertLocksReleased(); assertNull(f.services.load(LabProjectionSource.class));
        }
    }
    @Test void constructionLinkageFailureIsRolledBackAndDisablesThePlugin() throws Exception {
        try (var f = new Fixture(directory)) {
            f.failListener = "ArenaController"; f.listenerLinkage = true;
            assertDoesNotThrow(f::enable); assertFalse(f.plugin.isEnabled()); f.assertLocksReleased();
        }
    }
    @Test void serviceLookupFailureDuringDisableDoesNotKeepAnyWorkerLocked() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled()); f.failRecipeLookup = true;
            assertDoesNotThrow(() -> f.plugin.setEnabled(false)); f.assertLocksReleased();
            assertTrue(f.logs().contains("shutdown incomplete"));
            f.failRecipeLookup = false; assertDoesNotThrow(f.plugin::onDisable);
            assertTrue(f.logs().contains("stopped cleanly"));
        }
    }
    @Test void failedServiceUnregisterIsRetriedAfterAllWorkersHaveStopped() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); var culinary = f.services.load(CulinaryCatalog.class);
            f.failUnregister = true; assertDoesNotThrow(() -> f.plugin.setEnabled(false));
            assertNotNull(f.services.load(LabProjectionSource.class));
            assertSame(culinary, f.services.load(CulinaryCatalog.class)); assertThrows(IllegalStateException.class, culinary::sources);
            assertTrue(f.services.load(LabProjectionSource.class).snapshot(new UUID(0, 1)).isEmpty()); f.assertLocksReleased();
            f.failUnregister = false; f.plugin.onDisable(); assertNull(f.services.load(LabProjectionSource.class));
            assertNull(f.services.load(CulinaryCatalog.class));
        }
    }
    @Test void reenablePublishesANewCulinaryCatalogWithoutRevivingTheOldReference() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); var original = f.services.load(CulinaryCatalog.class); assertNotNull(original);
            var originalCommands = f.culinaryCommands(original);
            f.plugin.setEnabled(false); f.messages.clear();
            assertTrue(originalCommands.handle(f.console, new String[]{"sources"}));
            assertTrue(originalCommands.complete(f.console, new String[]{""}).isEmpty());
            assertTrue(f.messages.isEmpty());
            f.enable(); assertTrue(f.plugin.isEnabled(), f.logs());
            var replacement = f.services.load(CulinaryCatalog.class);
            assertNotNull(replacement); assertNotSame(original, replacement); assertTrue(replacement.sources().isEmpty());
            assertNotSame(originalCommands, f.culinaryCommands(replacement));
            assertThrows(IllegalStateException.class, original::sources);
            f.messages.clear();
            assertTrue(originalCommands.handle(f.console, new String[]{"sources"}));
            assertTrue(originalCommands.complete(f.console, new String[]{""}).isEmpty());
            assertTrue(f.messages.isEmpty());
            assertTrue(f.command.execute(f.console, "genesis", new String[]{"culinary", "sources"}));
            assertEquals(List.of("共享料理目录 · sources=0 · detached metadata"), f.messages);
        }
    }
    @Test void failedTickerCancellationRetainsControllerForRepeatedDisable() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); f.failCancel = true; assertDoesNotThrow(() -> f.plugin.setEnabled(false));
            f.assertLocksReleased(); assertEquals(1, f.cancelledTicks); assertTrue(f.logs().contains("shutdown incomplete"));
            f.failCancel = false; f.plugin.onDisable(); assertEquals(2, f.cancelledTicks);
            assertTrue(f.logs().contains("stopped cleanly"));
        }
    }
    @Test void savedRootExecutorAndCompleterStopAfterDisable() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); var executor = f.command.getExecutor(); var completer = f.command.getTabCompleter();
            f.plugin.setEnabled(false); f.messages.clear();
            assertTrue(executor.onCommand(f.console, f.command, "genesis", new String[]{"status"}));
            assertTrue(completer.onTabComplete(f.console, f.command, "genesis", new String[]{""}).isEmpty());
            assertTrue(f.messages.isEmpty());
        }
    }
    @Test void failedStartupCanReenableAfterConfigurationIsCorrected() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("config-version: 1", "config-version: 9"); f.enable(); assertFalse(f.plugin.isEnabled());
            f.config("config-version: 1", "config-version: 1"); f.enable(); assertTrue(f.plugin.isEnabled(), f.logs());
            assertNotNull(f.services.load(LabProjectionSource.class)); assertEquals(1, f.disables);
        }
    }
    @Test void foliaStartupSelectsCommandLabWithoutCreatingInventories() throws Exception {
        try (var f = new Fixture(directory)) {
            f.platformName = "Folia"; f.enable(); assertTrue(f.plugin.isEnabled(), f.logs());
            f.command.execute(f.console, "genesis", new String[]{"status"});
            assertTrue(f.messages.stream().anyMatch(s -> s.contains("FOLIA_COMMAND_LAB"))); f.plugin.setEnabled(false); f.assertLocksReleased();
        }
    }
    @Test void disabledSettlementModesDoNotDiscoverExternalExecutionServices() throws Exception {
        try (var f = new Fixture(directory)) {
            f.enable(); assertTrue(f.plugin.isEnabled());
            assertTrue(f.lookups.stream().noneMatch(type -> type.getSimpleName().contains("Settlement")));
            assertFalse(Files.exists(directory.resolve("settlements/.execution")));
            assertFalse(Files.exists(directory.resolve("settlements/.review")));
        }
    }
    @Test void invalidOptionalRadioSettingsRejectBeforeAnyListenerOrWorker() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("enabled: false", "enabled: 'false'"); f.enable(); assertFalse(f.plugin.isEnabled());
            assertTrue(f.listeners.isEmpty()); assertFalse(Files.exists(directory.resolve("labs")));
        }
    }
    @Test void malformedSettlementSettingsRejectBeforeAnyListenerOrWorker() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("allow-real-settlement: false", "allow-real-settlement: 'false'"); f.enable(); assertFalse(f.plugin.isEnabled());
            assertTrue(f.listeners.isEmpty()); assertFalse(Files.exists(directory.resolve("labs")));
        }
    }
    @Test void validExistingConfigurationIsNotOverwritten() throws Exception {
        try (var f = new Fixture(directory)) {
            f.config("step-duration-millis: 100", "step-duration-millis: 250"); byte[] before = Files.readAllBytes(directory.resolve("config.yml"));
            f.enable(); assertTrue(f.plugin.isEnabled()); assertArrayEquals(before, Files.readAllBytes(directory.resolve("config.yml")));
            f.command.execute(f.console, "genesis", new String[]{"debug", "budgets"});
            assertTrue(f.messages.getLast().contains("stepMillis=250"));
        }
    }
    @Test void secondInstanceCanOpenTheSameStorageAfterTheFirstInstanceDisables() throws Exception {
        try (var f = new Fixture(directory)) { f.enable(); assertTrue(f.plugin.isEnabled()); f.plugin.setEnabled(false); f.assertLocksReleased(); }
        try (var f = new Fixture(directory)) { f.enable(); assertTrue(f.plugin.isEnabled(), f.logs()); }
    }

    static final class Fixture implements AutoCloseable {
        final Path directory;
        final Field serverField;
        final Object previousServer;
        final Logger logger = Logger.getAnonymousLogger();
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final List<String> messages = new ArrayList<>();
        final List<Listener> listeners = new ArrayList<>();
        final List<Class<?>> lookups = new ArrayList<>();
        final SimpleServicesManager services;
        final Server server;
        final PluginManager manager;
        ConsoleCommandSender console;
        final Loader loader;
        JavaPlugin plugin;
        PluginCommand command;
        int cancelledTicks, disables;
        String failListener;
        Class<?> failRegisterType;
        CulinaryCatalog publishedCulinary;
        String platformName = "Paper";
        boolean failRegister, failUnregister, failDisable, missingCommand, failSchedule, failCancel, listenerLinkage, failRecipeLookup;

        Fixture(Path directory) throws Exception {
            this.directory = directory;
            logger.setUseParentHandlers(false);
            logger.addHandler(new Handler() {
                @Override public void publish(LogRecord record) { records.add(record); }
                @Override public void flush() { }
                @Override public void close() { }
            });
            manager = proxy(PluginManager.class, (m, a) -> switch (m) {
                case "getPlugins" -> plugin == null ? new Plugin[0] : new Plugin[]{plugin};
                case "getPlugin" -> null;
                case "registerEvents" -> {
                    Listener listener = (Listener) a[0]; listeners.add(listener);
                    if (listener.getClass().getSimpleName().equals(failListener)) {
                        if (listenerLinkage) throw new NoClassDefFoundError("registration API");
                        throw new IllegalStateException("registration");
                    }
                    yield null;
                }
                case "callEvent" -> null;
                case "disablePlugin" -> {
                    disables++; if (failDisable) throw new IllegalStateException("disable");
                    ((JavaPlugin) a[0]).setEnabled(false); yield null;
                }
                default -> throw new AssertionError("PluginManager." + m);
            });
            services = new SimpleServicesManager() {
                @Override public <T> void register(Class<T> type, T provider, Plugin owner, ServicePriority priority) {
                    super.register(type, provider, owner, priority);
                    if (type == CulinaryCatalog.class) publishedCulinary = (CulinaryCatalog) provider;
                    if (failRegister || type == failRegisterType) throw new IllegalStateException("service registration after publication");
                }
                @Override public void unregisterAll(Plugin owner) {
                    if (failUnregister) throw new IllegalStateException("service unregistration");
                    super.unregisterAll(owner);
                }
                @Override public <T> org.bukkit.plugin.RegisteredServiceProvider<T> getRegistration(Class<T> type) {
                    lookups.add(type);
                    if (failRecipeLookup && type.getSimpleName().equals("RecipeCatalog")) throw new IllegalStateException("recipe service lookup");
                    return super.getRegistration(type);
                }
                @Override public <T> List<org.bukkit.plugin.RegisteredServiceProvider<T>> getRegistrations(Class<T> type) {
                    lookups.add(type); return super.getRegistrations(type);
                }
            };
            var tick = proxy(ScheduledTask.class, (m, a) -> {
                assertEquals("cancel", m); cancelledTicks++; if (failCancel) throw new IllegalStateException("cancel"); return null;
            });
            var scheduler = proxy(GlobalRegionScheduler.class, (m, a) -> {
                assertEquals("runAtFixedRate", m); if (failSchedule) throw new IllegalStateException("scheduler"); return tick;
            });
            var lifecycle = proxy(LifecycleEventManager.class, (m, a) -> { throw new AssertionError(m); });
            var unsafe = proxy(UnsafeValues.class, (m, a) -> {
                assertEquals("createPluginLifecycleEventManager", m); return lifecycle;
            });
            server = proxy(Server.class, (m, a) -> switch (m) {
                case "getUnsafe" -> unsafe;
                case "getPluginManager" -> manager;
                case "getServicesManager" -> services;
                case "getName" -> platformName;
                case "getVersion" -> "1.21.11-test";
                case "getMinecraftVersion" -> "1.21.11";
                case "getLogger" -> logger;
                case "getOnlinePlayers" -> List.of();
                case "getGlobalRegionScheduler" -> scheduler;
                case "getPluginCommand" -> missingCommand ? null : command;
                case "getConsoleSender" -> console;
                case "isGlobalTickThread", "isPrimaryThread" -> true;
                default -> throw new AssertionError("Server." + m);
            });
            console = proxy(ConsoleCommandSender.class, (m, a) -> switch (m) {
                case "getServer" -> server;
                case "hasPermission" -> true;
                case "sendMessage" -> { messages.add((String) a[0]); yield null; }
                default -> throw new AssertionError("Console." + m);
            });
            serverField = Bukkit.class.getDeclaredField("server"); serverField.setAccessible(true);
            previousServer = serverField.get(null); serverField.set(null, server);
            loader = new Loader(this);
            try {
                plugin = (JavaPlugin) loader.loadClass("dev.stargenesis.paper.StarGenesisPlugin").getConstructor().newInstance();
                command = (PluginCommand) PluginCommandYamlParser.parse(plugin).getFirst();
            } catch (Throwable failure) {
                loader.close(); serverField.set(null, previousServer); throw failure;
            }
        }
        void config(String before, String after) throws IOException {
            Files.createDirectories(directory);
            try (var stream = plugin.getResource("config.yml")) {
                assertNotNull(stream); String text = new String(stream.readAllBytes(), StandardCharsets.UTF_8); assertTrue(text.contains(before));
                Files.writeString(directory.resolve("config.yml"), text.replace(before, after));
            }
        }
        void enable() { plugin.setEnabled(true); }
        CulinaryCatalogController culinaryCommands(CulinaryCatalog expected) throws ReflectiveOperationException {
            Field controllerField = plugin.getClass().getDeclaredField("culinaryCommands"); controllerField.setAccessible(true);
            var controller = (CulinaryCatalogController) controllerField.get(plugin); assertNotNull(controller);
            Field catalogField = controller.getClass().getDeclaredField("catalog"); catalogField.setAccessible(true);
            assertSame(expected, catalogField.get(controller));
            return controller;
        }
        String logs() { return records.stream().map(LogRecord::getMessage).collect(java.util.stream.Collectors.joining("\n")); }
        void assertLocksReleased() throws IOException {
            if (!Files.exists(directory)) return;
            List<Path> locks;
            try (var files = Files.walk(directory)) { locks = files.filter(p -> p.getFileName().toString().equals(".worker.lock")).toList(); }
            for (Path lock : locks) try (var reopened = PersistentWorker.commands("bootstrap-reopen", lock.getParent(), 1)) {
                assertFalse(reopened.isStopped());
            }
        }
        @Override public void close() throws Exception {
            failDisable = false; failUnregister = false; failCancel = false; failRecipeLookup = false;
            try { if (plugin != null) { plugin.setEnabled(false); plugin.onDisable(); } }
            finally { try { loader.close(); } finally { serverField.set(null, previousServer); } }
        }
    }

    static final class Loader extends URLClassLoader implements ConfiguredPluginClassLoader {
        final Fixture fixture;
        final PluginDescriptionFile description;
        JavaPlugin plugin;
        Loader(Fixture fixture) throws Exception {
            super(new URL[]{StarGenesisPlugin.class.getProtectionDomain().getCodeSource().getLocation()}, StarGenesisPlugin.class.getClassLoader());
            this.fixture = fixture;
            try (var stream = getResourceAsStream("plugin.yml")) { description = new PluginDescriptionFile(stream); }
        }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                String prefix = "dev.stargenesis.paper.";
                if (name.startsWith(prefix) && !name.substring(prefix.length()).contains(".")) {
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

    /** Test-classpath-only service required by the Paper API's JavaPlugin.init implementation. */
    public static final class LoaderService implements org.bukkit.plugin.PluginLoader {
        public LoaderService() { }
        @Override public Plugin loadPlugin(java.io.File file) { throw new UnsupportedOperationException("Use the controlled classloader"); }
        @Override public PluginDescriptionFile getPluginDescription(java.io.File file) { throw new UnsupportedOperationException(); }
        @Override public java.util.regex.Pattern[] getPluginFileFilters() { throw new UnsupportedOperationException(); }
        @Override public java.util.Map<Class<? extends org.bukkit.event.Event>, java.util.Set<org.bukkit.plugin.RegisteredListener>>
                createRegisteredListeners(Listener listener, Plugin plugin) { throw new UnsupportedOperationException(); }
        @Override public void enablePlugin(Plugin plugin) { throw new UnsupportedOperationException("Use JavaPlugin.setEnabled"); }
        @Override public void disablePlugin(Plugin plugin) { throw new UnsupportedOperationException("Use JavaPlugin.setEnabled"); }
    }
}
