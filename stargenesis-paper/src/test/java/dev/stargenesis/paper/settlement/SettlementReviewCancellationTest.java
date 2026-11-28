package dev.stargenesis.paper.settlement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementReviewCancellationTest {
    @TempDir Path directory;

    @Test void queuedRetryExpiresAtStartDeadlineInsteadOfReturningSavedSuccess() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered);
                queued = f.submit(review);
                f.clock.set(Duration.ofSeconds(30).toNanos());
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("未确认完成"));
            assertEquals(3, f.queries.get()); assertEquals(1, f.store.reviews(ID).size());
        }
    }

    @Test void commandCancelsQueuedRetryInsteadOfReturningSavedSuccess() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered);
                queued = f.submit(review);
                f.command(f.player, "reconcile-cancel", queued.toString());
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("未确认完成"));
            assertEquals(3, f.queries.get()); assertEquals(1, f.store.reviews(ID).size());
        }
    }

    @Test void queuedRetryCanStartOneNanosecondBeforeDeadline() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered);
                queued = f.submit(review);
                f.clock.set(Duration.ofSeconds(30).toNanos() - 1);
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("已保存"));
            assertEquals(3, f.queries.get()); assertEquals(1, f.store.reviews(ID).size());
        }
    }

    @Test void startedReviewCanFinishAfterTheStartDeadlineWithoutPolling() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            f.onQuery = () -> f.clock.set(Duration.ofHours(1).toNanos());
            UUID receipt = f.submit(UUID.randomUUID());
            assertTrue(f.awaitResult(receipt).getFirst().contains("已保存"));
            assertEquals(3, f.queries.get()); assertEquals(1, f.store.reviews(ID).size());
        }
    }

    @Test void runningQueryCancellationWaitsForExitAndPreservesOriginalDocument() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            byte[] original = f.bytes();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID receipt = f.submit(UUID.randomUUID());
            try {
                await(entered);
                f.command(f.player, "reconcile-cancel", receipt.toString());
                assertTrue(f.messages.getLast().contains("已请求取消"));
                assertTrue(f.result(receipt).getFirst().contains("处理中"));
                f.command(f.player, "reconcile-cancel", receipt.toString());
                assertTrue(f.result(receipt).getFirst().contains("处理中"));
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(receipt).getFirst().contains("未确认完成"));
            assertEquals(1, f.queries.get()); assertTrue(f.store.reviews(ID).isEmpty());
            assertArrayEquals(original, f.bytes());
        }
    }

    @Test void completedReviewCancellationKeepsItsSavedSuccessAndRetentionDeadline() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            UUID receipt = f.submit(UUID.randomUUID()); List<String> result = f.awaitResult(receipt);
            assertTrue(result.getFirst().contains("已保存")); byte[] original = f.bytes();
            f.clock.set(Duration.ofSeconds(59).toNanos());
            f.command(f.player, "reconcile-cancel", receipt.toString());
            f.command(f.player, "reconcile-cancel", receipt.toString());
            assertEquals(result, f.result(receipt));
            f.clock.set(Duration.ofSeconds(60).toNanos());
            f.command(f.player, "reconcile-cancel", receipt.toString());
            assertTrue(f.messages.getLast().contains("已过期"));
            assertArrayEquals(original, f.bytes()); assertEquals(3, f.queries.get());
        }
    }

    @Test void cancelledQueuedReceiptsKeepQuotaUntilWorkerConsumesThem() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review);
            var cancelled = new ArrayList<UUID>();
            try {
                await(entered);
                for (int i = 1; i < 8; i++) {
                    UUID receipt = f.submit(review); cancelled.add(receipt);
                    f.command(f.player, "reconcile-cancel", receipt.toString());
                    assertTrue(f.result(receipt).getFirst().contains("未确认完成"));
                }
                f.clock.set(Duration.ofMinutes(5).toNanos());
                for (UUID receipt : cancelled) {
                    assertTrue(f.result(receipt).getFirst().contains("未确认完成"));
                    f.command(f.player, "reconcile-cancel", receipt.toString());
                }
                f.command(f.player, f.request(review, "1", "200", "case-entry"));
                assertTrue(f.messages.getLast().contains("最多 8"));
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            // A successful later worker job proves every cancelled runnable ahead of it was consumed.
            var request = new dev.stargenesis.integrations.SettlementReviewRequest(review, ID, REVIEWER, 1, "case-entry");
            var after = f.onRegion(() -> f.service.submit(f.player, request, 200));
            after.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            for (UUID receipt : cancelled) assertTrue(f.result(receipt).getFirst().contains("已过期"));
            assertTrue(f.awaitResult(f.submit(review)).getFirst().contains("已保存"));
            assertEquals(3, f.queries.get()); assertEquals(1, f.store.reviews(ID).size());
        }
    }

    @Test void otherPlayerAndReplacementConnectionCannotCancelOriginalReceipt() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered); queued = f.submit(review);
                UUID otherId = UUID.randomUUID(); var other = f.newPlayer(otherId); f.onlinePlayers.put(otherId, other);
                f.command(other, "reconcile-cancel", queued.toString()); String unknown = f.messages.getLast();
                assertTrue(unknown.contains("不属于当前连接"));
                f.command(other, "reconcile-cancel", UUID.randomUUID().toString());
                assertEquals(unknown, f.messages.getLast());
                var replacement = f.newPlayer(REVIEWER); f.onlinePlayers.put(REVIEWER, replacement);
                f.command(replacement, "reconcile-cancel", queued.toString());
                assertEquals(unknown, f.messages.getLast());
                f.onlinePlayers.put(REVIEWER, f.player);
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("已保存"));
            assertEquals(3, f.queries.get());
        }
    }

    @Test void unauthorizedOfflineAndWrongRegionCancellationCannotAffectQueuedWork() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered); queued = f.submit(review); int messages = f.messages.size();
                f.allowed = false; f.command(f.player, "reconcile-cancel", queued.toString());
                f.allowed = true; f.online = false; f.command(f.player, "reconcile-cancel", queued.toString());
                f.online = true; f.controller.handle(f.player, new String[]{"reconcile-cancel", queued.toString()});
                f.enabled = false; f.command(f.player, "reconcile-cancel", queued.toString()); f.enabled = true;
                assertEquals(messages, f.messages.size());
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("已保存"));
            assertEquals(3, f.queries.get());
        }
    }

    @Test void cancellationPermissionCallbackReplacingConnectionFailsClosed() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered); queued = f.submit(review); int messages = f.messages.size();
                f.onPermission = () -> f.onlinePlayers.put(REVIEWER, f.newPlayer(REVIEWER));
                f.command(f.player, "reconcile-cancel", queued.toString());
                assertEquals(messages, f.messages.size());
                f.onPermission = () -> { }; f.onlinePlayers.put(REVIEWER, f.player);
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("已保存"));
        }
    }

    @Test void malformedCancellationCannotCancelQueuedWork() throws Exception {
        try (var f = new SettlementReviewEntryFixture(directory, true)) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            f.onQuery = () -> { entered.countDown(); await(release); };
            UUID review = UUID.randomUUID(), first = f.submit(review), queued;
            try {
                await(entered); queued = f.submit(review);
                for (String id : List.of("0-0-0-0-1", "bad", "a".repeat(1025))) {
                    f.command(f.player, "reconcile-cancel", id);
                    assertTrue(f.messages.getLast().contains("参数无效"));
                }
                f.command(f.player, "reconcile-cancel", queued.toString(), "extra");
                assertTrue(f.messages.getLast().contains("<receipt-uuid>"));
                assertTrue(SettlementReviewController.handles(new String[]{"RECONCILE-CANCEL"}));
            } finally { release.countDown(); }
            assertTrue(f.awaitResult(first).getFirst().contains("已保存"));
            assertTrue(f.awaitResult(queued).getFirst().contains("已保存"));
        }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS), "Test barrier timed out"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
    }
}
