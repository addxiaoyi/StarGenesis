package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.SimulationWorld;
import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.paper.lab.LabController;
import dev.stargenesis.paper.blueprint.BlueprintController;
import dev.stargenesis.paper.blueprint.BlueprintStore;
import dev.stargenesis.paper.program.ProgramController;
import dev.stargenesis.paper.program.ProgramStore;
import dev.stargenesis.paper.communication.RadioController;
import dev.stargenesis.paper.ecology.EcologyController;
import dev.stargenesis.paper.factory.FactoryController;
import dev.stargenesis.paper.arena.ArenaController;
import dev.stargenesis.paper.arena.ArenaRulesetStore;
import dev.stargenesis.paper.design.DesignImportController;
import dev.stargenesis.paper.design.PublisherTrustController;
import dev.stargenesis.paper.settlement.SettlementController;
import dev.stargenesis.integrations.CapabilityRegistry;
import dev.stargenesis.integrations.ModelCatalog;
import dev.stargenesis.integrations.EntityProjection;
import dev.stargenesis.integrations.LabProjectionSource;
import dev.stargenesis.paper.integration.ModelCatalogController;
import dev.stargenesis.paper.integration.ItemCatalogController;
import dev.stargenesis.integrations.ItemCatalog;
import dev.stargenesis.integrations.RecipeCatalog;
import dev.stargenesis.integrations.CulinaryCatalog;
import dev.stargenesis.paper.integration.RecipeCatalogController;
import dev.stargenesis.paper.integration.CulinaryCatalogService;
import dev.stargenesis.paper.integration.CulinaryCatalogController;
import dev.stargenesis.paper.cookery.CookeryUpstreamController;
import dev.stargenesis.paper.cookery.CookeryCulinaryCatalog;
import dev.stargenesis.paper.farmersdelight.FarmersDelightController;
import dev.stargenesis.paper.farmersdelight.FarmersDelightCulinaryCatalog;
import dev.stargenesis.paper.instrument.InstrumentController;
import dev.stargenesis.paper.textfx.TextEffectsController;
import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.IntegrationStatus;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.entity.Player;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.InvalidConfigurationException;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.nio.charset.StandardCharsets;
import java.io.IOException;

/** Server lifecycle owns adapters. This foundation does not access worlds or player inventories. */
public final class StarGenesisPlugin extends JavaPlugin {
    private List<IntegrationStatus> statuses = List.of();
    private SimulationBudget budget;
    private long stepDuration;
    private LabController labs;
    private BlueprintController blueprints;
    private ProgramController programs;
    private RadioController radio;
    private EcologyController ecology;
    private FactoryController factory;
    private ArenaController arenas;
    private DesignImportController designImports;
    private PublisherTrustController publisherTrust;
    private ModelCatalogController modelCatalog;
    private ItemCatalogController itemCatalog;
    private RecipeCatalogController recipeCatalog;
    private CookeryUpstreamController cookeryUpstream;
    private FarmersDelightController farmersDelight;
    private InstrumentController instruments;
    private TextEffectsController textEffects;
    private CulinaryCatalogService culinaryCatalog;
    private CulinaryCatalogController culinaryCommands;
    private CookeryCulinaryCatalog cookeryCulinary;
    private FarmersDelightCulinaryCatalog farmersCulinary;
    private SettlementController settlements;
    private GenesisPlayerNames playerNames;
    private GenesisCommands commands;
    private volatile FileConfiguration configuration;

    @Override public FileConfiguration getConfig() {
        if (configuration == null) reloadConfig();
        return configuration;
    }

    @Override public void reloadConfig() {
        try { configuration = GenesisConfiguration.load(getDataFolder().toPath().resolve("config.yml"), getResource("config.yml")); }
        catch (IOException | InvalidConfigurationException | IllegalArgumentException failure) {
            throw new IllegalStateException("Invalid StarGenesis configuration; previous configuration retained", failure);
        }
    }

    @Override public void onEnable() {
        try {
            saveDefaultConfig();
            reloadConfig();
            var settings = GenesisConfiguration.from(getConfig());
            budget = settings.budget(); stepDuration = settings.stepDuration();
            verifyBundledDesigns();
            statuses = inspectCapabilities();
            modelCatalog = new ModelCatalogController(this, this::currentModelCatalog);
            recipeCatalog = new RecipeCatalogController(this, this::currentRecipeCatalog);
            itemCatalog = new ItemCatalogController(this, this::currentItemCatalog);
            cookeryUpstream = new CookeryUpstreamController(this);
            farmersDelight = new FarmersDelightController(this);
            instruments = new InstrumentController(this);
            textEffects = new TextEffectsController(this, settings.notificationEffectId());
            cookeryCulinary = new CookeryCulinaryCatalog(this);
            farmersCulinary = new FarmersDelightCulinaryCatalog(this);
            culinaryCatalog = new CulinaryCatalogService(Map.of("cookery.official", cookeryCulinary,
                    "farmersdelight", farmersCulinary));
            culinaryCommands = new CulinaryCatalogController(this, culinaryCatalog);
            labs = new LabController(this, budget, stepDuration, getDataFolder().toPath().resolve("labs"));
            getServer().getServicesManager().register(LabProjectionSource.class, labs::projectionSnapshot,
                    this, org.bukkit.plugin.ServicePriority.Normal);
            getServer().getServicesManager().register(CulinaryCatalog.class, culinaryCatalog,
                    this, org.bukkit.plugin.ServicePriority.Normal);
            blueprints = new BlueprintController(this,
                    new BlueprintStore(getDataFolder().toPath().resolve("blueprints"), new DesignCodec()));
            programs = new ProgramController(this,
                    new ProgramStore(getDataFolder().toPath().resolve("programs"), new dev.stargenesis.design.TypedProgramCodec()), budget);
            ecology = new EcologyController(this, getDataFolder().toPath().resolve("ecology"));
            factory = new FactoryController(this, getDataFolder().toPath().resolve("factory"));
            arenas = new ArenaController(this, new ArenaRulesetStore(getDataFolder().toPath().resolve("arenas")),
                    getDataFolder().toPath().resolve("arena-matches"));
            designImports = DesignImportController.open(this, getDataFolder().toPath());
            publisherTrust = PublisherTrustController.open(this, getDataFolder().toPath());
            settlements = SettlementController.open(this, getDataFolder().toPath().resolve("settlements"), settings.review(), settings.execution(), settings.migration());
            radio = new RadioController(this, budget.messagesPerStep());
            radio.description().forEach(getLogger()::info);
            playerNames = new GenesisPlayerNames(this);
            playerNames.start();
            PluginCommand command = Objects.requireNonNull(getCommand("genesis"), "Missing genesis command");
            commands = new GenesisCommands(new GenesisCommands.Host() {
                public org.bukkit.plugin.Plugin plugin() { return StarGenesisPlugin.this; }
                public TextEffectsController.NotificationResult sendBrandLine(CommandSender sender, String text,
                                             java.util.function.BooleanSupplier authorized,
                                             java.util.function.BooleanSupplier active) {
                    return textEffects.sendNotification(sender, text, authorized, active);
                }
                public boolean handle(String route, CommandSender sender, String[] args) {
                    return switch (route) {
                        case "model" -> modelCatalog.handle(sender, args);
                        case "item" -> itemCatalog.handle(sender, args);
                        case "recipe" -> recipeCatalog.handle(sender, args);
                        case "cookery" -> cookeryUpstream.handle(sender, args);
                        case "farmers" -> farmersDelight.handle(sender, args);
                        case "culinary" -> culinaryCommands.handle(sender, args);
                        case "instrument" -> instruments.handle(sender, args);
                        case "textfx" -> textEffects.handle(sender, args);
                        case "settlement" -> settlements.handle(sender, args);
                        case "publishers" -> publisherTrust.handle(sender, args);
                        case "design" -> designImports.handle((Player) sender, args);
                        case "lab" -> labs.handle((Player) sender, args);
                        case "blueprint" -> blueprints.handle((Player) sender, args);
                        case "program" -> programs.handle((Player) sender, args);
                        case "radio" -> radio.handle((Player) sender, args);
                        case "ecology" -> ecology.handle((Player) sender, args);
                        case "factory" -> factory.handle((Player) sender, args);
                        case "arena" -> arenas.handle((Player) sender, args);
                        default -> throw new IllegalArgumentException("Unknown command route");
                    };
                }
                public List<String> complete(String route, CommandSender sender, String[] args) {
                    return switch (route) {
                        case "cookery" -> cookeryUpstream.complete(sender, args);
                        case "farmers" -> farmersDelight.complete(sender, args);
                        case "culinary" -> culinaryCommands.complete(sender, args);
                        case "instrument" -> instruments.complete(sender, args);
                        case "textfx" -> textEffects.complete(sender, args);
                        case "settlement" -> settlements.complete(sender, args);
                        case "publishers" -> publisherTrust.complete(sender, args);
                        case "design" -> designImports.complete(sender, args);
                        default -> List.of();
                    };
                }
                public String version() { return getPluginMeta().getVersion(); }
                public SimulationBudget budget() { return budget; }
                public long stepDuration() { return stepDuration; }
                public boolean labAvailable() { return labs.isAvailable(); }
                public String labAvailabilityReason() { return labs.availabilityReason(); }
                public boolean settlementEnabled() { return settlements.executionEnabled(); }
                public List<IntegrationStatus> statuses() { return statuses; }
                public List<IntegrationStatus> inspectCapabilities() { return StarGenesisPlugin.this.inspectCapabilities(); }
                public List<String> radioProtocols() { return radio.protocolIds(); }
                public List<String> playerNames(Player viewer) { return playerNames.snapshot(viewer); }
            });
            command.setExecutor(commands);
            command.setTabCompleter(commands);
            getLogger().info("StarGenesis ready | P0 accepted | P1/P3 simulations available, player acceptance pending | api=1 | engine="
                    + SimulationWorld.ENGINE_VERSION + " | P3 typed program workspace=available | P4 virtual radio=available | P5 ecology=available | P6 factory=available | P7 arena UGC=available | P8 territory match=available | P9 durable saga contract=available, execution=" + (settlements.executionEnabled() ? "configured" : "disabled") + " | settlement diagnostics=available | P10 signed design import=available | real-settlement=" + (settlements.executionEnabled() ? "configured" : "disabled") + " | lab=" + labs.availabilityReason());
            statuses.forEach(s -> getLogger().info(s.toString()));
        } catch (RuntimeException | IOException | LinkageError failure) {
            GenesisShutdown.rejectStartup(getLogger(), failure, this::shutdown,
                    () -> {
                        try { getServer().getPluginManager().disablePlugin(this); }
                        finally { if (isEnabled()) setEnabled(false); }
                    });
        }
    }

    private ModelCatalog currentModelCatalog() {
        var registration = getServer().getServicesManager().getRegistration(ModelCatalog.class);
        return registration == null || !registration.getPlugin().isEnabled() ? null : registration.getProvider();
    }

    private EntityProjection currentProjection() {
        var registration = getServer().getServicesManager().getRegistration(EntityProjection.class);
        return registration == null || !registration.getPlugin().isEnabled() ? null : registration.getProvider();
    }

    private ItemCatalog currentItemCatalog() {
        var registration = getServer().getServicesManager().getRegistration(ItemCatalog.class);
        return registration == null || !registration.getPlugin().isEnabled() ? null : registration.getProvider();
    }

    private RecipeCatalog currentRecipeCatalog() {
        var registration = getServer().getServicesManager().getRegistration(RecipeCatalog.class);
        return registration == null || !registration.getPlugin().isEnabled() ? null : registration.getProvider();
    }

    private List<IntegrationStatus> inspectCapabilities() {
        Map<String, InstalledPlugin> inventory = Arrays.stream(getServer().getPluginManager().getPlugins())
                .map(p -> new InstalledPlugin(p.getName(), p.getPluginMeta().getVersion(), p.isEnabled()))
                .collect(Collectors.toUnmodifiableMap(InstalledPlugin::name, Function.identity()));
        try (CapabilityRegistry registry = CapabilityRegistry.auditedDefaults()) {
            ModelCatalog catalog = currentModelCatalog();
            if (catalog != null && catalog.integrationId().equals("helstera"))
                // The supplying plugin owns closure; this inspection only borrows verification.
                registry.registerAdapter("helstera", plugin -> {
                    var inspection = catalog.verify(plugin);
                    EntityProjection projection = currentProjection();
                    if (projection != null) {
                        try { return projection.verify(plugin); }
                        catch (RuntimeException | LinkageError unavailable) { /* Inspection remains available. */ }
                    }
                    return inspection;
                });
            var items = currentItemCatalog();
            if (items != null && items.integrationId().equals("craftengine")) registry.registerAdapter("craftengine", items::verify);
            var recipes = currentRecipeCatalog();
            if (recipes != null && recipes.integrationId().equals("senluo.cookery")) registry.registerAdapter("senluo.cookery", recipes::verify);
            return registry.inspect(name -> Optional.ofNullable(inventory.get(name)));
        }
    }

    private void verifyBundledDesigns() {
        DesignCodec codec = new DesignCodec();
        for (DesignKind kind : DesignKind.values()) {
            String resource = "/examples/" + kind.name().toLowerCase(Locale.ROOT) + ".json";
            try (var input = DesignCodec.class.getResourceAsStream(resource)) {
                if (input == null || codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8)).kind() != kind)
                    throw new IllegalStateException("Missing or mismatched bundled design: " + resource);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot verify bundled design: " + resource, failure);
            }
        }
        getLogger().info("StarGenesis design self-check passed: 5 hashed schema-v1 examples");
    }

    @Override public void onDisable() { shutdown(); }

    private boolean shutdown() {
        boolean clean = GenesisShutdown.close(getLogger(), new GenesisShutdown.Host() {
            public boolean closeOwned(String name) {
                boolean done = true;
                switch (name) {
                    case "Root commands" -> { if (commands != null) { commands.close(); commands = null; } }
                    case "Official Cookery commands" -> { if (cookeryUpstream != null) { cookeryUpstream.close(); cookeryUpstream = null; } }
                    case "FarmersDelight commands" -> { if (farmersDelight != null) { farmersDelight.close(); farmersDelight = null; } }
                    case "Instrument commands" -> { if (instruments != null) { instruments.close(); instruments = null; } }
                    case "Text effect commands" -> { if (textEffects != null) { textEffects.close(); textEffects = null; } }
                    case "Culinary commands" -> { if (culinaryCommands != null) { culinaryCommands.close(); culinaryCommands = null; } }
                    case "Culinary catalog" -> { if (culinaryCatalog != null) { culinaryCatalog.close(); culinaryCatalog = null; } }
                    case "FarmersDelight culinary source" -> { if (farmersCulinary != null) { farmersCulinary.close(); farmersCulinary = null; } }
                    case "Official Cookery culinary source" -> { if (cookeryCulinary != null) { cookeryCulinary.close(); cookeryCulinary = null; } }
                    case "Player names" -> { if (playerNames != null) { playerNames.close(); playerNames = null; } }
                    case "Settlement commands" -> { if (settlements != null) { done = stop(name, settlements::close, settlements::isStopped); if (done) settlements = null; } }
                    case "Publisher commands" -> { if (publisherTrust != null) { done = stop(name, publisherTrust::close, publisherTrust::isStopped); if (done) publisherTrust = null; } }
                    case "Import commands" -> { if (designImports != null) { done = stop(name, designImports::close, designImports::isStopped); if (done) designImports = null; } }
                    case "Arena" -> { if (arenas != null) { done = stop(name, arenas::close, arenas::isStopped); if (done) arenas = null; } }
                    case "Factory" -> { if (factory != null) { done = stop(name, factory::close, factory::isStopped); if (done) factory = null; } }
                    case "Ecology" -> { if (ecology != null) { done = stop(name, ecology::close, ecology::isStopped); if (done) ecology = null; } }
                    case "Radio" -> { if (radio != null) { done = stop(name, radio::close, radio::isStopped); if (done) radio = null; } }
                    case "Program" -> { if (programs != null) { done = stop(name, programs::close, () -> true); if (done) programs = null; } }
                    case "Blueprint" -> { if (blueprints != null) { done = stop(name, blueprints::close, () -> true); if (done) blueprints = null; } }
                    case "Lab" -> { if (labs != null) { done = stop(name, labs::close, labs::isStopped); if (done) labs = null; } }
                    default -> throw new IllegalArgumentException("Unknown owned service");
                }
                return done;
            }
            public RecipeCatalog recipes() { return currentRecipeCatalog(); }
            public ItemCatalog items() { return currentItemCatalog(); }
            public EntityProjection projection() { return currentProjection(); }
            public void unregister() { getServer().getServicesManager().unregisterAll(StarGenesisPlugin.this); }
        });
        modelCatalog = null; itemCatalog = null; recipeCatalog = null; statuses = List.of();
        if (clean) getLogger().info("StarGenesis stopped cleanly; owned workers and registered services stopped.");
        else getLogger().severe("StarGenesis shutdown incomplete; inspect service failures. Active workers retain their storage directory locks until they exit.");
        return clean;
    }

    private boolean stop(String service, Runnable action, java.util.function.BooleanSupplier stopped) {
        try { action.run(); return stopped.getAsBoolean(); }
        catch (RuntimeException | LinkageError failure) {
            getLogger().log(java.util.logging.Level.SEVERE, service + " shutdown failed; continuing other service cleanup", failure);
            return false;
        }
    }
}
