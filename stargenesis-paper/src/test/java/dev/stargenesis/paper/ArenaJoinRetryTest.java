package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignCodec;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ArenaJoinRetryTest {
    private static final UUID HOST = new UUID(0, 1), MEMBER = new UUID(0, 2), ROOM = new UUID(0, 100);
    @TempDir Path directory;

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void sameSeatRetrySucceedsWithoutStorageButChangingSeatsStillRequiresCommit(boolean relayed) throws Exception {
        ArenaRoom room = lobby();
        try (Fixture fixture = new Fixture(room)) {
            fixture.operations.rejectSync = true;
            byte[] saved = fixture.bytes();
            for (int attempt = 0; attempt < 3; attempt++)
                assertEquals(success("red:1"), fixture.join(relayed, "red:1", room.revision()));
            assertEquals(0, fixture.operations.calls, "A same-seat retry must not reach storage");
            assertArrayEquals(saved, fixture.bytes());
            assertTrue(fixture.notifications.isEmpty());
            assertTrue(fixture.join(relayed, "red:2", room.revision()).contains("Slot is already taken"));
            assertTrue(fixture.join(relayed, "red:9", room.revision()).contains("Unknown slot"));
            if (relayed) assertTrue(fixture.join(true, "red:1", room.revision() - 1).contains("Room revision is 2"));
            assertEquals(0, fixture.operations.calls);

            String failedMove = fixture.join(relayed, "blue:1", room.revision());
            if (relayed) assertNull(failedMove); else assertTrue(failedMove.contains("竞技房间未保存，旧状态仍有效"));
            assertEquals(1, fixture.operations.calls, "An actual seat change must attempt a durable commit");
            assertArrayEquals(saved, fixture.bytes());
            fixture.store.requireAvailable();
            assertEquals(success("red:1"), fixture.join(relayed, "red:1", room.revision()));
            assertEquals(1, fixture.operations.calls, "A failed change must preserve the original seat in memory");

            fixture.operations.rejectSync = false;
            assertEquals(success("blue:1"), fixture.join(relayed, "blue:1", room.revision()));
            ArenaRoom.Data committed = ArenaRoomCheckpointCodec.decode(fixture.bytes());
            assertEquals(room.revision() + 1, committed.revision());
            assertEquals(2, committed.seats().size());
            assertEquals(HOST, committed.seats().get("blue:1"));
            assertFalse(committed.seats().containsKey("red:1"));
            assertEquals(room.checkpoint().world(), committed.world());
            int calls = fixture.operations.calls;
            byte[] changed = fixture.bytes();
            fixture.operations.rejectSync = true;
            assertEquals(success("blue:1"), fixture.join(relayed, "blue:1", committed.revision()));
            if (relayed) assertTrue(fixture.join(true, "blue:1", room.revision()).contains("Room revision is 3"));
            assertEquals(calls, fixture.operations.calls);
            assertArrayEquals(changed, fixture.bytes());
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void uncertainCommitStillFencesAnOtherwiseIdempotentJoin(boolean relayed) throws Exception {
        ArenaRoom room = lobby();
        try (Fixture fixture = new Fixture(room)) {
            byte[] saved = fixture.bytes();
            fixture.operations.rejectMove = true;
            String failedMove = fixture.join(relayed, "blue:1", room.revision());
            if (relayed) assertNull(failedMove); else assertTrue(failedMove.contains("结果待确认"));
            assertThrows(ArenaRoomStore.CommitUncertainException.class, fixture.store::requireAvailable);
            int calls = fixture.operations.calls;
            String retry = fixture.join(relayed, "red:1", room.revision());
            if (relayed) assertNull(retry); else assertTrue(retry.contains("存储已暂停"));
            assertEquals(calls, fixture.operations.calls);
            assertArrayEquals(saved, fixture.bytes());
            assertTrue(fixture.notifications.isEmpty());
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void sameSeatCannotBypassTheStartedRosterLock(boolean relayed) throws Exception {
        ArenaRoom room = lobby();
        room.join(new UUID(0, 3), "blue:1");
        room.join(new UUID(0, 4), "blue:2");
        room.start(HOST, 1);
        try (Fixture fixture = new Fixture(room)) {
            fixture.operations.rejectSync = true;
            byte[] saved = fixture.bytes();
            assertTrue(fixture.join(relayed, "red:1", room.revision()).contains("The roster is locked after the match starts"));
            assertEquals(0, fixture.operations.calls);
            assertArrayEquals(saved, fixture.bytes());
        }
    }

    private static String success(String slot) { return "已加入竞技房间 " + ROOM + " 的 " + slot + "。"; }

    private ArenaRoom lobby() throws IOException {
        ArenaRuleset rules;
        try (var input = getClass().getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            rules = (ArenaRuleset) new DesignCodec().load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        ArenaRoom room = new ArenaRoom(ROOM, HOST, rules);
        room.join(HOST, "red:1");
        room.join(MEMBER, "red:2");
        return room;
    }

    private final class Fixture implements AutoCloseable {
        final FaultOperations operations = new FaultOperations();
        final ArenaRoomStore store = new ArenaRoomStore(directory, operations);
        final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
        final AtomicLong clock = new AtomicLong(1);
        final List<String> notifications = new ArrayList<>();
        final ArenaMatchService service;

        Fixture(ArenaRoom room) throws Exception {
            new ArenaRoomStore(directory).save(room.checkpoint());
            PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("published"), new DesignCodec());
            releases.seedBundled(room.ruleset());
            Logger logger = Logger.getAnonymousLogger();
            logger.setUseParentHandlers(false);
            var environment = new ArenaMatchService.Environment(queue::add, ignored -> { },
                    (player, message) -> notifications.add(message), logger, clock::get);
            service = new ArenaMatchService(releases, store, new ArenaNetworkPolicy("local", ""), null, environment);
            service.start();
            List<String> restored = new ArrayList<>();
            service.status(ROOM, new UUID(0, 999), restored::add);
            awaitReply(restored);
            assertTrue(restored.getFirst().contains("revision " + room.revision()));
            operations.calls = 0;
        }

        String join(boolean relayed, String slot, long revision) throws InterruptedException {
            clock.addAndGet(1_000_000_000L);
            List<String> replies = new ArrayList<>();
            if (relayed) service.executeRelayed(HOST, ArenaRelayCommand.parse(
                    List.of("join", ROOM.toString(), Long.toString(revision), slot)),
                    System.currentTimeMillis() + 30_000, replies::add);
            else service.join(ROOM, HOST, slot, replies::add);
            awaitReply(replies);
            assertEquals(1, replies.size());
            return replies.getFirst();
        }

        private void awaitReply(List<String> replies) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (replies.isEmpty()) {
                Runnable task = queue.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                assertNotNull(task, "Arena worker did not deliver the reply");
                task.run();
            }
        }

        byte[] bytes() throws IOException { return Files.readAllBytes(directory.resolve("arena-matches/" + ROOM + ".match")); }
        @Override public void close() { service.closeAll(); }
    }

    private static final class FaultOperations extends ArenaRoomStore.FileOperations {
        boolean rejectSync, rejectMove;
        int calls;
        @Override void forceDirectory(Path path) throws IOException {
            calls++;
            if (rejectSync) throw new IOException("injected precommit sync failure");
            super.forceDirectory(path);
        }
        @Override void move(Path temporary, Path target) throws IOException {
            calls++;
            if (rejectMove) throw new IOException("injected uncertain move failure");
            super.move(temporary, target);
        }
    }
}
