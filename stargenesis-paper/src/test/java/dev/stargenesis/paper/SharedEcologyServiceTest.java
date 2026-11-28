package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class SharedEcologyServiceTest {
    private static final UUID OWNER = new UUID(0, 1), MEMBER = new UUID(0, 2);
    @TempDir Path directory;
    private final AtomicLong clock = new AtomicLong();
    private final List<Runnable> queue = new ArrayList<>();
    private final List<String> replies = new ArrayList<>(), warnings = new ArrayList<>();
    private final AtomicInteger inspections = new AtomicInteger();
    private UUID group;

    @Test
    void commandsAndMenusShareActorQuotaBeforeSchedulingAndOtherMembersCanQuery() throws Exception {
        SharedEcologyService service = service(queue::add);
        Map<String, String> before = files();
        for (int i = 0; i < 2; i++) {
            service.execute(OWNER, new String[] {"status", group.toString()}, replies::add);
            service.inspect(OWNER, view -> assertEquals(1, view.groups().size()), replies::add);
        }
        for (int i = 0; i < 2_000; i++) {
            if (i % 2 == 0) service.execute(OWNER, new String[] {"disband", group.toString()}, replies::add);
            else service.inspect(OWNER, view -> fail("Rejected inspection ran"), replies::add);
        }
        assertEquals(4, queue.size());
        assertEquals(2_000, replies.size());
        assertTrue(replies.stream().allMatch(value -> value.contains("队列繁忙")));
        assertEquals(0, inspections.get());
        assertEquals(before, files());
        service.execute(MEMBER, new String[] {"status", group.toString()}, replies::add);
        assertEquals(5, queue.size());
        drain();
        assertEquals(2, inspections.get());
        assertTrue(replies.getLast().contains("步数=0"));
        assertEquals(before, files());
    }

    @Test
    void totalQueueStaysBoundedAcrossDistinctIdentities() throws Exception {
        SharedEcologyService service = service(queue::add);
        Map<String, String> before = files();
        for (int i = 0; i < 300; i++) service.execute(new UUID(1, i), new String[] {"list"}, replies::add);
        assertEquals(256, queue.size());
        assertEquals(44, replies.size());
        drain();
        assertEquals(300, replies.size());
        assertEquals(before, files());
    }

    @Test
    void expiredStepsRosterChangesDeletionCreationAndInspectionLeaveExactStateForRetry() throws Exception {
        SharedEcologyService service = service(queue::add);
        Map<String, String> before = files();
        service.execute(OWNER, new String[] {"step", group.toString(), "0"}, replies::add);
        service.execute(OWNER, new String[] {"remove", group.toString(), MEMBER.toString()}, replies::add);
        service.execute(OWNER, new String[] {"disband", group.toString()}, replies::add);
        service.inspect(OWNER, view -> fail("Expired inspection ran"), replies::add);
        service.execute(MEMBER, new String[] {"create"}, replies::add);
        clock.set(30_000_000_000L);
        drain();
        assertEquals(5, replies.size());
        assertTrue(replies.stream().allMatch(value -> value.contains("已过期")));
        assertEquals(0, inspections.get());
        assertEquals(before, files());
        service.execute(MEMBER, new String[] {"step", group.toString(), "0"}, replies::add);
        drain();
        assertTrue(replies.getLast().contains("第 1 步"));
        Map<String, String> committed = files();
        assertNotEquals(before, committed);
        service.execute(OWNER, new String[] {"step", group.toString(), "0"}, replies::add);
        drain();
        assertTrue(replies.getLast().contains("当前步数为 1"));
        assertEquals(committed, files());
    }

    @Test
    void deadlineIsExclusiveAndCallerCannotChangeQueuedArguments() throws Exception {
        SharedEcologyService service = service(queue::add);
        String[] arguments = {"step", group.toString(), "0"};
        service.execute(OWNER, arguments, replies::add);
        arguments[2] = "1";
        clock.set(29_999_999_999L);
        drain();
        assertTrue(replies.getLast().contains("第 1 步"));
        assertEquals(1, new EcologyGroupStore(directory).load(group).orElseThrow().checkpoint().snapshot().tick());
    }

    @Test
    void shutdownSkipsQueuedMutationsAndBlocksNewCommandsAndMenus() throws Exception {
        SharedEcologyService service = service(queue::add);
        Map<String, String> before = files();
        service.execute(OWNER, new String[] {"disband", group.toString()}, replies::add);
        service.inspect(OWNER, view -> fail("Closed inspection ran"), replies::add);
        service.close();
        drain();
        assertTrue(replies.isEmpty());
        service.execute(OWNER, new String[] {"disband", group.toString()}, replies::add);
        service.inspect(MEMBER, view -> fail("Closed inspection scheduled"), replies::add);
        assertTrue(queue.isEmpty());
        assertEquals(2, replies.size());
        assertTrue(replies.stream().allMatch(value -> value.contains("队列繁忙")));
        assertEquals(before, files());
    }

    @Test
    void rejectedSchedulerReleasesEveryPermitAndReportsMenuBackpressure() throws Exception {
        AtomicBoolean rejecting = new AtomicBoolean(true);
        SharedEcologyService service = service(work -> {
            if (rejecting.get()) throw new RejectedExecutionException("fixture full");
            queue.add(work);
        });
        for (int i = 0; i < 4; i++) service.inspect(OWNER, view -> fail(), replies::add);
        assertEquals(4, replies.size());
        assertTrue(replies.stream().allMatch(value -> value.contains("队列繁忙")));
        rejecting.set(false);
        for (int i = 0; i < 4; i++) service.inspect(OWNER, view -> assertEquals(1, view.groups().size()), replies::add);
        assertEquals(4, queue.size());
        drain();
        assertEquals(4, inspections.get());
    }

    @Test
    void failedPersistenceAndThrowingCallbackDoNotLeakQuotasOrAdvanceState() throws Exception {
        SharedEcologyService service = service(queue::add);
        Path saved = directory.resolve("saved-groups"), groups = directory.resolve("ecology-groups");
        Files.move(groups, saved);
        Files.writeString(groups, "deny checkpoint directory creation on all test platforms");
        for (int i = 0; i < 4; i++) {
            service.execute(OWNER, new String[] {"step", group.toString(), "0"}, replies::add);
            drain();
        }
        assertEquals(4, warnings.size());
        assertTrue(replies.stream().allMatch(value -> value.contains("旧状态仍有效")));
        Files.delete(groups);
        Files.move(saved, groups);
        assertEquals(0, new EcologyGroupStore(directory).load(group).orElseThrow().checkpoint().snapshot().tick());
        service.inspect(OWNER, view -> { throw new IllegalStateException("caller failed"); }, replies::add);
        assertThrows(IllegalStateException.class, () -> queue.removeFirst().run());
        service.execute(OWNER, new String[] {"step", group.toString(), "0"}, replies::add);
        drain();
        assertEquals(1, new EcologyGroupStore(directory).load(group).orElseThrow().checkpoint().snapshot().tick());
    }

    private SharedEcologyService service(Consumer<Runnable> scheduler) throws IOException {
        SharedEcologyCommands setup = new SharedEcologyCommands(directory);
        setup.execute(OWNER, new String[] {"create"});
        group = setup.groupsFor(OWNER).getFirst().id();
        setup.execute(OWNER, new String[] {"add", group.toString(), MEMBER.toString()});
        return new SharedEcologyService(new EcologyGroupStore(directory), scheduler, Runnable::run, () -> {
            inspections.incrementAndGet();
            return List.of(new SharedEcologyService.OnlineMember(OWNER, "Owner"));
        }, warnings::add, new PlayerRequestGate(clock::get));
    }

    private void drain() { while (!queue.isEmpty()) queue.removeFirst().run(); }

    private Map<String, String> files() throws IOException {
        Map<String, String> snapshot = new TreeMap<>();
        try (var files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList())
                snapshot.put(directory.relativize(file).toString(), java.util.HexFormat.of().formatHex(Files.readAllBytes(file)));
        }
        return snapshot;
    }
}
