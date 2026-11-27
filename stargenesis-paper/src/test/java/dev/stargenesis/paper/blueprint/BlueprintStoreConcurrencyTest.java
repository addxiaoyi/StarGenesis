package dev.stargenesis.paper.blueprint;

import dev.stargenesis.api.design.DesignId;
import dev.stargenesis.api.design.DesignPermissions;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.design.Blueprint;
import dev.stargenesis.design.BlueprintWorkspace;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.paper.runtime.DocumentWriteRace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintStoreConcurrencyTest {
    private static final UUID OWNER = new UUID(0, 950), EDITOR = new UUID(0, 951);
    private static final DesignId ID = new DesignId("player:concurrent-blueprint");
    @TempDir Path root;

    @Test void concurrentCreationCannotReplaceTheFirstDocument() throws Exception { race(false, false); }
    @Test void concurrentSaveRechecksTheCommittedHash() throws Exception { race(true, false); }
    @Test void concurrentCreationCannotExceedTheLastDirectorySlot() throws Exception { race(false, true); }

    private void race(boolean update, boolean lastSlot) throws Exception {
        var other = new BlueprintStore(root, new DesignCodec());
        var initial = other.newBlueprint(OWNER, ID);
        if (update) initial = other.save(OWNER, initial, "");
        if (lastSlot) for (int i = 0; i < BlueprintStore.MAX_BLUEPRINTS_PER_PLAYER - 1; i++)
            other.save(OWNER, other.newBlueprint(OWNER, new DesignId("player:seed-" + i)), "");
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new BlueprintStore(root, new DesignCodec(), (file, bytes) -> {
            DocumentWriteRace.hold(writing, release);
            BlueprintStore.writeAtomic(file, bytes);
        });
        var winner = moved(initial, 1);
        var contender = lastSlot ? other.newBlueprint(OWNER, new DesignId("player:last-slot")) : moved(initial, 2);
        String base = update ? initial.metadata().hash() : "";
        var saved = DocumentWriteRace.rejectsContender(() -> first.save(OWNER, winner, base),
                () -> other.save(OWNER, contender, base), writing, release);
        assertEquals(saved, other.load(OWNER, ID).orElseThrow());
        assertEquals(lastSlot ? BlueprintStore.MAX_BLUEPRINTS_PER_PLAYER : 1, other.list(OWNER).size());
    }

    @Test void cloneChecksPermissionAfterConcurrentAuthorRevocation() throws Exception {
        var other = new BlueprintStore(root, new DesignCodec());
        var initial = other.newBlueprint(OWNER, ID);
        var shared = permissions(initial, new DesignPermissions(true, true, Set.of(EDITOR)));
        var saved = other.save(OWNER, shared, "");
        var revoked = permissions(saved, new DesignPermissions(false, false, Set.of()));
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new BlueprintStore(root, new DesignCodec(), (file, bytes) -> {
            DocumentWriteRace.hold(writing, release);
            BlueprintStore.writeAtomic(file, bytes);
        });
        var updated = DocumentWriteRace.rejectsContender(() -> first.save(OWNER, revoked, saved.metadata().hash()), () -> {
            try { return other.cloneBlueprint(EDITOR, OWNER, ID, new DesignId("player:late-copy")); }
            catch (SecurityException denied) { throw new java.io.IOException("Permission revoked", denied); }
        }, writing, release);
        assertEquals(updated, other.load(OWNER, ID).orElseThrow());
        assertTrue(other.list(EDITOR).isEmpty());
    }

    private static Blueprint moved(Blueprint value, int x) {
        var workspace = new BlueprintWorkspace(value);
        workspace.move("core", x, 0, 0);
        return workspace.current();
    }

    @Test void failedPublicationKeepsTheSavedBytesAndReleasesTheDirectoryLock() throws Exception {
        var store = new BlueprintStore(root, new DesignCodec());
        var saved = store.save(OWNER, store.newBlueprint(OWNER, ID), "");
        Path file;
        try (var files = Files.list(root.resolve(OWNER.toString()))) { file = files.findFirst().orElseThrow(); }
        byte[] before = Files.readAllBytes(file);
        var failing = new BlueprintStore(root, new DesignCodec(), (target, bytes) -> { throw new IOException("Injected"); });
        assertThrows(IOException.class, () -> failing.save(OWNER, moved(saved, 1), saved.metadata().hash()));
        assertArrayEquals(before, Files.readAllBytes(file));
        var retry = new BlueprintStore(root, new DesignCodec());
        var updated = retry.save(OWNER, moved(saved, 2), saved.metadata().hash());
        assertEquals(updated, store.load(OWNER, ID).orElseThrow());
    }

    private static Blueprint permissions(Blueprint value, DesignPermissions permissions) {
        var old = value.metadata();
        return new Blueprint(new DesignMetadata(old.id(), old.schemaVersion(), old.version(), old.author(),
                old.source(), old.dependencies(), "", permissions), value.components(), value.connections());
    }
}
