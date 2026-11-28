package dev.stargenesis.paper;

import dev.stargenesis.sim.EcologyWorld;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class SharedEcologyCommandsTest {
    private static final Pattern GROUP_ID = Pattern.compile("组 ID ([0-9a-f-]{36})");

    @TempDir Path temporaryDirectory;

    @Test
    void extinctSharedEcologyCommitsAndSurvivesReloadWithoutRepeatingTheFinalStep() throws IOException {
        UUID groupId = new UUID(0, 401), owner = new UUID(0, 402);
        EcologyGroupStore store = new EcologyGroupStore(temporaryDirectory);
        try (EcologyWorld world = new EcologyWorld(EcologySession.sharedSettings(groupId))) {
            for (long id = 0; id < 3; id++) {
                for (int edit = 0; edit < 3; edit++) {
                    world.editGenome(id, 0, -1);
                    world.editGenome(id, 1, 1);
                }
            }
            store.save(new EcologyGroupRecord(groupId, owner, java.util.List.of(owner), world.checkpoint()));
        }
        SharedEcologyCommands commands = new SharedEcologyCommands(temporaryDirectory);
        assertTrue(commands.execute(owner, new String[]{"step", groupId.toString(), "0"}).contains("EXTINCT"));
        var terminal = commands.groupsFor(owner).getFirst().checkpoint();
        assertEquals(3, terminal.snapshot().statistics().deaths());
        assertEquals(0, terminal.snapshot().statistics().births());
        SharedEcologyCommands restored = new SharedEcologyCommands(temporaryDirectory);
        assertTrue(restored.execute(owner, new String[]{"status", groupId.toString()}).contains("种群=0"));
        assertThrows(IllegalArgumentException.class,
                () -> restored.execute(owner, new String[]{"step", groupId.toString(), "0"}));
        assertThrows(IllegalStateException.class,
                () -> restored.execute(owner, new String[]{"step", groupId.toString(), "1"}));
        assertEquals(terminal, new SharedEcologyCommands(temporaryDirectory).groupsFor(owner).getFirst().checkpoint());
    }

    @Test
    void membersShareProgressAndRestoreWhileOwnerControlsLifecycle() throws IOException {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-000000000401");
        UUID member = UUID.fromString("00000000-0000-0000-0000-000000000402");
        UUID guest = UUID.fromString("00000000-0000-0000-0000-000000000403");
        SharedEcologyCommands commands = new SharedEcologyCommands(temporaryDirectory);

        assertTrue(commands.execute(owner, new String[]{"list"}).contains("你还没有加入"));
        Matcher created = GROUP_ID.matcher(commands.execute(owner, new String[]{"create"}));
        assertTrue(created.find());
        String groupId = created.group(1);
        assertTrue(commands.execute(owner, new String[]{"list"}).contains("所有者"));
        assertEquals(1, commands.groupsFor(owner).size());
        assertTrue(commands.groupsFor(guest).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> commands.groupsFor(owner).clear());
        assertThrows(IllegalArgumentException.class,
                () -> commands.execute(owner, new String[]{"list", "2"}));
        assertThrows(SecurityException.class,
                () -> commands.execute(guest, new String[]{"status", groupId}));

        assertTrue(commands.execute(owner, new String[]{"add", groupId, member.toString()}).contains("2/8"));
        assertTrue(commands.execute(member, new String[]{"list"}).contains("成员"));
        assertTrue(commands.execute(member, new String[]{"status", groupId}).contains("步数=0"));
        assertTrue(commands.execute(member, new String[]{"step", groupId, "0"}).contains("第 1 步"));
        assertTrue(commands.execute(owner, new String[]{"status", groupId}).contains("步数=1"));
        assertThrows(SecurityException.class,
                () -> commands.execute(member, new String[]{"disband", groupId}));
        assertTrue(commands.execute(member, new String[]{"leave", groupId}).contains("已离开"));
        assertTrue(commands.execute(member, new String[]{"list"}).contains("你还没有加入"));

        commands.execute(owner, new String[]{"add", groupId, member.toString()});
        commands.execute(member, new String[]{"step", groupId, "1"});
        SharedEcologyCommands restored = new SharedEcologyCommands(temporaryDirectory);
        assertTrue(restored.execute(owner, new String[]{"status", groupId}).contains("步数=2"));
        assertTrue(restored.execute(member, new String[]{"status", groupId}).contains("步数=2"));
        assertTrue(restored.execute(owner, new String[]{"disband", groupId}).contains("已删除"));
        assertTrue(restored.execute(owner, new String[]{"list"}).contains("你还没有加入"));
        assertTrue(new EcologyGroupStore(temporaryDirectory).loadAll().isEmpty());
    }

    @Test
    void staleMemberCommandsCannotAdvanceAgainBeforeOrAfterRestart() throws IOException {
        UUID owner = UUID.randomUUID();
        UUID member = UUID.randomUUID();
        SharedEcologyCommands commands = new SharedEcologyCommands(temporaryDirectory);
        String groupId = create(commands, owner);
        commands.execute(owner, new String[]{"add", groupId, member.toString()});
        commands.execute(member, new String[]{"step", groupId, "0"});
        Path saved = temporaryDirectory.resolve("ecology-groups").resolve(groupId + ".eco");
        byte[] committed = Files.readAllBytes(saved);

        assertThrows(IllegalArgumentException.class,
                () -> commands.execute(owner, new String[]{"step", groupId, "0"}));
        SharedEcologyCommands restored = new SharedEcologyCommands(temporaryDirectory);
        assertThrows(IllegalArgumentException.class,
                () -> restored.execute(member, new String[]{"step", groupId, "0"}));
        assertArrayEquals(committed, Files.readAllBytes(saved));
        assertEquals(commands.groupsFor(owner), restored.groupsFor(owner));
        assertTrue(restored.execute(owner, new String[]{"step", groupId, "1"}).contains("第 2 步"));
    }

    @Test
    void missingMalformedFutureAndUnauthorizedStepsDoNotChangeTheCheckpoint() throws IOException {
        UUID owner = UUID.randomUUID();
        SharedEcologyCommands commands = new SharedEcologyCommands(temporaryDirectory);
        String groupId = create(commands, owner);
        Path saved = temporaryDirectory.resolve("ecology-groups").resolve(groupId + ".eco");
        byte[] initial = Files.readAllBytes(saved);
        assertThrows(IllegalArgumentException.class,
                () -> commands.execute(owner, new String[]{"step", groupId}));
        assertThrows(IllegalArgumentException.class,
                () -> commands.execute(owner, new String[]{"step", groupId, "0", "extra"}));
        for (String tick : new String[]{"-1", "+0", "00", "1.0", "0 ", "1", "100001", "9223372036854775808"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> commands.execute(owner, new String[]{"step", groupId, tick}));
        }
        assertThrows(SecurityException.class,
                () -> commands.execute(UUID.randomUUID(), new String[]{"step", groupId, "0"}));
        assertArrayEquals(initial, Files.readAllBytes(saved));
        assertEquals(0, commands.groupsFor(owner).getFirst().checkpoint().snapshot().tick());
    }

    @Test
    void repeatedFailedCommitsKeepTheExactStateAndTheSameTickCanBeRetried() throws IOException {
        UUID owner = UUID.randomUUID();
        SharedEcologyCommands commands = new SharedEcologyCommands(temporaryDirectory);
        String groupId = create(commands, owner);
        EcologyGroupRecord initial = commands.groupsFor(owner).getFirst();
        Path directory = temporaryDirectory.resolve("ecology-groups");
        Path backup = temporaryDirectory.resolve("saved-groups");
        byte[] initialBytes = Files.readAllBytes(directory.resolve(groupId + ".eco"));
        Files.move(directory, backup);
        Files.writeString(directory, "deny directory creation on all test platforms");
        try {
            for (int retry = 0; retry < 10; retry++) {
                assertThrows(IOException.class,
                        () -> commands.execute(owner, new String[]{"step", groupId, "0"}));
                assertEquals(initial, commands.groupsFor(owner).getFirst());
                assertArrayEquals(initialBytes, Files.readAllBytes(backup.resolve(groupId + ".eco")));
            }
        } finally {
            Files.delete(directory);
            Files.move(backup, directory);
        }
        SharedEcologyCommands restored = new SharedEcologyCommands(temporaryDirectory);
        assertEquals(initial, restored.groupsFor(owner).getFirst());
        restored.execute(owner, new String[]{"step", groupId, "0"});
        try (EcologyWorld expected = EcologyWorld.restore(initial.checkpoint())) {
            expected.step();
            assertEquals(expected.checkpoint(), restored.groupsFor(owner).getFirst().checkpoint());
        }
        assertEquals(restored.groupsFor(owner), new SharedEcologyCommands(temporaryDirectory).groupsFor(owner));
        assertThrows(IllegalArgumentException.class,
                () -> restored.execute(owner, new String[]{"step", groupId, "0"}));
    }

    private static String create(SharedEcologyCommands commands, UUID owner) throws IOException {
        Matcher created = GROUP_ID.matcher(commands.execute(owner, new String[]{"create"}));
        assertTrue(created.find());
        return created.group(1);
    }
}
