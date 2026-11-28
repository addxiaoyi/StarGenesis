package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.ArenaRulesetValidator;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.sim.ArenaMatchWorld;
import dev.stargenesis.design.ArenaRuleset.Cell;
import dev.stargenesis.design.ArenaRuleset.Combination;
import dev.stargenesis.design.ArenaRuleset.Metric;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ArenaRulesetMenu implements Listener {
    private static final int SIZE = 27;
    private static final int PUBLIC_READ = 2;
    private static final int ALLOW_CLONE = 5;
    private static final int WIDTH_DOWN = 10;
    private static final int WIDTH_UP = 11;
    private static final int HEIGHT_DOWN = 12;
    private static final int HEIGHT_UP = 13;
    private static final int DURATION_DOWN = 14;
    private static final int DURATION_UP = 15;
    private static final int UNITS_DOWN = 16;
    private static final int UNITS_UP = 17;
    private static final int PREVIEW = 19;
    private static final int UNDO = 20;
    private static final int VERSION = 21;
    private static final int SAVE = 22;
    private static final int PUBLISH = 23;
    private static final int CLOSE = 25;
    private static final int UPGRADE = 24;
    private static final int MAP = 26;
    private static final int MAP_BACK = 41;
    private static final int MAP_CLOSE = 44;
    private static final int MAP_PREVIEW = 36;
    private static final int MAP_UNDO = 37;
    private static final int MAP_SAVE = 38;
    private static final int MAP_PUBLISH = 39;
    private static final int MODE_PREVIOUS = 24;
    private static final int MODE_NEXT = 26;
    private static final int X_PREVIOUS = 0;
    private static final int X_NEXT = 8;
    private static final int Y_PREVIOUS = 1;
    private static final int Y_NEXT = 7;
    private static final int MAP_TOOLS = 35;
    private static final int TOOLS_PREVIOUS = 45;
    private static final int TOOLS_HELP = 47;
    private static final int TOOLS_BACK = 48;
    private static final int TOOLS_INFO = 49;
    private static final int TOOLS_NEXT = 53;
    private static final int[] MAP_SLOTS = {10, 11, 12, 13, 14, 19, 20, 21, 22, 23, 28, 29, 30, 31, 32};

    private final JavaPlugin plugin;
    private final DesignCodec codec = new DesignCodec();
    private final PublishedDesignStore releases;
    private final ArenaEditService editService;
    private final ArenaCloneService cloneService;
    private final ArenaReviewQueue reviews;
    private final ArenaMatchService matches;
    private final PlayerStateStore stateStore;
    private final NamespacedKey checkpointKey;
    private final NamespacedKey savedRulesetKey;
    private final ArenaRuleset starter;
    private final ArenaRuleset legacyStarter;

    ArenaRulesetMenu(JavaPlugin plugin, PublishedDesignStore releases, ArenaReviewQueue reviews,
                     ArenaMatchService matches, PlayerStateFileStore files) {
        this.plugin = plugin;
        this.releases = releases;
        editService = new ArenaEditService(releases);
        cloneService = new ArenaCloneService(releases);
        this.reviews = reviews;
        this.matches = matches;
        checkpointKey = new NamespacedKey(plugin, "arena-editor-checkpoint-v1");
        savedRulesetKey = new NamespacedKey(plugin, "arena-ruleset-saved-v1");
        stateStore = new PlayerStateStore(files, "arena", checkpointKey, savedRulesetKey);
        starter = loadStarter();
        legacyStarter = loadLegacyStarter();
    }

    void seedBundledRelease() throws IOException {
        releases.seedBundled(legacyStarter);
        releases.seedBundled(starter);
    }

    void open(Player player, boolean reset) {
        if (!player.hasPermission("stargenesis.arena")) {
            player.sendMessage(Component.text("你没有编辑竞技规则集的权限。"));
            return;
        }
        try {
            ArenaRulesetEditorSession session = loadEditor(player, reset);
            ArenaHolder holder = new ArenaHolder(player.getUniqueId(), session);
            Inventory inventory = Bukkit.createInventory(holder, SIZE, Component.text("竞技规则集编辑器"));
            holder.inventory = inventory;
            inventory.setContents(render(holder));
            player.openInventory(inventory);
        } catch (IOException | IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage(Component.text("无法打开竞技规则集编辑器：" + failure.getMessage()));
        }
    }

    void openPublishedEditor(Player player, String id, String version) {
        if (!player.hasPermission("stargenesis.arena")) return;
        try {
            var prepared = editService.prepare(player.getUniqueId(), id, version);
            var source = prepared.source().metadata();
            var confirmation = new ArenaEditService.Confirmation(player.getUniqueId(), prepared.source(),
                    stateStore.get(player, checkpointKey), stateStore.get(player, savedRulesetKey));
            EditHolder holder = new EditHolder(player.getUniqueId(), confirmation);
            holder.inventory = Bukkit.createInventory(holder, 27, Component.text("确认编辑已发布规则"));
            holder.inventory.setItem(4, item(Material.WRITABLE_BOOK, source.id().value(), List.of(
                    "来源版本 " + source.version() + " → 草稿 " + prepared.draftVersion(),
                    "作者 " + source.author(), "内容 " + source.hash(), "作者归属与发布权限不变")));
            holder.inventory.setItem(11, item(Material.EMERALD, "确认替换竞技草稿", List.of(
                    "当前草稿与撤销历史将被替换", "已保存规则保留，直到你验证并保存新草稿", "新版本仍须签名审核后发布")));
            holder.inventory.setItem(15, item(Material.OAK_DOOR, "取消编辑", List.of("保留当前草稿")));
            player.openInventory(holder.inventory);
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法打开已发布规则：" + failure.getMessage()));
        }
    }

    private void confirmPublishedEditor(InventoryClickEvent event, EditHolder holder) {
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.owner.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.arena")) { player.closeInventory(); return; }
        if (event.getRawSlot() == 15) { player.closeInventory(); return; }
        if (event.getRawSlot() != 11) return;
        try {
            holder.confirmation.apply(player.getUniqueId(), editService,
                    stateStore.get(player, checkpointKey), stateStore.get(player, savedRulesetKey),
                    bytes -> stateStore.set(player, checkpointKey, bytes));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("竞技编辑未应用：", failure)));
            return;
        }
        player.closeInventory();
        player.sendMessage(Component.text("已发布规则已打开为竞技草稿；请验证并保存，新版本仍须审核。"));
        open(player, false);
    }

    void openPublishedClone(Player player, String id, String version) {
        if (!player.hasPermission("stargenesis.arena")) return;
        try {
            byte[] saved = stateStore.get(player, savedRulesetKey);
            var prepared = cloneService.prepare(player.getUniqueId(), id, version, saved);
            var source = prepared.source().metadata();
            var confirmation = new ArenaCloneService.Confirmation(player.getUniqueId(), prepared,
                    stateStore.get(player, checkpointKey), saved);
            CloneHolder holder = new CloneHolder(player.getUniqueId(), confirmation);
            holder.inventory = Bukkit.createInventory(holder, 27, Component.text("确认复制竞技规则"));
            holder.inventory.setItem(4, item(Material.WRITABLE_BOOK, source.id().value(), List.of(
                    "来源版本 " + source.version(), "作者 " + source.author(), "内容 " + source.hash(),
                    "个人草稿 " + prepared.target().id().value() + "@" + prepared.target().version(),
                    "复制品归你所有，默认私有；精确来源将保留")));
            holder.inventory.setItem(11, item(Material.EMERALD, "确认复制为个人草稿", List.of(
                    "当前草稿与撤销历史将被替换", "已保存规则保留，直到你验证并保存新草稿", "发布仍须签名审核")));
            holder.inventory.setItem(15, item(Material.OAK_DOOR, "取消复制", List.of("保留当前草稿")));
            player.openInventory(holder.inventory);
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法复制竞技规则：" + failure.getMessage()));
        }
    }

    private void confirmPublishedClone(InventoryClickEvent event, CloneHolder holder) {
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.owner.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.arena")) { player.closeInventory(); return; }
        if (event.getRawSlot() == 15) { player.closeInventory(); return; }
        if (event.getRawSlot() != 11) return;
        try {
            holder.confirmation.apply(player.getUniqueId(), cloneService,
                    stateStore.get(player, checkpointKey), stateStore.get(player, savedRulesetKey),
                    bytes -> stateStore.set(player, checkpointKey, bytes));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("竞技复制未应用：", failure)));
            return;
        }
        player.closeInventory();
        player.sendMessage(Component.text("规则已复制为你的私有竞技草稿；请验证并保存，发布仍须审核。"));
        open(player, false);
    }

    private void openMap(Player player, ArenaHolder holder) {
        holder.viewX = holder.session.draft().width() / 2;
        holder.viewY = holder.session.draft().height() / 2;
        showMap(player, holder);
    }

    private void showMap(Player player, ArenaHolder holder) {
        holder.mapMode = true;
        holder.toolMode = false;
        Inventory inventory = Bukkit.createInventory(holder, 45, Component.text("竞技地图编辑器"));
        holder.inventory = inventory;
        inventory.setContents(render(holder));
        player.openInventory(inventory);
    }

    void editSpawn(Player player, String[] args) {
        if (!player.hasPermission("stargenesis.arena")) {
            player.sendMessage(Component.text("你没有编辑竞技规则集的权限。"));
            return;
        }
        try {
            ArenaSpawnEdit edit = ArenaSpawnEdit.parse(args);
            ArenaRulesetEditorSession staged = loadEditor(player, false);
            edit.apply(staged);
            persistCheckpoint(player, staged);
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof ArenaHolder holder
                    && holder.playerId.equals(player.getUniqueId())) {
                holder.session = staged;
                // Removal renumbers later slots, so require a fresh selection before another map edit.
                holder.tool = edit.cell() == null ? ArenaMapTool.OBSTACLE
                        : new ArenaMapTool(ArenaMapTool.Kind.SPAWN, edit.team(), edit.slot());
                if (edit.cell() != null) {
                    holder.viewX = edit.cell().x();
                    holder.viewY = edit.cell().y();
                }
                holder.inventory.setContents(render(holder));
            }
            player.sendMessage(Component.text("竞技出生位草稿已更新：" + edit.team() + ":" + edit.slot()
                    + (edit.cell() == null ? "。后续编号已顺移；最后一个出生位删除后队伍也会移除。" : "。")
                    + "可撤销；请验证地图与预算后保存。"));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("竞技出生位操作未应用：", failure)));
        }
    }

    void openMap(Player player) {
        if (!player.hasPermission("stargenesis.arena")) {
            player.sendMessage(Component.text("你没有编辑竞技规则集的权限。"));
            return;
        }
        try {
            ArenaRulesetEditorSession session = loadEditor(player, false);
            if (session.draft().layout() == null)
                throw new IllegalStateException("请先升级竞技规则集格式到 schema 2");
            openMap(player, new ArenaHolder(player.getUniqueId(), session));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法打开竞技地图编辑器：" + failure.getMessage()));
        }
    }

    void publishSaved(Player player) {
        try {
            ArenaRuleset ruleset = loadSaved(player);
            if (ruleset == null) {
                player.sendMessage(Component.text("请先在 /genesis arena 中预览并保存规则集。"));
                return;
            }
            submitForReview(player, ruleset);
        } catch (IOException | IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage(Component.text("竞技规则集提交失败：" + failure.getMessage()));
        }
    }

    void approveReview(Player player, String hash, String signature) {
        try {
            ArenaRuleset published = reviews.approve(hash, player.getUniqueId(), signature);
            player.sendMessage(Component.text("已审核并发布 " + published.metadata().id().value() + "@"
                    + published.metadata().version() + " #" + published.metadata().hash()));
        } catch (IOException | IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage(Component.text("竞技规则集审核未通过：" + failure.getMessage()));
        }
    }

    void approveLegacyReviewRecovery(Player player, String hash) {
        try {
            ArenaRuleset published = reviews.approve(hash, player.getUniqueId());
            player.sendMessage(Component.text("已恢复旧版审核发布 " + published.metadata().id().value() + "@"
                    + published.metadata().version() + " #" + published.metadata().hash()));
        } catch (IOException | IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage(Component.text("旧版竞技审核恢复未通过：" + failure.getMessage()));
        }
    }

    void rejectReview(Player player, String hash, String reason, String signature) {
        try {
            reviews.reject(hash, player.getUniqueId(), reason, signature);
            player.sendMessage(Component.text("已拒绝该规则集，原因已记录。"));
        } catch (IOException | IllegalArgumentException | SecurityException | IllegalStateException failure) {
            player.sendMessage(Component.text("竞技规则集审核未完成：" + failure.getMessage()));
        }
    }

    void rejectLegacyReviewRecovery(Player player, String hash, String reason) {
        try {
            reviews.reject(hash, player.getUniqueId(), reason);
            player.sendMessage(Component.text("已确认旧版拒绝记录。"));
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            player.sendMessage(Component.text("旧版竞技审核恢复未完成：" + failure.getMessage()));
        }
    }

    void changeEditor(Player player, UUID editorId, boolean grant) {
        try {
            ArenaRuleset saved = loadStoredRuleset(player);
            if (saved == null) throw new IllegalStateException("请先保存你的竞技规则集草稿");
            // The current draft may be a personal copy while the outer save still belongs to a collaborator.
            ArenaRulesetEditorSession session = loadEditor(player, false);
            if (grant) session.grantEditor(editorId);
            else session.revokeEditor(editorId);
            session.preview();
            String encoded = session.save(codec);
            stateStore.set(player, Map.of(savedRulesetKey, encoded.getBytes(StandardCharsets.UTF_8),
                    checkpointKey, session.encodeCheckpoint(codec)));
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof ArenaHolder holder
                    && holder.playerId.equals(player.getUniqueId())) {
                holder.session = session;
                holder.inventory.setContents(render(holder));
            }
            player.sendMessage(Component.text("规则集草稿已" + (grant ? "授权" : "撤销") + "编辑者 " + editorId
                    + "，新版本 " + session.saved().metadata().version() + "。使用 /genesis arena publish 激活权限。"));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text(PlayerStateStore.failureMessage("编辑者权限未更改：", failure)));
        }
    }

    void listReleases(Player player, int requestedPage) {
        try {
            ArenaReleaseCatalog.Page page = releases.arenaPage(player.getUniqueId(), requestedPage);
            player.sendMessage(Component.text("已发布竞技规则集 " + page.number() + "/" + page.pages()
                    + " | 可见版本 " + page.total()));
            for (ArenaReleaseCatalog.Entry entry : page.entries()) {
                Component row = Component.text(entry.label()).hoverEvent(
                        Component.text(entry.ruleset().metadata().hash()));
                if (entry.playable()) row = row.append(Component.text(" [游玩]")
                        .clickEvent(ClickEvent.suggestCommand(entry.playCommand())));
                if (entry.editable()) row = row.append(Component.text(" [编辑]")
                        .clickEvent(ClickEvent.suggestCommand(entry.editCommand())));
                if (entry.cloneable()) row = row.append(Component.text(" [复制]")
                        .clickEvent(ClickEvent.suggestCommand(entry.cloneCommand())));
                player.sendMessage(row);
            }
            Component navigation = Component.empty();
            if (page.number() > 1) navigation = navigation.append(Component.text("[上一页] ")
                    .clickEvent(ClickEvent.runCommand("/genesis arena releases " + (page.number() - 1))));
            if (page.number() < page.pages()) navigation = navigation.append(Component.text("[下一页]")
                    .clickEvent(ClickEvent.runCommand("/genesis arena releases " + (page.number() + 1))));
            if (page.pages() > 1) player.sendMessage(navigation);
        } catch (IOException | IllegalArgumentException failure) {
            player.sendMessage(Component.text("无法读取竞技规则集发布目录：" + failure.getMessage()));
        }
    }

    void startMatch(Player player) {
        try {
            ArenaRuleset ruleset = loadSaved(player);
            if (ruleset == null) throw new IllegalStateException("请先保存 schema 2 竞技规则集");
            if (ruleset.layout() == null) throw new IllegalStateException("请先把规则集升级到 schema 2 并保存地图");
            matches.createRoom(player.getUniqueId(), ArenaRoom.reference(ruleset), reply(player));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            player.sendMessage(Component.text("无法开始竞技对局：" + failure.getMessage()));
        }
    }

    void startMatch(Player player, String designId, String version) {
        try {
            DesignId requestedId = new DesignId(designId);
            ArenaRuleset ruleset = releases.list(DesignKind.ARENA_RULESET).stream()
                    .map(ArenaRuleset.class::cast)
                    .filter(candidate -> candidate.metadata().id().equals(requestedId)
                            && candidate.metadata().version().equals(version))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("找不到指定的已发布规则版本"));
            DesignDependency reference = ArenaRoom.reference(ruleset);
            matches.createRoom(player.getUniqueId(), reference, reply(player));
        } catch (IOException | IllegalArgumentException | SecurityException failure) {
            player.sendMessage(Component.text("无法开始竞技对局：" + failure.getMessage()));
        }
    }

    void listMatches(Player player, int page) { matches.listRooms(player.getUniqueId(), page, reply(player)); }

    void joinMatch(Player player, UUID roomId, String slot) {
        matches.join(roomId, player.getUniqueId(), slot, reply(player));
    }

    void leaveMatch(Player player, UUID roomId) { matches.leave(roomId, player.getUniqueId(), reply(player)); }

    void startMatch(Player player, UUID roomId) { matches.startRoom(roomId, player.getUniqueId(), reply(player)); }

    void actMatch(Player player, UUID roomId, long tick, ArenaMatchWorld.Action action) {
        matches.act(roomId, player.getUniqueId(), tick, action, reply(player));
    }

    void matchStatus(Player player, UUID roomId) { matches.status(roomId, player.getUniqueId(), reply(player)); }

    void matchRoster(Player player, UUID roomId, int page) { matches.roster(roomId, player.getUniqueId(), page, reply(player)); }

    void spectateMatch(Player player, UUID roomId) { matches.spectate(roomId, player.getUniqueId(), reply(player)); }

    void spectateMatch(Player player, UUID roomId, int x, int y) {
        matches.spectate(roomId, player.getUniqueId(), x, y, reply(player));
    }

    void stopMatch(Player player, UUID roomId) { matches.stop(roomId, player.getUniqueId(), reply(player)); }

    void kickMatch(Player player, UUID roomId, UUID target) {
        matches.kick(roomId, player.getUniqueId(), target, reply(player));
    }

    private java.util.function.Consumer<String> reply(Player player) {
        return message -> player.getScheduler().run(plugin,
                task -> player.sendMessage(Component.text(message)), () -> { });
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof CloneHolder confirmation) {
            confirmPublishedClone(event, confirmation);
            return;
        }
        if (event.getView().getTopInventory().getHolder() instanceof EditHolder confirmation) {
            confirmPublishedEditor(event, confirmation);
            return;
        }
        if (!(event.getView().getTopInventory().getHolder() instanceof ArenaHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !holder.playerId.equals(player.getUniqueId())) return;
        if (!player.hasPermission("stargenesis.arena")) {
            player.closeInventory();
            return;
        }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= holder.inventory.getSize()) return;
        boolean save = holder.mapMode ? slot == MAP_SAVE || slot == MAP_PUBLISH : slot == SAVE || slot == PUBLISH;
        boolean publish = holder.mapMode ? slot == MAP_PUBLISH : slot == PUBLISH;
        boolean preview = holder.mapMode ? slot == MAP_PREVIEW : slot == PREVIEW;
        boolean savedForReview = false;
        try {
            if (navigate(player, holder, slot)) return;
            releases.requireCanEdit(holder.session.saved(), player.getUniqueId());
            if (save) {
                ArenaRuleset ruleset = publish && !holder.session.hasUnsavedChanges() ? loadStoredRuleset(player) : null;
                if (ruleset == null || !ruleset.equals(holder.session.saved())) {
                    ArenaRulesetEditorSession candidate = ArenaRulesetEditorSession.resume(holder.playerId,
                            holder.session.encodeCheckpoint(codec), codec);
                    ruleset = saveLocal(player, candidate);
                    holder.session = candidate;
                }
                savedForReview = publish;
                if (publish) submitForReview(player, ruleset);
            } else {
                ArenaRulesetEditorSession candidate = ArenaRulesetEditorSession.resume(holder.playerId,
                        holder.session.encodeCheckpoint(codec), codec);
                ArenaRuleset originalDraft = candidate.draft();
                ArenaRulesetValidator.Analysis analysis = null;
                if (preview) analysis = candidate.preview();
                else if (holder.mapMode) activateMap(candidate, holder, slot);
                else activate(candidate, slot);
                // Bounded controls can leave an immutable draft unchanged, including its preview and history.
                if (!preview && candidate.draft() == originalDraft) return;
                persistCheckpoint(player, candidate);
                holder.session = candidate;
                if (analysis != null) showPreview(player, analysis);
            }
            if (holder.mapMode && holder.session.draft().layout() == null) navigate(player, holder, MAP_BACK);
            if (player.getOpenInventory().getTopInventory().getHolder() == holder)
                holder.inventory.setContents(render(holder));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException failure) {
            String prefix = savedForReview ? "规则集已保存，但提交审核失败：" : "竞技规则集操作未应用：";
            player.sendMessage(Component.text(PlayerStateStore.failureMessage(prefix, failure)
                    + (savedForReview ? "。可再次点击提交审核或使用 /genesis arena publish 重试。" : "")));
            holder.inventory.setContents(render(holder));
        }
    }

    /** View and tool selection do not consume undo history, clear preview, or write player storage. */
    private boolean navigate(Player player, ArenaHolder holder, int slot) {
        if (holder.toolMode) {
            List<ArenaMapTool> tools = ArenaMapTool.all(holder.session.draft());
            if (slot == TOOLS_BACK) showMap(player, holder);
            else if (slot == TOOLS_HELP) showSpawnCommands(player, holder);
            else if (slot == TOOLS_PREVIOUS || slot == TOOLS_NEXT) {
                holder.toolPage = Math.clamp(holder.toolPage + (slot == TOOLS_PREVIOUS ? -1 : 1),
                        0, (tools.size() - 1) / ArenaMapTool.PAGE_SIZE);
                holder.inventory.setContents(render(holder));
            } else if (slot < ArenaMapTool.PAGE_SIZE) {
                int index = holder.toolPage * ArenaMapTool.PAGE_SIZE + slot;
                if (index < tools.size()) {
                    holder.tool = tools.get(index);
                    Cell cell = holder.tool.existingCell(holder.session.draft());
                    if (cell != null) { holder.viewX = cell.x(); holder.viewY = cell.y(); }
                    showMap(player, holder);
                }
            }
            return true;
        }
        if (!holder.mapMode) {
            if (slot == CLOSE) { player.closeInventory(); return true; }
            if (slot == MAP && holder.session.draft().layout() != null) {
                openMap(player, holder); return true;
            }
            if (slot == UNDO && !holder.session.canUndo()) {
                player.sendMessage(Component.text("没有可撤销的规则集编辑。"));
                return true;
            }
            return switch (slot) {
                case WIDTH_DOWN, WIDTH_UP, HEIGHT_DOWN, HEIGHT_UP, DURATION_DOWN, DURATION_UP,
                        UNITS_DOWN, UNITS_UP, PREVIEW, UNDO, VERSION, SAVE, PUBLISH -> false;
                case PUBLIC_READ, ALLOW_CLONE -> !holder.session.draft().metadata().author().equals(holder.playerId);
                case UPGRADE -> holder.session.draft().layout() != null;
                case 6, 7, 8, 9, 18 -> holder.session.draft().victory() == null;
                default -> true;
            };
        }
        if (slot == MAP_BACK) {
            holder.mapMode = false;
            holder.inventory = Bukkit.createInventory(holder, SIZE, Component.text("竞技规则集编辑器"));
            holder.inventory.setContents(render(holder));
            player.openInventory(holder.inventory);
            return true;
        }
        if (slot == MAP_CLOSE) { player.closeInventory(); return true; }
        if (slot == MAP_TOOLS || slot == 4) {
            holder.toolMode = true;
            holder.inventory = Bukkit.createInventory(holder, 54, Component.text("竞技地图元素"));
            holder.inventory.setContents(render(holder));
            player.openInventory(holder.inventory);
            return true;
        }
        if (slot == X_PREVIOUS) holder.viewX = Math.max(0, holder.viewX - 1);
        else if (slot == X_NEXT) holder.viewX = Math.min(holder.session.draft().width() - 1, holder.viewX + 1);
        else if (slot == Y_PREVIOUS) holder.viewY = Math.max(0, holder.viewY - 1);
        else if (slot == Y_NEXT) holder.viewY = Math.min(holder.session.draft().height() - 1, holder.viewY + 1);
        else if (slot == MODE_PREVIOUS || slot == MODE_NEXT) {
            List<ArenaMapTool> tools = ArenaMapTool.all(holder.session.draft());
            int index = Math.max(0, tools.indexOf(holder.tool));
            holder.tool = tools.get(Math.floorMod(index + (slot == MODE_PREVIOUS ? -1 : 1), tools.size()));
        } else {
            if (slot == MAP_UNDO && !holder.session.canUndo()) {
                player.sendMessage(Component.text("没有可撤销的规则集编辑。"));
                return true;
            }
            if (slot == MAP_PREVIEW || slot == MAP_UNDO || slot == MAP_SAVE || slot == MAP_PUBLISH) return false;
            Cell cell = mapCell(holder, slot);
            return cell == null || cell.equals(holder.tool.existingCell(holder.session.draft()));
        }
        holder.inventory.setContents(render(holder));
        return true;
    }

    private void showSpawnCommands(Player player, ArenaHolder holder) {
        player.closeInventory();
        player.sendMessage(Component.text("最多 8 队，每队 16 位；新队从 1 开始，已有队伍只能追加下一位。"
                + "总出生位须满足单位预算（最多 64），保存前还会检查重叠、路径及工作量。"));
        String add = "/genesis arena spawn green 1 " + holder.viewX + " " + holder.viewY;
        player.sendMessage(Component.text("新增/移动（点击填入后修改）：" + add).clickEvent(ClickEvent.suggestCommand(add)));
        if (holder.tool.kind() == ArenaMapTool.Kind.SPAWN) {
            String remove = "/genesis arena spawn remove " + holder.tool.team() + " " + holder.tool.slot();
            player.sendMessage(Component.text("删除（后续编号顺移，可撤销）：" + remove)
                    .clickEvent(ClickEvent.suggestCommand(remove)));
        } else player.sendMessage(Component.text(ArenaSpawnEdit.usage()));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof ArenaHolder || holder instanceof EditHolder || holder instanceof CloneHolder) event.setCancelled(true);
    }

    private ArenaRulesetEditorSession loadEditor(Player player, boolean reset) throws IOException {
        if (reset) {
            ArenaRuleset previous = editService.personalPrevious(player.getUniqueId(), loadStoredRuleset(player));
            ArenaRulesetEditorSession created = ArenaRulesetEditorSession.create(player.getUniqueId(), starter, previous);
            persistCheckpoint(player, created);
            return created;
        }
        byte[] checkpoint = stateStore.get(player, checkpointKey);
        if (checkpoint != null) {
            try {
                ArenaRulesetEditorSession restored = ArenaRulesetEditorSession.resume(player.getUniqueId(), checkpoint, codec);
                releases.requireCanEdit(restored.saved(), player.getUniqueId());
                return restored;
            } catch (IllegalArgumentException | SecurityException failure) {
                throw new IllegalArgumentException("规则集编辑存档无效，请使用 /genesis arena reset 重建。", failure);
            }
        }
        ArenaRuleset saved = loadSaved(player);
        ArenaRulesetEditorSession session = saved == null
                ? ArenaRulesetEditorSession.create(player.getUniqueId(), starter)
                : ArenaRulesetEditorSession.edit(player.getUniqueId(), saved);
        persistCheckpoint(player, session);
        return session;
    }

    private ArenaRuleset loadSaved(Player player) throws IOException {
        ArenaRuleset ruleset = loadStoredRuleset(player);
        if (ruleset == null) return null;
        if (!ruleset.metadata().permissions().mayEdit(player.getUniqueId(), ruleset.metadata().author()))
            throw new SecurityException("Saved arena ruleset is not editable by this player");
        releases.requireCanEdit(ruleset, player.getUniqueId());
        return ruleset;
    }

    private ArenaRuleset loadStoredRuleset(Player player) {
        byte[] stored = stateStore.get(player, savedRulesetKey);
        if (stored == null) return null;
        String json = new String(stored, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(stored, json.getBytes(StandardCharsets.UTF_8)))
            throw new IllegalArgumentException("Saved arena ruleset contains invalid UTF-8");
        DesignDocument document = codec.load(json);
        if (!(document instanceof ArenaRuleset ruleset))
            throw new IllegalArgumentException("Saved design is not an arena ruleset");
        return ruleset;
    }

    private void activate(ArenaRulesetEditorSession session, int slot) {
        if (slot == WIDTH_DOWN) session.adjustWidth(-1);
        else if (slot == WIDTH_UP) session.adjustWidth(1);
        else if (slot == HEIGHT_DOWN) session.adjustHeight(-1);
        else if (slot == HEIGHT_UP) session.adjustHeight(1);
        else if (slot == DURATION_DOWN) session.adjustDuration(-100);
        else if (slot == DURATION_UP) session.adjustDuration(100);
        else if (slot == UNITS_DOWN) session.adjustUnitBudget(-1);
        else if (slot == UNITS_UP) session.adjustUnitBudget(1);
        else if ((slot == PUBLIC_READ || slot == ALLOW_CLONE)
                && session.draft().metadata().author().equals(session.actor())) {
            var permissions = session.draft().metadata().permissions();
            session.setSharing(slot == PUBLIC_READ ? !permissions.publicRead() : permissions.publicRead(),
                    slot == ALLOW_CLONE ? !permissions.allowClone() : permissions.allowClone());
        }
        else if (slot == UNDO) session.undo();
        else if (slot == VERSION) {
            session.bumpPatchVersion();
        } else if (slot == UPGRADE) {
            session.upgrade(codec);
        } else if (slot == 6 && session.draft().victory() != null) {
            Combination current = session.draft().victory().combination();
            session.setVictoryMode(current == Combination.ANY ? Combination.ALL : Combination.ANY);
        } else if (slot == 7 && session.draft().victory() != null) {
            adjustVictory(session, Metric.CONTROLLED_OBJECTIVES, -1);
        } else if (slot == 8 && session.draft().victory() != null) {
            adjustVictory(session, Metric.CONTROLLED_OBJECTIVES, 1);
        } else if (slot == 9 && session.draft().victory() != null) {
            adjustVictory(session, Metric.OBJECTIVE_POINTS, -25);
        } else if (slot == 18 && session.draft().victory() != null) {
            adjustVictory(session, Metric.OBJECTIVE_POINTS, 25);
        }
    }

    private void activateMap(ArenaRulesetEditorSession session, ArenaHolder holder, int slot) {
        if (slot == MAP_UNDO) session.undo();
        else holder.tool.apply(session, mapCell(holder, slot));
    }

    private Cell mapCell(ArenaHolder holder, int slot) {
        for (int index = 0; index < MAP_SLOTS.length; index++) {
            if (MAP_SLOTS[index] == slot) {
                int x = holder.viewX + index % 5 - 2;
                int y = holder.viewY + index / 5 - 1;
                if (x < 0 || y < 0 || x >= holder.session.draft().width() || y >= holder.session.draft().height()) return null;
                return new Cell(x, y);
            }
        }
        return null;
    }

    private static void adjustVictory(ArenaRulesetEditorSession session, Metric metric, int delta) {
        ArenaRuleset ruleset = session.draft();
        int current = ruleset.victory().conditions().stream().filter(condition -> condition.metric() == metric)
                .mapToInt(condition -> condition.threshold()).findFirst().orElse(0);
        int maximum = metric == Metric.CONTROLLED_OBJECTIVES
                ? ruleset.layout().objectives().size()
                : (int) Math.min(Integer.MAX_VALUE, ruleset.durationSteps() * Math.max(1, ruleset.layout().objectives().size()));
        session.setVictoryThreshold(metric, Math.max(0, Math.min(maximum, current + delta)));
    }

    private ArenaRuleset saveLocal(Player player, ArenaRulesetEditorSession session) {
        String encoded = session.save(codec);
        ArenaRuleset ruleset = (ArenaRuleset) codec.load(encoded);
        stateStore.set(player, Map.of(savedRulesetKey, encoded.getBytes(StandardCharsets.UTF_8),
                checkpointKey, session.encodeCheckpoint(codec)));
        player.sendMessage(Component.text("竞技规则集已保存到玩家数据。"));
        return ruleset;
    }

    private void showPreview(Player player, ArenaRulesetValidator.Analysis analysis) {
        player.sendMessage(Component.text("规则预览 " + (analysis.valid() ? "可保存" : "超出预算")
                + " | 格点 " + analysis.cellCount() + " | 可达格点 " + analysis.reachableCellCount()
                + " | 估算工作 " + analysis.estimatedWorkUnits() + "/" + ArenaRulesetValidator.MAX_WORK_UNITS));
        analysis.issues().forEach(issue -> player.sendMessage(Component.text("规则校验：" + issue)));
    }

    private void persistCheckpoint(Player player, ArenaRulesetEditorSession session) {
        stateStore.set(player, checkpointKey, session.encodeCheckpoint(codec));
    }

    private void submitForReview(Player player, ArenaRuleset ruleset) throws IOException {
        ArenaRuleset submitted = reviews.submit(ruleset, player.getUniqueId());
        player.sendMessage(Component.text("规则集已提交审核，SHA-256 " + submitted.metadata().hash()
                + "。审核者需用其已固定 Ed25519 密钥签名；命令见 docs/DESIGN_EXCHANGE.md。"));
    }

    void submitImported(ArenaRuleset ruleset, String keyFingerprint,
                        org.bukkit.command.CommandSender sender) throws IOException {
        ArenaRuleset submitted = reviews.submitSigned(ruleset, ruleset.metadata().author(), keyFingerprint);
        sender.sendMessage(Component.text("签名已验证，规则集已提交审核，SHA-256 " + submitted.metadata().hash()
                + "。审核者需用其已固定 Ed25519 密钥签名；命令见 docs/DESIGN_EXCHANGE.md。"));
    }

    private ItemStack[] render(ArenaHolder holder) {
        if (holder.toolMode) return renderTools(holder);
        ArenaRuleset ruleset = holder.session.draft();
        ItemStack[] contents = new ItemStack[holder.mapMode ? 45 : SIZE];
        if (!holder.mapMode && ruleset.metadata().author().equals(holder.playerId)) {
            var permissions = ruleset.metadata().permissions();
            contents[PUBLIC_READ] = item(Material.ENDER_EYE, permissions.publicRead() ? "公开读取：开" : "公开读取：关",
                    List.of("启用并通过审核后，此版本可用于公开房间", "后续关闭不撤回历史版本的公开许可"));
            contents[ALLOW_CLONE] = item(Material.WRITABLE_BOOK, permissions.allowClone() ? "允许克隆：开" : "允许克隆：关",
                    List.of("同时开启公开读取并通过审核后，此版本可复制", "后续关闭不撤回历史版本的复制许可"));
        }
        contents[WIDTH_DOWN] = item(Material.ARROW, "缩小宽度", List.of("当前 " + ruleset.width(), "最小 4"));
        contents[WIDTH_UP] = item(Material.SPECTRAL_ARROW, "增加宽度", List.of("当前 " + ruleset.width(), "最大 128"));
        contents[HEIGHT_DOWN] = item(Material.ARROW, "缩小高度", List.of("当前 " + ruleset.height(), "最小 4"));
        contents[HEIGHT_UP] = item(Material.SPECTRAL_ARROW, "增加高度", List.of("当前 " + ruleset.height(), "最大 128"));
        contents[DURATION_DOWN] = item(Material.CLOCK, "缩短时长", List.of("当前 " + ruleset.durationSteps() + " 步", "每次调整 100 步"));
        contents[DURATION_UP] = item(Material.CLOCK, "延长时长", List.of("当前 " + ruleset.durationSteps() + " 步", "每次调整 100 步"));
        contents[UNITS_DOWN] = item(Material.IRON_INGOT, "减少单位预算", List.of("当前 " + ruleset.unitBudget(), "最小 1"));
        contents[UNITS_UP] = item(Material.GOLD_INGOT, "增加单位预算", List.of("当前 " + ruleset.unitBudget(), "最大 64"));
        contents[PREVIEW] = item(Material.SPYGLASS, "验证规则", List.of("检查有限工作量与可达格点"));
        contents[UNDO] = item(Material.SPECTRAL_ARROW, "撤销", List.of(holder.session.canUndo() ? "撤销最近的规则编辑" : "没有可撤销编辑"));
        contents[VERSION] = item(Material.WRITABLE_BOOK, "提升补丁版本", List.of("当前 " + ruleset.metadata().version(), "已发布版本不可覆盖"));
        contents[SAVE] = item(Material.BOOK, "保存草稿", List.of("需要先验证当前规则"));
        contents[PUBLISH] = item(Material.EMERALD, "保存并提交审核", List.of("草稿变更须先预览；已保存内容可直接重试", "待管理员签名审核后发布"));
        contents[CLOSE] = item(Material.BARRIER, "关闭", List.of());
        contents[UPGRADE] = item(ruleset.metadata().schemaVersion() == ArenaRuleset.SCHEMA_VERSION
                        ? Material.LIME_STAINED_GLASS_PANE : Material.END_CRYSTAL,
                ruleset.metadata().schemaVersion() == ArenaRuleset.SCHEMA_VERSION ? "竞技地图 v2" : "升级竞技规则格式",
                ruleset.layout() == null ? List.of("加入障碍、队伍出生点和目标", "升级会提升补丁版本")
                        : List.of("胜利条件 " + ruleset.victory().combination(), "目标数量 " + ruleset.layout().objectives().size()));
        if (ruleset.victory() != null) {
            int controlled = victoryThreshold(ruleset, Metric.CONTROLLED_OBJECTIVES);
            int points = victoryThreshold(ruleset, Metric.OBJECTIVE_POINTS);
            contents[6] = item(Material.COMPARATOR, "胜利组合", List.of("当前 " + ruleset.victory().combination(), "点击切换 ANY / ALL"));
            contents[7] = item(Material.REDSTONE_TORCH, "减少控点目标数", List.of("当前 " + controlled, "降至 0 移除该条件"));
            contents[8] = item(Material.REDSTONE, "增加控点目标数", List.of("当前 " + controlled));
            contents[9] = item(Material.CLOCK, "减少目标积分", List.of("当前 " + points, "每次调整 25 分"));
            contents[18] = item(Material.EXPERIENCE_BOTTLE, "增加目标积分", List.of("当前 " + points, "每次调整 25 分"));
        }
        contents[MAP] = item(Material.FILLED_MAP, "编辑竞技地图", List.of(ruleset.layout() == null
                ? "升级到 schema 2 后开放地图编辑" : "编辑障碍、出生位和目标"));
        contents[4] = item(Material.MAP, "竞技规则集", List.of("尺寸 " + ruleset.width() + " × " + ruleset.height(),
                "时长 " + ruleset.durationSteps() + " 步 | 单位预算 " + ruleset.unitBudget(),
                "版本 " + ruleset.metadata().version(), ruleset.victory() == null ? "胜利条件 未设置"
                        : "胜利 " + ruleset.victory().combination() + " | 控点 " + victoryThreshold(ruleset, Metric.CONTROLLED_OBJECTIVES)
                        + " | 积分 " + victoryThreshold(ruleset, Metric.OBJECTIVE_POINTS)));
        if (holder.mapMode) renderMap(holder, contents);
        return contents;
    }

    private static int victoryThreshold(ArenaRuleset ruleset, Metric metric) {
        if (ruleset.victory() == null) return 0;
        return ruleset.victory().conditions().stream().filter(condition -> condition.metric() == metric)
                .mapToInt(condition -> condition.threshold()).findFirst().orElse(0);
    }

    private void renderMap(ArenaHolder holder, ItemStack[] contents) {
        ArenaRuleset ruleset = holder.session.draft();
        java.util.Arrays.fill(contents, null);
        List<ArenaMapTool> tools = ArenaMapTool.all(ruleset);
        if (!tools.contains(holder.tool)) holder.tool = ArenaMapTool.OBSTACLE;
        int selected = tools.indexOf(holder.tool);
        holder.viewX = Math.clamp(holder.viewX, 0, ruleset.width() - 1);
        holder.viewY = Math.clamp(holder.viewY, 0, ruleset.height() - 1);
        contents[X_PREVIOUS] = item(Material.ARROW, "西移", List.of("X " + holder.viewX));
        contents[X_NEXT] = item(Material.ARROW, "东移", List.of("X " + holder.viewX));
        contents[Y_PREVIOUS] = item(Material.ARROW, "北移", List.of("Y " + holder.viewY));
        contents[Y_NEXT] = item(Material.ARROW, "南移", List.of("Y " + holder.viewY));
        contents[MODE_PREVIOUS] = item(Material.SPECTRAL_ARROW, "上一种地图元素", List.of(tools.get(Math.floorMod(selected - 1, tools.size())).label()));
        contents[MODE_NEXT] = item(Material.SPECTRAL_ARROW, "下一种地图元素", List.of(tools.get((selected + 1) % tools.size()).label()));
        contents[MAP_TOOLS] = item(Material.CHEST, "选择地图元素", List.of("分页浏览所有队伍与出生位", "新增队伍 / 删除出生位命令"));
        contents[MAP_PREVIEW] = item(Material.SPYGLASS, "验证地图与规则", List.of("检查出生点到目标的路线"));
        contents[MAP_UNDO] = item(Material.SPECTRAL_ARROW, "撤销地图编辑", List.of(holder.session.canUndo() ? "撤销最近的更改" : "没有可撤销编辑"));
        contents[MAP_SAVE] = item(Material.BOOK, "保存地图草稿", List.of("保存当前规则版本"));
        contents[MAP_PUBLISH] = item(Material.EMERALD, "保存地图并提交审核", List.of("草稿变更须先预览；已保存内容可直接重试", "待管理员签名审核后发布"));
        contents[MAP_BACK] = item(Material.OAK_DOOR, "返回规则", List.of());
        contents[MAP_CLOSE] = item(Material.BARRIER, "关闭", List.of());
        contents[4] = item(Material.FILLED_MAP, "竞技地图", List.of("X " + holder.viewX + " / " + (ruleset.width() - 1)
                + " | Y " + holder.viewY + " / " + (ruleset.height() - 1), "元素 " + holder.tool.label(), "点击选择其他元素"));
        for (int index = 0; index < MAP_SLOTS.length; index++) {
            int x = holder.viewX + index % 5 - 2;
            int y = holder.viewY + index / 5 - 1;
            contents[MAP_SLOTS[index]] = x < 0 || y < 0 || x >= ruleset.width() || y >= ruleset.height()
                    ? item(Material.GRAY_STAINED_GLASS_PANE, "边界外", List.of())
                    : renderCell(ruleset, new Cell(x, y), holder.tool.label());
        }
    }

    private ItemStack[] renderTools(ArenaHolder holder) {
        ArenaRuleset ruleset = holder.session.draft();
        List<ArenaMapTool> tools = ArenaMapTool.all(ruleset);
        int pages = (tools.size() + ArenaMapTool.PAGE_SIZE - 1) / ArenaMapTool.PAGE_SIZE;
        holder.toolPage = Math.clamp(holder.toolPage, 0, pages - 1);
        ItemStack[] contents = new ItemStack[54];
        for (int slot = 0; slot < ArenaMapTool.PAGE_SIZE; slot++) {
            int index = holder.toolPage * ArenaMapTool.PAGE_SIZE + slot;
            if (index >= tools.size()) break;
            ArenaMapTool tool = tools.get(index);
            Cell cell = tool.existingCell(ruleset);
            String detail = tool.kind() != ArenaMapTool.Kind.SPAWN ? "点击选择，再点击地图格切换"
                    : cell == null ? "追加下一出生位；选择后点击空地"
                    : "(" + cell.x() + ", " + cell.y() + ") | 选择并定位，再点击地图格移动";
            contents[slot] = item(tool.kind() == ArenaMapTool.Kind.SPAWN ? Material.WHITE_BED
                    : tool.kind() == ArenaMapTool.Kind.OBJECTIVE ? Material.BEACON : Material.BLACK_STAINED_GLASS_PANE,
                    tool.label(), List.of(detail));
        }
        int count = ruleset.layout().teams().stream().mapToInt(team -> team.spawns().size()).sum();
        contents[TOOLS_PREVIOUS] = item(Material.ARROW, "上一页元素", List.of());
        contents[TOOLS_NEXT] = item(Material.ARROW, "下一页元素", List.of());
        contents[TOOLS_INFO] = item(Material.PAPER, "元素页 " + (holder.toolPage + 1) + "/" + pages,
                List.of("队伍 " + ruleset.layout().teams().size() + "/8 | 出生位 " + count + "/" + ruleset.unitBudget()));
        contents[TOOLS_HELP] = item(Material.WRITABLE_BOOK, "新增队伍 / 删除出生位", List.of("点击获取可填写的命令", "删除后编号顺移，可撤销；至少保留两队"));
        contents[TOOLS_BACK] = item(Material.OAK_DOOR, "返回地图", List.of(holder.tool.label()));
        return contents;
    }

    private static ItemStack renderCell(ArenaRuleset ruleset, Cell cell, String mode) {
        List<String> details = new java.util.ArrayList<>(List.of("(" + cell.x() + ", " + cell.y() + ")"));
        Material material = Material.LIGHT_GRAY_STAINED_GLASS_PANE;
        boolean occupied = false;
        if (ruleset.layout().obstacles().contains(cell)) {
            material = Material.BLACK_STAINED_GLASS_PANE;
            details.add("障碍");
            occupied = true;
        }
        for (var team : ruleset.layout().teams()) {
            if (team.spawns().contains(cell)) {
                material = team.id().equals("red") ? Material.RED_BED : team.id().equals("blue")
                        ? Material.BLUE_BED : Material.WHITE_BED;
                details.add(team.id() + " 出生位 " + (team.spawns().indexOf(cell) + 1));
                occupied = true;
            }
        }
        if (ruleset.layout().objectives().contains(cell)) {
            material = Material.BEACON;
            details.add("目标");
            occupied = true;
        }
        if (!occupied) details.add("可放置 " + mode);
        return item(material, occupied ? "地图格" : "空地", details);
    }

    private ArenaRuleset loadStarter() {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            if (input == null) throw new IllegalStateException("Bundled starter arena ruleset is missing");
            DesignDocument document = codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            if (!(document instanceof ArenaRuleset ruleset)) throw new IllegalStateException("Starter is not an arena ruleset");
            return ruleset;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load the starter arena ruleset", failure);
        }
    }

    private ArenaRuleset loadLegacyStarter() {
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset.json")) {
            if (input == null) throw new IllegalStateException("Bundled legacy arena ruleset is missing");
            DesignDocument document = codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            if (!(document instanceof ArenaRuleset ruleset)) throw new IllegalStateException("Legacy starter is not an arena ruleset");
            return ruleset;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot load the legacy starter arena ruleset", failure);
        }
    }

    private static ItemStack item(Material material, String title, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(title));
        meta.lore(lore.stream().map(Component::text).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    private static final class EditHolder implements InventoryHolder {
        private final UUID owner;
        private final ArenaEditService.Confirmation confirmation;
        private Inventory inventory;

        EditHolder(UUID owner, ArenaEditService.Confirmation confirmation) {
            this.owner = owner;
            this.confirmation = confirmation;
        }

        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class CloneHolder implements InventoryHolder {
        private final UUID owner;
        private final ArenaCloneService.Confirmation confirmation;
        private Inventory inventory;

        CloneHolder(UUID owner, ArenaCloneService.Confirmation confirmation) {
            this.owner = owner;
            this.confirmation = confirmation;
        }

        @Override public Inventory getInventory() { return inventory; }
    }

    private static final class ArenaHolder implements InventoryHolder {
        private final java.util.UUID playerId;
        private ArenaRulesetEditorSession session;
        private Inventory inventory;
        private boolean mapMode;
        private boolean toolMode;
        private int toolPage;
        private int viewX;
        private int viewY;
        private ArenaMapTool tool = ArenaMapTool.OBSTACLE;

        private ArenaHolder(java.util.UUID playerId, ArenaRulesetEditorSession session) {
            this.playerId = playerId;
            this.session = session;
        }

        @Override public Inventory getInventory() { return inventory; }
    }
}
