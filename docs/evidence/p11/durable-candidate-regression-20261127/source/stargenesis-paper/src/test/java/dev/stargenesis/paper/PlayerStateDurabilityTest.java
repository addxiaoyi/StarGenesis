package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class PlayerStateDurabilityTest {
    @TempDir Path directory;
    private final UUID owner = new UUID(0, 1);

    @Test void firstCommitFlushesTheEntireNewNamespaceAndThenTheRenamedRecord() throws IOException {
        Path data = directory.resolve("plugin");
        Path player = data.resolve("player-state").resolve(owner.toString());
        List<Path> forced = new ArrayList<>();
        var moved = new AtomicBoolean();
        var store = new PlayerStateFileStore(data, (temporary, target) -> {
            assertTrue(forced.containsAll(List.of(directory, data, data.resolve("player-state"), player)),
                    "Every newly created directory must have its parent and own entry flushed before commit");
            assertFalse(Files.exists(target));
            replace(temporary, target);
            forced.clear();
            moved.set(true);
        }, path -> {
            PlayerStateFileStore.forceDirectory(path);
            forced.add(path);
        });
        store.save(owner, "program", fields(1));
        assertTrue(moved.get());
        assertEquals(List.of(player), forced, "Success must wait for the post-rename directory barrier");
        assertArrayEquals(new byte[] {1}, new PlayerStateFileStore(data).load(owner, "program")
                .orElseThrow().get("draft"));
    }

    @Test void failedParentBarrierIsRetriedEvenWhenTheCreatedDirectoryNowExists() throws IOException {
        Path data = directory.resolve("plugin");
        var fail = new AtomicBoolean(true);
        var parentRetried = new AtomicBoolean();
        var store = new PlayerStateFileStore(data, PlayerStateDurabilityTest::replace, path -> {
            if (path.equals(directory)) {
                if (fail.getAndSet(false)) throw new IOException("new directory entry is not durable");
                parentRetried.set(true);
            }
            PlayerStateFileStore.forceDirectory(path);
        });
        assertThrows(IOException.class, () -> store.save(owner, "program", fields(1)));
        assertTrue(Files.isDirectory(data));
        assertFalse(Files.exists(store.path(owner, "program")));
        store.save(owner, "program", fields(2));
        assertTrue(parentRetried.get(), "A leftover directory must not skip its failed parent barrier");
        assertArrayEquals(new byte[] {2}, store.load(owner, "program").orElseThrow().get("draft"));
    }

    @Test void failedPreCommitDirectoryBarrierPreservesOldStateAndAllowsRetry() throws IOException {
        var original = new PlayerStateFileStore(directory);
        original.save(owner, "program", fields(1));
        byte[] before = Files.readAllBytes(original.path(owner, "program"));
        Path player = original.path(owner, "program").getParent();
        var fail = new AtomicBoolean(true);
        var store = new PlayerStateFileStore(directory, PlayerStateDurabilityTest::replace, path -> {
            if (path.equals(player) && fail.getAndSet(false)) throw new IOException("pre-commit sync failure");
            PlayerStateFileStore.forceDirectory(path);
        });
        IOException failure = assertThrows(IOException.class, () -> store.save(owner, "program", fields(2)));
        assertFalse(failure instanceof PlayerStateFileStore.CommitUncertainException);
        assertArrayEquals(before, Files.readAllBytes(original.path(owner, "program")));
        store.save(owner, "program", fields(3));
        assertArrayEquals(new byte[] {3}, store.load(owner, "program").orElseThrow().get("draft"));
    }

    @Test void failedPostCommitBarrierFencesStaleSessionsAcrossPlayersAndDomains() throws IOException {
        var original = new PlayerStateFileStore(directory);
        original.save(owner, "program", fields(1));
        var moved = new AtomicBoolean();
        var store = new PlayerStateFileStore(directory, (temporary, target) -> {
            replace(temporary, target);
            moved.set(true);
        }, path -> {
            if (moved.get()) throw new IOException("post-rename sync failure");
            PlayerStateFileStore.forceDirectory(path);
        });
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(owner, "program", fields(2)));
        byte[] visible = Files.readAllBytes(store.path(owner, "program"));
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> store.load(owner, "program"));
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(owner, "program", fields(1)));
        UUID another = new UUID(0, 2);
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> store.load(another, "laboratory"));
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(another, "laboratory", fields(9)));
        assertFalse(Files.exists(store.path(another, "laboratory")));
        assertArrayEquals(visible, Files.readAllBytes(store.path(owner, "program")));
        try (var paths = Files.list(store.path(owner, "program").getParent())) {
            assertEquals(1, paths.count());
        }
        var restarted = new PlayerStateFileStore(directory);
        assertArrayEquals(new byte[] {2}, restarted.load(owner, "program").orElseThrow().get("draft"));
        assertArrayEquals(new byte[] {12}, restarted.load(owner, "program").orElseThrow().get("saved"));
        restarted.save(owner, "program", fields(3));
        assertArrayEquals(new byte[] {3}, restarted.load(owner, "program").orElseThrow().get("draft"));
    }

    @Test void moveThatCommitsThenThrowsCannotBeRetriedUsingOldState() throws IOException {
        new PlayerStateFileStore(directory).save(owner, "program", fields(1));
        var store = new PlayerStateFileStore(directory, (temporary, target) -> {
            replace(temporary, target);
            throw new IOException("lost commit result");
        });
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(owner, "program", fields(2)));
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(owner, "program", fields(1)));
        assertArrayEquals(new byte[] {2}, new PlayerStateFileStore(directory).load(owner, "program")
                .orElseThrow().get("draft"));
    }

    @Test void ambiguousMoveFailureAlsoFencesWhenTheOldRecordIsStillVisible() throws IOException {
        new PlayerStateFileStore(directory).save(owner, "program", fields(1));
        var store = new PlayerStateFileStore(directory, (temporary, target) -> {
            throw new IOException("no reliable commit result");
        });
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(owner, "program", fields(2)));
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> store.load(owner, "program"));
        assertArrayEquals(new byte[] {1}, new PlayerStateFileStore(directory).load(owner, "program")
                .orElseThrow().get("draft"));
    }

    @Test void explicitlyUnsupportedAtomicMoveDoesNotFenceOrFallBackToOrdinaryMove() throws IOException {
        new PlayerStateFileStore(directory).save(owner, "program", fields(1));
        var fail = new AtomicBoolean(true);
        var store = new PlayerStateFileStore(directory, (temporary, target) -> {
            if (fail.getAndSet(false)) throw new AtomicMoveNotSupportedException(
                    temporary.toString(), target.toString(), "atomic replacement unavailable");
            replace(temporary, target);
        });
        assertThrows(AtomicMoveNotSupportedException.class, () -> store.save(owner, "program", fields(2)));
        assertArrayEquals(new byte[] {1}, store.load(owner, "program").orElseThrow().get("draft"));
        store.save(owner, "program", fields(3));
        assertArrayEquals(new byte[] {3}, store.load(owner, "program").orElseThrow().get("draft"));
    }

    @Test void recoveryRequiresDirectoryBarriersWithoutRewritingTheRecord() throws IOException {
        var original = new PlayerStateFileStore(directory);
        original.save(owner, "program", fields(2));
        Path target = original.path(owner, "program");
        byte[] before = Files.readAllBytes(target);
        var modified = Files.getLastModifiedTime(target);
        var fail = new AtomicBoolean(true);
        List<Path> forced = new ArrayList<>();
        var restarted = new PlayerStateFileStore(directory, (temporary, ignored) -> {
            fail("Reading a recovered record must not replace it");
        }, path -> {
            forced.add(path);
            if (path.equals(target.getParent()) && fail.getAndSet(false)) throw new IOException("recovery sync failed");
            PlayerStateFileStore.forceDirectory(path);
        });
        assertThrows(IOException.class, () -> restarted.load(owner, "program"));
        assertArrayEquals(new byte[] {2}, restarted.load(owner, "program").orElseThrow().get("draft"));
        assertTrue(forced.containsAll(List.of(directory.getParent(), directory,
                directory.resolve("player-state"), target.getParent())));
        assertArrayEquals(before, Files.readAllBytes(target));
        assertEquals(modified, Files.getLastModifiedTime(target));
    }

    @Test void unsupportedDirectorySyncAfterRenameAlsoFences() throws IOException {
        var moved = new AtomicBoolean();
        var store = new PlayerStateFileStore(directory, (temporary, target) -> {
            replace(temporary, target);
            moved.set(true);
        }, path -> {
            if (moved.get()) throw new UnsupportedOperationException("directory sync unsupported");
            PlayerStateFileStore.forceDirectory(path);
        });
        assertThrows(PlayerStateFileStore.CommitUncertainException.class,
                () -> store.save(owner, "program", fields(2)));
        assertThrows(PlayerStateFileStore.CommitUncertainException.class, () -> store.load(owner, "program"));
        assertArrayEquals(new byte[] {2}, new PlayerStateFileStore(directory).load(owner, "program")
                .orElseThrow().get("draft"));
    }

    private static Map<String, byte[]> fields(int value) {
        return Map.of("draft", new byte[] {(byte) value}, "saved", new byte[] {(byte) (value + 10)});
    }

    private static void replace(Path temporary, Path target) throws IOException {
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
