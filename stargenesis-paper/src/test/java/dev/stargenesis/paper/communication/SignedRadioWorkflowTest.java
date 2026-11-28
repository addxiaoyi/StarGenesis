package dev.stargenesis.paper.communication;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import static dev.stargenesis.paper.communication.SignedRadioFixture.*;
import static org.junit.jupiter.api.Assertions.*;

class SignedRadioWorkflowTest {
    @TempDir Path root;

    @Test void allFieldTypesRoundTripAcrossRestartAndExplicitAcknowledgement() throws Exception {
        var f = new SignedRadioFixture(root); var profile = f.open("experiment"); var d = profile.definitions();
        ProtocolMessageCodec.Message message;
        try (var service = new RadioService(persistence(profile), 8)) {
            join(service, d, OWNER, OTHER);
            var command = parse(d, "send fields example:telemetry " + OTHER + " 7 count=42 enabled=true position=1,2,3 resource=iron tag=sample");
            assertTrue(service.send(OWNER, command.protocol(), command.recipient(), command.sequence(), command.payload()).queued());
            assertTrue(service.poll(OTHER, 8).isEmpty()); service.advance(); message = service.poll(OTHER, 8).getFirst();
            assertEquals(f.radio.metadata().hash(), message.protocolHash()); assertEquals(5, message.payload().size());
        }
        try (var restored = new RadioService(persistence(f.open("experiment")), 8)) {
            assertEquals(0, restored.participantCount()); join(restored, d, OWNER, OTHER);
            assertEquals(List.of(message), restored.poll(OTHER, 8));
            assertTrue(restored.acknowledge(OTHER, RadioAcknowledgement.parse(new String[]{"ack", OWNER.toString(), "0", "7", "example:telemetry"}, d)));
            assertTrue(restored.poll(OTHER, 8).isEmpty());
            assertFalse(restored.send(OWNER, f.radio, OTHER, 7, message.payload()).queued());
            assertEquals(1, restored.retainedEvidenceCount());
        }
        assertEquals(1, persistence(f.open("experiment")).load().orElseThrow().radio().acknowledged().size());
    }

    @Test void selectedContractLimitsExtraFieldsAndCompletionSurviveRestartAndRotation() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var d = p.definitions();
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, d, OWNER, OTHER);
            send(service, d, OWNER, "send fields contract " + OTHER + " 1 contract=order action=offer units=5 receipt=r1");
            service.advance(); service.inbox(OTHER, 8); assertEquals(4, service.contract(OWNER, "order").expiresAt());
            send(service, d, OTHER, "send fields example:service " + OWNER + " 1 contract=order action=accept units=5 receipt=r2");
            service.advance(); service.inbox(OWNER, 8);
        }
        try (var restored = new RadioService(persistence(f.open("experiment")), 8)) {
            join(restored, d, OWNER, OTHER); assertEquals(ContractRuntime.State.ACCEPTED, restored.contract(OWNER, "order").state());
            send(restored, d, OTHER, "send fields contract " + OWNER + " 2 contract=order action=fulfill units=5 receipt=r3");
            restored.advance(); restored.inbox(OWNER, 8); assertEquals(ContractRuntime.State.COMPLETED, restored.contract(OWNER, "order").state());
            assertEquals(5, restored.contract(OTHER, "order").fulfilledUnits()); assertEquals(1, restored.rotate());
        }
        try (var archived = new RadioService(persistence(f.open("experiment")), 8)) {
            assertEquals(1, archived.archiveCount()); assertEquals(ContractRuntime.State.COMPLETED, archived.contract(OTHER, "order").state());
            join(archived, d, OWNER, OTHER);
            assertFalse(archived.send(OWNER, f.service, OTHER, 1, Map.of("contract", "order", "action", "offer", "units", "5", "receipt", "r1")).queued());
            assertThrows(IllegalArgumentException.class, () -> archived.send(OWNER, f.service, OTHER, 3, control("order", "offer", 1)));
            assertThrows(SecurityException.class, () -> archived.contract(new java.util.UUID(0, 999), "order"));
        }
    }

    @Test void selectedTimeoutAndUnitLimitAreEnforcedByActualContractRuntime() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment");
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, p.definitions(), OWNER, OTHER);
            service.send(OWNER, f.service, OTHER, 1, control("large", "offer", 6)); service.advance();
            assertTrue(service.inbox(OTHER, 8).stream().anyMatch(line -> line.contains("retained for review")));
            assertEquals(1, service.pendingCount(OTHER)); assertEquals(0, service.activeContracts());
            service.acknowledge(OTHER, service.poll(OTHER, 8).getFirst());
            service.send(OWNER, f.service, OTHER, 2, control("expire", "offer", 5)); service.advance(); service.inbox(OTHER, 8);
            assertEquals(5, service.contract(OWNER, "expire").expiresAt());
            for (int i = 0; i < 3; i++) service.advance();
            assertEquals(ContractRuntime.State.OFFERED, service.contract(OWNER, "expire").state()); service.advance();
            assertEquals(ContractRuntime.State.EXPIRED, service.contract(OWNER, "expire").state());
        }
        try (var restored = new RadioService(persistence(f.open("experiment")), 8)) {
            assertEquals(ContractRuntime.State.EXPIRED, restored.contract(OWNER, "expire").state());
        }
    }

    @Test void invalidFieldsDoNotConsumeIdentityBudgetOrWriteStateAndCanBeCorrected() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var d = p.definitions();
        try (var service = new RadioService(persistence(p), 1)) {
            join(service, d, OWNER, OTHER); var original = service.radioSnapshot();
            String base = "send fields example:telemetry " + OTHER + " 9 ";
            for (String fields : List.of("count=1 enabled=TRUE position=1,2,3 resource=iron", "count=bad enabled=true position=1,2,3 resource=iron",
                    "count=1 enabled=true position=1000001,2,3 resource=iron", "count=1 enabled=true position=1,2,3 resource=bad!",
                    "count=1 enabled=true position=1,2,3", "count=1 enabled=true position=1,2,3 resource=iron extra=value"))
                assertThrows(IllegalArgumentException.class, () -> send(service, d, OWNER, base + fields));
            assertEquals(original, service.radioSnapshot()); assertFalse(Files.exists(p.directory().resolve("radio-state.json")));
            send(service, d, OWNER, base + "count=1 enabled=true position=1,2,3 resource=iron");
            assertEquals(1, service.retainedEvidenceCount());
        }
    }

    @Test void genericCommandRejectsDuplicatesMalformedAssignmentsUnknownProtocolsAndUnboundedInput() throws Exception {
        var f = new SignedRadioFixture(root); var d = f.open("experiment").definitions();
        for (String command : List.of("send fields", "send fields example:telemetry " + OTHER,
                "send fields example:missing " + OTHER + " 1 count=1", "send fields example:telemetry 0-0-0-0-1 1 count=1",
                "send fields example:telemetry " + OTHER + " -1 count=1", "send fields example:telemetry " + OTHER + " 2147483648 count=1",
                "send fields example:telemetry " + OTHER + " 1 count=1 count=2", "send fields example:telemetry " + OTHER + " 1 =1",
                "send fields example:telemetry " + OTHER + " 1 count=", "send fields example:telemetry " + OTHER + " 1 count=1=2",
                "send fields example:telemetry " + OTHER + " 1 count", "send fields example:telemetry " + OTHER + " 1 count=" + "x".repeat(257),
                "send fields example:telemetry " + OTHER + " 1 " + "a=1 ".repeat(33)))
            assertThrows(IllegalArgumentException.class, () -> parse(d, command), command);
        assertThrows(IllegalArgumentException.class, () -> RadioAcknowledgement.parse(new String[]{"ack", OWNER.toString(), "0", "1", "genesis:radio"}, d));
    }

    @Test void extraRequiredContractFieldsUseGenericCommandAndCompactAliasIsStillStrict() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var d = p.definitions();
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, d, OWNER, OTHER);
            assertThrows(IllegalArgumentException.class, () -> send(service, d, OWNER, "send contract " + OTHER + " 1 order offer 1"));
            assertFalse(Files.exists(p.directory().resolve("radio-state.json")));
            send(service, d, OWNER, "send fields contract " + OTHER + " 1 contract=order action=offer units=1 receipt=custom");
            service.advance(); service.inbox(OTHER, 8); assertEquals(ContractRuntime.State.OFFERED, service.contract(OWNER, "order").state());
        }
        assertEquals(d.service(), parse(d, "send contract " + OTHER + " 2 order accept 1").protocol());
        assertEquals(d.service(), parse(d, "send example:service " + OTHER + " 2 order accept 1").protocol());
    }

    @Test void unselectedProtocolsAndOldChipsCannotJoinSendOrConsumeAnyState() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment");
        try (var service = new RadioService(persistence(p), 8)) {
            var endpoint = new VirtualMessageBus.Endpoint("custom", 0, 0, 0, 16);
            assertThrows(SecurityException.class, () -> service.join(OWNER, endpoint, Set.of(RadioProtocol.key())));
            assertEquals(0, service.participantCount()); join(service, p.definitions(), OWNER, OTHER);
            assertThrows(SecurityException.class, () -> service.send(OWNER, RadioProtocol.protocol(), OTHER, 1,
                    Map.of("sequence", "1", "channel", "test", "value", "test")));
            assertEquals(0, service.retainedEvidenceCount()); assertFalse(Files.exists(p.directory().resolve("radio-state.json")));
        }
    }

    @Test void profilesKeepIdenticalMessageKeysAndContractReferencesInSeparateJournals() throws Exception {
        var f = new SignedRadioFixture(root); var a = f.open("a"); var b = f.open("b");
        try (var first = new RadioService(persistence(a), 8); var second = new RadioService(persistence(b), 8)) {
            join(first, a.definitions(), OWNER, OTHER); join(second, b.definitions(), OWNER, OTHER);
            assertTrue(first.send(OWNER, f.radio, OTHER, 1, payload()).queued()); assertTrue(second.send(OWNER, f.radio, OTHER, 1, payload()).queued());
            first.advance(); first.acknowledge(OTHER, first.poll(OTHER, 8).getFirst()); first.rotate();
            assertEquals(0, second.archiveCount()); assertEquals(1, second.retainedEvidenceCount());
        }
        assertEquals(1, persistence(b).load().orElseThrow().radio().pending().size());
        assertFalse(Files.exists(root.resolve("radio-state.json")));
        assertTrue(Files.exists(a.directory().resolve("radio-state.json.archives")));
        assertFalse(Files.exists(b.directory().resolve("radio-state.json.archives")));
    }

    @Test void restoringWithDifferentDefinitionsRejectsBeforeChangingStoredHistory() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment");
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, p.definitions(), OWNER, OTHER); service.send(OWNER, f.radio, OTHER, 1, payload());
        }
        var state = p.directory().resolve("radio-state.json"); byte[] saved = Files.readAllBytes(state);
        var wrong = new RadioPersistence(state, RadioProtocol.protocol(), ServiceContractDefinition.protocol(), ServiceContractDefinition.contract());
        assertThrows(IOException.class, () -> new RadioService(wrong, 8)); assertArrayEquals(saved, Files.readAllBytes(state));
        try (var restored = new RadioService(persistence(f.open("experiment")), 8)) { assertEquals(1, restored.retainedEvidenceCount()); }
    }

    @Test void failedCustomJournalPublicationRetainsStateAndSameRequestCanRetry() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment");
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, p.definitions(), OWNER, OTHER); var before = service.radioSnapshot();
            Path temporary = p.directory().resolve("radio-state.json.tmp"); Files.createDirectory(temporary);
            assertThrows(IOException.class, () -> service.send(OWNER, f.radio, OTHER, 1, payload()));
            assertEquals(before, service.radioSnapshot()); assertFalse(Files.exists(p.directory().resolve("radio-state.json")));
            // Move the test obstacle aside; preserve it as evidence until TempDir cleanup.
            Files.move(temporary, p.directory().resolve("test-obstacle"));
            assertTrue(service.send(OWNER, f.radio, OTHER, 1, payload()).queued()); assertEquals(1, service.retainedEvidenceCount());
        }
    }

    @Test void customRuntimeRetainsSingleWorkerLeaseAndFinalCheckpoint() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var logger = Logger.getAnonymousLogger(); logger.setLevel(Level.OFF);
        var runtime = new RadioRuntime(p, 8, logger);
        try {
            assertThrows(IOException.class, () -> new RadioRuntime(p, 8, logger));
            var connection = runtime.connected(OWNER); runtime.connected(OTHER); var done = new CompletableFuture<List<String>>();
            runtime.execute(connection, service -> {
                join(service, p.definitions(), OWNER, OTHER); service.send(OWNER, f.radio, OTHER, 1, payload()); service.advance(); return List.of("saved");
            }, done::complete);
            assertEquals(List.of("saved"), done.get(5, TimeUnit.SECONDS));
        } finally { assertTrue(runtime.close(Duration.ofSeconds(5), Duration.ofSeconds(1)).complete()); }
        assertEquals(1, persistence(p).load().orElseThrow().radio().tick());
        var reopened = new RadioRuntime(f.open("experiment"), 8, logger);
        assertTrue(reopened.close(Duration.ofSeconds(5), Duration.ofSeconds(1)).complete());
    }

    @Test void customAcknowledgementAmbiguityListsActualProtocolChoicesAndPreservesMessages() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var d = p.definitions();
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, d, OWNER, OTHER); service.send(OWNER, f.radio, OTHER, 7, payload());
            service.send(OWNER, f.service, OTHER, 7, control("order", "offer", 1)); service.advance();
            var before = service.radioSnapshot();
            var error = assertThrows(IllegalArgumentException.class, () -> service.acknowledge(OTHER,
                    RadioAcknowledgement.parse(new String[]{"ack", OWNER.toString(), "0", "7"}, d)));
            assertTrue(error.getMessage().contains("example:telemetry")); assertTrue(error.getMessage().contains("example:service"));
            assertEquals(before, service.radioSnapshot());
            assertTrue(service.acknowledge(OTHER, RadioAcknowledgement.parse(new String[]{"ack", OWNER.toString(), "0", "7", "contract"}, d)));
            assertEquals(f.radio.metadata().id(), service.poll(OTHER, 8).getFirst().protocol()); assertEquals(0, service.activeContracts());
        }
    }

    @Test void optionalEmptyPayloadIsAcceptedButDeclaredPayloadByteBudgetStillApplies() throws Exception {
        var f = new SignedRadioFixture(root);
        var small = (Protocol) f.stage(new Protocol(metadata("example:small", SHARED, List.of()),
                List.of(new Protocol.Field("tag", Protocol.FieldType.TOKEN, false)), 16), "small");
        var p = RadioProfile.open(root, f.settings("small", small, null)); var d = p.definitions();
        try (var service = new RadioService(persistence(p), 8)) {
            join(service, d, OWNER, OTHER);
            assertThrows(IllegalArgumentException.class, () -> send(service, d, OWNER,
                    "send fields example:small " + OTHER + " 1 tag=" + "x".repeat(20)));
            assertEquals(0, service.retainedEvidenceCount());
            send(service, d, OWNER, "send fields example:small " + OTHER + " 1"); service.advance();
            assertEquals(Map.of(), service.poll(OTHER, 8).getFirst().payload());
        }
    }

    @Test void persistenceCannotLabelAnotherContractOrProtocolHistoryWithSelectedPins() throws Exception {
        var f = new SignedRadioFixture(root); var p = f.open("experiment"); var store = persistence(p);
        var bus = new VirtualMessageBus(0, 8);
        var wrongContract = new ContractRuntime(ServiceContractDefinition.contract(), ServiceContractDefinition.protocol(), 0, 8);
        assertThrows(IOException.class, () -> store.save(bus, wrongContract));
        var endpoint = new VirtualMessageBus.Endpoint("wrong", 0, 0, 0, 16);
        bus.register(OWNER, endpoint, Set.of(RadioProtocol.key())); bus.register(OTHER, endpoint, Set.of(RadioProtocol.key()));
        bus.sendNow(OWNER, RadioProtocol.protocol(), OTHER, 1, Map.of("sequence", "1", "channel", "test", "value", "value"));
        var correctContract = new ContractRuntime(f.contract, f.service, 0, 8);
        assertThrows(IOException.class, () -> store.save(bus, correctContract)); assertFalse(Files.exists(p.directory().resolve("radio-state.json")));
    }

    private static RadioSendCommand parse(RadioDefinitions d, String command) { return RadioSendCommand.parse(command.split(" "), d); }
    private static void send(RadioService service, RadioDefinitions d, java.util.UUID sender, String command) throws Exception {
        var parsed = parse(d, command); assertTrue(service.send(sender, parsed.protocol(), parsed.recipient(), parsed.sequence(), parsed.payload()).queued());
    }
}
