package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.SettlementSaga;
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

import static dev.stargenesis.paper.settlement.SettlementExecutionFixture.*;
import static dev.stargenesis.paper.settlement.SettlementReviewEntryFixture.proxy;
import static org.junit.jupiter.api.Assertions.*;

class SettlementExecutionControllerTest {
    @TempDir Path directory;

    @Test void settingsFailClosedForWrongTypesMissingNamesAndSelfProviders() throws Exception {
        var config = new MemoryConfiguration();
        assertFalse(SettlementExecutionController.Settings.from(config).enabled());
        config.set("integrations.allow-real-settlement", "true");
        assertThrows(IllegalArgumentException.class, () -> SettlementExecutionController.Settings.from(config));
        config.set("integrations.allow-real-settlement", true);
        assertThrows(IllegalArgumentException.class, () -> SettlementExecutionController.Settings.from(config));
        config.set("integrations.settlement-execution-provider", "FixtureAssets");
        config.set("integrations.settlement-execution-policy", "FixturePolicy");
        assertTrue(SettlementExecutionController.Settings.from(config).enabled());
        config.set("integrations.settlement-execution-policy", true);
        assertThrows(IllegalArgumentException.class, () -> SettlementExecutionController.Settings.from(config));
        try (var f = new SettlementExecutionFixture(directory)) {
            assertThrows(IllegalArgumentException.class, () -> SettlementExecutionController.open(f.plugin, directory.resolve("invalid"),
                    new SettlementExecutionController.Settings(true, "StarGenesis", "FixturePolicy")));
            assertFalse(Files.exists(directory.resolve("invalid")));
        }
    }

    @Test void disabledEntryCreatesNoStorageWorkerOrServiceLookup() throws Exception {
        try (var f = new SettlementExecutionFixture(directory);
             var disabled = SettlementExecutionController.open(f.plugin, directory.resolve("disabled"),
                     new SettlementExecutionController.Settings(false, "", ""))) {
            f.onRegion(() -> disabled.handle(f.player, beginArgs()));
            assertTrue(f.messages.getLast().contains("未启用"));
            assertTrue(disabled.isStopped()); assertFalse(disabled.enabled());
            assertFalse(Files.exists(directory.resolve("disabled"))); assertEquals(0, f.lookups.get());
        }
    }

    @Test void commandBeginAdvanceAndPollDoNotRepeatSideEffects() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var begun = submit(f, beginArgs()); assertTrue(awaitResult(f, begun).getFirst().contains("PREPARED"));
            var paid = submit(f, "advance", ID.toString(), "0"); assertTrue(awaitResult(f, paid).getFirst().contains("PAYMENT_APPLIED"));
            for (int i = 0; i < 3; i++) assertTrue(result(f, paid).getFirst().contains("PAYMENT_APPLIED"));
            var retry = submit(f, "advance", ID.toString(), "0");
            assertTrue(awaitResult(f, retry).getFirst().contains("PAYMENT_APPLIED")); assertEquals(1, f.applies.get());
            var delivered = submit(f, "advance", ID.toString(), "1");
            assertTrue(awaitResult(f, delivered).getFirst().contains("COMPLETED")); assertEquals(2, f.applies.get());
        }
    }

    @Test void malformedArgumentsNeverEnterWorkerOrDiscoverServices() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            command(f, "advance", "1-1-1-1-1", "0");
            command(f, "advance", ID.toString(), "-1");
            command(f, "advance", ID.toString(), "9223372036854775808");
            command(f, "begin", ID.toString(), SELLER.toString(), "0", "fixture:iron", "2", "1000");
            command(f, "begin", ID.toString(), SELLER.toString(), "20", "fixture:../x", "2", "1000");
            command(f, "begin", ID.toString(), SELLER.toString(), "20", "fixture:iron", "65", "1000");
            command(f, "begin", ID.toString(), SELLER.toString(), "20", "fixture:iron", "2", "1000", "10");
            command(f, "advance", "a".repeat(1025), "0");
            assertEquals(8, f.messages.size()); assertEquals(0, f.lookups.get()); assertTrue(f.store.load(ID).isEmpty());
        }
    }

    @Test void consoleAndInspectionPermissionCannotExecuteOrCompleteCommands() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var console = proxy(CommandSender.class, (method, args) -> { assertEquals("sendMessage", method); return null; });
            assertTrue(f.controller.handle(console, beginArgs()));
            assertTrue(f.controller.complete(console, new String[]{""}).isEmpty());
            f.allowed = false; f.inspectAllowed = true;
            command(f, beginArgs()); assertTrue(f.messages.isEmpty());
            assertTrue(f.onRegion(() -> f.controller.complete(f.player, new String[]{""})).isEmpty());
            assertEquals(0, f.lookups.get());
        }
    }

    @Test void receiptsAreConnectionBoundAndReauthorizeEveryResponseLine() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var receipt = submit(f, beginArgs()); awaitResult(f, receipt);
            var original = f.player; f.player = f.newPlayer(ACTOR); f.onlinePlayers.put(ACTOR, f.player);
            assertTrue(result(f, receipt).getFirst().contains("不属于当前连接"));
            f.player = original; f.onlinePlayers.put(ACTOR, original);
            f.onSend = () -> f.allowed = false;
            assertEquals(1, result(f, receipt).size());
            assertTrue(result(f, receipt).isEmpty()); assertEquals(0, f.applies.get());
        }
    }

    @Test void completedReceiptsExpireAndCannotBeCancelledByAnotherPlayer() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var receipt = submit(f, beginArgs()); awaitResult(f, receipt);
            var original = f.player; f.player = f.newPlayer(SELLER); f.onlinePlayers.put(SELLER, f.player);
            command(f, "execute-cancel", receipt.toString()); assertTrue(f.messages.getLast().contains("不属于当前连接"));
            f.player = original; f.nanoClock.addAndGet(Duration.ofSeconds(61).toNanos());
            assertTrue(result(f, receipt).getFirst().contains("已过期")); assertEquals(1, f.commits.get());
        }
    }

    @Test void perPlayerLimitIncludesCancelledUndrainedReceipts() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); };
            var first = submit(f, beginArgs());
            try {
                await(entered);
                for (int i = 0; i < 7; i++) {
                    var receipt = submit(f, beginArgs()); command(f, "execute-cancel", receipt.toString());
                }
                f.nanoClock.addAndGet(Duration.ofSeconds(61).toNanos());
                command(f, beginArgs()); assertTrue(f.messages.getLast().contains("最多 8 项"));
                assertEquals(1, f.grants.get());
            } finally { release.countDown(); }
            assertTrue(awaitResult(f, first).getFirst().contains("PREPARED"));
        }
    }

    @Test void globalLimitIncludesMultiplePlayersAndRejectsBeforeSubmission() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onGrant = () -> { entered.countDown(); uninterruptible(release); };
            submit(f, beginArgs());
            try {
                await(entered);
                for (int i = 1; i < 32; i++) {
                    UUID owner = new UUID(0, 1000 + i / 8);
                    f.player = f.newPlayer(owner); f.onlinePlayers.put(owner, f.player); submit(f, beginArgs());
                }
                f.player = f.newPlayer(new UUID(0, 2000)); f.onlinePlayers.put(new UUID(0, 2000), f.player);
                command(f, beginArgs()); assertTrue(f.messages.getLast().contains("已满或服务已停止"));
                assertEquals(1, f.grants.get());
            } finally { release.countDown(); }
        }
    }

    @Test void facadeOwnsThreeWorkersAndReportsConfiguredExecutionAccurately() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.controller.close();
            var commands = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"));
            try {
                assertTrue(commands.executionEnabled()); assertFalse(commands.isStopped()); f.inspectAllowed = true;
                f.onRegion(() -> commands.handle(f.player, new String[]{"status"}));
                assertTrue(f.messages.getLast().contains("已配置启用"));
                assertTrue(f.onRegion(() -> commands.complete(f.player, new String[]{""})).contains("advance"));
                f.onRegion(() -> commands.handle(f.player, beginArgs()));
                var receipt = receipt(f.messages.getLast());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                do {
                    f.onRegion(() -> commands.handle(f.player, new String[]{"execute-result", receipt.toString()}));
                    if (f.messages.getLast().contains("revision")) break;
                    Thread.sleep(2);
                } while (System.nanoTime() < end);
                assertEquals(SettlementSaga.State.PREPARED, f.store.load(ID).orElseThrow().state());
            } finally { commands.close(); }
            assertTrue(commands.isStopped()); assertFalse(commands.executionEnabled());
            try (var reopened = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"))) {
                assertFalse(reopened.isStopped());
            }
        }
    }

    @Test void failedExecutionStartupReleasesPreviouslyOpenedReviewAndDiagnosticWorkers() throws Exception {
        try (var f = new SettlementExecutionFixture(directory)) {
            f.controller.close();
            assertThrows(IllegalArgumentException.class, () -> SettlementController.open(f.plugin, directory,
                    new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "StarGenesis")));
            try (var reopened = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(true, "FixtureAssets"),
                    new SettlementExecutionController.Settings(true, "FixtureAssets", "FixturePolicy"))) {
                assertFalse(reopened.isStopped());
            }
        }
    }

    @Test void bundledPermissionIsExplicitAndDefaultConfigurationHasNoProvider() throws Exception {
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input); var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.loadFromString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(false, config.get("permissions.stargenesis.settlement.execute.default"));
        }
        try (var input = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(input); var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.loadFromString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            var settings = SettlementExecutionController.Settings.from(config);
            assertFalse(settings.enabled()); assertTrue(settings.providerPlugin().isEmpty()); assertTrue(settings.policyPlugin().isEmpty());
        }
    }

    private static String[] beginArgs() { return new String[]{"begin", ID.toString(), SELLER.toString(), "20", "fixture:iron", "2", "1000"}; }
    private static void command(SettlementExecutionFixture f, String... args) { f.onRegion(() -> f.controller.handle(f.player, args)); }
    private static UUID receipt(String line) {
        assertTrue(line.contains("execute-result "), line); return UUID.fromString(line.substring(line.lastIndexOf(' ') + 1));
    }
    private static UUID submit(SettlementExecutionFixture f, String... args) { command(f, args); return receipt(f.messages.getLast()); }
    private static List<String> result(SettlementExecutionFixture f, UUID id) {
        int before = f.messages.size(); command(f, "execute-result", id.toString());
        return List.copyOf(f.messages.subList(before, f.messages.size()));
    }
    private static List<String> awaitResult(SettlementExecutionFixture f, UUID id) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < end) {
            var lines = result(f, id);
            if (!lines.isEmpty() && !lines.getFirst().contains("处理中")) return lines;
            Thread.sleep(2);
        }
        fail("Execution receipt did not finish"); return List.of();
    }
}
