package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.Protocol;
import dev.stargenesis.sim.ProtocolMessage;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ProtocolPlayerStoreTest {
    private static final UUID OWNER = new UUID(0, 1), SENDER = new UUID(0, 2);
    private static final String PROTOCOL = ProtocolChipState.STARTER_PROTOCOL_ID;
    private static final NamespacedKey CHIP = new NamespacedKey("stargenesis", "protocol-chips-v1");
    private static final NamespacedKey INBOX = new NamespacedKey("stargenesis", "protocol-inbox-v1");
    @TempDir Path directory;
    private final Thread playerThread = Thread.currentThread();
    private final Map<NamespacedKey, byte[]> legacy = new HashMap<>();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final AtomicLong nanos = new AtomicLong(), millis = new AtomicLong(1_000);
    private final AtomicBoolean permitted = new AtomicBoolean(true);
    private final List<ProtocolPlayerStore> stores = new ArrayList<>();
    private final Player player = player();

    @AfterEach void close() { stores.forEach(store -> assertTrue(store.close())); }

    @Test void capturesLegacyOnPlayerThreadAndCommitsBeforePublishingWithoutBukkitOnWorker() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var moved = new AtomicBoolean();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            assertEquals("StarGenesis-protocol-player-storage", Thread.currentThread().getName());
            entered.countDown(); await(release);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); moved.set(true);
        });
        var store = store(files);
        legacy.put(CHIP, ProtocolChipStateCodec.encode(equipped()));
        var result = new AtomicReference<ProtocolChipState>();
        try {
            store.loadChip(player, success(result), () -> fail());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            legacy.put(CHIP, ProtocolChipStateCodec.encode(ProtocolChipState.empty(OWNER)));
            assertTrue(callbacks.isEmpty()); assertFalse(moved.get());
            release.countDown(); callback();
            assertTrue(moved.get()); assertEquals(equipped(), result.get());
            assertEquals(equipped(), chip(new PlayerStateFileStore(directory)));
        } finally { release.countDown(); }
    }

    @Test void serialInboxMutationsRetainNewArrivalsAndReceiptAfterDeletingVisibleEntry() throws Exception {
        var files = new PlayerStateFileStore(directory);
        var first = entry(1); var second = entry(2); UUID receipt = UUID.randomUUID();
        saveInbox(files, new ProtocolInboxCheckpoint(OWNER, List.of(first), Map.of(receipt, ProtocolRelayReceipt.legacy(100_000L))));
        var store = store(files);
        var result = new AtomicReference<ProtocolInboxCheckpoint>();
        var appended = new CountDownLatch(1);
        store.append(player, List.of(second), (state, failure) -> { assertNull(failure); appended.countDown(); }, () -> fail());
        store.changeInbox(player, current -> current.remove(first), success(result), () -> fail());
        assertTrue(appended.await(5, TimeUnit.SECONDS)); callback();
        assertEquals(List.of(second), result.get().entries()); assertEquals(Map.of(receipt, ProtocolRelayReceipt.legacy(100_000L)), result.get().relayReceipts());
        store.changeInbox(player, ProtocolInboxCheckpoint::clearMessages, success(result), () -> fail()); callback();
        assertTrue(result.get().entries().isEmpty()); assertEquals(Map.of(receipt, ProtocolRelayReceipt.legacy(100_000L)), inbox(files).relayReceipts());
    }

    @Test void staleChipActionRefreshesInsteadOfApplyingAChangeAndResetRepairsOnlyInnerData() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped()); var store = store(files);
        var result = new AtomicReference<ProtocolPlayerStore.ChipChange>();
        store.changeChip(player, ProtocolChipState.empty(OWNER), ignored -> fail("Stale action applied"), success(result)); callback();
        assertFalse(result.get().applied()); assertEquals(equipped(), result.get().state());
        files.save(OWNER, "protocol-chips", Map.of(CHIP.getKey(), new byte[] {1}));
        var reset = new AtomicReference<ProtocolChipState>(); store.resetChip(player, success(reset)); callback();
        assertEquals(ProtocolChipState.empty(OWNER), chip(files));
        Files.write(files.path(OWNER, "protocol-chips"), new byte[] {1});
        var failure = new AtomicReference<RuntimeException>();
        store.resetChip(player, (state, problem) -> failure.set(problem)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, failure.get());
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(files.path(OWNER, "protocol-chips")));
    }

    @Test void malformedChipOrInboxHasNoTerminalRelayAcknowledgement() throws Exception {
        var files = new PlayerStateFileStore(directory); var store = store(files); var protocol = protocol();
        files.save(OWNER, "protocol-chips", Map.of(CHIP.getKey(), new byte[] {1}));
        var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet(), protocol, answers::add); callback();
        assertEquals(java.util.Collections.singletonList(null), answers);
        saveChip(files, equipped());
        files.save(OWNER, "protocol-inbox", Map.of(INBOX.getKey(), new byte[] {1}));
        store.receiveRelay(player, packet(), protocol, answers::add); callback();
        assertEquals(java.util.Arrays.asList(null, null), answers);
    }

    @Test void fullInboxRejectsButDurableDuplicateSucceedsEvenAfterClear() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        saveInbox(files, new ProtocolInboxCheckpoint(OWNER, java.util.stream.LongStream.range(0, 128).mapToObj(this::entry).toList()));
        var store = store(files); var protocol = protocol(); var answers = new ArrayList<Boolean>(); var packet = packet();
        store.receiveRelay(player, packet, protocol, answers::add); callback(); assertEquals(List.of(false), answers);
        store.changeInbox(player, ProtocolInboxCheckpoint::clearMessages, (state, failure) -> assertNull(failure), () -> fail()); callback();
        store.receiveRelay(player, packet, protocol, answers::add); callback(); assertEquals(List.of(false, true), answers);
        store.changeInbox(player, ProtocolInboxCheckpoint::clearMessages, (state, failure) -> assertNull(failure), () -> fail()); callback();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(List.of(false, true, true), answers); assertTrue(inbox(files).entries().isEmpty());
        assertEquals(Map.of(packet.messageId(), new ProtocolRelayReceipt(packet.expiresAtMillis(), ProtocolRelayPacketCodec.requestDigest(packet))), inbox(files).relayReceipts());
    }

    @Test void durableReceiptSurvivesChipResetAndPermissionRevocationButNewMessagesAreRejected() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        var store = store(files); var protocol = protocol(); var packet = packet(); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        byte[] delivered = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
        store.resetChip(player, (value, failure) -> assertNull(failure)); callback();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(List.of(true, true), answers);
        assertArrayEquals(delivered, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
        store.receiveRelay(player, packet(), protocol, answers::add); callback();
        assertEquals(List.of(true, true, false), answers);
        store.changeInbox(player, ProtocolInboxCheckpoint::clearMessages,
                (value, failure) -> assertNull(failure), () -> fail()); callback();
        byte[] cleared = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
        permitted.set(false);
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        store.receiveRelay(player, packet(), protocol, answers::add); callback();
        assertEquals(List.of(true, true, false, true, false), answers);
        assertArrayEquals(cleared, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
        assertEquals(ProtocolChipState.empty(OWNER), chip(files));
    }

    @Test void confirmedRetryNeedsOneInboxReadAndNoChipReadOrRewrite() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); saveChip(ordinary, equipped());
        var packet = packet(); var originalStore = store(ordinary); var answers = new ArrayList<Boolean>();
        originalStore.receiveRelay(player, packet, protocol(), answers::add); callback();
        assertTrue(originalStore.close());
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
        // An unrelated chip record cannot undo a confirmed delivery, even across a new worker instance.
        Files.write(ordinary.path(OWNER, "protocol-chips"), new byte[] {1});
        var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Confirmed retry rewrote storage"), path -> {
            PlayerStateFileStore.forceDirectory(path);
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
        });
        var reopened = store(files);
        reopened.receiveRelay(player, packet, protocol(), answers::add); callback();
        assertEquals(List.of(true, true), answers);
        assertEquals(1, reads.get());
        assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(ordinary.path(OWNER, "protocol-chips")));
        reopened.receiveRelay(player, packet(), protocol(), answers::add); callback();
        assertEquals(java.util.Arrays.asList(true, true, null), answers);
    }

    @Test void sameIdWithDifferentPayloadIsRejectedWithoutChangingSuccessfulReceipt() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        var store = store(files); var packet = packet(); var protocol = protocol(); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(List.of(true), answers);
        byte[] delivered = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
        var changed = new ProtocolRelayPacket(packet.sourceServer(), packet.targetServer(), packet.messageId(),
                packet.senderId(), packet.senderName(), packet.recipientId(), packet.protocolId(),
                "8:sequence=1:8", packet.createdAtMillis(), packet.expiresAtMillis());
        store.receiveRelay(player, changed, protocol, answers::add); callback();
        assertEquals(List.of(true, false), answers);
        assertArrayEquals(delivered, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(List.of(true, false, true), answers);
    }

    @Test void conflictingRequestsRemainRejectedAfterClearResetRevocationAndWorkerReopen() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        var packet = packet(); var protocol = protocol(); var store = store(files);
        var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(List.of(true), answers);
        for (int phase = 0; phase < 2; phase++) {
            byte[] before = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
            for (String field : List.of("source", "target", "sender", "name", "protocol", "payload", "created", "expires")) {
                answers.clear();
                store.receiveRelay(player, ProtocolRelayRequestBindingTest.changed(packet, field), protocol, answers::add); callback();
                assertEquals(List.of(false), answers, field);
                assertArrayEquals(before, Files.readAllBytes(files.path(OWNER, "protocol-inbox")), field);
                store.receiveRelay(player, packet, protocol, answers::add); callback();
                assertEquals(List.of(false, true), answers, field);
            }
            if (phase == 0) {
                store.changeInbox(player, ProtocolInboxCheckpoint::clearMessages,
                        (value, failure) -> assertNull(failure), () -> fail()); callback();
                store.resetChip(player, (value, failure) -> assertNull(failure)); callback();
                permitted.set(false); assertTrue(store.close()); store = store(files);
            }
        }
        assertTrue(inbox(files).entries().isEmpty());
        assertEquals(ProtocolChipState.empty(OWNER), chip(files));
    }

    @Test void unboundLegacyReceiptWithholdsAckWithoutReadingChipOrRewritingInbox() throws Exception {
        var packet = packet(); var ordinary = new PlayerStateFileStore(directory);
        // Version 2 has no source/target or request binding, even when its visible message is retained.
        byte[] legacyInbox = ProtocolInboxCheckpointCodecTest.versionTwoReceipt(OWNER, packet.messageId(), packet.expiresAtMillis());
        ordinary.save(OWNER, "protocol-inbox", Map.of(INBOX.getKey(), legacyInbox));
        Files.write(ordinary.path(OWNER, "protocol-chips"), new byte[] {1});
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
        var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Legacy retry changed storage"), path -> {
            PlayerStateFileStore.forceDirectory(path);
            if (path.getFileName().toString().equals(OWNER.toString())) reads.incrementAndGet();
        });
        var store = store(files); var answers = new ArrayList<Boolean>();
        for (boolean allowed : new boolean[] {true, false}) {
            permitted.set(allowed);
            store.receiveRelay(player, packet, protocol(), answers::add); callback();
            store.receiveRelay(player, ProtocolRelayRequestBindingTest.changed(packet, "payload"), protocol(), answers::add); callback();
        }
        assertEquals(java.util.Arrays.asList(null, null, null, null), answers);
        assertEquals(4, reads.get());
        assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
        assertNull(inbox(ordinary).relayReceipts().get(packet.messageId()).requestDigest());
    }

    @Test void deniedRecipientWithUnavailableInboxHasNoTerminalAckUntilReceiptCanBeRead() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        var store = store(files); var packet = packet(); var protocol = protocol(); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        byte[] committed = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
        permitted.set(false);
        Files.write(files.path(OWNER, "protocol-inbox"), new byte[] {1});
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(java.util.Arrays.asList(true, null), answers);
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
        Files.write(files.path(OWNER, "protocol-inbox"), committed);
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(java.util.Arrays.asList(true, null, true), answers);
        assertArrayEquals(committed, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
    }

    @Test void receiptDoesNotExtendExpiredPacketOrBypassExpiredAdmission() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        var store = store(files); var packet = packet(); var protocol = protocol(); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        byte[] committed = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
        permitted.set(false);
        store.receiveRelay(player, packet, protocol, () -> false, answers::add); callback();
        millis.set(packet.expiresAtMillis());
        store.receiveRelay(player, packet, protocol, answers::add); callback();
        assertEquals(java.util.Arrays.asList(true, null, null), answers);
        assertArrayEquals(committed, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
    }

    @Test void slowRecordReadRechecksOriginalPacketExpiryBeforeMutation() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); saveChip(ordinary, equipped()); saveInbox(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")); var ownerBarriers = new AtomicInteger();
        var packet = packet();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Expired packet wrote a file"), path -> {
            PlayerStateFileStore.forceDirectory(path);
            if (path.getFileName().toString().equals(OWNER.toString()) && ownerBarriers.incrementAndGet() == 2)
                millis.set(packet.expiresAtMillis());
        });
        var store = store(files); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol(), answers::add); callback();
        assertEquals(2, ownerBarriers.get()); assertEquals(java.util.Collections.singletonList(null), answers);
        assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
    }

    @Test void receiptLookupRechecksExpiryAfterReadingAndDoesNotLoadChip() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); saveChip(ordinary, equipped());
        var packet = packet(); var first = store(ordinary); var answers = new ArrayList<Boolean>();
        first.receiveRelay(player, packet, protocol(), answers::add); callback(); assertTrue(first.close());
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
        var reads = new AtomicInteger();
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Expired receipt wrote a file"), path -> {
            PlayerStateFileStore.forceDirectory(path);
            if (path.getFileName().toString().equals(OWNER.toString())) {
                reads.incrementAndGet(); millis.set(packet.expiresAtMillis());
            }
        });
        store(files).receiveRelay(player, packet, protocol(), answers::add); callback();
        assertEquals(java.util.Arrays.asList(true, null), answers); assertEquals(1, reads.get());
        assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
    }

    @Test void revokedRecipientMigratesBoundReceiptFromPdcBeforeConfirmingWithoutImportingChip() throws Exception {
        var packet = packet();
        var received = new ProtocolInboxCheckpoint(OWNER, List.of(), Map.of(packet.messageId(), new ProtocolRelayReceipt(packet.expiresAtMillis(), ProtocolRelayPacketCodec.requestDigest(packet))));
        legacy.put(INBOX, ProtocolInboxCheckpointCodec.encode(received));
        legacy.put(CHIP, ProtocolChipStateCodec.encode(equipped())); permitted.set(false);
        var files = new PlayerStateFileStore(directory); var store = store(files); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet, protocol(), accepted -> {
            assertEquals(Boolean.TRUE, accepted);
            try { assertEquals(received, inbox(files)); } catch (IOException failure) { fail(failure); }
            answers.add(accepted);
        }); callback();
        assertEquals(List.of(true), answers); assertFalse(Files.exists(files.path(OWNER, "protocol-chips")));
        millis.set(2_000);
        saveInbox(files, new ProtocolInboxCheckpoint(OWNER, List.of(), Map.of(packet.messageId(), ProtocolRelayReceipt.legacy(1_000L))));
        store.receiveRelay(player, packet, protocol(), answers::add); callback();
        assertEquals(List.of(true, false), answers);
        assertEquals(Map.of(packet.messageId(), ProtocolRelayReceipt.legacy(1_000L)), inbox(files).relayReceipts());
        assertFalse(Files.exists(files.path(OWNER, "protocol-chips")));
    }

    @Test void allowedPeerClockSkewCommitsBeforePositiveAckAndKeepsReceiptAfterClear() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped());
        var store = store(files); var protocol = protocol(); var answers = new ArrayList<Boolean>();
        for (long offset : List.of(1L, 30_000L)) {
            var packet = new ProtocolRelayPacket("source", "target", UUID.randomUUID(), SENDER, "Sender", OWNER,
                    PROTOCOL, "8:sequence=1:7", millis.get() + offset, millis.get() + offset + 120_000);
            byte[] signed = ProtocolRelayPacketCodec.encode(packet, new byte[32]);
            var decoded = ProtocolRelayPacketCodec.decode(signed, new byte[32], "target", java.util.Set.of("source"), millis.get());
            store.receiveRelay(player, decoded, protocol, accepted -> {
                assertEquals(Boolean.TRUE, accepted);
                try {
                    assertEquals(packet.expiresAtMillis(), inbox(files).relayReceipts().get(packet.messageId()).expiresAtMillis());
                    assertEquals(packet.payload(), inbox(files).entries().getFirst().message().payload());
                } catch (IOException failure) { fail(failure); }
                answers.add(accepted);
            });
            callback();
            store.changeInbox(player, ProtocolInboxCheckpoint::clearMessages,
                    (state, failure) -> assertNull(failure), () -> fail()); callback();
            byte[] cleared = Files.readAllBytes(files.path(OWNER, "protocol-inbox"));
            store.receiveRelay(player, decoded, protocol, answers::add); callback();
            assertArrayEquals(cleared, Files.readAllBytes(files.path(OWNER, "protocol-inbox")));
        }
        assertEquals(List.of(true, true, true, true), answers);
        assertTrue(inbox(files).entries().isEmpty());
        assertEquals(2, inbox(files).relayReceipts().size());
    }

    @Test void uncertainCommitWithholdsAckAndSharedFencePreventsSubsequentChipReset() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); saveChip(ordinary, equipped()); saveInbox(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            throw new IOException("lost commit result");
        });
        var store = store(files); var answers = new ArrayList<Boolean>(); var packet = packet();
        store.receiveRelay(player, packet, protocol(), answers::add); callback();
        assertEquals(java.util.Collections.singletonList(null), answers);
        var error = new AtomicReference<RuntimeException>(); store.resetChip(player, (state, failure) -> error.set(failure)); callback();
        assertInstanceOf(PlayerStateStore.UnavailableException.class, error.get()); assertEquals(equipped(), chip(ordinary));
        assertTrue(inbox(ordinary).relayReceipts().containsKey(packet.messageId()));
    }

    @Test void oldConnectionQuitAndLateCallbacksCannotInvalidateNewLogin() throws Exception {
        var files = new PlayerStateFileStore(directory); saveChip(files, equipped()); var store = store(files);
        var abandoned = new AtomicInteger(); var values = new AtomicInteger();
        store.loadChip(player, (state, failure) -> values.incrementAndGet(), abandoned::incrementAndGet);
        Runnable old = take(); store.disconnected(player);
        Player reconnected = player(); store.connected(reconnected); store.disconnected(player);
        old.run(); assertEquals(1, abandoned.get()); assertEquals(0, values.get()); assertTrue(store.isConnected(reconnected));
        store.loadChip(reconnected, (state, failure) -> { assertNull(failure); values.incrementAndGet(); }, () -> fail()); callback();
        assertEquals(1, values.get());
    }

    @Test void expiredUpstreamAdmissionCannotImportChipOrInboxDuringWorkerHandoff() throws Exception {
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Expired request touched storage"));
        var store = store(files); var answers = new ArrayList<Boolean>();
        store.receiveRelay(player, packet(), protocol(), () -> false, answers::add); callback();
        assertEquals(java.util.Collections.singletonList(null), answers);
        var failure = new AtomicReference<RuntimeException>();
        store.loadChip(player, () -> false, (state, error) -> failure.set(error), () -> fail()); callback();
        assertEquals(ProtocolPlayerStore.EXPIRED, failure.get().getMessage());
        assertFalse(Files.exists(files.path(OWNER, "protocol-chips")));
        assertFalse(Files.exists(files.path(OWNER, "protocol-inbox")));
    }

    @Test void localDeadlineIsCheckedAfterTheAuthoritativeReadWithoutWritingAnExpiredMessage() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); saveInbox(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        byte[] before = Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox"));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var done = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> fail("Expired message rewrote inbox"), path -> {
            if (path.getFileName().toString().equals(OWNER.toString())) { entered.countDown(); await(release); }
            PlayerStateFileStore.forceDirectory(path);
        });
        var store = store(files); var hub = new dev.stargenesis.sim.ProtocolMailboxHub();
        var recipient = new AgentId(OWNER); var sender = new AgentId(SENDER);
        hub.register(sender, java.util.Set.of(PROTOCOL)); hub.register(recipient, java.util.Set.of(PROTOCOL));
        var message = hub.send(sender, recipient, PROTOCOL, "expired", 1).message();
        var tracker = new ProtocolDeliveryTracker();
        var batch = tracker.begin(recipient, List.of(new ProtocolInboxEntry(message, "Sender", new UUID(0, 3))), hub.tick());
        var result = new AtomicReference<ProtocolInboxCheckpoint>(); var error = new AtomicReference<RuntimeException>();
        try {
            store.append(player, batch::admit, (state, failure) -> { result.set(state); error.set(failure); done.countDown(); }, () -> fail());
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertTrue(tracker.advance(hub).isEmpty()); release.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS)); assertNull(error.get()); assertTrue(result.get().entries().isEmpty());
            assertArrayEquals(before, Files.readAllBytes(ordinary.path(OWNER, "protocol-inbox")));
            assertEquals(List.of(new ProtocolDeliveryTracker.Expiry(message, false)), tracker.finish(hub, recipient, batch, true).expired());
            assertTrue(callbacks.isEmpty());
        } finally { release.countDown(); }
    }

    @Test void admittedLocalSaveCanFinishAfterExpiryAndAcknowledgeItsActualDurableResult() throws Exception {
        var ordinary = new PlayerStateFileStore(directory); saveInbox(ordinary, ProtocolInboxCheckpoint.empty(OWNER));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var done = new CountDownLatch(1);
        var files = new PlayerStateFileStore(directory, (temporary, target) -> {
            entered.countDown(); await(release);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        });
        var store = store(files); var hub = new dev.stargenesis.sim.ProtocolMailboxHub();
        var recipient = new AgentId(OWNER); var sender = new AgentId(SENDER);
        hub.register(sender, java.util.Set.of(PROTOCOL)); hub.register(recipient, java.util.Set.of(PROTOCOL));
        var message = hub.send(sender, recipient, PROTOCOL, "admitted", 1).message();
        var tracker = new ProtocolDeliveryTracker(); var entry = new ProtocolInboxEntry(message, "Sender", new UUID(0, 3));
        var batch = tracker.begin(recipient, List.of(entry), hub.tick()); var error = new AtomicReference<RuntimeException>();
        try {
            store.append(player, batch::admit, (state, failure) -> { error.set(failure); done.countDown(); }, () -> fail());
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertEquals(1, done.getCount());
            assertTrue(tracker.advance(hub).isEmpty()); release.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS)); assertNull(error.get());
            assertEquals(List.of(entry), inbox(ordinary).entries());
            var result = tracker.finish(hub, recipient, batch, true);
            assertEquals(List.of(message), result.persisted()); assertTrue(result.expired().isEmpty());
            assertTrue(callbacks.isEmpty());
        } finally { release.countDown(); }
    }

    private ProtocolPlayerStore store(PlayerStateFileStore files) {
        var store = new ProtocolPlayerStore(CHIP, INBOX, files, (player, work, retired) -> { callbacks.add(work); return true; },
                (message, failure) -> fail(message, failure), nanos::get, millis::get);
        stores.add(store); store.connected(player); return store;
    }
    private <T> BiConsumer<T, RuntimeException> success(AtomicReference<T> result) {
        return (value, failure) -> { assertSame(playerThread, Thread.currentThread()); assertNull(failure); result.set(value); };
    }
    private Player player() {
        var pdc = (PersistentDataContainer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PersistentDataContainer.class},
                (proxy, method, args) -> { assertSame(playerThread, Thread.currentThread()); return legacy.get(args[0]); });
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class}, (proxy, method, args) -> {
            assertSame(playerThread, Thread.currentThread(), "Bukkit accessed from storage worker");
            return switch (method.getName()) {
                case "getUniqueId" -> OWNER;
                case "getPersistentDataContainer" -> pdc;
                case "hasPermission" -> permitted.get();
                default -> throw new AssertionError("Unexpected player method " + method.getName());
            };
        });
    }
    private ProtocolChipState equipped() { return ProtocolChipState.empty(OWNER).unlock(PROTOCOL).equip(PROTOCOL); }
    private void saveChip(PlayerStateFileStore files, ProtocolChipState state) throws IOException { files.save(OWNER, "protocol-chips", Map.of(CHIP.getKey(), ProtocolChipStateCodec.encode(state))); }
    private void saveInbox(PlayerStateFileStore files, ProtocolInboxCheckpoint state) throws IOException { files.save(OWNER, "protocol-inbox", Map.of(INBOX.getKey(), ProtocolInboxCheckpointCodec.encode(state))); }
    private ProtocolChipState chip(PlayerStateFileStore files) throws IOException { return ProtocolChipStateCodec.decode(files.load(OWNER, "protocol-chips").orElseThrow().get(CHIP.getKey()), OWNER); }
    private ProtocolInboxCheckpoint inbox(PlayerStateFileStore files) throws IOException { return ProtocolInboxCheckpointCodec.decode(files.load(OWNER, "protocol-inbox").orElseThrow().get(INBOX.getKey()), OWNER); }
    private ProtocolInboxEntry entry(long sequence) { return new ProtocolInboxEntry(new ProtocolMessage(sequence, 0, 100, new AgentId(SENDER), new AgentId(OWNER), PROTOCOL, "payload"), "Sender", new UUID(0, 3)); }
    private ProtocolRelayPacket packet() { return new ProtocolRelayPacket("source", "target", UUID.randomUUID(), SENDER, "Sender", OWNER, PROTOCOL, "8:sequence=1:7", 1_000, 121_000); }
    private Protocol protocol() throws IOException {
        try (var input = getClass().getResourceAsStream("/examples/protocol.json")) {
            return (Protocol) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
    private Runnable take() throws InterruptedException { Runnable callback = callbacks.poll(5, TimeUnit.SECONDS); assertNotNull(callback); return callback; }
    private void callback() throws InterruptedException { take().run(); nanos.addAndGet(PlayerRequestGate.TOKEN_NANOS); }
    private static void await(CountDownLatch latch) throws IOException {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("Latch timeout"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
    }
}
