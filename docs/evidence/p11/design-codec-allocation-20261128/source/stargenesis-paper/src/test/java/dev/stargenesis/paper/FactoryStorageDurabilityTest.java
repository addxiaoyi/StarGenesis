package dev.stargenesis.paper;

import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.sim.FactoryWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class FactoryStorageDurabilityTest {
    private static final UUID ACTOR = new UUID(0, 1), REQUEST = new UUID(0, 20), PREVIOUS = new UUID(0, 21);
    private static final List<UUID> MEMBERS = List.of(ACTOR, new UUID(0, 2), new UUID(0, 3), new UUID(0, 4));
    private static final String DIGEST = "a".repeat(64);
    private static final String LEDGER = "factory-v1.checkpoint", ROSTER = "factory-organization-v1.checkpoint";
    private static final String RECEIPTS = "factory-relay/inbox-v1.checkpoint", JOURNAL = "factory-relay/transaction-v1.checkpoint";
    private static final FactorySession BEFORE = readyForCollection();
    private static final FactorySession.CommandResult COLLECTED = BEFORE.command(ACTOR, new String[] {"station", "collect", "2", "2"});
    @TempDir Path directory;

    enum Stage {
        JOURNAL_WRITE(JOURNAL, 1), PENDING_RECEIPT(RECEIPTS, 1), LEDGER_WRITE(LEDGER, 1),
        DONE_RECEIPT(RECEIPTS, 2), JOURNAL_DELETE(JOURNAL, 1);
        final String file;
        final int occurrence;
        Stage(String file, int occurrence) { this.file = file; this.occurrence = occurrence; }
    }
    enum Fault { BEFORE, AFTER, DIRECTORY }
    enum Record { LEDGER, ROSTER, RECEIPTS, JOURNAL }

    @ParameterizedTest @MethodSource("transactionFailures")
    void uncertaintyAtEveryTransactionBoundaryFencesTheFamilyAndRecoversExactlyOnce(Stage stage, Fault fault) throws IOException {
        seed();
        var operations = new FaultOperations(directory.resolve(stage.file), stage.occurrence,
                stage == Stage.JOURNAL_DELETE, fault);
        Fixture fixture = new Fixture(new FactoryStorage(directory, operations));
        operations.armed = true;
        var failure = assertThrows(FactoryStorage.CommitUncertainException.class, () -> {
            fixture.prepare(); fixture.recover();
        });
        assertTrue(operations.triggered);
        Map<String, String> visible = snapshot();
        assertFenced(fixture, failure);
        assertEquals(visible, snapshot(), "Rejected operations must not overwrite or resurrect visible state");
        String message = FactoryStorage.failureMessage(failure);
        assertTrue(message.contains("已暂停") && message.contains("待确认") && message.contains("重启"));
        assertFalse(message.contains("请稍后重试"));

        Fixture restarted = new Fixture(new FactoryStorage(directory));
        if (!Files.exists(directory.resolve(JOURNAL)) && restarted.receipts.find(REQUEST).isEmpty()) restarted.prepare();
        restarted.recover();
        assertEquals(COLLECTED.session().checkpoint(), restarted.factory.load().orElseThrow());
        assertEquals(COLLECTED.message(), restarted.receipts.find(REQUEST).orElseThrow().response());
        assertEquals("old response", restarted.receipts.find(PREVIOUS).orElseThrow().response());
        assertFalse(Files.exists(directory.resolve(JOURNAL)));
        try (FactoryWorld world = FactoryWorld.restore(restarted.factory.load().orElseThrow())) {
            assertEquals(26, world.balance(FactoryWorld.playerAccount(new AgentId(ACTOR)), FactoryWorld.COMPONENT_RESOURCE));
        }
        Map<String, String> recovered = snapshot();
        restarted.recover();
        assertEquals(restarted.receipts.find(REQUEST).orElseThrow(), restarted.receipts.complete(REQUEST, DIGEST, COLLECTED.message()));
        assertEquals(recovered, snapshot());
    }

    @Test
    void successfulTransactionFlushesEachCommitBeforeStartingTheNextOne() throws IOException {
        seed();
        List<String> commits = new ArrayList<>();
        var operations = new FactoryStorage.FileOperations() {
            Path waiting;
            String label;
            @Override void move(Path temporary, Path target, boolean replace) throws IOException {
                assertNull(waiting, "Prior commit directory was not flushed");
                assertTrue(Files.size(temporary) > 32);
                super.move(temporary, target, replace);
                waiting = target.getParent(); label = "write " + directory.relativize(target);
            }
            @Override void remove(Path path) throws IOException {
                assertNull(waiting, "Completed receipt must be durable before journal deletion");
                super.remove(path);
                waiting = path.getParent(); label = "delete " + directory.relativize(path);
            }
            @Override void forceDirectory(Path path) throws IOException {
                super.forceDirectory(path);
                if (waiting != null) { assertEquals(waiting, path); commits.add(label); waiting = null; }
            }
        };
        Fixture fixture = new Fixture(new FactoryStorage(directory, operations));
        fixture.prepare(); fixture.recover();
        assertEquals(List.of("write " + JOURNAL, "write " + RECEIPTS, "write " + LEDGER,
                "write " + RECEIPTS, "delete " + JOURNAL), commits);
        assertEquals(COLLECTED.session().checkpoint(), fixture.factory.load().orElseThrow());
    }

    @ParameterizedTest @MethodSource("serviceFailures")
    void uncertainLocalWriteBlocksStaleServiceCommandsCachedReceiptsAndMenus(boolean roster, Fault fault) throws IOException {
        if (roster) new FactoryOrganizationStore(directory).save(new FactoryOrganization("team", ACTOR, List.of(ACTOR)));
        else seed();
        var packet = FactoryRelayPacket.request("hub_a", "hub_b", PREVIOUS, ACTOR, List.of("status"));
        var receipts = new FactoryRelayReceiptStore(directory);
        if (!roster) {
            // A different cached response still must not bypass the family's pause.
            packet = FactoryRelayPacket.request("hub_a", "hub_b", new UUID(0, 22), ACTOR, List.of("status"));
        }
        receipts.begin(packet.requestId(), FactoryRelayPacketCodec.fingerprint(packet));
        receipts.complete(packet.requestId(), FactoryRelayPacketCodec.fingerprint(packet), "cached response");
        var operations = new FaultOperations(directory.resolve(roster ? ROSTER : LEDGER), 1, false, fault);
        var storage = new FactoryStorage(directory, operations);
        List<String> replies = new ArrayList<>(), warnings = new ArrayList<>();
        FactoryService service = new FactoryService(storage, Runnable::run, Runnable::run,
                () -> { fail("Paused menu must not inspect online players"); return List.of(); }, warnings::add, new PlayerRequestGate());
        operations.armed = true;
        service.execute(ACTOR, roster ? new String[] {"org", "add", MEMBERS.get(1).toString()}
                : new String[] {"advance", "2", "1"}, replies::add);
        assertTrue(replies.getLast().contains("结果待确认"));
        Map<String, String> visible = snapshot();
        service.execute(ACTOR, new String[] {"status"}, replies::add);
        assertTrue(replies.getLast().contains("已暂停"));
        service.inspectOrganization(ACTOR, ignored -> fail("Paused menu returned stale roster"), replies::add);
        assertTrue(replies.getLast().contains("已暂停"));
        service.executeRelayed(packet, replies::add);
        assertNull(replies.getLast(), "No cached terminal reply while any factory commit is uncertain");
        assertThrows(FactoryStorage.CommitUncertainException.class, () -> service.relayReceipts().find(PREVIOUS));
        assertEquals(visible, snapshot());
        assertTrue(warnings.stream().anyMatch(value -> value.contains("Factory storage paused")));
        service.close();
        FactoryService restarted = new FactoryService(new FactoryStorage(directory), Runnable::run, Runnable::run, List::of, warnings::add, new PlayerRequestGate());
        restarted.executeRelayed(packet, replies::add);
        assertEquals("cached response", replies.getLast());
        if (roster) assertEquals(fault == Fault.BEFORE ? 1 : 2, new FactoryOrganizationStore(directory).load().orElseThrow().members().size());
        else assertEquals(fault == Fault.BEFORE ? 2 : 3, new FactoryCheckpointStore(directory).load().orElseThrow().tick());
        assertEquals(visible, snapshot());
        restarted.close();
    }

    @ParameterizedTest @EnumSource(Record.class)
    void unsupportedAtomicMoveDoesNotFenceOrFallBackAndCanRetry(Record record) throws IOException {
        seed();
        var fail = new AtomicBoolean(true);
        Fixture fixture = new Fixture(new FactoryStorage(directory, new FactoryStorage.FileOperations() {
            @Override void move(Path temporary, Path target, boolean replace) throws IOException {
                if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "fixture");
                super.move(temporary, target, replace);
            }
        }));
        Map<String, String> before = snapshot();
        IOException failure = assertThrows(IOException.class, () -> write(fixture, record));
        assertFalse(failure instanceof FactoryStorage.CommitUncertainException);
        fixture.storage.requireAvailable();
        assertEquals(before, snapshot());
        write(fixture, record);
        assertNotEquals(before, snapshot());
    }

    @ParameterizedTest @EnumSource(Record.class)
    void recoveryBarrierFailuresRefuseReadsAndRetryWithoutMutatingRecords(Record record) throws IOException {
        seed();
        new FactoryRelayTransactionStore(directory).prepare(BEFORE.checkpoint(), COLLECTED.session().checkpoint(),
                REQUEST, DIGEST, COLLECTED.message());
        var fail = new AtomicBoolean();
        Fixture fixture = new Fixture(new FactoryStorage(directory, new FactoryStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (fail.getAndSet(false)) throw new IOException("recovery directory unavailable");
                super.forceDirectory(path);
            }
        }));
        Map<String, String> before = snapshot();
        fail.set(true);
        assertThrows(IOException.class, () -> read(fixture, record));
        fixture.storage.requireAvailable();
        assertEquals(before, snapshot());
        read(fixture, record);
        if (record != Record.JOURNAL) assertEquals(before, snapshot());
        else assertEquals(COLLECTED.session().checkpoint(), fixture.factory.load().orElseThrow());
    }

    @Test
    void failedNewParentBarrierCompletesBeforeCreatingChildrenOnRetry() throws IOException {
        Path data = directory.resolve("new/parent/data");
        var fail = new AtomicBoolean(true);
        var retried = new AtomicBoolean();
        FactoryStorage storage = new FactoryStorage(data, new FactoryStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory)) {
                    if (fail.getAndSet(false)) throw new IOException("parent barrier failed");
                    retried.set(true);
                }
                super.forceDirectory(path);
            }
        });
        var roster = new FactoryOrganizationStore(storage);
        var value = new FactoryOrganization("team", ACTOR, MEMBERS);
        assertThrows(IOException.class, () -> roster.save(value));
        assertTrue(Files.isDirectory(directory.resolve("new")));
        assertFalse(Files.exists(data));
        storage.requireAvailable();
        roster.save(value);
        assertTrue(retried.get());
        assertEquals(value, new FactoryOrganizationStore(data).load().orElseThrow());
    }

    @Test
    void precommitDirectoryFailureKeepsTheOldLedgerAndCanRetryInTheSameFamily() throws IOException {
        seed();
        var fail = new AtomicBoolean();
        Fixture fixture = new Fixture(new FactoryStorage(directory, new FactoryStorage.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory) && fail.getAndSet(false)) throw new IOException("precommit error");
                super.forceDirectory(path);
            }
        }));
        Map<String, String> before = snapshot();
        fail.set(true);
        assertThrows(IOException.class, () -> fixture.factory.save(COLLECTED.session().checkpoint()));
        fixture.storage.requireAvailable();
        assertEquals(before, snapshot());
        fixture.factory.save(COLLECTED.session().checkpoint());
        assertEquals(COLLECTED.session().checkpoint(), fixture.factory.load().orElseThrow());
    }

    private void seed() throws IOException {
        var storage = new FactoryStorage(directory);
        new FactoryCheckpointStore(storage).save(BEFORE.checkpoint());
        new FactoryOrganizationStore(storage).save(new FactoryOrganization("team", ACTOR, MEMBERS));
        var receipts = new FactoryRelayReceiptStore(storage);
        receipts.begin(PREVIOUS, DIGEST); receipts.complete(PREVIOUS, DIGEST, "old response");
    }

    private static void assertFenced(Fixture f, IOException original) {
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, f.factory::load));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, f.organizations::load));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, () -> f.receipts.find(PREVIOUS)));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, f.receipts::size));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, () -> f.receipts.begin(PREVIOUS, DIGEST)));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, () -> f.receipts.complete(PREVIOUS, DIGEST, "old response")));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, () -> f.factory.save(BEFORE.checkpoint())));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class,
                () -> f.organizations.save(new FactoryOrganization("changed", ACTOR, List.of(ACTOR)))));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, f::prepare));
        assertSame(original, assertThrows(FactoryStorage.CommitUncertainException.class, f::recover));
    }

    private static void write(Fixture f, Record record) throws IOException {
        switch (record) {
            case LEDGER -> f.factory.save(COLLECTED.session().checkpoint());
            case ROSTER -> f.organizations.save(new FactoryOrganization("changed", ACTOR, List.of(ACTOR)));
            case RECEIPTS -> f.receipts.begin(REQUEST, DIGEST);
            case JOURNAL -> f.prepare();
        }
    }

    private static void read(Fixture f, Record record) throws IOException {
        switch (record) {
            case LEDGER -> f.factory.load();
            case ROSTER -> f.organizations.load();
            case RECEIPTS -> new FactoryRelayReceiptStore(f.storage);
            case JOURNAL -> f.recover();
        }
    }

    private Map<String, String> snapshot() throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                files.put(directory.relativize(path).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(path)));
        }
        return files;
    }

    private static FactorySession readyForCollection() {
        FactorySession session = FactorySession.start(MEMBERS);
        session = session.command(ACTOR, new String[] {"station", "queue", "factory:frame", "1", "1"}).session();
        return session.command(ACTOR, new String[] {"advance", "0", "2"}).session();
    }

    private static Stream<Arguments> transactionFailures() {
        return Stream.of(Stage.values()).flatMap(stage -> Stream.of(Fault.values()).map(fault -> Arguments.of(stage, fault)));
    }

    private static Stream<Arguments> serviceFailures() {
        return Stream.of(false, true).flatMap(roster -> Stream.of(Fault.values()).map(fault -> Arguments.of(roster, fault)));
    }

    private static final class Fixture {
        final FactoryStorage storage;
        final FactoryCheckpointStore factory;
        final FactoryOrganizationStore organizations;
        final FactoryRelayReceiptStore receipts;
        final FactoryRelayTransactionStore transactions;
        Fixture(FactoryStorage storage) throws IOException {
            this.storage = storage;
            factory = new FactoryCheckpointStore(storage); organizations = new FactoryOrganizationStore(storage);
            receipts = new FactoryRelayReceiptStore(storage); transactions = new FactoryRelayTransactionStore(storage);
        }
        void prepare() throws IOException {
            transactions.prepare(BEFORE.checkpoint(), COLLECTED.session().checkpoint(), REQUEST, DIGEST, COLLECTED.message());
        }
        void recover() throws IOException { transactions.recover(factory, receipts); }
    }

    private static final class FaultOperations extends FactoryStorage.FileOperations {
        final Path target;
        final int occurrence;
        final boolean deletion;
        final Fault fault;
        boolean armed, triggered;
        int calls;
        Path pendingDirectory;
        FaultOperations(Path target, int occurrence, boolean deletion, Fault fault) {
            this.target = target; this.occurrence = occurrence; this.deletion = deletion; this.fault = fault;
        }
        @Override void move(Path temporary, Path path, boolean replace) throws IOException {
            boolean selected = armed && !deletion && path.equals(target) && ++calls == occurrence;
            if (selected && fault == Fault.BEFORE) failNow();
            super.move(temporary, path, replace);
            if (selected && fault == Fault.AFTER) failNow();
            if (selected && fault == Fault.DIRECTORY) pendingDirectory = path.getParent();
        }
        @Override void remove(Path path) throws IOException {
            boolean selected = armed && deletion && path.equals(target);
            if (selected && fault == Fault.BEFORE) failNow();
            super.remove(path);
            if (selected && fault == Fault.AFTER) failNow();
            if (selected && fault == Fault.DIRECTORY) pendingDirectory = path.getParent();
        }
        @Override void forceDirectory(Path path) throws IOException {
            if (path.equals(pendingDirectory)) failNow();
            super.forceDirectory(path);
        }
        private void failNow() throws IOException { triggered = true; throw new IOException("injected uncertain " + fault); }
    }
}
