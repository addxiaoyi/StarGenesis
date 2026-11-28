package dev.stargenesis.paper.design;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static dev.stargenesis.paper.design.DesignCommandFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class PublisherTrustControllerTest {
    @TempDir Path root;
    private final Sender sender = new Sender();

    @Test void defaultListIsBoundedToEightEntries() throws Exception {
        var controller = new PublisherTrustController(publishers(root, 19));
        controller.handle(sender.console, new String[]{});
        assertEquals(8, sender.messages.stream().filter(line -> line.startsWith("TRUSTED ")).count());
        assertTrue(sender.messages.size() <= 10);
    }

    @Test void revocationDuringReadSuppressesTheWholeResponse() throws Exception {
        var access = new TrustAccess(publishers(root, 2));
        access.afterRead = () -> sender.publishers = false;
        new PublisherTrustController(access).handle(sender.console, new String[]{"list"});
        assertTrue(sender.messages.isEmpty());
        assertEquals(1, access.lists);
    }

    @Test void revocationAfterFirstLineStopsAllRemainingOutput() throws Exception {
        var controller = new PublisherTrustController(publishers(root, 2));
        sender.afterMessage = () -> sender.publishers = false;
        controller.handle(sender.console, new String[]{"list"});
        assertEquals(1, sender.messages.size());
    }

    @Test void allPagesShowMixedTrustStatesInStableOrderWithoutChangingRecords() throws Exception {
        var store = publishers(root, 19);
        store.revoke("key-03", "retired three");
        store.revoke("key-18", "retired eighteen");
        var before = savedData(root);
        var access = new TrustAccess(store);
        var controller = new PublisherTrustController(access);
        var seen = new ArrayList<String>();
        for (int page = 1; page <= 3; page++) {
            sender.messages.clear();
            controller.handle(sender.console, new String[]{"LIST", Integer.toString(page)});
            assertTrue(sender.messages.getFirst().contains("page=" + page + "/3"));
            var rows = sender.messages.stream().filter(line -> line.startsWith("TRUSTED ") || line.startsWith("REVOKED ")).toList();
            assertEquals(page == 3 ? 3 : 8, rows.size());
            seen.addAll(rows.stream().map(line -> line.split(" ")[1]).toList());
            assertEquals(page < 3, sender.messages.getLast().contains("下一页"));
            assertTrue(sender.messages.size() <= 10);
        }
        assertEquals(java.util.stream.IntStream.range(0, 19).mapToObj(i -> String.format("key-%02d", i)).toList(), seen);
        assertTrue(sender.messages.stream().anyMatch(line -> line.startsWith("REVOKED key-18 ") && line.endsWith("reason=retired eighteen")));
        assertEquals(3, access.lists);
        assertEquals(before, savedData(root));
    }

    @Test void invalidPageSyntaxAndExtraArgumentsDoNotReadStorage() throws Exception {
        var access = new TrustAccess(null);
        var controller = new PublisherTrustController(access);
        for (String page : List.of("0", "-1", "01", "+1", "1.0", "517", "999999999999", " 1", "", "1\n"))
            assertTrue(controller.handle(sender.console, new String[]{"list", page}));
        controller.handle(sender.console, new String[]{"list", "1", "extra"});
        assertEquals(0, access.calls());
    }

    @Test void emptyAndOutOfRangePagesAreClear() throws Exception {
        var controller = new PublisherTrustController(new PublisherKeyStore(root.resolve("trusted-publishers")));
        controller.handle(sender.console, new String[]{});
        assertTrue(sender.messages.getLast().contains("page=1/1"));
        controller.handle(sender.console, new String[]{"list", "2"});
        assertTrue(sender.messages.getLast().contains("页码超出范围"));
    }

    @Test void legacyActiveKeysBeyondFullRevocationHistoryRemainReachableOnLastPage() {
        var access = new TrustAccess(null) {
            @Override public List<PublisherKeyStore.PublisherEntry> listEntries() {
                lists++;
                return java.util.stream.IntStream.range(0, PublisherKeyStore.MAX_REVOKED_KEYS + PublisherKeyStore.MAX_KEYS)
                        .mapToObj(i -> new PublisherKeyStore.PublisherEntry("key-" + i, i >= 4096, "0".repeat(64),
                                "2026-11-28T00:00:00Z", "fixture")).toList();
            }
        };
        new PublisherTrustController(access).handle(sender.console, new String[]{"list", "516"});
        assertTrue(sender.messages.getFirst().contains("total=4128 · page=516/516"));
        assertEquals(9, sender.messages.size());
        assertTrue(sender.messages.get(1).startsWith("TRUSTED key-4120 "));
        assertTrue(sender.messages.getLast().startsWith("TRUSTED key-4127 "));
        assertEquals(1, access.lists);
    }

    @Test void missingPermissionBlocksEveryReadAndMutation() {
        var access = new TrustAccess(null);
        var controller = new PublisherTrustController(access);
        sender.publishers = false;
        for (var args : List.of(new String[]{}, new String[]{"list", "1"},
                new String[]{"add", "key", "file"}, new String[]{"revoke", "key", "reason"}, new String[]{"help"}))
            assertTrue(controller.handle(sender.console, args));
        assertEquals(0, access.calls());
        assertEquals(5, sender.messages.size());
        assertTrue(sender.messages.stream().allMatch(line -> line.contains("permission denied")));
    }

    @Test void completionRechecksPermissionAndNeverEnumeratesStoredIdentifiers() {
        var access = new TrustAccess(null);
        var controller = new PublisherTrustController(access);
        assertEquals(List.of("revoke"), controller.complete(sender.console, new String[]{"RE"}));
        assertEquals(8, controller.complete(sender.console, new String[]{"list", ""}).size());
        assertTrue(controller.complete(sender.console, new String[]{"revoke", ""}).isEmpty());
        assertTrue(controller.complete(sender.console, new String[]{"add", ""}).isEmpty());
        sender.publishers = false;
        assertTrue(controller.complete(sender.console, new String[]{""}).isEmpty());
        sender.failPermission = true;
        assertTrue(controller.complete(sender.console, new String[]{"list", ""}).isEmpty());
        assertEquals(0, access.calls());
    }

    @Test void brokenPermissionOrDenialDeliveryDoesNotEscapeOrAccessStorage() {
        var access = new TrustAccess(null);
        sender.failPermission = true;
        sender.failSend = true;
        assertTrue(new PublisherTrustController(access).handle(sender.console, new String[]{"add", "key", "file"}));
        assertEquals(0, access.calls());
        assertEquals(1, sender.sendCalls);
    }

    @Test void brokenPermissionAfterHeaderSuppressesTheRemainingPage() throws Exception {
        sender.afterMessage = () -> sender.failPermission = true;
        assertTrue(new PublisherTrustController(publishers(root, 2)).handle(sender.console, new String[]{"list"}));
        assertEquals(1, sender.messages.size());
    }

    @Test void failedDeliveryAfterAddingKeyDoesNotRepeatTheMutation() throws Exception {
        var store = new PublisherKeyStore(root.resolve("trusted-publishers"));
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.writeString(root.resolve("publisher-inbox/new.pub"), pem(keys));
        var access = new TrustAccess(store);
        var controller = new PublisherTrustController(access);
        sender.failSend = true;
        assertTrue(controller.handle(sender.console, new String[]{"add", "new-key", "new"}));
        assertEquals(1, access.adds);
        assertEquals(1, sender.sendCalls);
        assertTrue(store.loadAll().containsKey("new-key"));
        var before = savedData(root);
        sender.failSend = false;
        controller.handle(sender.console, new String[]{"add", "new-key", "new"});
        assertTrue(sender.messages.getLast().startsWith("Publisher trust root active new-key "));
        assertEquals(before, savedData(root));
    }

    @Test void revocationCommittedBeforePermissionLossRetainsEvidenceAndSuppressesReceipt() throws Exception {
        publishers(root, 1);
        var store = new PublisherKeyStore(root.resolve("trusted-publishers"), (path, bytes) -> {
            PublisherKeyStore.writeNewAtomic(path, bytes);
            sender.publishers = false;
        });
        assertTrue(new PublisherTrustController(store).handle(sender.console, new String[]{"revoke", "key-00", "planned", "rotation"}));
        assertTrue(sender.messages.isEmpty());
        var entry = new PublisherKeyStore(root.resolve("trusted-publishers")).listEntries().getFirst();
        assertFalse(entry.trusted());
        assertEquals("planned rotation", entry.reason());
        var before = savedData(root);
        sender.publishers = true;
        new PublisherTrustController(root).handle(sender.console, new String[]{"revoke", "key-00", "retry"});
        assertEquals(before, savedData(root));
    }

    @Test void readErrorsDoNotExposeStoragePathsOrParserContent() {
        var access = new TrustAccess(null);
        access.failure = new IOException("C:/private/secret-key-data §c\nparser context");
        assertTrue(new PublisherTrustController(access).handle(sender.console, new String[]{"list"}));
        assertEquals(1, sender.messages.size());
        assertFalse(sender.messages.getFirst().contains("private"));
        assertFalse(sender.messages.getFirst().contains("parser"));
        safeLines(sender.messages);
    }

    @Test void permissionLossWhileReadFailsSuppressesTheErrorResponse() {
        var access = new TrustAccess(null) {
            @Override public List<PublisherKeyStore.PublisherEntry> listEntries() throws IOException {
                sender.publishers = false; throw new IOException("private storage failure");
            }
        };
        assertTrue(new PublisherTrustController(access).handle(sender.console, new String[]{"list"}));
        assertTrue(sender.messages.isEmpty());
    }

    @Test void storedRevocationReasonCannotInjectChatFormatting() throws Exception {
        var store = publishers(root, 1);
        store.revoke("key-00", "§c\u202e\u2028\u2029" + "界".repeat(240));
        var before = savedData(root);
        new PublisherTrustController(root).handle(sender.console, new String[]{"list"});
        safeLines(sender.messages);
        assertTrue(sender.messages.stream().anyMatch(line -> line.startsWith("REVOKED key-00 ")));
        assertEquals(before, savedData(root));
    }

    @Test void migrationRequiresPermissionAndExactSyntaxBeforeAnyStorageAccess() {
        var access = new TrustAccess(null);
        var controller = new PublisherTrustController(access);
        controller.handle(sender.console, new String[]{"migrate-history", "extra"});
        assertEquals(0, access.calls());
        assertEquals(List.of("migrate-history"), controller.complete(sender.console, new String[]{"MIG"}));
        assertEquals(0, access.calls());
        sender.publishers = false;
        controller.handle(sender.console, new String[]{"migrate-history"});
        assertTrue(sender.messages.getLast().contains("permission denied"));
        assertTrue(controller.complete(sender.console, new String[]{"mig"}).isEmpty());
        assertEquals(0, access.calls());
    }

    @Test void successfulMigrationResponseRespectsCurrentPermissionAndDoesNotRepeatTheOperation() {
        var access = new TrustAccess(null) {
            @Override public PublisherKeyStore.HistoryCapacity migrateLegacyHistory() {
                migrations++;
                sender.publishers = false;
                return new PublisherKeyStore.HistoryCapacity(true, 4128, 32);
            }
        };
        new PublisherTrustController(access).handle(sender.console, new String[]{"migrate-history"});
        assertEquals(1, access.migrations);
        assertTrue(sender.messages.isEmpty());
    }

    @Test void migrationFailureUsesBoundedErrorWithoutExposingStorageDetails() {
        var access = new TrustAccess(null);
        access.failure = new IOException("C:/private/history-reserve.v2.json parser contents");
        new PublisherTrustController(access).handle(sender.console, new String[]{"migrate-history"});
        assertEquals(1, access.migrations);
        assertEquals(1, sender.messages.size());
        assertFalse(sender.messages.getFirst().contains("private"));
        assertFalse(sender.messages.getFirst().contains("parser"));
        safeLines(sender.messages);
    }
}
