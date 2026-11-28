package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.IdempotentSettlementPort;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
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
import static org.junit.jupiter.api.Assertions.*;

class SettlementReviewControllerTest {
    @TempDir Path directory;

    @Test void disabledStartupHasNoStorageOrProviderAccess() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory.resolve("fixture"), false)) {
            Path unopened = directory.resolve("disabled");
            try (var disabled = SettlementReviewController.open(f.plugin, unopened, new SettlementReviewController.Settings(false, ""))) {
                assertFalse(Files.exists(unopened));
                f.onRegion(() -> disabled.handle(f.player, new String[]{"review-status"}));
                assertTrue(f.messages.getLast().contains("未启用"));
                assertEquals(0, f.lookups.get());
                assertTrue(disabled.isStopped());
            }
        }
    }

    @Test void settingsRequireExplicitBooleanAndExactProviderWhenEnabled() throws Exception {
        var config = new YamlConfiguration();
        assertEquals(new SettlementReviewController.Settings(false, ""), SettlementReviewController.Settings.from(config));
        config.set("integrations.enable-settlement-review", "true");
        assertThrows(IllegalArgumentException.class, () -> SettlementReviewController.Settings.from(config));
        config.set("integrations.enable-settlement-review", true);
        assertThrows(IllegalArgumentException.class, () -> SettlementReviewController.Settings.from(config));
        for (Object invalid : List.of(1, " ", "FixtureEconomy ", "../provider", "x".repeat(65))) {
            config.set("integrations.settlement-review-provider", invalid);
            assertThrows(IllegalArgumentException.class, () -> SettlementReviewController.Settings.from(config));
        }
        config.set("integrations.settlement-review-provider", "FixtureEconomy");
        assertEquals(new SettlementReviewController.Settings(true, "FixtureEconomy"), SettlementReviewController.Settings.from(config));
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            assertThrows(IllegalArgumentException.class, () -> SettlementReviewController.open(f.plugin, directory.resolve("self"),
                    new SettlementReviewController.Settings(true, "StarGenesis")));
        }
    }

    @Test void bundledConfigLeavesReviewDisabledAndPermissionExplicit() throws Exception {
        var config = new YamlConfiguration();
        try (var input = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(input);
            config.loadFromString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        assertEquals(new SettlementReviewController.Settings(false, ""), SettlementReviewController.Settings.from(config));
        assertFalse(config.getBoolean("integrations.allow-real-settlement"));
        var descriptor = new YamlConfiguration();
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input);
            descriptor.loadFromString(new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        assertEquals(false, descriptor.get("permissions.stargenesis.settlement.review.default"));
        assertEquals("op", descriptor.get("permissions.stargenesis.settlement.inspect.default"));
    }

    @Test void fullCommandCommitsRealEvidenceAndPollingNeverRepeatsQueries() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID review = UUID.randomUUID();
            UUID receipt = f.submit(f.player, f.request(review, "1", "200", "case", "with", "spaces"));
            List<String> result = f.awaitResult(receipt);
            assertEquals(3, result.size()); assertTrue(result.get(1).contains("state=FAILED"));
            var saved = f.store.reviews(ID).getFirst();
            assertEquals(REVIEWER, saved.request().reviewer());
            assertEquals("case with spaces", saved.request().caseReference());
            assertEquals(review, saved.request().reviewId()); assertEquals(200, saved.logicalTick());
            assertEquals(3, f.queries.get());
            byte[] bytes = f.bytes();
            assertEquals(result, f.result(receipt));
            assertEquals(3, f.queries.get()); assertArrayEquals(bytes, f.bytes());
        }
    }

    @Test void originalReviewCanRetryAfterReconnectAndProviderDisappears() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID review = UUID.randomUUID(), receipt = f.submit(review);
            assertTrue(f.awaitResult(receipt).getFirst().contains("已保存"));
            byte[] bytes = f.bytes(); int lookups = f.lookups.get();
            f.registrations.clear(); f.providerEnabled = false;
            f.player = f.newPlayer(REVIEWER); f.onlinePlayers.put(REVIEWER, f.player);
            assertTrue(f.result(receipt).getFirst().contains("不属于当前连接"));
            UUID retry = f.submit(review);
            assertTrue(f.awaitResult(retry).getFirst().contains("已保存"));
            assertEquals(lookups, f.lookups.get()); assertEquals(3, f.queries.get());
            assertArrayEquals(bytes, f.bytes());
        }
    }

    @Test void invalidParametersAreRejectedBeforeProviderLookupOrQueueing() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] bytes = f.bytes(); UUID id = UUID.randomUUID();
            for (String value : List.of("-1", "01", "1.0", "9223372036854775808", "1".repeat(1025))) {
                f.command(f.player, f.request(id, value, "200", "case"));
                assertTrue(f.messages.getLast().contains("参数无效"));
                f.command(f.player, f.request(id, "1", value, "case"));
                assertTrue(f.messages.getLast().contains("参数无效"));
            }
            var shortId = f.request(id, "1", "200", "case"); shortId[1] = "0-0-0-0-1";
            f.command(f.player, shortId); assertTrue(f.messages.getLast().contains("参数无效"));
            f.command(f.player, f.request(id, "1", "200", "x".repeat(257)));
            assertTrue(f.messages.getLast().contains("参数无效"));
            f.command(f.player, f.request(id, "1", "200", "case\ncontrol"));
            assertTrue(f.messages.getLast().contains("参数无效"));
            assertEquals(0, f.lookups.get()); assertArrayEquals(bytes, f.bytes());
        }
    }

    @Test void unauthorizedOfflineOrWrongRegionPlayersCannotSubmitOrReceive() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var args = f.request(UUID.randomUUID(), "1", "200", "case");
            f.allowed = false; f.command(f.player, args);
            f.allowed = true; f.online = false; f.command(f.player, args);
            f.online = true; f.controller.handle(f.player, args);
            f.enabled = false; f.command(f.player, args);
            assertEquals(0, f.lookups.get()); assertTrue(f.messages.isEmpty());
        }
    }

    @Test void permissionCallbackReplacingConnectionCannotAdmitRequest() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            f.onPermission = () -> f.onlinePlayers.put(REVIEWER, f.newPlayer(REVIEWER));
            f.command(f.player, f.request(UUID.randomUUID(), "1", "200", "case"));
            assertTrue(f.messages.isEmpty()); assertEquals(0, f.lookups.get());
        }
    }

    @Test void consoleAndCompletionCannotQueryStorageOrRevealIdentifiers() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var console = SettlementReviewEntryFixture.proxy(CommandSender.class, (method, args) -> {
                assertEquals("sendMessage", method); return null;
            });
            f.controller.handle(console, f.request(UUID.randomUUID(), "1", "200", "case"));
            assertTrue(f.controller.complete(console, new String[]{""}).isEmpty());
            assertEquals(List.of("review-status", "reconcile", "reconcile-result", "reconcile-cancel"),
                    f.onRegion(() -> f.controller.complete(f.player, new String[]{""})));
            assertTrue(f.onRegion(() -> f.controller.complete(f.player, new String[]{"reconcile", ""})).isEmpty());
            f.allowed = false;
            assertTrue(f.onRegion(() -> f.controller.complete(f.player, new String[]{""})).isEmpty());
            assertEquals(0, f.lookups.get());
        }
    }

    @Test void providerReplacementDuringQueryLeavesOriginalFileUntouched() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] bytes = f.bytes();
            f.onQuery = () -> { f.registrations.clear(); f.registrations.add(f.registration(f.port)); };
            UUID receipt = f.submit(UUID.randomUUID());
            assertTrue(f.awaitResult(receipt).getFirst().contains("未确认完成"));
            assertEquals(1, f.queries.get()); assertArrayEquals(bytes, f.bytes());
            assertTrue(f.store.reviews(ID).isEmpty());
        }
    }

    @Test void permissionWithdrawalDuringQueryPreventsCommitAndOutputUntilRegranted() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] bytes = f.bytes(); var queried = new CountDownLatch(1);
            f.onQuery = () -> { f.allowed = false; queried.countDown(); };
            UUID receipt = f.submit(UUID.randomUUID()); assertTrue(queried.await(5, TimeUnit.SECONDS));
            assertTrue(f.result(receipt).isEmpty());
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            f.allowed = true;
            assertTrue(f.result(receipt).getFirst().contains("未确认完成"));
            assertArrayEquals(bytes, f.bytes());
        }
    }

    @Test void perLineAuthorizationStopsResponseWithoutRepeatingCommittedWork() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID receipt = f.submit(UUID.randomUUID()); f.awaitResult(receipt);
            byte[] bytes = f.bytes();
            f.onSend = () -> f.allowed = false;
            assertEquals(1, f.result(receipt).size());
            f.onSend = () -> { }; f.allowed = true;
            assertEquals(3, f.result(receipt).size()); assertEquals(3, f.queries.get());
            assertArrayEquals(bytes, f.bytes());
        }
    }

    @Test void completedReceiptsExpireIndividuallyAndPollingDoesNotReleaseQuota() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID review = UUID.randomUUID(); UUID first = f.submit(review); f.awaitResult(first);
            f.clock.set(Duration.ofSeconds(30).toNanos());
            for (int i = 1; i < 8; i++) f.awaitResult(f.submit(review));
            f.command(f.player, f.request(review, "1", "200", "case-entry"));
            assertTrue(f.messages.getLast().contains("最多 8"));
            assertEquals(3, f.result(first).size());
            f.clock.set(Duration.ofSeconds(60).toNanos());
            assertTrue(f.result(first).getFirst().contains("已过期"));
            f.awaitResult(f.submit(review));
            f.command(f.player, f.request(review, "1", "200", "case-entry"));
            assertTrue(f.messages.getLast().contains("最多 8")); assertEquals(3, f.queries.get());
        }
    }

    @Test void reconnectDoesNotResetQuotaAndAnotherPlayerCannotReadResults() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID review = UUID.randomUUID(), receipt = f.submit(review); f.awaitResult(receipt);
            for (int i = 1; i < 8; i++) f.awaitResult(f.submit(review));
            f.player = f.newPlayer(REVIEWER); f.onlinePlayers.put(REVIEWER, f.player);
            f.command(f.player, f.request(review, "1", "200", "case-entry"));
            assertTrue(f.messages.getLast().contains("最多 8"));
            assertTrue(f.result(receipt).getFirst().contains("不属于当前连接"));
            var otherId = UUID.randomUUID(); var other = f.newPlayer(otherId); f.onlinePlayers.put(otherId, other);
            f.command(other, "reconcile-result", receipt.toString());
            assertTrue(f.messages.getLast().contains("不属于当前连接"));
        }
    }

    @Test void hungQueryRetainsCapacityPastRetentionAndCloseRetainsDirectoryLease() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] bytes = f.bytes(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); awaitIgnoringInterrupt(release); };
            try {
                UUID review = UUID.randomUUID(); f.submit(review); assertTrue(entered.await(5, TimeUnit.SECONDS));
                for (int i = 1; i < 8; i++) f.submit(review);
                f.clock.set(Duration.ofHours(1).toNanos());
                f.command(f.player, f.request(review, "1", "200", "case-entry"));
                assertTrue(f.messages.getLast().contains("最多 8"));
                assertFalse(f.service.shutdown(Duration.ZERO, Duration.ofMillis(20)).complete());
                assertFalse(f.controller.isStopped());
                assertThrows(java.io.IOException.class, () -> SettlementReviewController.open(f.plugin, directory,
                        new SettlementReviewController.Settings(true, "FixtureEconomy")));
            } finally { release.countDown(); }
            assertTrue(f.service.shutdown(Duration.ofSeconds(2), Duration.ZERO).complete());
            f.controller.close(); assertTrue(f.controller.isStopped());
            assertArrayEquals(bytes, f.bytes());
            try (var reopened = SettlementReviewController.open(f.plugin, directory, new SettlementReviewController.Settings(true, "FixtureEconomy"))) {
                assertFalse(reopened.isStopped());
            }
        }
    }

    @Test void explicitIndependentReviewerCannotSupplyTradeParticipantOrOutcome() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] bytes = f.bytes(); var buyer = f.newPlayer(BUYER); f.onlinePlayers.put(BUYER, buyer);
            UUID receipt = f.submit(buyer, f.request(UUID.randomUUID(), "1", "200", "force-success"));
            assertTrue(f.awaitResult(buyer, receipt).getFirst().contains("未确认完成"));
            assertEquals(0, f.queries.get()); assertArrayEquals(bytes, f.bytes());
        }
    }

    @Test void globalCapacityCountsAllPlayersAndExistingResultsRemainReadable() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID first = f.submit(UUID.randomUUID()); f.awaitResult(first);
            for (int playerIndex = 0; playerIndex < 4; playerIndex++) {
                UUID owner = playerIndex == 0 ? REVIEWER : UUID.randomUUID();
                var actor = playerIndex == 0 ? f.player : f.newPlayer(owner);
                f.onlinePlayers.put(owner, actor);
                for (int i = playerIndex == 0 ? 1 : 0; i < 8; i++) {
                    UUID receipt = f.submit(actor, f.request(UUID.randomUUID(), "1", "200", "case-entry"));
                    f.awaitResult(actor, receipt);
                }
            }
            UUID otherId = UUID.randomUUID(); var other = f.newPlayer(otherId); f.onlinePlayers.put(otherId, other);
            f.command(other, f.request(UUID.randomUUID(), "1", "200", "case-entry"));
            assertTrue(f.messages.getLast().contains("请求/结果已满"));
            assertEquals(3, f.result(first).size()); assertEquals(3, f.queries.get());
        }
    }

    @Test void schemaLegacyMissingBindingRejectsBeforeAnyExternalQuery() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory.resolve("bound"), true)) {
            Path legacyPath = directory.resolve("legacy"); var legacy = new FileSettlementSagaRepository(legacyPath);
            seed(legacy, false, 0); var initial = initial();
            legacy.replace(new dev.stargenesis.integrations.SettlementSaga(1, initial.request(), initial.permit(),
                    dev.stargenesis.integrations.SettlementSaga.State.MANUAL_REVIEW, 1, "EXTERNAL_OUTCOME_UNKNOWN"), 0);
            byte[] original = Files.readAllBytes(legacyPath.resolve(ID + ".settlement.json"));
            try (var service = PlayerSettlementReviewService.openWithPorts(f.plugin, legacyPath,
                    () -> new RegisteredSettlementReviewPort(f.plugin, "FixtureEconomy"), 2, Duration.ofSeconds(2))) {
                var request = new dev.stargenesis.integrations.SettlementReviewRequest(UUID.randomUUID(), ID, REVIEWER, 1, "legacy");
                var submitted = f.onRegion(() -> service.submit(f.player, request, 200));
                assertThrows(java.util.concurrent.ExecutionException.class, () -> submitted.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals(0, f.queries.get()); assertArrayEquals(original, Files.readAllBytes(legacyPath.resolve(ID + ".settlement.json")));
            }
        }
    }

    @Test void persistedRevisionAndClockAreCheckedBeforeNewProviderQueries() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            f.observation = IdempotentSettlementPort.Observation.UNKNOWN;
            UUID review = UUID.randomUUID(); f.awaitResult(f.submit(review));
            assertEquals(2, f.store.load(ID).orElseThrow().revision());
            byte[] bytes = f.bytes();
            UUID stale = f.submit(UUID.randomUUID()); assertTrue(f.awaitResult(stale).getFirst().contains("未确认完成"));
            UUID backwards = f.submit(f.player, f.request(UUID.randomUUID(), "2", "199", "clock"));
            assertTrue(f.awaitResult(backwards).getFirst().contains("未确认完成"));
            assertEquals(3, f.queries.get()); assertArrayEquals(bytes, f.bytes());
            UUID next = f.submit(f.player, f.request(UUID.randomUUID(), "2", "201", "clock"));
            assertTrue(f.awaitResult(next).getFirst().contains("已保存")); assertEquals(6, f.queries.get());
        }
    }

    @Test void retiredSchedulerAndStorageErrorsReturnBoundedMessagesWithoutPaths() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] original = f.bytes(); f.retireScheduler = true;
            UUID retired = f.submit(UUID.randomUUID());
            assertTrue(f.awaitResult(retired).getFirst().contains("未确认完成"));
            assertArrayEquals(original, f.bytes()); assertEquals(0, f.queries.get());
            f.retireScheduler = false;
            Files.writeString(directory.resolve(ID + ".settlement.json"), "corrupt-secret-path=/private/data");
            UUID broken = f.submit(UUID.randomUUID());
            List<String> result = f.awaitResult(broken);
            assertEquals(1, result.size()); assertFalse(result.getFirst().contains("private"));
            assertFalse(result.getFirst().contains(directory.toString())); assertEquals(0, f.queries.get());
        }
    }

    @Test void sendFailureRetainsCommittedResultForExplicitRetry() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID receipt = f.submit(UUID.randomUUID()); f.awaitResult(receipt); byte[] bytes = f.bytes();
            f.onSend = () -> { throw new IllegalStateException("sender unavailable"); };
            assertEquals(1, f.result(receipt).size());
            f.onSend = () -> { };
            assertEquals(3, f.result(receipt).size()); assertArrayEquals(bytes, f.bytes()); assertEquals(3, f.queries.get());
        }
    }

    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            while (true) try { if (!latch.await(10, TimeUnit.SECONDS)) fail("Fixture timed out"); return; }
            catch (InterruptedException ignored) { interrupted = true; }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
}
