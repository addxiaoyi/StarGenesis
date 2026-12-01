package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.api.sim.SimulationWorld;
import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetValidator;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;
import dev.stargenesis.integrations.CapabilityRegistry;
import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.InstalledPlugin;
import dev.stargenesis.integrations.IntegrationAdapter;
import dev.stargenesis.integrations.IntegrationExtension;
import dev.stargenesis.integrations.IntegrationStatus;
import dev.stargenesis.integrations.SettlementExecutionExtension;
import dev.stargenesis.integrations.SettlementExecutionGateway;
import dev.stargenesis.integrations.SettlementObserver;
import dev.stargenesis.integrations.SettlementRecoveryExtension;
import net.kyori.adventure.text.Component;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.Plugin;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.net.URISyntaxException;
import java.util.HexFormat;

/** Server lifecycle owns adapters. This foundation does not access worlds or player inventories. */
public final class StarGenesisPlugin extends JavaPlugin implements Listener {
    private volatile List<IntegrationStatus> statuses = List.of();
    private List<ExtensionGrant> extensionGrants = List.of();
    private final Map<String, RegisteredExtensionProvider> activeExtensionOwners = new HashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean extensionRefreshQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong extensionServiceGeneration = new java.util.concurrent.atomic.AtomicLong();
    private CapabilityRegistry capabilityRegistry;
    private SimulationBudget budget;
    private long stepDuration;
    private LaboratoryMenu laboratory;
    private BlueprintEditorMenu blueprintEditor;
    private BlueprintAssemblyMenu blueprintAssembly;
    private ProgramEditorMenu programEditor;
    private DesignCloneMenu designCloneMenu;
    private DesignLibraryCommands designLibrary;
    private DesignCommandWorker designCommands;
    private DesignAdminCommands designAdmin;
    private DesignExportMenu designExportMenu;
    private ProtocolMenu protocolMenu;
    private ProtocolPlayerStore protocolPlayers;
    private PlayerMenuRequests menuRequests;
    private ProtocolNetworkService protocolNetwork;
    private ProtocolInboxMenu protocolInboxMenu;
    private EcosystemMenu ecosystemMenu;
    private EcologyRecipeMenu ecologyRecipeMenu;
    private SharedEcologyService sharedEcology;
    private SharedEcologyMenu sharedEcologyMenu;
    private FactoryService factoryService;
    private FactoryCommandRelayService factoryCommandRelay;
    private ArenaCommandRelayService arenaCommandRelay;
    private FactoryOrganizationMenu factoryOrganizationMenu;
    private ArenaRulesetMenu arenaRulesetMenu;
    private ArenaReviewCommands arenaReviewCommands;
    private ArenaReviewRecoveryCommands arenaReviewRecoveryCommands;
    private ArenaMatchService arenaMatches;
    private SettlementJournalCommands settlementJournal;
    private SettlementRecoveryCommands settlementRecovery;
    private SettlementPrepareCommands settlementPrepare;
    private SettlementCancelCommands settlementCancel;
    private SettlementAdvanceCommands settlementAdvance;
    private SettlementCommandExecutor settlementExecutor;
    private DesignSigningTrustFileStore designTrust;
    private ArenaReviewTrustFileStore arenaReviewTrust;
    private DesignExchange designExchange;
    private SignedDesignArchiveStore importedDesigns;
    private Path signedDesignImports;

    @Override public void onEnable() {
        try {
            saveDefaultConfig();
            if (getConfig().getInt("config-version", -1) != 1) throw new IllegalArgumentException("Unsupported config-version; migrate explicitly");
            extensionGrants = loadExtensionGrants();
            if (getConfig().getBoolean("integrations.allow-real-settlement")) {
                if (!ProtocolRelayPacket.validServerId(getConfig().getString("integrations.settlement-authority-server", ""))
                        || !ProtocolRelayPacket.validServerId(getConfig().getString("protocol-relay.server-id", "")))
                    throw new IllegalArgumentException("Real settlement requires valid settlement-authority-server and protocol-relay.server-id values");
                if (extensionGrants.stream().noneMatch(grant -> grant.capabilities().contains("settlement.execute")))
                    throw new IllegalArgumentException("Real settlement requires an explicit settlement.execute extension grant");
            }
            budget = new SimulationBudget(getConfig().getInt("simulation.nodes-per-agent-step"), getConfig().getInt("simulation.max-agents"),
                    getConfig().getInt("simulation.path-requests-per-step"), getConfig().getLong("simulation.max-steps"),
                    getConfig().getInt("simulation.sensor-radius"), getConfig().getInt("simulation.messages-per-step"));
            stepDuration = getConfig().getLong("simulation.step-duration-millis");
            if (stepDuration < 50 || stepDuration > 1000) throw new IllegalArgumentException("step-duration-millis must be 50..1000");
            verifyBundledDesigns();
            capabilityRegistry = CapabilityRegistry.withExtensions(extensionGrants);
            getServer().getPluginManager().registerEvents(this, this);
            reconcileTrustedExtensions();
            refreshIntegrationStatuses();
            PlayerStateFileStore playerStates = new PlayerStateFileStore(getDataFolder().toPath());
            menuRequests = new PlayerMenuRequests();
            getServer().getPluginManager().registerEvents(menuRequests, this);
            laboratory = new LaboratoryMenu(this, budget, stepDuration, playerStates, menuRequests);
            getServer().getPluginManager().registerEvents(laboratory, this);
            blueprintEditor = new BlueprintEditorMenu(this, playerStates, menuRequests);
            getServer().getPluginManager().registerEvents(blueprintEditor, this);
            blueprintAssembly = new BlueprintAssemblyMenu(blueprintEditor.store());
            getServer().getPluginManager().registerEvents(blueprintAssembly, this);
            ProgramDebugMenu programDebugger = new ProgramDebugMenu(laboratory);
            getServer().getPluginManager().registerEvents(programDebugger, this);
            programEditor = new ProgramEditorMenu(this, laboratory, programDebugger, playerStates, menuRequests);
            getServer().getPluginManager().registerEvents(programEditor, this);
            protocolPlayers = new ProtocolPlayerStore(this, playerStates, menuRequests);
            protocolInboxMenu = new ProtocolInboxMenu(protocolPlayers);
            getServer().getPluginManager().registerEvents(protocolInboxMenu, this);
            ProtocolRelaySettings relaySettings = ProtocolRelaySettings.from(getConfig());
            boolean factoryRelayEnabled = getConfig().getBoolean("factory-relay.enabled", false);
            if (factoryRelayEnabled && !relaySettings.enabled())
                throw new IllegalArgumentException("factory-relay.enabled requires an enabled protocol-relay peer configuration");
            boolean arenaRelayEnabled = getConfig().getBoolean("arena-relay.enabled", false);
            if (arenaRelayEnabled && !relaySettings.enabled())
                throw new IllegalArgumentException("arena-relay.enabled requires an enabled protocol-relay peer configuration");
            ArenaClusterSettings arenaCluster;
            try { arenaCluster = ArenaClusterSettings.from(getConfig(), relaySettings, arenaRelayEnabled, getDataFolder().toPath()); }
            catch (IOException failure) { throw new IllegalStateException("Cannot configure arena cluster", failure); }
            ArenaNetworkPolicy arenaNetworkPolicy = arenaCluster == null
                    ? ArenaNetworkPolicy.from(arenaRelayEnabled, relaySettings, getConfig().get("arena-relay.authority-server"))
                    : ArenaNetworkPolicy.clustered(arenaCluster);
            protocolNetwork = new ProtocolNetworkService(this, protocolPlayers, relaySettings);
            protocolMenu = new ProtocolMenu(this, protocolNetwork, protocolInboxMenu, protocolPlayers);
            protocolNetwork.start(protocolMenu::receiveRelay);
            getServer().getPluginManager().registerEvents(protocolMenu, this);
            ecosystemMenu = new EcosystemMenu(this, playerStates, menuRequests);
            ecologyRecipeMenu = new EcologyRecipeMenu(ecosystemMenu);
            ecosystemMenu.setRecipeMenu(ecologyRecipeMenu);
            getServer().getPluginManager().registerEvents(ecosystemMenu, this);
            getServer().getPluginManager().registerEvents(ecologyRecipeMenu, this);
            try {
                sharedEcology = new SharedEcologyService(this);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot restore shared ecology checkpoints", failure);
            }
            sharedEcologyMenu = new SharedEcologyMenu(this, sharedEcology, menuRequests);
            getServer().getPluginManager().registerEvents(sharedEcologyMenu, this);
            try {
                factoryService = new FactoryService(this);
                factoryCommandRelay = new FactoryCommandRelayService(
                        this, relaySettings, factoryService, factoryRelayEnabled);
                protocolNetwork.setFactoryCommandRelay(factoryCommandRelay);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot load virtual factory or relay checkpoints", failure);
            }
            factoryOrganizationMenu = new FactoryOrganizationMenu(this, factoryService, menuRequests);
            getServer().getPluginManager().registerEvents(factoryOrganizationMenu, this);
            SettlementStorage settlementStorage = new SettlementStorage(getDataFolder().toPath());
            SettlementSagaFileStore settlementSagas = new SettlementSagaFileStore(settlementStorage);
            SettlementRecoveryAuditStore settlementAudit = new SettlementRecoveryAuditStore(settlementStorage);
            settlementJournal = new SettlementJournalCommands(settlementSagas, settlementAudit);
            getLogger().info(settlementJournal.startupReport(getConfig().getBoolean("integrations.allow-real-settlement")));
            settlementRecovery = new SettlementRecoveryCommands(settlementSagas, settlementAudit, this::settlementObserver);
            settlementPrepare = new SettlementPrepareCommands(settlementSagas);
            settlementCancel = new SettlementCancelCommands(settlementSagas);
            settlementAdvance = new SettlementAdvanceCommands(settlementSagas);
            settlementExecutor = new SettlementCommandExecutor(
                    work -> getServer().getGlobalRegionScheduler().execute(this, work), this::settlementObserver,
                    this::settlementExecutionProvider,
                    () -> getConfig().getBoolean("integrations.allow-real-settlement"), this::isSettlementAuthority);
            designTrust = new DesignSigningTrustFileStore(getDataFolder().toPath());
            arenaReviewTrust = new ArenaReviewTrustFileStore(getDataFolder().toPath());
            designExchange = new DesignExchange(new DesignCodec());
            importedDesigns = new SignedDesignArchiveStore(getDataFolder().toPath(), designExchange);
            designCommands = new DesignCommandWorker(this);
            getServer().getPluginManager().registerEvents(designCommands, this);
            getServer().getOnlinePlayers().forEach(designCommands::connected);
            designLibrary = new DesignLibraryCommands(new DesignLibraryCatalog(importedDesigns, designTrust));
            designCloneMenu = new DesignCloneMenu(
                    new DesignCloneService(importedDesigns, designTrust, budget.nodesPerAgentStep()), blueprintEditor, programEditor);
            getServer().getPluginManager().registerEvents(designCloneMenu, this);
            signedDesignImports = getDataFolder().toPath().resolve("design-imports").toAbsolutePath().normalize();
            try {
                getLogger().info("Design signing trust verified | authors=" + designTrust.loadAll().size()
                        + " | signed-archive=" + importedDesigns.list().size());
                getLogger().info("Arena reviewer signing trust verified | reviewers=" + arenaReviewTrust.loadAll().size());
                Files.createDirectories(signedDesignImports);
                if (!Files.isDirectory(signedDesignImports, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Design import path is not a directory");
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot load the design signing trust store", failure);
            }
            PublishedDesignStore publishedDesigns = new PublishedDesignStore(
                    getDataFolder().toPath().resolve("published-designs"), new DesignCodec());
            ArenaReviewQueue arenaReviews = new ArenaReviewQueue(getDataFolder().toPath(), new DesignCodec(),
                    publishedDesigns, arenaReviewTrust);
            designAdmin = new DesignAdminCommands(designTrust, arenaReviewTrust, designExchange, importedDesigns,
                    signedDesignImports, arenaReviews);
            arenaReviewCommands = new ArenaReviewCommands(arenaReviews);
            arenaReviewRecoveryCommands = new ArenaReviewRecoveryCommands(arenaReviews);
            arenaMatches = new ArenaMatchService(this, publishedDesigns, arenaNetworkPolicy, arenaCluster);
            arenaRulesetMenu = new ArenaRulesetMenu(this, publishedDesigns, arenaReviews, arenaMatches, playerStates, designCommands, menuRequests);
            designExportMenu = new DesignExportMenu(
                    new DesignExportService(new DesignExportStore(getDataFolder().toPath())),
                    programEditor.store(), blueprintEditor.store(), arenaRulesetMenu.store());
            getServer().getPluginManager().registerEvents(designExportMenu, this);
            try {
                arenaRulesetMenu.seedBundledRelease();
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot initialize the immutable design release catalog", failure);
            }
            arenaMatches.start();
            arenaCommandRelay = new ArenaCommandRelayService(this, relaySettings, arenaMatches, arenaRelayEnabled, arenaNetworkPolicy);
            protocolNetwork.setArenaCommandRelay(arenaCommandRelay);
            arenaMatches.setRemoteNotifications(arenaCommandRelay::notifyParticipant);
            getLogger().info("Arena room network | authority=" + (arenaNetworkPolicy.authorityServer().isEmpty()
                    ? "independent" : arenaNetworkPolicy.authorityServer()) + " | hosts-rooms=" + arenaNetworkPolicy.hostsRooms()
                    + " | cluster=" + arenaNetworkPolicy.clustered());
            getServer().getPluginManager().registerEvents(arenaRulesetMenu, this);
            PluginCommand command = Objects.requireNonNull(getCommand("genesis"), "Missing genesis command");
            command.setExecutor((sender, cmd, label, args) -> {
                try { return execute(sender, cmd, label, args); }
                catch (PlayerStateStore.UnavailableException failure) {
                    sender.sendMessage(Component.text(failure.getMessage()));
                    getLogger().warning("Player state operation failed: " + failure.getCause().getMessage());
                    return true;
                }
            });
            command.setTabCompleter((sender, cmd, alias, args) -> {
                List<String> options = args.length == 1 ? List.of("help", "status", "debug", "lab", "blueprint", "assemble", "program", "protocol", "ecosystem", "factory", "arena")
                        : args.length == 2 && args[0].equalsIgnoreCase("debug") && sender.hasPermission("stargenesis.debug")
                        ? List.of("capabilities", "budgets")
                        : args.length == 2 && args[0].equalsIgnoreCase("lab") && sender.hasPermission("stargenesis.lab")
                        ? List.of("reset", "close")
                        : args.length == 2 && args[0].equalsIgnoreCase("blueprint") && sender.hasPermission("stargenesis.blueprint")
                        ? List.of("reset", "clone", "view", "export", "library") : List.of();
                if (args.length == 2 && args[0].equalsIgnoreCase("assemble") && sender.hasPermission("stargenesis.blueprint"))
                    options = List.of("reset");
                if (args.length == 2 && args[0].equalsIgnoreCase("program") && sender.hasPermission("stargenesis.program"))
                    options = List.of("reset", "run", "debug", "params", "inputs", "clone", "export", "library");
                if (args.length == 3 && args[1].equalsIgnoreCase("library")
                        && (args[0].equalsIgnoreCase("blueprint") && sender.hasPermission("stargenesis.blueprint")
                        || args[0].equalsIgnoreCase("program") && sender.hasPermission("stargenesis.program")))
                    options = java.util.stream.IntStream.rangeClosed(1, DesignLibraryCatalog.MAX_PAGES).mapToObj(Integer::toString).toList();
                if (args.length == 5 && args[1].equalsIgnoreCase("export")
                        && (args[0].equalsIgnoreCase("blueprint") && sender.hasPermission("stargenesis.blueprint")
                        || args[0].equalsIgnoreCase("program") && sender.hasPermission("stargenesis.program")
                        || args[0].equalsIgnoreCase("arena") && sender.hasPermission("stargenesis.arena")))
                    options = List.of("private", "cloneable");
                if (args.length == 2 && args[0].equalsIgnoreCase("protocol") && sender.hasPermission("stargenesis.protocol"))
                    options = List.of("send", "inbox", "reset");
                if (args.length == 2 && args[0].equalsIgnoreCase("ecosystem") && sender.hasPermission("stargenesis.ecosystem"))
                    options = List.of("reset", "share");
                if (args.length == 3 && args[0].equalsIgnoreCase("ecosystem")
                        && args[1].equalsIgnoreCase("share") && sender.hasPermission("stargenesis.ecosystem"))
                    options = List.of("menu", "list", "create", "add", "remove", "leave", "disband", "status", "step");
                if (args.length == 2 && args[0].equalsIgnoreCase("factory") && sender.hasPermission("stargenesis.factory"))
                    options = List.of("identity", "org", "create", "status", "orders", "order", "bid", "contribute", "fulfill", "advance", "station", "remote");
                if (args.length == 3 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("remote") && sender.hasPermission("stargenesis.factory"))
                    options = factoryCommandRelay.trustedPeers();
                if (args.length == 4 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("remote") && sender.hasPermission("stargenesis.factory"))
                    options = List.of("status", "orders", "bid", "contribute", "fulfill", "advance", "station");
                if (args.length == 5 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("remote") && args[3].equalsIgnoreCase("station")
                        && sender.hasPermission("stargenesis.factory"))
                    options = List.of("status", "queue", "cancel", "collect");
                if (args.length == 6 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("remote") && args[3].equalsIgnoreCase("station")
                        && args[4].equalsIgnoreCase("queue") && sender.hasPermission("stargenesis.factory"))
                    options = dev.stargenesis.sim.FactoryWorld.recipes().stream()
                            .map(recipe -> recipe.id().value()).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("station") && sender.hasPermission("stargenesis.factory"))
                    options = List.of("status", "queue", "cancel", "collect");
                if (args.length == 4 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("station") && args[2].equalsIgnoreCase("queue")
                        && sender.hasPermission("stargenesis.factory"))
                    options = dev.stargenesis.sim.FactoryWorld.recipes().stream()
                            .map(recipe -> recipe.id().value()).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("org") && sender.hasPermission("stargenesis.factory"))
                    options = List.of("menu", "status", "create", "add", "remove");
                if (args.length == 4 && args[0].equalsIgnoreCase("factory")
                        && args[1].equalsIgnoreCase("org")
                        && (args[2].equalsIgnoreCase("add") || args[2].equalsIgnoreCase("remove"))
                        && sender.hasPermission("stargenesis.factory"))
                    options = getServer().getOnlinePlayers().stream().map(player -> player.getUniqueId().toString()).toList();
                if (sender.hasPermission("stargenesis.settlement.review")) {
                    if (args.length == 1) options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("settlement")).toList();
                    if (args.length == 2 && args[0].equalsIgnoreCase("settlement")) options = List.of("list", "inspect", "reviews");
                }
                if (sender.hasPermission(SettlementRecoveryCommands.PERMISSION)) {
                    if (args.length == 1) options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("settlement")).toList();
                    if (args.length == 2 && args[0].equalsIgnoreCase("settlement"))
                        options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("reconcile")).toList();
                    if (args.length == 5 && args[0].equalsIgnoreCase("settlement") && args[1].equalsIgnoreCase("reconcile"))
                        options = extensionGrants.stream().filter(grant -> grant.capabilities().contains("settlement.observe"))
                                .map(ExtensionGrant::id).toList();
                }
                if (sender.hasPermission(SettlementAdvanceCommands.PERMISSION)) {
                    if (args.length == 1) options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("settlement")).toList();
                    if (args.length == 2 && args[0].equalsIgnoreCase("settlement"))
                        options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("advance")).toList();
                    if (args.length == 5 && args[0].equalsIgnoreCase("settlement") && args[1].equalsIgnoreCase("advance"))
                        options = extensionGrants.stream().filter(grant -> grant.capabilities().contains("settlement.execute"))
                                .map(ExtensionGrant::id).toList();
                }
                if (sender.hasPermission(SettlementPrepareCommands.PERMISSION) && sender instanceof Player) {
                    if (args.length == 1) options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("settlement")).toList();
                    if (args.length == 2 && args[0].equalsIgnoreCase("settlement"))
                        options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("prepare")).toList();
                    if (args.length == 4 && args[0].equalsIgnoreCase("settlement") && args[1].equalsIgnoreCase("prepare"))
                        options = extensionGrants.stream().filter(grant -> grant.capabilities().contains("settlement.execute"))
                                .map(ExtensionGrant::id).toList();
                }
                if (sender.hasPermission(SettlementCancelCommands.PERMISSION) && sender instanceof Player) {
                    if (args.length == 1) options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("settlement")).toList();
                    if (args.length == 2 && args[0].equalsIgnoreCase("settlement"))
                        options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("cancel")).toList();
                }
                if (sender.hasPermission("stargenesis.design.admin")) {
                    if (args.length == 1) options = java.util.stream.Stream.concat(options.stream(), java.util.stream.Stream.of("design")).toList();
                    if (args.length == 2 && args[0].equalsIgnoreCase("design"))
                        options = List.of("keys", "trust", "revoke", "reviewers", "import", "imports", "inspect");
                    if (args.length == 3 && args[0].equalsIgnoreCase("design")
                            && args[1].equalsIgnoreCase("reviewers"))
                        options = List.of("list", "trust", "revoke");
                    if (args.length == 3 && args[0].equalsIgnoreCase("design")
                            && args[1].equalsIgnoreCase("imports"))
                        options = java.util.stream.IntStream.rangeClosed(1,
                                (SignedDesignArchiveStore.MAX_ARCHIVED_DESIGNS + 19) / 20)
                                .mapToObj(Integer::toString).toList();
                }
                if (args.length == 2 && args[0].equalsIgnoreCase("arena") && sender.hasPermission("stargenesis.arena"))
                    options = List.of("reset", "publish", "releases", "review", "approve", "reject", "grant", "revoke", "map", "spawn", "edit", "clone", "export", "play", "rooms", "join", "leave", "ready", "act", "match", "roster", "spectate", "kick", "stop", "remote");
                if (args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("spawn")
                        && sender.hasPermission("stargenesis.arena")) options = List.of("remove");
                if (args.length == 3 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("remote")
                        && sender.hasPermission("stargenesis.arena")) options = arenaCommandRelay.trustedPeers();
                if (args.length == 4 && args[0].equalsIgnoreCase("arena") && args[1].equalsIgnoreCase("remote")
                        && sender.hasPermission("stargenesis.arena"))
                    options = List.of("rooms", "match", "roster", "spectate", "join", "leave", "kick", "ready", "act", "stop");
                if (args.length == 2 && args[0].equalsIgnoreCase("arena")) {
                    options = options.stream().filter(option -> !ArenaReviewCommands.requiresReviewPermission(option)).toList();
                    if (sender.hasPermission("stargenesis.arena.review"))
                        options = java.util.stream.Stream.concat(options.stream(),
                                java.util.stream.Stream.of("review", "candidate", "approve", "reject", "decisions", "decision", "recover")).toList();
                }
                if (args.length == 3 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("review") && sender.hasPermission("stargenesis.arena.review"))
                    options = java.util.stream.IntStream.rangeClosed(1, Math.ceilDiv(ArenaReviewQueue.MAX_PENDING, ArenaReviewQueue.PENDING_PAGE_SIZE))
                            .mapToObj(Integer::toString).toList();
                if (args.length == 4 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("candidate") && sender.hasPermission("stargenesis.arena.review"))
                    options = java.util.stream.IntStream.rangeClosed(1, ArenaCandidateDetails.MAX_PAGES).mapToObj(Integer::toString).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("decisions") && sender.hasPermission("stargenesis.arena.review"))
                    options = java.util.stream.IntStream.rangeClosed(1,
                            Math.ceilDiv(ArenaReviewQueue.MAX_DECISIONS, ArenaReviewQueue.DECISION_PAGE_SIZE))
                            .mapToObj(Integer::toString).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("releases") && sender.hasPermission("stargenesis.arena"))
                    options = java.util.stream.IntStream.rangeClosed(1, ArenaReleaseCatalog.MAX_PAGES)
                            .mapToObj(Integer::toString).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("rooms") && sender.hasPermission("stargenesis.arena"))
                    options = java.util.stream.IntStream.rangeClosed(1, ArenaMatchService.MAX_ROOM_PAGES)
                            .mapToObj(Integer::toString).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("join") && sender.hasPermission("stargenesis.arena"))
                    options = List.of("red:1", "red:2", "blue:1", "blue:2");
                if (args.length == 4 && args[0].equalsIgnoreCase("arena")
                        && args[1].equalsIgnoreCase("act") && sender.hasPermission("stargenesis.arena"))
                    options = List.of("wait", "north", "east", "south", "west");
                if (args.length == 3 && args[0].equalsIgnoreCase("arena")
                        && (args[1].equalsIgnoreCase("grant") || args[1].equalsIgnoreCase("revoke"))
                        && sender.hasPermission("stargenesis.arena"))
                    options = getServer().getOnlinePlayers().stream().map(player -> player.getUniqueId().toString()).toList();
                if (args.length == 3 && args[0].equalsIgnoreCase("protocol")
                        && sender.hasPermission("stargenesis.protocol")) {
                    options = args[1].equalsIgnoreCase("send")
                            ? getServer().getOnlinePlayers().stream().map(Player::getName).toList()
                            : args[1].equalsIgnoreCase("inbox") ? List.of("clear") : List.of();
                }
                String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
                return options.stream().filter(s -> s.startsWith(prefix)).toList();
            });
            getLogger().info("StarGenesis ready | phases=P1-P10 development | api=1 | engine=" + SimulationWorld.ENGINE_VERSION
                    + " | " + settlementConfigurationStatus());
            statuses.forEach(s -> getLogger().info(s.toString()));
        } catch (RuntimeException failure) {
            getLogger().severe("StarGenesis startup rejected: " + failure.getMessage());
            getServer().getPluginManager().disablePlugin(this);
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
        String arenaV2 = "/examples/arena_ruleset-v2.json";
        try (var input = getClass().getResourceAsStream(arenaV2)) {
            if (input == null || !(codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8)) instanceof ArenaRuleset ruleset)
                    || ruleset.metadata().schemaVersion() != ArenaRuleset.SCHEMA_VERSION)
                throw new IllegalStateException("Missing or mismatched bundled arena schema-v2 example");
            new ArenaRulesetValidator().requireValid(ruleset);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot verify bundled arena schema-v2 example", failure);
        }
        getLogger().info("StarGenesis design self-check passed: 5 signed schema-v1 examples and arena schema-v2");
    }

    private List<ExtensionGrant> loadExtensionGrants() {
        ConfigurationSection extensions = getConfig().getConfigurationSection("integrations.extensions");
        if (extensions == null || !extensions.getBoolean("enabled", false)) return List.of();
        Object configuredProviders = extensions.get("providers");
        if (!(configuredProviders instanceof List<?> providers) || providers.isEmpty() || providers.size() > 32) {
            throw new IllegalArgumentException("integrations.extensions.providers must contain 1..32 trusted providers");
        }
        List<ExtensionGrant> grants = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object configuredProvider : providers) {
            if (!(configuredProvider instanceof Map<?, ?> provider)) {
                throw new IllegalArgumentException("Each trusted extension provider must be a configuration map");
            }
            Set<String> allowedKeys = Set.of("id", "plugin", "version", "sha256", "capabilities");
            Set<String> keys = provider.keySet().stream().filter(String.class::isInstance)
                    .map(String.class::cast).collect(Collectors.toSet());
            if (keys.size() != provider.size() || !allowedKeys.containsAll(keys) || !keys.containsAll(allowedKeys)) {
                throw new IllegalArgumentException("A trusted extension provider must define only id, plugin, version, sha256 and capabilities");
            }
            String id = providerString(provider, "id");
            Object configuredCapabilities = provider.get("capabilities");
            if (!(configuredCapabilities instanceof List<?> capabilityList) || capabilityList.isEmpty()
                    || capabilityList.size() > 64 || capabilityList.stream().anyMatch(value -> !(value instanceof String))) {
                throw new IllegalArgumentException("Extension capabilities must contain 1..64 strings");
            }
            Set<String> capabilities = capabilityList.stream().map(String.class::cast).collect(Collectors.toSet());
            if (capabilities.size() != capabilityList.size()) {
                throw new IllegalArgumentException("Duplicate capability in extension grant " + id);
            }
            ExtensionGrant grant = new ExtensionGrant(id, providerString(provider, "plugin"),
                    providerString(provider, "version"), providerString(provider, "sha256"), capabilities);
            if (!ids.add(grant.id())) throw new IllegalArgumentException("Duplicate extension id: " + grant.id());
            grants.add(grant);
        }
        return List.copyOf(grants);
    }

    private static String providerString(Map<?, ?> provider, String key) {
        Object value = provider.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("Extension provider field " + key + " must be a non-empty string");
        }
        return text;
    }

    private void reconcileTrustedExtensions() {
        if (extensionGrants.isEmpty()) return;
        java.util.Collection<RegisteredServiceProvider<IntegrationExtension>> registrations =
                getServer().getServicesManager().getRegistrations(IntegrationExtension.class);
        if (registrations.size() > 128) {
            List.copyOf(activeExtensionOwners.keySet()).forEach(this::withdrawExtension);
            getLogger().warning("More than 128 StarGenesis extension services are registered; extension activation refused");
            return;
        }
        for (ExtensionGrant grant : extensionGrants) {
            List<RegisteredExtensionProvider> trustedProviders = new ArrayList<>();
            for (RegisteredServiceProvider<IntegrationExtension> registration : registrations) {
                Plugin providerPlugin = registration.getPlugin();
                if (!providerPlugin.isEnabled()
                        || !grant.providerPlugin().equals(providerPlugin.getName())
                        || !grant.providerVersion().equals(providerPlugin.getPluginMeta().getVersion())) continue;
                try {
                    Path pluginArtifact = codeSourceFile(providerPlugin.getClass());
                    Path providerArtifact = codeSourceFile(registration.getProvider().getClass());
                    if (!Files.isSameFile(pluginArtifact, providerArtifact)
                            || !grant.artifactSha256().equals(artifactSha256(pluginArtifact))) {
                        getLogger().warning("Extension provider failed its pinned artifact check: " + grant.id());
                        continue;
                    }
                    IntegrationExtension extension = registration.getProvider();
                    if (extension.apiVersion() != IntegrationExtension.API_VERSION
                            || !grant.id().equals(extension.integrationId())) continue;
                    trustedProviders.add(new RegisteredExtensionProvider(providerPlugin, extension));
                } catch (IOException | RuntimeException | LinkageError failure) {
                    getLogger().warning("Extension provider rejected: " + grant.id() + " | "
                            + failure.getClass().getSimpleName());
                }
            }
            RegisteredExtensionProvider active = activeExtensionOwners.get(grant.id());
            RegisteredExtensionProvider selected = trustedProviders.size() == 1 ? trustedProviders.getFirst() : null;
            if (active != null && (selected == null || active.plugin() != selected.plugin()
                    || active.extension() != selected.extension())) withdrawExtension(grant.id());
            if (trustedProviders.size() == 1) {
                if (activeExtensionOwners.containsKey(grant.id())) continue;
                RegisteredExtensionProvider provider = trustedProviders.getFirst();
                try {
                    IntegrationAdapter adapter = Objects.requireNonNull(provider.extension().adapter(), "extension adapter");
                    capabilityRegistry.registerAdapter(grant.id(), adapter);
                    activeExtensionOwners.put(grant.id(), provider);
                } catch (RuntimeException | LinkageError failure) {
                    getLogger().warning("Extension adapter initialization failed: " + grant.id() + " | "
                            + failure.getClass().getSimpleName());
                }
            } else if (trustedProviders.size() > 1) {
                getLogger().warning("Multiple trusted services matched extension id; activation refused: " + grant.id());
            }
        }
    }

    private void refreshIntegrationStatuses() {
        if (capabilityRegistry == null) return;
        Map<String, InstalledPlugin> inventory = Arrays.stream(getServer().getPluginManager().getPlugins())
                .map(plugin -> new InstalledPlugin(plugin.getName(), plugin.getPluginMeta().getVersion(), plugin.isEnabled()))
                .collect(Collectors.toUnmodifiableMap(InstalledPlugin::name, Function.identity()));
        statuses = capabilityRegistry.inspect(name -> Optional.ofNullable(inventory.get(name)));
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        if (capabilityRegistry == null || event.getPlugin() == this) return;
        boolean trustedProvider = extensionGrants.stream()
                .anyMatch(grant -> grant.providerPlugin().equals(event.getPlugin().getName()));
        if (!trustedProvider) return;
        queueExtensionRefresh();
    }

    @EventHandler
    public void onExtensionServiceRegister(ServiceRegisterEvent event) {
        if (event.getProvider().getService() == IntegrationExtension.class) {
            extensionServiceGeneration.incrementAndGet();
            queueExtensionRefresh();
        }
    }

    @EventHandler
    public void onExtensionServiceUnregister(ServiceUnregisterEvent event) {
        if (event.getProvider().getService() == IntegrationExtension.class) {
            extensionServiceGeneration.incrementAndGet();
            queueExtensionRefresh();
        }
    }

    /** Coalesce service and plugin events; provider callbacks run only on the global scheduler. */
    private void queueExtensionRefresh() {
        if (capabilityRegistry == null || extensionGrants.isEmpty() || !isEnabled()
                || !extensionRefreshQueued.compareAndSet(false, true)) return;
        getServer().getGlobalRegionScheduler().runDelayed(this, task -> {
            extensionRefreshQueued.set(false);
            if (capabilityRegistry == null || !isEnabled()) return;
            reconcileTrustedExtensions();
            refreshIntegrationStatuses();
        }, 1);
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent event) {
        if (capabilityRegistry == null) return;
        List<String> removed = activeExtensionOwners.entrySet().stream()
                .filter(entry -> entry.getValue().plugin() == event.getPlugin()).map(Map.Entry::getKey).toList();
        removed.forEach(this::withdrawExtension);
        if (!removed.isEmpty()) refreshIntegrationStatuses();
    }

    private void withdrawExtension(String id) {
        activeExtensionOwners.remove(id);
        try {
            capabilityRegistry.unregisterAdapter(id);
        } catch (RuntimeException failure) {
            getLogger().severe("Integration adapter cleanup failed: " + id + " | " + failure.getMessage());
        }
    }

    private record RegisteredExtensionProvider(Plugin plugin, IntegrationExtension extension) { }

    private boolean isSettlementAuthority() {
        String authority = getConfig().getString("integrations.settlement-authority-server", "");
        String serverId = getConfig().getString("protocol-relay.server-id", "");
        return ProtocolRelayPacket.validServerId(authority) && authority.equals(serverId);
    }

    private String settlementConfigurationStatus() {
        String authority = getConfig().getString("integrations.settlement-authority-server", "");
        return "real-settlement=" + (getConfig().getBoolean("integrations.allow-real-settlement") ? "enabled" : "disabled")
                + " | settlement-authority=" + (authority == null || authority.isBlank() ? "unconfigured" : authority)
                + " | local-settlement-authority=" + isSettlementAuthority();
    }

    private SettlementAdvanceCommands.Provider settlementExecutionProvider(String extensionId) {
        reconcileTrustedExtensions();
        refreshIntegrationStatuses();
        ExtensionGrant grant = extensionGrants.stream().filter(value -> value.id().equals(extensionId)
                && value.capabilities().contains("settlement.execute")).findFirst().orElse(null);
        RegisteredExtensionProvider active = activeExtensionOwners.get(extensionId);
        if (grant == null || active == null || !(active.extension() instanceof SettlementExecutionExtension extension)
                || statuses.stream().noneMatch(status -> status.id().equals(extensionId)
                    && Boolean.TRUE.equals(status.capabilities().get("settlement.execute")))) return null;
        long generation = extensionServiceGeneration.get();
        SettlementExecutionGateway gateway = Objects.requireNonNull(extension.settlementGateway(), "settlement gateway");
        return new SettlementAdvanceCommands.Provider(grant, new SettlementExecutionGateway() {
            private void requireCurrent() {
                var registrations = getServer().getServicesManager().getRegistrations(IntegrationExtension.class);
                long matching = registrations.stream().filter(registration -> registration.getPlugin() == active.plugin()
                        && extensionId.equals(registration.getProvider().integrationId())).count();
                boolean selected = registrations.stream().anyMatch(registration -> registration.getPlugin() == active.plugin()
                        && registration.getProvider() == active.extension());
                if (extensionServiceGeneration.get() != generation || !active.plugin().isEnabled()
                        || activeExtensionOwners.get(extensionId) != active
                        || registrations.size() > 128 || matching != 1 || !selected)
                    throw new IllegalStateException("Settlement execution service was withdrawn or replaced");
            }
            @Override public String providerId() {
                requireCurrent();
                String providerId = gateway.providerId();
                requireCurrent();
                return providerId;
            }
            @Override public void validatePlan(dev.stargenesis.integrations.SettlementPlan plan) {
                requireCurrent();
                gateway.validatePlan(plan);
                requireCurrent();
            }
            @Override public Observation observe(String key, dev.stargenesis.integrations.SettlementTransfer transfer,
                                                 Operation operation) {
                throw new IllegalStateException("Settlement execution requires the saved initiator");
            }
            @Override public Result transfer(String key, dev.stargenesis.integrations.SettlementTransfer transfer) {
                throw new IllegalStateException("Settlement execution requires the saved initiator");
            }
            @Override public Result compensate(String key, dev.stargenesis.integrations.SettlementTransfer transfer) {
                throw new IllegalStateException("Settlement execution requires the saved initiator");
            }
            @Override public Observation observe(UUID initiator, String key,
                    dev.stargenesis.integrations.SettlementTransfer transfer, Operation operation) throws Exception {
                requireCurrent();
                Observation observation = gateway.observe(initiator, key, transfer, operation);
                requireCurrent();
                return observation;
            }
            @Override public Result transfer(UUID initiator, String key,
                    dev.stargenesis.integrations.SettlementTransfer transfer) throws Exception {
                requireCurrent();
                return gateway.transfer(initiator, key, transfer);
            }
            @Override public Result compensate(UUID initiator, String key,
                    dev.stargenesis.integrations.SettlementTransfer transfer) throws Exception {
                requireCurrent();
                return gateway.compensate(initiator, key, transfer);
            }
        });
    }

    private SettlementRecoveryCommands.Provider settlementObserver(String extensionId) {
        reconcileTrustedExtensions();
        refreshIntegrationStatuses();
        ExtensionGrant grant = extensionGrants.stream().filter(value -> value.id().equals(extensionId)
                && value.capabilities().contains("settlement.observe")).findFirst().orElse(null);
        RegisteredExtensionProvider active = activeExtensionOwners.get(extensionId);
        if (grant == null || active == null || !(active.extension() instanceof SettlementRecoveryExtension extension)
                || statuses.stream().noneMatch(status -> status.id().equals(extensionId)
                    && Boolean.TRUE.equals(status.capabilities().get("settlement.observe")))) return null;
        long generation = extensionServiceGeneration.get();
        SettlementObserver observer = Objects.requireNonNull(extension.settlementObserver(), "settlement observer");
        return new SettlementRecoveryCommands.Provider(grant, new SettlementObserver() {
            private void requireCurrent() {
                var registrations = getServer().getServicesManager().getRegistrations(IntegrationExtension.class);
                long matching = registrations.stream().filter(registration -> registration.getPlugin() == active.plugin()
                        && extensionId.equals(registration.getProvider().integrationId())).count();
                boolean selected = registrations.stream().anyMatch(registration -> registration.getPlugin() == active.plugin()
                        && registration.getProvider() == active.extension());
                if (extensionServiceGeneration.get() != generation || !active.plugin().isEnabled()
                        || activeExtensionOwners.get(extensionId) != active
                        || registrations.size() > 128 || matching != 1 || !selected)
                    throw new IllegalStateException("Settlement observer service was withdrawn or replaced");
            }
            @Override public String providerId() {
                requireCurrent();
                String providerId = observer.providerId();
                requireCurrent();
                return providerId;
            }
            @Override public dev.stargenesis.integrations.SettlementGateway.Observation observe(String key,
                    dev.stargenesis.integrations.SettlementTransfer transfer,
                    dev.stargenesis.integrations.SettlementGateway.Operation operation) throws Exception {
                requireCurrent();
                var observation = observer.observe(key, transfer, operation);
                requireCurrent();
                return observation;
            }
            @Override public dev.stargenesis.integrations.SettlementGateway.Observation observe(UUID initiator,
                    String key, dev.stargenesis.integrations.SettlementTransfer transfer,
                    dev.stargenesis.integrations.SettlementGateway.Operation operation) throws Exception {
                requireCurrent();
                var observation = observer.observe(initiator, key, transfer, operation);
                requireCurrent();
                return observation;
            }
        });
    }

    private static Path codeSourceFile(Class<?> type) throws IOException {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        if (source == null) throw new IOException("Extension code source is unavailable");
        try {
            Path path = Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 128L * 1024 * 1024) {
                throw new IOException("Extension provider must be packaged in a regular JAR no larger than 128 MiB");
            }
            return path;
        } catch (URISyntaxException failure) {
            throw new IOException("Extension code source is not a local file", failure);
        }
    }

    private static String artifactSha256(Path artifact) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        try (InputStream input = Files.newInputStream(artifact, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private boolean execute(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        String permission = sub.equals("arena") && args.length >= 2
                && ArenaReviewCommands.requiresReviewPermission(args[1])
                ? "stargenesis.arena.review" : "stargenesis." + (sub.equals("debug") ? "debug"
                : sub.equals("status") ? "status" : sub.equals("lab") ? "lab"
                : sub.equals("blueprint") || sub.equals("assemble") ? "blueprint"
                : sub.equals("program") ? "program" : sub.equals("protocol") ? "protocol"
                : sub.equals("ecosystem") ? "ecosystem" : sub.equals("factory") ? "factory"
                : sub.equals("arena") ? "arena" : sub.equals("settlement")
                ? (args.length >= 2 && args[1].equalsIgnoreCase("cancel") ? "settlement.cancel"
                    : args.length >= 2 && args[1].equalsIgnoreCase("prepare") ? "settlement.prepare"
                    : args.length >= 2 && args[1].equalsIgnoreCase("advance") ? "settlement.advance"
                    : args.length >= 2 && args[1].equalsIgnoreCase("reconcile") ? "settlement.reconcile" : "settlement.review")
                : sub.equals("design") ? "design.admin" : "help");
        if (!sender.hasPermission(permission)) { sender.sendMessage("StarGenesis: permission denied (" + permission + ")"); return true; }
        if (sub.equals("design")) {
            designCommands.messages(sender, permission, args, designAdmin::execute);
        } else if (sub.equals("settlement")) {
            boolean prepare = args.length >= 2 && args[1].equalsIgnoreCase("prepare");
            boolean cancel = args.length >= 2 && args[1].equalsIgnoreCase("cancel");
            boolean reconcile = args.length >= 2 && args[1].equalsIgnoreCase("reconcile");
            boolean advance = args.length >= 2 && args[1].equalsIgnoreCase("advance");
            if ((prepare || cancel) && !(sender instanceof Player)) {
                sender.sendMessage(Component.text("Settlement preparation and cancellation require the initiating player to act on their own plan."));
                return true;
            }
            String reviewer = sender instanceof Player player ? player.getUniqueId().toString()
                    : sender instanceof ConsoleCommandSender ? "CONSOLE" : null;
            if ((reconcile || advance) && reviewer == null) {
                sender.sendMessage(Component.text("Settlement changes require a player or server console identity."));
                return true;
            }
            String[] request = args.clone();
            SettlementJournalCommands journal = settlementJournal;
            SettlementRecoveryCommands recovery = settlementRecovery;
            SettlementPrepareCommands preparation = settlementPrepare;
            SettlementCancelCommands cancellation = settlementCancel;
            SettlementAdvanceCommands advancement = settlementAdvance;
            BooleanSupplier currentSession = sender instanceof Player player
                    ? () -> player.isOnline() && getServer().getPlayer(player.getUniqueId()) == player : () -> true;
            if (settlementExecutor == null || !settlementExecutor.submit(permission,
                    () -> isEnabled() && currentSession.getAsBoolean() && sender.hasPermission(permission), work -> {
                        List<String> messages = new java.util.ArrayList<>();
                        if (prepare) preparation.executeAuthorized(UUID.fromString(reviewer), request,
                                work::executionEnabled, work::executionAuthority,
                                work::executionProvider, work::commitExecution, messages::add);
                        else if (cancel) cancellation.executeAuthorized(UUID.fromString(reviewer), request,
                                work::executionAuthority, work::commitCancellation, messages::add);
                        else if (advance) advancement.executeAuthorized(request, work::executionEnabled, work::executionAuthority,
                                work::executionProvider, work::commitExecution, messages::add);
                        else if (reconcile) recovery.executeAuthorized(reviewer, request, work::provider, work, messages::add);
                        else journal.execute(messages::add, request);
                        return messages;
                    }, messages -> {
                        Runnable deliver = () -> {
                            if (!isEnabled() || !currentSession.getAsBoolean()) return;
                            if (!sender.hasPermission(permission)) {
                                sender.sendMessage(Component.text("StarGenesis: permission denied (" + permission + ")"));
                                return;
                            }
                            messages.forEach(text -> sender.sendMessage(Component.text(text)));
                        };
                        if (sender instanceof Player player) player.getScheduler().run(this, task -> deliver.run(), () -> {});
                        else deliver.run();
                    })) sender.sendMessage(Component.text(SettlementCommandExecutor.BUSY));
        } else if (sub.equals("arena")) {
            if (ArenaReviewCommands.isQuery(args)) {
                var handler = arenaReviewCommands;
                designCommands.messages(sender, permission, args, (request, output) -> handler.execute(output, request));
            } else if (args.length >= 2 && args[1].equalsIgnoreCase("recover")) {
                var handler = arenaReviewRecoveryCommands;
                designCommands.messages(sender, permission, args, (request, output) -> handler.execute(output, request));
            } else if (!(sender instanceof Player player)) {
                sender.sendMessage("竞技规则集编辑器仅能由玩家使用。");
            } else if (args.length >= 2 && args[1].equalsIgnoreCase("remote")) {
                if (args.length < 4) player.sendMessage(Component.text(
                        "Usage: /genesis arena remote <server-id> " + ArenaRelayCommand.usage()));
                else arenaCommandRelay.execute(new ArenaCommandActor(player.getUniqueId(),
                                designCommands.authorization(player, "stargenesis.arena")), args[2],
                        java.util.Arrays.copyOfRange(args, 3, args.length), message ->
                                player.getScheduler().execute(this, () -> {
                                    if (player.hasPermission("stargenesis.arena"))
                                        player.sendMessage(Component.text(message));
                                }, () -> { }, 1L));
            } else if (args.length == 1) {
                arenaRulesetMenu.open(player, false);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("reset")) {
                arenaRulesetMenu.open(player, true);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("publish")) {
                arenaRulesetMenu.publishSaved(player);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("releases")) {
                try {
                    arenaRulesetMenu.listReleases(player, args.length == 2 ? 1 : ArenaReleaseCatalog.parsePage(args[2]));
                } catch (IllegalArgumentException failure) {
                    player.sendMessage(Component.text(failure.getMessage()));
                }
            } else if (args.length == 3 && args[1].equalsIgnoreCase("approve")) {
                arenaRulesetMenu.approveLegacyReviewRecovery(player, args[2]);
            } else if (args.length == 4 && args[1].equalsIgnoreCase("approve")) {
                arenaRulesetMenu.approveReview(player, args[2], args[3]);
            } else if (args.length >= 5 && args[1].equalsIgnoreCase("reject")) {
                arenaRulesetMenu.rejectReview(player, args[2],
                        String.join(" ", Arrays.copyOfRange(args, 4, args.length)), args[3]);
            } else if (args.length >= 4 && args[1].equalsIgnoreCase("reject")) {
                arenaRulesetMenu.rejectLegacyReviewRecovery(player, args[2],
                        String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
            } else if (args.length == 2 && (args[1].equalsIgnoreCase("play") || args[1].equalsIgnoreCase("create"))) {
                arenaRulesetMenu.startMatch(player);
            } else if (args.length == 4 && args[1].equalsIgnoreCase("play")) {
                arenaRulesetMenu.startMatch(player, args[2], args[3]);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("rooms")) {
                int page = 1;
                if (args.length == 3) {
                    try {
                        if (!args[2].matches("[1-9][0-9]{0,1}")) throw new NumberFormatException();
                        page = Integer.parseInt(args[2]);
                    } catch (NumberFormatException failure) {
                        player.sendMessage(Component.text("房间页码须为 1..32 的整数。"));
                        return true;
                    }
                }
                arenaRulesetMenu.listMatches(player, page);
            } else if (args.length == 4 && args[1].equalsIgnoreCase("join")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) arenaRulesetMenu.joinMatch(player, roomId, args[3]);
            } else if (args.length == 3 && args[1].equalsIgnoreCase("leave")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) arenaRulesetMenu.leaveMatch(player, roomId);
            } else if (args.length == 3 && args[1].equalsIgnoreCase("ready")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) arenaRulesetMenu.startMatch(player, roomId);
            } else if (args.length == 5 && args[1].equalsIgnoreCase("act")) {
                long tick;
                try {
                    if (!args[3].matches("0|[1-9][0-9]{0,4}")) throw new NumberFormatException();
                    tick = Long.parseLong(args[3]);
                } catch (NumberFormatException failure) {
                    player.sendMessage(Component.text("回合号须为 0..72000 的非负整数。"));
                    return true;
                }
                try {
                    UUID roomId = readArenaRoomId(player, args[2]);
                    if (roomId != null) arenaRulesetMenu.actMatch(player, roomId, tick,
                            ArenaMatchService.parseAction(args[4]));
                } catch (IllegalArgumentException failure) {
                    player.sendMessage(Component.text("动作须为 wait、north、east、south 或 west。"));
                }
            } else if (args.length == 3 && args[1].equalsIgnoreCase("match")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) arenaRulesetMenu.matchStatus(player, roomId);
            } else if ((args.length == 3 || args.length == 4) && args[1].equalsIgnoreCase("roster")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) {
                    try {
                        arenaRulesetMenu.matchRoster(player, roomId, args.length == 3 ? 1 : ArenaRelayCommand.rosterPage(args[3]));
                    } catch (IllegalArgumentException failure) {
                        player.sendMessage(Component.text("席位页码须为 1..8 的整数，并在当前房间页数内。"));
                    }
                }
            } else if ((args.length == 3 || args.length == 5) && args[1].equalsIgnoreCase("spectate")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) {
                    try {
                        if (args.length == 3) arenaRulesetMenu.spectateMatch(player, roomId);
                        else arenaRulesetMenu.spectateMatch(player, roomId,
                                ArenaRelayCommand.coordinate(args[3]), ArenaRelayCommand.coordinate(args[4]));
                    } catch (IllegalArgumentException failure) {
                        player.sendMessage(Component.text("观战坐标须为 0..127 的整数，并在地图范围内。"));
                    }
                }
            } else if (args.length == 4 && args[1].equalsIgnoreCase("kick")) {
                try {
                    arenaRulesetMenu.kickMatch(player, parseArenaRoomId(args[2]), UUID.fromString(args[3]));
                } catch (IllegalArgumentException failure) {
                    player.sendMessage(Component.text("请提供有效的竞技房间和玩家 UUID。"));
                }
            } else if (args.length == 3 && args[1].equalsIgnoreCase("stop")) {
                UUID roomId = readArenaRoomId(player, args[2]);
                if (roomId != null) arenaRulesetMenu.stopMatch(player, roomId);
            } else if (args.length == 4 && args[1].equalsIgnoreCase("clone")) {
                arenaRulesetMenu.openPublishedClone(player, args[2], args[3]);
            } else if ((args.length == 4 || args.length == 5) && args[1].equalsIgnoreCase("export")) {
                designExportMenu.open(player, DesignKind.ARENA_RULESET, args[2], args[3], args.length == 5 ? args[4] : "private");
            } else if (args.length == 4 && args[1].equalsIgnoreCase("edit")) {
                arenaRulesetMenu.openPublishedEditor(player, args[2], args[3]);
            } else if (args.length >= 2 && args[1].equalsIgnoreCase("spawn")) {
                arenaRulesetMenu.editSpawn(player, args);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("map")) {
                arenaRulesetMenu.openMap(player);
            } else if (args.length == 3 && (args[1].equalsIgnoreCase("grant") || args[1].equalsIgnoreCase("revoke"))) {
                try {
                    arenaRulesetMenu.changeEditor(player, java.util.UUID.fromString(args[2]), args[1].equalsIgnoreCase("grant"));
                } catch (IllegalArgumentException failure) {
                    player.sendMessage(Component.text("请提供完整的玩家 UUID。"));
                }
            } else {
                sender.sendMessage("Usage: /genesis arena [reset|map|spawn|edit <design-id> <version>|clone <design-id> <version>|export <id> <version> [private|cloneable]|publish|releases [page]|review [page]|candidate <sha256> [page]|decisions [page]|decision <sha256>|recover <sha256> <reviewer-uuid> <signature>|approve <sha256> <signature>|reject <sha256> <signature> <reason>|play [design-id version]|rooms [page]|join <room> <slot>|ready <room>|act <room> <tick> <action>|match <room>|roster <room> [page]|spectate <room> [x y]|leave <room>|kick <room> <uuid>|stop <room>]");
            }
        } else if (sub.equals("factory")) {
            if (args.length == 2 && args[1].equalsIgnoreCase("identity")) {
                if (sender instanceof Player player) {
                    player.sendMessage(Component.text("你的 UUID " + player.getUniqueId()));
                } else {
                    sender.sendMessage("Use /genesis factory identity in-game to view a player UUID.");
                }
            } else if (sender instanceof Player player && args.length == 3
                    && args[1].equalsIgnoreCase("org") && args[2].equalsIgnoreCase("menu")) {
                factoryOrganizationMenu.open(player);
            } else if (sender instanceof Player player && args.length >= 2
                    && args[1].equalsIgnoreCase("remote")) {
                if (args.length < 4) {
                    player.sendMessage(Component.text("用法：/genesis factory remote <server> <工厂命令...>"));
                } else {
                    factoryCommandRelay.execute(player.getUniqueId(), args[2],
                            Arrays.copyOfRange(args, 3, args.length), message -> player.getScheduler().run(this,
                                    task -> player.sendMessage(Component.text(message)), () -> { }));
                }
            } else if (sender instanceof Player player) {
                factoryService.execute(player.getUniqueId(), Arrays.copyOfRange(args, 1, args.length),
                        message -> player.getScheduler().run(this,
                                task -> player.sendMessage(Component.text(message)), () -> { }));
            } else if (sender instanceof ConsoleCommandSender) {
                factoryService.execute(null, Arrays.copyOfRange(args, 1, args.length), sender::sendMessage);
            } else {
                sender.sendMessage("Factory commands are available to players and the server console.");
            }
        } else if (sub.equals("program")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("The program editor is available to players in-game.");
            } else if (args.length == 1) {
                programEditor.open(player, false);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("reset")) {
                programEditor.open(player, true);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("run")) {
                programEditor.runSaved(player);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("debug")) {
                programEditor.debugSaved(player);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("library")) {
                var library = designLibrary;
                UUID actor = player.getUniqueId();
                designCommands.messages(player, permission, args, (request, output) ->
                        library.execute(actor, DesignKind.PROGRAM, request.length == 3 ? request[2] : "1", output));
            } else if (args.length == 3 && args[1].equalsIgnoreCase("clone")) {
                designCloneMenu.open(player, DesignKind.PROGRAM, args[2]);
            } else if ((args.length == 4 || args.length == 5) && args[1].equalsIgnoreCase("export")) {
                designExportMenu.open(player, DesignKind.PROGRAM, args[2], args[3], args.length == 5 ? args[4] : "private");
            } else if (args.length >= 2 && (args[1].equalsIgnoreCase("params") || args[1].equalsIgnoreCase("inputs"))) {
                programEditor.editDraft(player, args);
            } else {
                sender.sendMessage("Usage: /genesis program [reset|run|debug|params|inputs|library [page]|clone <artifact-sha256>|export <id> <version> [private|cloneable]]");
            }
        } else if (sub.equals("protocol")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Protocol chips are available to players in-game.");
            } else {
                protocolMenu.execute(player, args);
            }
        } else if (sub.equals("ecosystem")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("The ecology laboratory is available to players in-game.");
            } else if (args.length == 1) {
                ecosystemMenu.open(player, false);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("reset")) {
                ecosystemMenu.open(player, true);
            } else if (args.length >= 3 && args[1].equalsIgnoreCase("share")) {
                if (args.length == 3 && args[2].equalsIgnoreCase("menu")) {
                    sharedEcologyMenu.open(player);
                } else {
                    sharedEcology.execute(player.getUniqueId(), Arrays.copyOfRange(args, 2, args.length),
                        message -> player.getScheduler().run(this,
                                task -> player.sendMessage(Component.text(message)), () -> { }));
                }
            } else {
                sender.sendMessage("Usage: /genesis ecosystem [reset|share menu|share <list|create|add|remove|leave|disband|status|step> ...]");
            }
        } else if (sub.equals("blueprint")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("The blueprint editor is available to players in-game.");
            } else if (args.length == 1) {
                blueprintEditor.open(player, false);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("reset")) {
                blueprintEditor.open(player, true);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("library")) {
                var library = designLibrary;
                UUID actor = player.getUniqueId();
                designCommands.messages(player, permission, args, (request, output) ->
                        library.execute(actor, DesignKind.BLUEPRINT, request.length == 3 ? request[2] : "1", output));
            } else if (args.length == 3 && args[1].equalsIgnoreCase("clone")) {
                designCloneMenu.open(player, DesignKind.BLUEPRINT, args[2]);
            } else if (args.length == 5 && args[1].equalsIgnoreCase("view")) {
                blueprintEditor.view(player, args[2], args[3], args[4]);
            } else if ((args.length == 4 || args.length == 5) && args[1].equalsIgnoreCase("export")) {
                designExportMenu.open(player, DesignKind.BLUEPRINT, args[2], args[3], args.length == 5 ? args[4] : "private");
            } else {
                sender.sendMessage("Usage: /genesis blueprint [reset|library [page]|clone <artifact-sha256>|view <x> <y> <z>|export <id> <version> [private|cloneable]]");
            }
        } else if (sub.equals("assemble")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Blueprint assembly is available to players in-game.");
            } else if (args.length == 1) {
                blueprintAssembly.open(player, false);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("reset")) {
                blueprintAssembly.open(player, true);
            } else {
                sender.sendMessage("Usage: /genesis assemble [reset]");
            }
        } else if (sub.equals("lab")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("The laboratory is available to players in-game.");
            } else if (args.length == 1) {
                laboratory.open(player, false);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("reset")) {
                laboratory.open(player, true);
            } else if (args.length == 2 && args[1].equalsIgnoreCase("close")) {
                laboratory.close(player);
            } else {
                sender.sendMessage("Usage: /genesis lab [reset|close]");
            }
        } else if (sub.equals("status") && args.length == 1) {
            sender.sendMessage("StarGenesis " + getPluginMeta().getVersion() + " | phase=P1-P10 development | engine=" + SimulationWorld.ENGINE_VERSION);
            sender.sendMessage("Grid=grid/1 | player-checkpoints=atomic-files | arena-room=2 | " + settlementConfigurationStatus()
                    + " | integrations=" + statuses.size());
            sender.sendMessage("P1-P10 tools are under development; P11 remains outstanding.");
        } else if (sub.equals("debug") && args.length == 2 && args[1].equalsIgnoreCase("capabilities")) {
            sender.sendMessage("StarGenesis capabilities (latest lifecycle snapshot; installed != active):");
            statuses.forEach(s -> sender.sendMessage(s.toString()));
        } else if (sub.equals("debug") && args.length == 2 && args[1].equalsIgnoreCase("budgets")) {
            sender.sendMessage("StarGenesis budgets: stepMillis=" + stepDuration + " " + budget);
        } else {
            sender.sendMessage("StarGenesis - 玩家发明规则，世界检验发明。");
            sender.sendMessage("/genesis status - current foundation and capability state");
            sender.sendMessage("/genesis lab [reset|close] - open or reset the private simulation laboratory");
            sender.sendMessage("/genesis blueprint [reset] - edit, preview and save your private blueprint");
            sender.sendMessage("/genesis assemble [reset] - assemble the saved blueprint in a private virtual workbench");
            sender.sendMessage("/genesis program [reset|run|debug] - edit, compile, run or debug your private typed behavior graph");
            sender.sendMessage("/genesis program params <node> <key=value>... | inputs <node> [sources...] - edit existing graph nodes");
            sender.sendMessage("/genesis blueprint|program clone <artifact-sha256> - confirm copying a permitted signed design to your draft");
            sender.sendMessage("/genesis blueprint|program library [page] - browse readable designs signed by currently trusted authors");
            sender.sendMessage("/genesis blueprint|program|arena export <id> <version> [private|cloneable] - export saved JSON for offline author signing");
            sender.sendMessage("/genesis blueprint view <x> <y> <z> - navigate your blueprint; right-click its mode tool to browse components");
            sender.sendMessage("/genesis protocol - unlock and equip a public protocol chip");
            sender.sendMessage("/genesis ecosystem [reset] - inspect and advance your private closed ecosystem");
            sender.sendMessage("/genesis ecosystem share menu - open the shared ecology Inventory");
            sender.sendMessage("/genesis ecosystem share <list|create|add|remove|leave|disband|status|step> - manage a shared ecology group");
            sender.sendMessage("/genesis factory - manage a four-member virtual factory, production stations and orders");
            sender.sendMessage("/genesis arena [reset|map|spawn|edit <design-id> <version>|clone <design-id> <version>|export <id> <version> [private|cloneable]|publish|releases|review [page]|candidate <sha256> [page]|decisions|decision|recover|approve|reject|play|rooms|roster|join|ready|act|match|spectate|leave|kick|stop] - edit and play shared arena matches");
            sender.sendMessage(ArenaSpawnEdit.usage());
            sender.sendMessage("/genesis arena edit <design-id> <version> - confirm editing the latest published version you are authorized to edit");
            sender.sendMessage("/genesis arena clone <design-id> <version> - confirm copying a public cloneable release to your private personal draft");
            sender.sendMessage("/genesis arena releases [page] - browse public versions and private versions authorized by the current author/editor ACL");
            sender.sendMessage("/genesis arena roster <room> [page] - list available seats, player UUIDs and the host");
            sender.sendMessage("/genesis debug capabilities | /genesis debug budgets - operator diagnostics");
            if (sender.hasPermission("stargenesis.settlement.review"))
                sender.sendMessage("/genesis settlement list [page] | inspect <saga-uuid> | reviews <saga-uuid> [page] - review the settlement journal");
            if (sender.hasPermission(SettlementRecoveryCommands.PERMISSION))
                sender.sendMessage("/genesis settlement reconcile <saga-uuid> <revision> <extension-id> - recheck provider evidence");
            if (sender.hasPermission(SettlementAdvanceCommands.PERMISSION))
                sender.sendMessage("/genesis settlement advance <saga-uuid> <revision> <extension-id> - advance one step on the settlement authority");
            if (sender instanceof Player && sender.hasPermission(SettlementPrepareCommands.PERMISSION))
                sender.sendMessage(SettlementPrepareCommands.USAGE);
            if (sender instanceof Player && sender.hasPermission(SettlementCancelCommands.PERMISSION))
                sender.sendMessage(SettlementCancelCommands.USAGE);
            sender.sendMessage("/genesis help - this help. Laboratory resources never enter real inventory.");
        }
        return true;
    }

    @Override public void onDisable() {
        statuses = List.of();
        boolean settlementStopped = true;
        if (settlementExecutor != null) {
            try { settlementExecutor.close(); }
            catch (IllegalStateException failure) {
                settlementStopped = false;
                getLogger().severe(failure.getMessage());
            }
        }
        settlementExecutor = null;
        if (menuRequests != null) menuRequests.close();
        boolean designCommandsStopped = designCommands == null || designCommands.close();
        designCommands = null;
        designAdmin = null;
        boolean protocolStopped = protocolNetwork == null || protocolNetwork.stop();
        boolean protocolPlayersStopped = protocolPlayers == null || protocolPlayers.close();
        protocolPlayers = null;
        boolean arenaRelayStopped = arenaCommandRelay == null || arenaCommandRelay.close();
        boolean factoryRelayStopped = factoryCommandRelay == null || factoryCommandRelay.close();
        boolean factoryStopped = factoryService == null || factoryService.close();
        boolean ecologyStopped = sharedEcology == null || sharedEcology.close();
        boolean personalEcologyStopped = ecosystemMenu == null || ecosystemMenu.close();
        boolean arenaPlayersStopped = arenaRulesetMenu == null || arenaRulesetMenu.close();
        boolean blueprintStopped = blueprintEditor == null || blueprintEditor.close();
        boolean programStopped = programEditor == null || programEditor.close();
        boolean laboratoryStopped = laboratory == null || laboratory.close();
        protocolNetwork = null;
        factoryCommandRelay = null;
        boolean integrationsStopped = true;
        if (capabilityRegistry != null) {
            try {
                capabilityRegistry.close();
            } catch (RuntimeException failure) {
                integrationsStopped = false;
                getLogger().severe("Integration adapter cleanup failed: " + failure.getMessage());
            }
        }
        capabilityRegistry = null;
        activeExtensionOwners.clear();
        extensionRefreshQueued.set(false);
        extensionGrants = List.of();
        ecosystemMenu = null;
        ecologyRecipeMenu = null;
        sharedEcology = null;
        factoryService = null;
        settlementJournal = null;
        settlementRecovery = null;
        settlementPrepare = null;
        settlementCancel = null;
        settlementAdvance = null;
        designTrust = null;
        designExchange = null;
        importedDesigns = null;
        designLibrary = null;
        signedDesignImports = null;
        boolean arenaStopped = arenaMatches == null || arenaMatches.closeAll();
        arenaMatches = null;
        arenaRulesetMenu = null;
        if (settlementStopped && designCommandsStopped && arenaPlayersStopped && arenaStopped && ecologyStopped && personalEcologyStopped && laboratoryStopped && blueprintStopped && programStopped && factoryStopped && factoryRelayStopped && protocolStopped && protocolPlayersStopped && arenaRelayStopped && integrationsStopped)
            getLogger().info("StarGenesis stopped cleanly; no workers, entity projections or settlement jobs remain.");
        else getLogger().severe("StarGenesis shutdown is incomplete: settlement, design commands, arena, shared ecology, personal ecology, laboratory, blueprint storage, program storage, arena player storage, factory storage, factory outbox, protocol outbox, protocol player storage or arena outbox worker/callback exit, or integration adapter cleanup was not confirmed.");
    }

    private static UUID parseArenaRoomId(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException("Non-canonical UUID");
            return id;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("请提供完整的竞技房间 UUID。", failure);
        }
    }

    private static UUID readArenaRoomId(Player player, String value) {
        try {
            return parseArenaRoomId(value);
        } catch (IllegalArgumentException failure) {
            player.sendMessage(Component.text(failure.getMessage()));
            return null;
        }
    }
}
