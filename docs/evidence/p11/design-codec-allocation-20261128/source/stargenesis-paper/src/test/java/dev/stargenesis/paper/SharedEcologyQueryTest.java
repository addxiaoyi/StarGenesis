package dev.stargenesis.paper;

import dev.stargenesis.sim.EcologyCheckpoint;
import dev.stargenesis.sim.EcologySnapshot;
import dev.stargenesis.sim.EcologyWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SharedEcologyQueryTest {
    private static final UUID GROUP = new UUID(0, 501), OWNER = new UUID(0, 502), MEMBER = new UUID(0, 503);
    @TempDir Path directory;

    @Test
    void queuedQueriesObserveEarlierCommitsAndRevocationWithoutChangingSavedState() throws IOException {
        EcologyGroupRecord initial = group();
        EcologyGroupStore store = new EcologyGroupStore(directory);
        store.save(initial);
        List<Runnable> queue = new ArrayList<>();
        List<String> replies = new ArrayList<>();
        List<SharedEcologyService.View> views = new ArrayList<>();
        SharedEcologyService service = new SharedEcologyService(store, queue::add, Runnable::run, List::of,
                message -> fail(message), new PlayerRequestGate());
        service.execute(OWNER, new String[] {"step", GROUP.toString(), "0"}, replies::add);
        service.execute(MEMBER, new String[] {"status", GROUP.toString()}, replies::add);
        service.execute(OWNER, new String[] {"remove", GROUP.toString(), MEMBER.toString()}, replies::add);
        service.execute(MEMBER, new String[] {"status", GROUP.toString()}, replies::add);
        service.inspect(MEMBER, views::add, message -> fail(message));
        assertEquals(5, queue.size());
        queue.removeFirst().run();
        byte[] advancedBytes = Files.readAllBytes(path());
        EcologyGroupRecord advanced = store.load(GROUP).orElseThrow();
        queue.removeFirst().run();
        assertEquals(status(advanced), replies.getLast());
        assertArrayEquals(advancedBytes, Files.readAllBytes(path()));
        queue.removeFirst().run();
        byte[] removedBytes = Files.readAllBytes(path());
        while (!queue.isEmpty()) queue.removeFirst().run();
        assertTrue(replies.getLast().contains("你不是该共享生态组成员"));
        assertTrue(views.getFirst().groups().isEmpty());
        assertArrayEquals(removedBytes, Files.readAllBytes(path()));
        assertEquals(0, initial.checkpoint().snapshot().tick());
        assertEquals(List.of(OWNER, MEMBER), initial.members());
        SharedEcologyCommands restarted = new SharedEcologyCommands(directory);
        assertEquals(status(store.load(GROUP).orElseThrow()),
                restarted.execute(OWNER, new String[] {"status", GROUP.toString()}));
        assertThrows(SecurityException.class,
                () -> restarted.execute(MEMBER, new String[] {"status", GROUP.toString()}));
        service.close();
    }

    @Test
    void rehashedGroupEnvelopeCannotAdmitAnInvalidEcologySnapshot() throws Exception {
        EcologyGroupRecord valid = group();
        new EcologyGroupStore(directory).save(valid);
        byte[] bytes = Files.readAllBytes(path());
        String hash = valid.checkpoint().snapshot().stateHash();
        int offset = new String(bytes, StandardCharsets.ISO_8859_1).indexOf(hash);
        assertTrue(offset >= 0 && offset + hash.length() <= bytes.length - 32);
        bytes[offset] = (byte) (bytes[offset] == '0' ? '1' : '0');
        byte[] checksum = MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(bytes, bytes.length - 32));
        System.arraycopy(checksum, 0, bytes, bytes.length - 32, 32);
        Files.write(path(), bytes);
        IOException failure = assertThrows(IOException.class, () -> new SharedEcologyCommands(directory));
        assertTrue(failure.getMessage().contains("Cannot restore ecology group checkpoint"));
        assertArrayEquals(bytes, Files.readAllBytes(path()));
    }

    @Test
    void saveValidatesSnapshotBeforeReplacingPreviouslyCommittedGroup() throws IOException {
        EcologyGroupRecord valid = group();
        EcologyGroupStore store = new EcologyGroupStore(directory);
        store.save(valid);
        byte[] original = Files.readAllBytes(path());
        var snapshot = valid.checkpoint().snapshot();
        String badHash = (snapshot.stateHash().charAt(0) == '0' ? "1" : "0") + snapshot.stateHash().substring(1);
        var invalid = new EcologySnapshot(snapshot.engineVersion(), snapshot.worldId(), snapshot.seed(),
                snapshot.tick(), snapshot.nutrient(), snapshot.waste(), snapshot.organisms(),
                snapshot.reactionInventory(), snapshot.habitatCells(), snapshot.statistics(), badHash);
        var checkpoint = new EcologyCheckpoint(valid.checkpoint().settings(), invalid, valid.checkpoint().energyBaseline());
        assertThrows(IOException.class, () -> store.save(valid.withCheckpoint(checkpoint)));
        assertArrayEquals(original, Files.readAllBytes(path()));
        assertEquals(status(valid), new SharedEcologyCommands(store)
                .execute(OWNER, new String[] {"status", GROUP.toString()}));
    }

    private Path path() { return directory.resolve("ecology-groups").resolve(GROUP + ".eco"); }

    private static EcologyGroupRecord group() {
        try (EcologyWorld world = new EcologyWorld(EcologySession.sharedSettings(GROUP))) {
            return new EcologyGroupRecord(GROUP, OWNER, List.of(OWNER, MEMBER), world.checkpoint());
        }
    }

    private static String status(EcologyGroupRecord group) {
        var snapshot = group.checkpoint().snapshot();
        return "共享生态 " + GROUP + " | 步数=" + snapshot.tick() + " | 种群=" + snapshot.organisms().size()
                + " | 成员=" + group.members().size() + "/8 | 哈希=" + snapshot.stateHash();
    }
}
