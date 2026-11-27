package dev.stargenesis.paper;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class RelayOutboxDurabilityTest {
    private static final UUID ID = new UUID(0, 1), NEXT = new UUID(0, 2);
    private static final byte[] PACKET = {1, 2, 3};
    @TempDir Path directory;

    enum Domain {
        PROTOCOL("protocol-relay"), FACTORY("factory-relay"), ARENA("arena-relay");
        final String folder;
        Domain(String folder) { this.folder = folder; }
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void creationWaitsForNamespaceAndRecordDirectoryFlush(Domain domain) throws IOException {
        Path data = directory.resolve("data"), outbox = data.resolve(domain.folder).resolve("outbox");
        List<Path> forced = new ArrayList<>();
        var store = store(domain, data, new RelayStoragePaths.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException { super.forceDirectory(path); forced.add(path); }
            @Override void move(Path temporary, Path target) throws IOException {
                assertTrue(forced.containsAll(List.of(directory, data, outbox.getParent(), outbox)));
                assertArrayEquals(PACKET, Files.readAllBytes(temporary));
                assertFalse(Files.exists(target));
                super.move(temporary, target);
                forced.clear();
            }
        });
        store.save(ID, PACKET);
        assertEquals(List.of(outbox), forced, "A successful creation must include the final directory barrier");
        assertArrayEquals(PACKET, fresh(domain, data).load(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void partiallyCreatedAncestorsCompleteTheirFailedBarrierBeforeRetry(Domain domain) throws IOException {
        Path data = directory.resolve("new/parent/data");
        var fail = new AtomicBoolean(true);
        var retried = new AtomicBoolean();
        var store = store(domain, data, new RelayStoragePaths.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(directory)) {
                    if (fail.getAndSet(false)) throw new IOException("new parent is not durable");
                    retried.set(true);
                }
                super.forceDirectory(path);
            }
        });
        assertThrows(IOException.class, () -> store.save(ID, PACKET));
        assertFalse(store.paused());
        assertTrue(Files.isDirectory(directory.resolve("new")));
        assertFalse(Files.exists(data));
        store.save(ID, PACKET);
        assertTrue(retried.get());
        assertArrayEquals(PACKET, store.load(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void preCommitDirectoryFailurePreservesPriorPacketsAndAllowsRetry(Domain domain) throws IOException {
        fresh(domain, directory).save(ID, PACKET);
        Path outbox = path(domain, ID).getParent();
        var fail = new AtomicBoolean(true);
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(outbox) && fail.getAndSet(false)) throw new IOException("pre-commit directory error");
                super.forceDirectory(path);
            }
        });
        assertThrows(IOException.class, () -> store.save(NEXT, PACKET));
        assertFalse(store.paused());
        assertFalse(Files.exists(path(domain, NEXT)));
        assertArrayEquals(PACKET, Files.readAllBytes(path(domain, ID)));
        store.save(NEXT, PACKET);
        assertEquals(2, store.loadAll().size());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void renameThatCommitsThenThrowsFencesEveryOperation(Domain domain) throws IOException {
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                super.move(temporary, target);
                throw new IOException("lost rename result");
            }
        });
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.save(ID, PACKET));
        assertFenced(store);
        assertArrayEquals(PACKET, Files.readAllBytes(path(domain, ID)));
        assertArrayEquals(PACKET, fresh(domain, directory).load(ID).orElseThrow());
        try (var entries = Files.list(path(domain, ID).getParent())) { assertEquals(1, entries.count()); }
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void postRenameSyncFailureCannotDispatchRetryOrRemoveTheVisibleRecord(Domain domain) throws IOException {
        var moved = new AtomicBoolean();
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                super.move(temporary, target); moved.set(true);
            }
            @Override void forceDirectory(Path path) throws IOException {
                if (moved.get()) throw new IOException("post-rename directory error");
                super.forceDirectory(path);
            }
        });
        var failure = assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.save(ID, PACKET));
        String message = RelayStoragePaths.failureMessage("请求未能排队：", failure);
        assertTrue(message.contains("已暂停") && message.contains("待确认") && message.contains("重启服务器"));
        assertFalse(message.contains("未能排队"));
        assertEquals("请求未能排队：invalid", RelayStoragePaths.failureMessage("请求未能排队：", new IOException("invalid")));
        assertFenced(store);
        var restarted = fresh(domain, directory);
        restarted.save(ID, PACKET);
        assertThrows(IOException.class, () -> restarted.save(ID, new byte[] {9}));
        assertArrayEquals(PACKET, restarted.load(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void explicitlyUnsupportedAtomicMoveIsRetryableWithoutNonAtomicFallback(Domain domain) throws IOException {
        var fail = new AtomicBoolean(true);
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException {
                if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(temporary.toString(), target.toString(), "unsupported");
                super.move(temporary, target);
            }
        });
        assertThrows(IOException.class, () -> store.save(ID, PACKET));
        assertFalse(store.paused());
        assertFalse(Files.exists(path(domain, ID)));
        store.save(ID, PACKET);
        assertArrayEquals(PACKET, store.load(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void ambiguousRenameFailureFencesEvenWithNoVisibleNewRecord(Domain domain) throws IOException {
        fresh(domain, directory).save(ID, PACKET);
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException { throw new IOException("rename failed"); }
        });
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.save(NEXT, PACKET));
        assertFenced(store);
        assertFalse(Files.exists(path(domain, NEXT)));
        assertArrayEquals(PACKET, fresh(domain, directory).load(ID).orElseThrow());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void postDeleteSyncFailureFencesAndRestartConfirmsActualAbsence(Domain domain) throws IOException {
        fresh(domain, directory).save(ID, PACKET);
        var removed = new AtomicBoolean();
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override boolean remove(Path path) throws IOException {
                boolean result = super.remove(path); removed.set(true); return result;
            }
            @Override void forceDirectory(Path path) throws IOException {
                if (removed.get()) throw new IOException("post-delete directory error");
                super.forceDirectory(path);
            }
        });
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.remove(ID));
        assertFenced(store);
        assertFalse(Files.exists(path(domain, ID)));
        assertTrue(fresh(domain, directory).loadAll().isEmpty());
        assertFalse(fresh(domain, directory).remove(ID));
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void deleteThatTakesEffectThenThrowsDoesNotResurrectTheRecord(Domain domain) throws IOException {
        fresh(domain, directory).save(ID, PACKET);
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override boolean remove(Path path) throws IOException {
                super.remove(path); throw new IOException("lost delete result");
            }
        });
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.remove(ID));
        assertFenced(store);
        assertFalse(Files.exists(path(domain, ID)));
        assertTrue(fresh(domain, directory).load(ID).isEmpty());
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void failedDeleteWithUncertainResultRetainsOriginalBytesForRestart(Domain domain) throws IOException {
        fresh(domain, directory).save(ID, PACKET);
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override boolean remove(Path path) throws IOException { throw new IOException("uncertain delete"); }
        });
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.remove(ID));
        assertFenced(store);
        assertArrayEquals(PACKET, Files.readAllBytes(path(domain, ID)));
        var restarted = fresh(domain, directory);
        assertArrayEquals(PACKET, restarted.load(ID).orElseThrow());
        assertTrue(restarted.remove(ID));
    }

    @ParameterizedTest @MethodSource("recoveryOperations")
    void readsAndExactRetriesRequireTheRecoveryBarrierWithoutRewriting(Domain domain, int operation) throws IOException {
        fresh(domain, directory).save(ID, PACKET);
        Path record = path(domain, ID);
        var modified = Files.getLastModifiedTime(record);
        var fail = new AtomicBoolean(true);
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void forceDirectory(Path path) throws IOException {
                if (path.equals(record.getParent()) && fail.getAndSet(false)) throw new IOException("recovery barrier failed");
                super.forceDirectory(path);
            }
            @Override void move(Path temporary, Path target) { fail("Recovery and exact retry must not replace a packet"); }
        });
        assertThrows(IOException.class, () -> recoveryOperation(store, operation));
        assertFalse(store.paused());
        recoveryOperation(store, operation);
        assertEquals(modified, Files.getLastModifiedTime(record));
        assertArrayEquals(PACKET, Files.readAllBytes(record));
    }

    @ParameterizedTest @EnumSource(Domain.class)
    void pausingOneRelayDoesNotDisableOtherRelayStores(Domain domain) throws IOException {
        var store = store(domain, directory, new RelayStoragePaths.FileOperations() {
            @Override void move(Path temporary, Path target) throws IOException { throw new IOException("uncertain rename"); }
        });
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.save(ID, PACKET));
        for (Domain other : Domain.values()) if (other != domain) {
            var healthy = fresh(other, directory);
            healthy.save(ID, PACKET);
            assertArrayEquals(PACKET, healthy.load(ID).orElseThrow());
            assertFalse(healthy.paused());
        }
        assertFenced(store);
    }

    private static Stream<Arguments> recoveryOperations() {
        return Arrays.stream(Domain.values()).flatMap(domain -> Stream.of(0, 1, 2).map(op -> Arguments.of(domain, op)));
    }

    private static void recoveryOperation(Store store, int operation) throws IOException {
        switch (operation) {
            case 0 -> assertArrayEquals(PACKET, store.load(ID).orElseThrow());
            case 1 -> { assertEquals(1, store.loadAll().size()); assertArrayEquals(PACKET, store.loadAll().getFirst()); }
            case 2 -> store.save(ID, PACKET);
            default -> throw new AssertionError(operation);
        }
    }

    private static void assertFenced(Store store) {
        assertTrue(store.paused());
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.load(ID));
        assertThrows(RelayStoragePaths.CommitUncertainException.class, store::loadAll);
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.save(ID, PACKET));
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.save(NEXT, new byte[] {9}));
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.remove(ID));
        assertThrows(RelayStoragePaths.CommitUncertainException.class, () -> store.remove(NEXT));
    }

    private Path path(Domain domain, UUID id) { return directory.resolve(domain.folder).resolve("outbox").resolve(id + ".bin"); }
    private static Store fresh(Domain domain, Path data) { return store(domain, data, new RelayStoragePaths.FileOperations()); }

    private interface Store {
        void save(UUID id, byte[] packet) throws IOException;
        Optional<byte[]> load(UUID id) throws IOException;
        List<byte[]> loadAll() throws IOException;
        boolean remove(UUID id) throws IOException;
        boolean paused();
    }

    private static Store store(Domain domain, Path data, RelayStoragePaths.FileOperations operations) {
        if (domain == Domain.PROTOCOL) {
            var store = new ProtocolRelayOutboxStore(data, operations);
            return new Store() {
                public void save(UUID id, byte[] packet) throws IOException { store.save(id, packet); }
                public Optional<byte[]> load(UUID id) throws IOException { return store.load(id).map(ProtocolRelayOutboxStore.PendingRelay::packet); }
                public List<byte[]> loadAll() throws IOException { return store.loadAll().stream().map(ProtocolRelayOutboxStore.PendingRelay::packet).toList(); }
                public boolean remove(UUID id) throws IOException { return store.remove(id); }
                public boolean paused() { return store.isPaused(); }
            };
        }
        var store = domain == Domain.FACTORY ? new FactoryRelayOutboxStore(data, operations)
                : new PeerCommandOutboxStore(data, domain.folder, 8192, operations);
        return new Store() {
            public void save(UUID id, byte[] packet) throws IOException { store.save(id, packet); }
            public Optional<byte[]> load(UUID id) throws IOException { return store.load(id).map(PeerCommandOutboxStore.PendingRequest::packet); }
            public List<byte[]> loadAll() throws IOException { return store.loadAll().stream().map(PeerCommandOutboxStore.PendingRequest::packet).toList(); }
            public boolean remove(UUID id) throws IOException { return store.remove(id); }
            public boolean paused() { return store.isPaused(); }
        };
    }
}
