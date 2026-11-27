package dev.stargenesis.paper.settlement;

import dev.stargenesis.integrations.*;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementDiagnosticsControllerTest {
    @TempDir Path directory;
    private final List<String> messages = new ArrayList<>();
    private boolean allowed = true;
    private Runnable afterMessage = () -> { };
    private final CommandSender sender = (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
            new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                case "hasPermission" -> { assertEquals(SettlementDiagnosticsController.PERMISSION, args[0]); yield allowed; }
                case "sendMessage" -> { messages.add((String) args[0]); afterMessage.run(); yield null; }
                default -> throw new AssertionError("Unexpected sender operation: " + method.getName());
            });

    @Test void permissionDenialPrecedesEveryReadAndCompletion() {
        var controller = new SettlementDiagnosticsController(id -> { fail("Unauthorized storage access"); return Optional.empty(); });
        allowed = false;
        for (var args : List.of(new String[]{"status"}, new String[]{"inspect", ID.toString()},
                new String[]{"reviews", ID.toString()}, new String[]{"review", ID.toString(), new UUID(1, 0).toString()}, new String[]{}))
            assertTrue(controller.handle(sender, args));
        assertTrue(controller.complete(sender, new String[]{""}).isEmpty());
        assertTrue(controller.complete(sender, new String[]{"reviews", ID.toString(), ""}).isEmpty());
        assertEquals(5, messages.size());
        assertTrue(messages.stream().allMatch(value -> value.contains("permission denied")));
    }

    @Test void malformedIdsPagesAndMutationRequestsNeverReadRecords() {
        var controller = new SettlementDiagnosticsController(id -> { fail("Invalid command touched storage"); return Optional.empty(); });
        for (var args : List.of(new String[]{"inspect"}, new String[]{"inspect", "1-1-1-1-1"},
                new String[]{"inspect", "../secret"}, new String[]{"inspect", ID + " "},
                new String[]{"inspect", ID.toString(), "extra"}, new String[]{"reviews", ID.toString(), "0"},
                new String[]{"reviews", ID.toString(), "5"}, new String[]{"reviews", ID.toString(), "01"},
                new String[]{"review", ID.toString(), "bad"}, new String[]{"approve", ID.toString()},
                new String[]{"refund", ID.toString()}, new String[]{"migrate", ID.toString()}))
            assertTrue(controller.handle(sender, args));
        assertEquals(12, messages.size());
    }

    @Test void statusAndUsageDoNotQueryStorageOrClaimThatTradingIsEnabled() {
        var controller = new SettlementDiagnosticsController(id -> { fail("Status touched storage"); return Optional.empty(); });
        controller.handle(sender, new String[]{"status"});
        controller.handle(sender, new String[]{});
        assertTrue(messages.getFirst().contains("入口已关闭"));
        assertTrue(messages.getLast().contains("inspect <saga-uuid>"));
    }

    @Test void inspectionShowsRecordedBindingsAndPreservesAllFiles() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 1);
        byte[] before = Files.readAllBytes(file());
        var calls = new AtomicInteger();
        var controller = new SettlementDiagnosticsController(id -> { calls.incrementAndGet(); return store.inspect(id); });
        controller.handle(sender, new String[]{"INSPECT", ID.toString().toUpperCase(java.util.Locale.ROOT)});
        assertEquals(1, calls.get());
        assertTrue(messages.getFirst().contains("revision=2"));
        assertTrue(messages.stream().anyMatch(value -> value.contains("credits=25 item=test:ore count=3")));
        assertTrue(messages.stream().anyMatch(value -> value.contains("绑定=RECORDED")));
        assertTrue(messages.stream().anyMatch(value -> value.contains("fixture:credits-history")));
        assertTrue(messages.getFirst().contains("未查询外部资产"));
        assertFalse(String.join("\n", messages).contains("private-permit-evidence"));
        assertEquals(8, messages.size());
        assertArrayEquals(before, Files.readAllBytes(file()));
        try (var files = Files.list(directory)) { assertEquals(2, files.count()); }
    }

    @Test void legacyInspectionReportsUnboundInsteadOfInferringCurrentAuthority() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 1);
        var controller = new SettlementDiagnosticsController(store::inspect);
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        assertTrue(messages.getLast().contains("UNBOUND_LEGACY"));
        assertFalse(String.join("\n", messages).contains("fixture:credits"));
        assertTrue(store.authorityBinding(ID).isEmpty());
    }

    @Test void allSixteenReviewsArePagedInOrderAndSingleReviewShowsStoredObservations() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 16);
        byte[] before = Files.readAllBytes(file());
        var controller = new SettlementDiagnosticsController(store::inspect);
        for (int page = 1; page <= 4; page++) {
            messages.clear();
            controller.handle(sender, new String[]{"reviews", ID.toString(), Integer.toString(page)});
            assertEquals(5, messages.size());
            assertTrue(messages.getFirst().contains("page=" + page + "/4"));
            for (int row = 1; row <= 4; row++) assertTrue(messages.get(row).endsWith("case=case-" + ((page - 1) * 4 + row - 1)));
        }
        messages.clear();
        controller.handle(sender, new String[]{"review", ID.toString(), new UUID(1, 15).toString()});
        assertEquals(9, messages.size());
        assertTrue(messages.stream().anyMatch(value -> value.contains("before=MANUAL_REVIEW@16 after=MANUAL_REVIEW@17")));
        assertTrue(messages.contains("recorded PAYMENT=UNKNOWN"));
        assertTrue(messages.contains("recorded DELIVERY=UNKNOWN"));
        assertTrue(messages.contains("recorded COMPENSATION=UNKNOWN"));
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void missingCasesEmptyHistoryAndOutOfRangePagesHaveDistinctResults() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        var controller = new SettlementDiagnosticsController(store::inspect);
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        assertTrue(messages.getLast().contains("未找到结算记录"));
        seed(store, true, 0);
        controller.handle(sender, new String[]{"reviews", ID.toString()});
        assertTrue(messages.getLast().contains("reviews=0 page=1/1"));
        controller.handle(sender, new String[]{"reviews", ID.toString(), "2"});
        assertTrue(messages.getLast().contains("页码超出范围"));
        controller.handle(sender, new String[]{"review", ID.toString(), new UUID(1, 0).toString()});
        assertTrue(messages.getLast().contains("该结算中未找到审核记录"));
    }

    @Test void permissionIsRecheckedOnEveryCommandAndTabRequest() {
        var calls = new AtomicInteger();
        var controller = new SettlementDiagnosticsController(id -> { calls.incrementAndGet(); return Optional.empty(); });
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        allowed = false;
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        assertTrue(controller.complete(sender, new String[]{""}).isEmpty());
        assertEquals(1, calls.get());
        assertTrue(messages.getLast().contains("permission denied"));
    }

    @Test void permissionRevokedWhileReadingDoesNotDiscloseTheRecord() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 1);
        var controller = new SettlementDiagnosticsController(id -> { allowed = false; return store.inspect(id); });
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        assertTrue(messages.isEmpty(), "A withdrawn permission must suppress the completed query");
    }

    @Test void permissionRevokedByOneResponseLineStopsRemainingLines() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 1);
        var controller = new SettlementDiagnosticsController(store::inspect);
        afterMessage = () -> allowed = false;
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        assertEquals(1, messages.size(), "No subsequent record fields after permission revocation");
    }

    @Test void completionUsesNoStoredIdentifiersOrDiskReads() {
        var controller = new SettlementDiagnosticsController(id -> { fail("Tab completion touched storage"); return Optional.empty(); });
        assertEquals(List.of("reviews", "review"), controller.complete(sender, new String[]{"RE"}));
        assertTrue(controller.complete(sender, new String[]{"inspect", ""}).isEmpty());
        assertTrue(controller.complete(sender, new String[]{"review", ID.toString(), ""}).isEmpty());
        assertEquals(List.of("1", "2", "3", "4"), controller.complete(sender, new String[]{"reviews", ID.toString(), ""}));
        assertTrue(controller.complete(sender, new String[]{"reviews", "1-1-1-1-1", ""}).isEmpty());
    }

    @Test void failedOrMisidentifiedInspectionsDoNotLeakPathsOrPartialFinancialData() throws Exception {
        for (var failure : List.of(new IllegalStateException("C:/private/customer-accounts"),
                new FileSettlementSagaRepository.SagaStorageException("secret parser details"), new NoSuchMethodError("private provider"))) {
            messages.clear();
            var controller = new SettlementDiagnosticsController(id -> {
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw (LinkageError) failure;
            });
            controller.handle(sender, new String[]{"inspect", ID.toString()});
            assertEquals(List.of("结算记录暂不可读或完整性校验失败；本次未更改记录。"), messages);
        }
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 0);
        messages.clear();
        new SettlementDiagnosticsController(id -> store.inspect(ID)).handle(sender, new String[]{"inspect", new UUID(0, 7999).toString()});
        assertEquals(1, messages.size());
        assertFalse(messages.getFirst().contains("credits="));
    }

    @Test void untrustedEvidenceCannotInjectChatFormattingOrUnboundedOutput() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, true, 0);
        var initial = initial();
        var manual = new SettlementSaga(1, initial.request(), initial.permit(), SettlementSaga.State.MANUAL_REVIEW,
                1, "EXTERNAL_OUTCOME_UNKNOWN");
        store.replace(manual, 0);
        var regular = nextReview(manual, List.of(), 0);
        String display = "§c\u202E\u2028" + "界".repeat(210);
        var request = new SettlementReviewRequest(regular.request().reviewId(), ID, REVIEWER, 1, display);
        var noisy = new SettlementReview(1, request, new SettlementReviewAuthorizer.Authorization(display, display),
                "\u001b[31m\n\r\t" + display.repeat(3), regular.logicalTick(), manual, regular.previouslyApplied(), regular.observations(), regular.after());
        store.commitReview(noisy);
        byte[] before = Files.readAllBytes(file());
        var controller = new SettlementDiagnosticsController(store::inspect);
        controller.handle(sender, new String[]{"reviews", ID.toString()});
        controller.handle(sender, new String[]{"review", ID.toString(), request.reviewId().toString()});
        assertTrue(messages.stream().anyMatch(value -> value.contains("…")));
        for (String message : messages) {
            assertTrue(message.codePointCount(0, message.length()) <= 512, message);
            assertFalse(message.codePoints().anyMatch(point -> Character.isISOControl(point)
                    || Character.getType(point) == Character.FORMAT || point == '§' || point == '\u2028'));
        }
        assertArrayEquals(before, Files.readAllBytes(file()));
    }

    @Test void descriptorRestrictsDiagnosticsToOperatorsByDefault() throws Exception {
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input);
            var plugin = new PluginDescriptionFile(input);
            var permission = plugin.getPermissions().stream().filter(value -> value.getName().equals(SettlementDiagnosticsController.PERMISSION)).findFirst().orElseThrow();
            assertEquals(PermissionDefault.OP, permission.getDefault());
            assertTrue(permission.getChildren().isEmpty());
        }
    }

    private Path file() { return directory.resolve(ID + ".settlement.json"); }
}
