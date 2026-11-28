package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementBindingMigrationRequest;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.MemoryConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static dev.stargenesis.paper.settlement.SettlementExecutionFixture.await;
import static dev.stargenesis.paper.settlement.SettlementExecutionFixture.uninterruptible;
import static dev.stargenesis.paper.settlement.SettlementReviewEntryFixture.proxy;
import static org.junit.jupiter.api.Assertions.*;

class SettlementMigrationControllerTest {
    @TempDir Path directory;

    @Test void settingsRequireStrictBooleanAndExactExternalPolicyName() throws Exception {
        var config = new MemoryConfiguration();
        assertFalse(SettlementMigrationController.Settings.from(config).enabled());
        config.set("integrations.enable-settlement-migration", "true");
        assertThrows(IllegalArgumentException.class, () -> SettlementMigrationController.Settings.from(config));
        config.set("integrations.enable-settlement-migration", true);
        assertThrows(IllegalArgumentException.class, () -> SettlementMigrationController.Settings.from(config));
        config.set("integrations.settlement-migration-policy", "FixturePolicy");
        assertTrue(SettlementMigrationController.Settings.from(config).enabled());
        config.set("integrations.settlement-migration-policy", true);
        assertThrows(IllegalArgumentException.class, () -> SettlementMigrationController.Settings.from(config));
        try (var f = new SettlementMigrationFixture(directory)) {
            assertThrows(IllegalArgumentException.class, () -> SettlementMigrationController.open(f.base.plugin, directory.resolve("self"),
                    new SettlementMigrationController.Settings(true, "StarGenesis")));
            assertFalse(Files.exists(directory.resolve("self")));
        }
    }

    @Test void disabledEntryDoesNotCreateWorkerStorageOrDiscoverPolicy() throws Exception {
        try (var f = new SettlementMigrationFixture(directory);
             var disabled = SettlementMigrationController.open(f.base.plugin, directory.resolve("disabled"),
                     new SettlementMigrationController.Settings(false, ""))) {
            byte[] before = f.bytes();
            f.base.onRegion(() -> disabled.handle(f.base.player, f.args()));
            assertTrue(f.base.messages.getLast().contains("未启用")); assertTrue(disabled.isStopped());
            assertFalse(Files.exists(directory.resolve("disabled"))); assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void commandPersistsAuditAndPollingDoesNotRepeatPolicyOrWrite() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var receipt = submit(f); var result = awaitResult(f, receipt);
            assertEquals(3, result.size()); assertTrue(result.getFirst().contains(f.request.migrationId().toString()));
            assertTrue(result.get(1).contains(f.request.sourceSha256())); assertTrue(result.getLast().contains("未推进"));
            assertEquals(f.request, f.store.bindingMigration(ID).orElseThrow().request());
            int calls = f.base.lookups.get(); byte[] committed = f.bytes();
            assertEquals(result, result(f, receipt)); assertEquals(calls, f.base.lookups.get()); assertArrayEquals(committed, f.bytes());
            command(f, "migrate-cancel", receipt.toString()); assertTrue(f.base.messages.getLast().contains("已请求取消"));
            assertEquals(1, f.commits.get());
        }
    }

    @Test void malformedRequestsNeverDiscoverPolicyAndCannotSupplyCurrentTime() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            byte[] before = f.bytes();
            for (int index : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 9}) {
                var args = f.args(); args[index] = switch (index) {
                    case 1, 2 -> "1-1-1-1-1";
                    case 3 -> "-1";
                    case 4 -> "g".repeat(64);
                    case 9 -> "x".repeat(257);
                    default -> "bad domain";
                };
                command(f, args); assertTrue(f.base.messages.getLast().contains("参数无效"));
            }
            command(f, "migrate", "x".repeat(1025));
            assertTrue(f.base.messages.getLast().contains("参数无效")); assertEquals(0, f.base.lookups.get()); f.unchanged(before);
        }
    }

    @Test void consoleInspectAndExecutionPrivilegeDoNotGrantMigrationCommands() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var console = proxy(CommandSender.class, (method, args) -> { assertEquals("sendMessage", method); return null; });
            assertTrue(f.controller.handle(console, f.args())); assertTrue(f.controller.complete(console, new String[]{""}).isEmpty());
            f.base.migrationAllowed = false; f.base.allowed = true; f.base.inspectAllowed = true;
            command(f, f.args()); assertTrue(f.base.messages.isEmpty());
            assertTrue(f.base.onRegion(() -> f.controller.complete(f.base.player, new String[]{""})).isEmpty());
            assertEquals(0, f.base.lookups.get());
        }
    }

    @Test void receiptBelongsToOriginalConnectionAndEveryLineChecksCurrentPermission() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var receipt = submit(f); awaitResult(f, receipt); var original = f.base.player;
            f.base.player = f.base.newPlayer(REVIEWER); f.base.onlinePlayers.put(REVIEWER, f.base.player);
            assertTrue(result(f, receipt).getFirst().contains("不属于当前连接"));
            f.base.player = original; f.base.onlinePlayers.put(REVIEWER, original);
            f.base.onSend = () -> f.base.migrationAllowed = false;
            assertEquals(1, result(f, receipt).size()); assertTrue(result(f, receipt).isEmpty());
        }
    }

    @Test void completedResultsExpireAndCannotBeCancelledByAnotherReviewer() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var receipt = submit(f); awaitResult(f, receipt); var original = f.base.player;
            UUID other = new UUID(0, 8800); f.base.player = f.base.newPlayer(other); f.base.onlinePlayers.put(other, f.base.player);
            command(f, "migrate-cancel", receipt.toString()); assertTrue(f.base.messages.getLast().contains("不属于当前连接"));
            f.base.player = original; f.base.nanoClock.addAndGet(Duration.ofSeconds(61).toNanos());
            assertTrue(result(f, receipt).getFirst().contains("已过期")); assertEquals(1, f.commits.get());
        }
    }

    @Test void playerQuotaIncludesCancelledJobsUntilActualDrain() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); }; var first = submit(f);
            try {
                await(entered);
                for (int i = 0; i < 7; i++) { var queued = submit(f); command(f, "migrate-cancel", queued.toString()); }
                f.base.nanoClock.addAndGet(Duration.ofSeconds(61).toNanos()); command(f, f.args());
                assertTrue(f.base.messages.getLast().contains("最多 8 项")); assertEquals(1, f.grants.get());
            } finally { release.countDown(); }
            assertTrue(awaitResult(f, first).getFirst().contains("审计已保存"));
        }
    }

    @Test void globalQuotaBoundsMultipleReviewersBeforePolicyWork() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); }; submit(f);
            try {
                await(entered);
                for (int i = 1; i < 32; i++) {
                    UUID actor = new UUID(0, 9000 + i / 8);
                    f.base.player = f.base.newPlayer(actor); f.base.onlinePlayers.put(actor, f.base.player); submit(f);
                }
                UUID actor = new UUID(0, 10000); f.base.player = f.base.newPlayer(actor); f.base.onlinePlayers.put(actor, f.base.player);
                command(f, f.args()); assertTrue(f.base.messages.getLast().contains("已满或服务已停止")); assertEquals(1, f.grants.get());
            } finally { release.countDown(); }
        }
    }

    @Test void facadeSeparatesMigrationMutationFromReadOnlyMigrationDetailsAndOwnsFourWorkers() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            f.controller.close(); f.base.controller.close();
            var facade = SettlementController.open(f.base.plugin, directory, new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"), new SettlementMigrationController.Settings(true, "FixturePolicy"));
            try {
                assertFalse(facade.isStopped());
                assertEquals(List.of("migration-status", "migrate", "migrate-result", "migrate-cancel"),
                        f.base.onRegion(() -> facade.complete(f.base.player, new String[]{""})));
                f.base.onRegion(() -> facade.handle(f.base.player, f.args())); var receipt = receipt(f.base.messages.getLast());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                do {
                    f.base.onRegion(() -> facade.handle(f.base.player, new String[]{"migrate-result", receipt.toString()}));
                    if (f.base.messages.getLast().contains("未推进")) break;
                    Thread.sleep(2);
                } while (System.nanoTime() < end);
                assertTrue(f.store.bindingMigration(ID).isPresent()); assertEquals(initial(), f.store.load(ID).orElseThrow());
                f.base.inspectAllowed = true; f.base.migrationAllowed = false;
                assertEquals(List.of("migration"), f.base.onRegion(() -> facade.complete(f.base.player, new String[]{"mig"})));
                f.base.onRegion(() -> facade.handle(f.base.player, new String[]{"migration", ID.toString()}));
            } finally { facade.close(); }
            assertTrue(facade.isStopped());
            try (var reopened = SettlementController.open(f.base.plugin, directory, new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"), new SettlementMigrationController.Settings(true, "FixturePolicy"))) {
                assertFalse(reopened.isStopped());
            }
        }
    }

    @Test void failedMigrationStartupReleasesAllPreviouslyOpenedWorkers() throws Exception {
        try (var f = new SettlementMigrationFixture(directory)) {
            f.controller.close(); f.base.controller.close();
            assertThrows(IllegalArgumentException.class, () -> SettlementController.open(f.base.plugin, directory,
                    new SettlementReviewController.Settings(true, "FixtureAssets"), new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"),
                    new SettlementMigrationController.Settings(true, "StarGenesis")));
            try (var reopened = SettlementController.open(f.base.plugin, directory, new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"), new SettlementMigrationController.Settings(true, "FixturePolicy"))) {
                assertFalse(reopened.isStopped());
            }
        }
    }

    @Test void bundledPermissionAndConfigurationRequireExplicitMigrationOptIn() throws Exception {
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input); var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.loadFromString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(false, config.get("permissions.stargenesis.settlement.migrate.default"));
        }
        try (var input = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(input); var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.loadFromString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            var settings = SettlementMigrationController.Settings.from(config);
            assertFalse(settings.enabled()); assertTrue(settings.policyPlugin().isEmpty());
        }
    }

    private static void command(SettlementMigrationFixture f, String... args) { f.base.onRegion(() -> f.controller.handle(f.base.player, args)); }
    private static UUID receipt(String line) {
        assertTrue(line.contains("migrate-result "), line); return UUID.fromString(line.substring(line.lastIndexOf(' ') + 1));
    }
    private static UUID submit(SettlementMigrationFixture f) { command(f, f.args()); return receipt(f.base.messages.getLast()); }
    private static List<String> result(SettlementMigrationFixture f, UUID id) {
        int before = f.base.messages.size(); command(f, "migrate-result", id.toString());
        return List.copyOf(f.base.messages.subList(before, f.base.messages.size()));
    }
    private static List<String> awaitResult(SettlementMigrationFixture f, UUID id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < end) {
            var lines = result(f, id);
            if (!lines.isEmpty() && !lines.getFirst().contains("处理中")) return lines;
            Thread.sleep(2);
        }
        fail("Migration receipt did not finish"); return List.of();
    }
}
