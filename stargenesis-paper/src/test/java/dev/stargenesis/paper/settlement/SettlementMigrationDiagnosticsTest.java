package dev.stargenesis.paper.settlement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.stargenesis.paper.settlement.SettlementDiagnosticFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SettlementMigrationDiagnosticsTest {
    @TempDir Path directory;
    private final List<String> messages = new ArrayList<>();
    private boolean allowed = true;
    private Runnable afterMessage = () -> {};
    private final CommandSender sender = (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
            new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                case "hasPermission" -> { assertEquals(SettlementDiagnosticsController.PERMISSION, args[0]); yield allowed; }
                case "sendMessage" -> { messages.add((String) args[0]); afterMessage.run(); yield null; }
                default -> throw new AssertionError(method.getName());
            });

    @Test void detailReadsOneSnapshotAndDisplaysOriginalMigrationWithoutPermitDisclosure() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 2);
        var audit = migrate(store, "fixture:migration");
        byte[] original = Files.readAllBytes(file());
        var reads = new AtomicInteger();
        var controller = new SettlementDiagnosticsController(id -> { reads.incrementAndGet(); return store.inspect(id); });
        controller.handle(sender, new String[]{"MIGRATION", ID.toString()});
        assertEquals(1, reads.get());
        assertEquals(9, messages.size());
        assertTrue(messages.getFirst().contains("revision=3"));
        assertTrue(messages.stream().anyMatch(line -> line.contains("migration=" + audit.request().migrationId())
                && line.contains("reviewer=" + REVIEWER) && line.contains("tick=300")));
        assertTrue(messages.contains("sourceSha256=" + audit.source().sha256()));
        assertTrue(messages.contains("sourceFormat=v2 state=MANUAL_REVIEW revision=3 reviews=2"));
        assertTrue(messages.stream().anyMatch(line -> line.contains("fixture:credits-history")));
        assertTrue(messages.getLast().contains("未重新验证当前迁移授权策略"));
        assertFalse(String.join("\n", messages).contains("private-permit-evidence"));
        assertArrayEquals(original, Files.readAllBytes(file()));
    }

    @Test void summaryLinksToAuditWhileNativeBindingAndLegacyRemainDistinct() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 0);
        var controller = new SettlementDiagnosticsController(store::inspect);
        controller.handle(sender, new String[]{"migration", ID.toString()});
        assertTrue(messages.getLast().contains("没有已保存的绑定迁移记录；绑定=UNBOUND_LEGACY"));
        var audit = migrate(store, "fixture:migration");
        messages.clear();
        controller.handle(sender, new String[]{"inspect", ID.toString()});
        assertTrue(messages.getLast().contains("migration=" + audit.request().migrationId()));
        assertTrue(messages.getLast().contains("sourceFormat=v1 sourceRevision=0"));
        var nativeStore = new FileSettlementSagaRepository(directory.resolve("native"));
        seed(nativeStore, true, 0);
        messages.clear();
        new SettlementDiagnosticsController(nativeStore::inspect).handle(sender, new String[]{"migration", ID.toString()});
        assertEquals(2, messages.size());
        assertTrue(messages.getLast().contains("没有已保存的绑定迁移记录；绑定=RECORDED"));
    }

    @Test void permissionIsRequiredForMigrationReadsAndSuggestions() {
        var controller = new SettlementDiagnosticsController(id -> { throw new AssertionError("Unauthorized read"); });
        allowed = false;
        controller.handle(sender, new String[]{"migration", ID.toString()});
        assertEquals(1, messages.size());
        assertTrue(messages.getFirst().contains("permission denied"));
        assertTrue(controller.complete(sender, new String[]{"mig"}).isEmpty());
    }

    @Test void invalidArgumentsAndMutationSpellingDoNotReadOrSuggestStoredIds() {
        var controller = new SettlementDiagnosticsController(id -> { throw new AssertionError("Unexpected storage access"); });
        for (var args : List.of(new String[]{"migration"}, new String[]{"migration", "1-1-1-1-1"},
                new String[]{"migration", "../secret"}, new String[]{"migration", ID + " "},
                new String[]{"migration", ID.toString(), "execute"}, new String[]{"migrate", ID.toString()}))
            controller.handle(sender, args);
        assertEquals(6, messages.size());
        assertEquals(List.of("migration"), controller.complete(sender, new String[]{"MIG"}));
        assertTrue(controller.complete(sender, new String[]{"migration", ""}).isEmpty());
    }

    @Test void revocationDuringReadOrAfterFirstLineSuppressesMigrationEvidence() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 1); migrate(store, "fixture:migration");
        var controller = new SettlementDiagnosticsController(id -> { allowed = false; return store.inspect(id); });
        controller.handle(sender, new String[]{"migration", ID.toString()});
        assertTrue(messages.isEmpty());
        allowed = true;
        afterMessage = () -> allowed = false;
        new SettlementDiagnosticsController(store::inspect).handle(sender, new String[]{"migration", ID.toString()});
        assertEquals(1, messages.size());
        assertFalse(messages.getFirst().contains("policy="));
    }

    @Test void malformedMigrationDoesNotRevealSourceOrAuthorizationDetails() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 0); migrate(store, "fixture:private-migration");
        var mapper = new ObjectMapper();
        var root = (ObjectNode) mapper.readTree(Files.readAllBytes(file()));
        ((ObjectNode) root.path("migration").path("request")).put("sourceSha256", "bad-hash");
        byte[] corrupt = mapper.writeValueAsBytes(root);
        Files.write(file(), corrupt);
        new SettlementDiagnosticsController(store::inspect).handle(sender, new String[]{"migration", ID.toString()});
        assertEquals(List.of("结算记录暂不可读或完整性校验失败；本次未更改记录。"), messages);
        assertArrayEquals(corrupt, Files.readAllBytes(file()));
    }

    @Test void missingAndMisidentifiedMigrationSnapshotsDoNotLeakAnotherTrade() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        var controller = new SettlementDiagnosticsController(store::inspect);
        controller.handle(sender, new String[]{"migration", ID.toString()});
        assertTrue(messages.getLast().contains("未找到结算记录"));
        seed(store, false, 0); migrate(store, "fixture:private-migration");
        messages.clear();
        new SettlementDiagnosticsController(id -> store.inspect(ID)).handle(sender,
                new String[]{"migration", new UUID(0, 999).toString()});
        assertEquals(List.of("结算记录暂不可读或完整性校验失败；本次未更改记录。"), messages);
    }

    @Test void migrationEvidenceUsesBoundedPlainTextAndNeverPrintsTheOriginalPermit() throws Exception {
        var store = new FileSettlementSagaRepository(directory);
        seed(store, false, 1);
        String noisy = "§c\u202E\u2028\u2029" + "界".repeat(200);
        migrate(store, noisy);
        byte[] original = Files.readAllBytes(file());
        new SettlementDiagnosticsController(store::inspect).handle(sender, new String[]{"migration", ID.toString()});
        assertEquals(9, messages.size());
        assertTrue(messages.stream().anyMatch(line -> line.contains("…")));
        for (String line : messages) {
            assertTrue(line.codePointCount(0, line.length()) <= 512);
            assertFalse(line.codePoints().anyMatch(point -> Character.isISOControl(point) || point == '§'
                    || Character.getType(point) == Character.FORMAT || Character.getType(point) == Character.LINE_SEPARATOR
                    || Character.getType(point) == Character.PARAGRAPH_SEPARATOR));
        }
        assertFalse(String.join("\n", messages).contains("private-permit-evidence"));
        assertArrayEquals(original, Files.readAllBytes(file()));
    }

    private Path file() { return directory.resolve(ID + ".settlement.json"); }
}
