package dev.stargenesis.paper.settlement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementControllerTest {
    @TempDir Path directory;

    @Test void enabledStartupRoutesReviewWithoutInspectPermissionAndClosesBothWorkers() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            var commands = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(true, "FixtureEconomy"));
            try {
                assertFalse(commands.isStopped());
                assertEquals(List.of("review-status", "reconcile", "reconcile-result", "reconcile-cancel"),
                        f.onRegion(() -> commands.complete(f.player, new String[]{""})));
                f.onRegion(() -> commands.handle(f.player, new String[]{"review-status"}));
                assertTrue(f.messages.getLast().contains("入口已启用"));
                UUID review = UUID.randomUUID();
                f.onRegion(() -> commands.handle(f.player, f.request(review, "1", "200", "routed")));
                String response = f.messages.getLast(); assertTrue(response.contains("reconcile-result "));
                UUID receipt = UUID.fromString(response.substring(response.lastIndexOf(' ') + 1));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    f.onRegion(() -> commands.handle(f.player, new String[]{"reconcile-result", receipt.toString()}));
                    if (f.messages.getLast().contains("没有执行")) break;
                    Thread.sleep(10);
                }
                assertEquals(review, f.store.reviews(ID).getFirst().request().reviewId());
                assertTrue(f.messages.getLast().contains("没有执行")); assertEquals(3, f.queries.get());
                f.onRegion(() -> commands.handle(f.player, new String[]{"reconcile-cancel", receipt.toString()}));
                assertTrue(f.messages.getLast().contains("已请求取消"));
                assertEquals(3, f.queries.get()); assertEquals(1, f.store.reviews(ID).size());
            } finally { commands.close(); }
            assertTrue(commands.isStopped());
            try (var reopened = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(true, "FixtureEconomy"))) {
                assertFalse(reopened.isStopped());
            }
        }
    }

    @Test void failedReviewStartupReleasesAlreadyOpenedDiagnosticLease() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false)) {
            assertThrows(IllegalArgumentException.class, () -> SettlementController.open(f.plugin, directory,
                    new SettlementReviewController.Settings(true, "StarGenesis")));
            try (var recovered = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(false, ""))) {
                assertFalse(recovered.isStopped());
            }
        }
    }

    @Test void defaultDisabledReviewPreservesDiagnosticRoutingAndSeparatePermissions() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, false);
             var commands = SettlementController.open(f.plugin, directory, new SettlementReviewController.Settings(false, ""))) {
            byte[] original = f.bytes();
            f.inspectAllowed = true; f.allowed = false;
            assertEquals(List.of("status", "inspect", "reviews", "review", "migration"),
                    f.onRegion(() -> commands.complete(f.player, new String[]{""})));
            f.onRegion(() -> commands.handle(f.player, new String[]{"status"}));
            assertTrue(f.messages.getLast().contains("执行入口已关闭"));
            f.onRegion(() -> commands.handle(f.player, new String[]{"migration", ID.toString()}));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (f.messages.size() < 3 && System.nanoTime() < deadline) Thread.sleep(2);
            assertEquals(3, f.messages.size());
            assertTrue(f.messages.getLast().contains("没有已保存的绑定迁移记录"));
            int size = f.messages.size();
            f.onRegion(() -> commands.handle(f.player, f.request(UUID.randomUUID(), "1", "200", "denied")));
            assertEquals(size, f.messages.size());
            f.allowed = true;
            f.onRegion(() -> commands.handle(f.player, f.request(UUID.randomUUID(), "1", "200", "disabled")));
            assertTrue(f.messages.getLast().contains("未启用"));
            f.onRegion(() -> commands.handle(f.player, new String[]{"reconcile-cancel", UUID.randomUUID().toString()}));
            assertTrue(f.messages.getLast().contains("未启用"));
            assertEquals(0, f.lookups.get()); assertArrayEquals(original, f.bytes());
        }
    }
}
