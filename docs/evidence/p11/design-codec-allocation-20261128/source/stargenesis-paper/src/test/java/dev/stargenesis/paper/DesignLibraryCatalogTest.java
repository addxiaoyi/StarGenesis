package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class DesignLibraryCatalogTest {
    private static final UUID AUTHOR = new UUID(0, 1), EDITOR = new UUID(0, 2), OTHER = new UUID(0, 3);
    private static final DesignPermissions PUBLIC = new DesignPermissions(true, true, Set.of());
    @TempDir Path directory;
    private final DesignCodec codec = new DesignCodec();
    private final DesignExchange exchange = new DesignExchange(codec);
    private final KeyPair key = DesignExchange.newSigningKey();
    private SignedDesignArchiveStore archive() { return new SignedDesignArchiveStore(directory, exchange); }
    private DesignSigningTrustFileStore trust() { return new DesignSigningTrustFileStore(directory); }
    private DesignLibraryCatalog catalog() { return new DesignLibraryCatalog(archive(), trust()); }

    @Test void all256ArtifactsAreReachableOnceInNumericVersionOrderWithoutWrites() throws Exception {
        for (int n = 0; n < 256; n++) add(DesignKind.PROGRAM, "library:program", "1.0." + n, AUTHOR, PUBLIC, "test");
        List<Path> files;
        try (var paths = Files.walk(directory)) { files = paths.filter(Files::isRegularFile).sorted().toList(); }
        List<byte[]> before = new ArrayList<>();
        for (var file : files) before.add(Files.readAllBytes(file));
        List<String> versions = new ArrayList<>(), hashes = new ArrayList<>();
        for (int n = 1; n <= 13; n++) {
            var page = catalog().page(OTHER, DesignKind.PROGRAM, n);
            assertEquals(n, page.number()); assertEquals(13, page.pages()); assertEquals(256, page.total());
            assertEquals(n == 13 ? 16 : 20, page.entries().size());
            assertThrows(UnsupportedOperationException.class, () -> page.entries().clear());
            page.entries().forEach(e -> { versions.add(e.version()); hashes.add(e.artifactHash()); });
        }
        assertEquals(IntStream.iterate(255, i -> i >= 0, i -> i - 1).mapToObj(i -> "1.0." + i).toList(), versions);
        assertEquals(256, Set.copyOf(hashes).size());
        for (int i = 0; i < files.size(); i++) assertArrayEquals(before.get(i), Files.readAllBytes(files.get(i)));
    }

    @Test void filteringPrecedesPaginationAndReadPermissionDoesNotImplyClonePermission() throws Exception {
        add(DesignKind.BLUEPRINT, "library:public", "1.0.0", AUTHOR, PUBLIC, "test");
        add(DesignKind.PROGRAM, "library:other-kind", "1.0.0", AUTHOR, PUBLIC, "test");
        add(DesignKind.BLUEPRINT, "library:read-only", "1.0.0", AUTHOR, new DesignPermissions(true, false, Set.of()), "test");
        for (int n = 0; n < 22; n++) add(DesignKind.BLUEPRINT, "library:private", "1.0." + n, AUTHOR,
                new DesignPermissions(false, n % 2 == 0, Set.of(EDITOR)), "test");
        var other = catalog().page(OTHER, DesignKind.BLUEPRINT, 1);
        assertEquals(2, other.total()); assertEquals(1, other.pages());
        assertEquals(List.of("library:public", "library:read-only"), other.entries().stream().map(DesignLibraryCatalog.Entry::id).toList());
        assertTrue(other.entries().getFirst().cloneable()); assertFalse(other.entries().getLast().cloneable());
        assertEquals(1, catalog().page(OTHER, DesignKind.PROGRAM, 1).total());
        for (UUID actor : List.of(AUTHOR, EDITOR)) {
            assertEquals(24, catalog().page(actor, DesignKind.BLUEPRINT, 1).total());
            assertEquals(4, catalog().page(actor, DesignKind.BLUEPRINT, 2).entries().size());
        }
        assertThrows(DesignLibraryCatalog.PageOutOfRangeException.class, () -> catalog().page(OTHER, DesignKind.BLUEPRINT, 2));
    }

    @Test void sameIdentityAndVersionFromDifferentAuthorsOrContentsStayDistinctByArtifact() throws Exception {
        add(DesignKind.PROGRAM, "library:z", "1.0.0", AUTHOR, PUBLIC, "test");
        for (UUID author : List.of(OTHER, AUTHOR))
            for (String source : List.of("one", "two")) add(DesignKind.PROGRAM, "library:a", "10.0.0", author, PUBLIC, source);
        add(DesignKind.PROGRAM, "library:a", "2.0.0", AUTHOR, PUBLIC, "test");
        var entries = catalog().page(EDITOR, DesignKind.PROGRAM, 1).entries();
        assertEquals(6, entries.size()); assertEquals("library:z", entries.getLast().id());
        assertEquals(List.of("10.0.0", "10.0.0", "10.0.0", "10.0.0", "2.0.0", "1.0.0"), entries.stream().map(DesignLibraryCatalog.Entry::version).toList());
        assertEquals(List.of(AUTHOR, AUTHOR, OTHER, OTHER), entries.subList(0, 4).stream().map(DesignLibraryCatalog.Entry::author).toList());
        for (int start : List.of(0, 2)) {
            var hashes = entries.subList(start, start + 2).stream().map(DesignLibraryCatalog.Entry::artifactHash).toList();
            assertEquals(hashes.stream().sorted().toList(), hashes);
        }
    }

    @Test void revocationRotationAndRestorationUseCurrentPinsWithoutChangingArchive() throws Exception {
        String hash = add(DesignKind.PROGRAM, "library:program", "1.0.0", AUTHOR, PUBLIC, "test");
        byte[] original = Files.readAllBytes(path(hash));
        assertEquals(1, catalog().page(OTHER, DesignKind.PROGRAM, 1).total());
        trust().revoke(AUTHOR); assertEquals(0, catalog().page(AUTHOR, DesignKind.PROGRAM, 1).total());
        assertTrue(archive().find(hash).isPresent());
        trust().trust(AUTHOR, DesignExchange.newSigningKey().getPublic().getEncoded());
        assertEquals(0, catalog().page(OTHER, DesignKind.PROGRAM, 1).total());
        trust().trust(AUTHOR, key.getPublic().getEncoded());
        assertEquals(hash, catalog().page(OTHER, DesignKind.PROGRAM, 1).entries().getFirst().artifactHash());
        assertArrayEquals(original, Files.readAllBytes(path(hash)));
    }

    @Test void emptyCatalogAndPageSyntaxDoNotReadTrustAndOutOfRangeCountsOnlyVisibleEntries() throws Exception {
        DesignLibraryCatalog neverRead = new DesignLibraryCatalog(archive(), author -> { fail("unexpected trust read"); return java.util.Optional.empty(); });
        assertEquals(new DesignLibraryCatalog.Page(1, 1, 0, List.of()), neverRead.page(OTHER, DesignKind.PROGRAM, 1));
        assertFalse(Files.exists(directory.resolve("design-library")));
        for (String bad : List.of("", "0", "01", "14", "-1", "+1", "1.0", " 1", "１", "9".repeat(1000)))
            assertThrows(IllegalArgumentException.class, () -> DesignLibraryCatalog.parsePage(bad));
        assertThrows(IllegalArgumentException.class, () -> DesignLibraryCatalog.parsePage(null));
        for (int n : List.of(1, 9, 13)) assertEquals(n, DesignLibraryCatalog.parsePage("" + n));
        for (int n : List.of(-1, 0, 14, Integer.MAX_VALUE)) assertThrows(IllegalArgumentException.class, () -> neverRead.page(OTHER, DesignKind.PROGRAM, n));
        assertThrows(IllegalArgumentException.class, () -> neverRead.page(OTHER, DesignKind.PROTOCOL, 1));
        assertEquals("设计目录页码须在 1..1 之间。", assertThrows(DesignLibraryCatalog.PageOutOfRangeException.class,
                () -> neverRead.page(OTHER, DesignKind.PROGRAM, 2)).getMessage());
    }

    @Test void onePinReadPerRelevantAuthorAndHiddenOrOtherKindPinsAreNotRequested() throws Exception {
        for (int n = 0; n < 21; n++) add(DesignKind.PROGRAM, "library:program", "1.0." + n, AUTHOR, PUBLIC, "test");
        add(DesignKind.PROGRAM, "library:hidden", "1.0.0", OTHER, new DesignPermissions(false, true, Set.of()), "test");
        add(DesignKind.BLUEPRINT, "library:blueprint", "1.0.0", EDITOR, PUBLIC, "test");
        AtomicInteger reads = new AtomicInteger();
        var filtered = new DesignLibraryCatalog(archive(), author -> {
            assertEquals(AUTHOR, author); reads.incrementAndGet(); return trust().publicKey(author);
        });
        assertEquals(21, filtered.page(EDITOR, DesignKind.PROGRAM, 2).total()); assertEquals(1, reads.get());
    }

    @Test void corruptHiddenArtifactAndDirectoryOrRecordLinksRejectWholeQueryThenRecover() throws Exception {
        add(DesignKind.PROGRAM, "library:visible", "1.0.0", AUTHOR, PUBLIC, "test");
        String hash = add(DesignKind.BLUEPRINT, "library:hidden", "1.0.0", AUTHOR, new DesignPermissions(false, false, Set.of()), "test");
        Path path = path(hash), backup = directory.resolve("backup"); byte[] original = Files.readAllBytes(path);
        Files.write(path, new byte[]{1}); assertThrows(IOException.class, () -> catalog().page(OTHER, DesignKind.PROGRAM, 1));
        Files.write(path, original); Files.move(path, backup); Files.createSymbolicLink(path, backup);
        try { assertThrows(IOException.class, () -> catalog().page(OTHER, DesignKind.PROGRAM, 1)); }
        finally { Files.delete(path); Files.move(backup, path); }
        Path root = directory.resolve("design-library"); Files.move(root, backup); Files.createSymbolicLink(root, backup);
        try { assertThrows(IOException.class, () -> catalog().page(OTHER, DesignKind.PROGRAM, 1)); }
        finally { Files.delete(root); Files.move(backup, root); }
        assertEquals(1, catalog().page(OTHER, DesignKind.PROGRAM, 1).total()); assertArrayEquals(original, Files.readAllBytes(path));
    }

    @Test void trustReadFailureDoesNotBecomeAnEmptyCatalogAndRepairRestoresExactRow() throws Exception {
        String hash = add(DesignKind.BLUEPRINT, "library:visible", "1.0.0", AUTHOR, PUBLIC, "test");
        Path pin = directory.resolve("design-trust/" + AUTHOR + ".key"); byte[] bytes = Files.readAllBytes(pin);
        Files.write(pin, new byte[]{1}); assertThrows(IllegalStateException.class, () -> catalog().page(OTHER, DesignKind.BLUEPRINT, 1));
        Files.write(pin, bytes); assertEquals(hash, catalog().page(OTHER, DesignKind.BLUEPRINT, 1).entries().getFirst().artifactHash());
    }

    @Test void commandsExposeOnlyVisibleRowsAndSuggestExactClonesWhileNavigationIsReadOnly() throws Exception {
        for (int n = 0; n < 21; n++) add(DesignKind.PROGRAM, "library:program", "1.0." + n, AUTHOR, PUBLIC, "test");
        String readOnly = add(DesignKind.PROGRAM, "library:z-read-only", "1.0.0", AUTHOR, new DesignPermissions(true, false, Set.of()), "test");
        String hidden = add(DesignKind.PROGRAM, "library:private", "1.0.0", AUTHOR, new DesignPermissions(false, true, Set.of()), "test");
        CapturedPlayer player = new CapturedPlayer(OTHER, true);
        new DesignLibraryCommands(catalog()).execute(OTHER, DesignKind.PROGRAM, "2", player.messages::add);
        assertTrue(player.text().startsWith("行为图设计目录 2/2 | 可见设计 22")); assertFalse(player.text().contains(hidden));
        List<ClickEvent> clicks = player.messages.stream().flatMap(c -> clicks(c).stream()).toList();
        String hash = catalog().page(OTHER, DesignKind.PROGRAM, 2).entries().getFirst().artifactHash();
        assertEquals(List.of(ClickEvent.suggestCommand("/genesis program clone " + hash), ClickEvent.runCommand("/genesis program library 1")), clicks);
        assertTrue(player.text().contains(readOnly));
        assertEquals(1, player.messages.stream().filter(c -> text(c).contains(readOnly)).count());
    }

    @Test void deniedPermissionAndInvalidPagesPrecedeStorageAndErrorsProduceNoPartialRows() throws Exception {
        add(DesignKind.PROGRAM, "library:visible", "1.0.0", AUTHOR, PUBLIC, "test");
        String hidden = add(DesignKind.PROGRAM, "library:hidden", "1.0.0", AUTHOR, new DesignPermissions(false, false, Set.of()), "test");
        Files.write(path(hidden), new byte[]{1});
        CapturedPlayer denied = new CapturedPlayer(OTHER, false), player = new CapturedPlayer(OTHER, true);
        var commands = new DesignLibraryCommands(catalog());
        var worker = new DesignCommandWorker((target, work, retired) -> fail("Denied library query was scheduled"),
                (message, failure) -> fail(message), System::nanoTime, java.time.Duration.ofSeconds(1));
        try { worker.messages(denied.player, "stargenesis.program", new String[]{"1"},
                (args, output) -> commands.execute(OTHER, DesignKind.PROGRAM, args[0], output)); }
        finally { assertTrue(worker.close()); } assertTrue(denied.text().contains("permission denied")); assertEquals(1, denied.messages.size());
        commands.execute(OTHER, DesignKind.PROGRAM, "01", player.messages::add); assertTrue(player.text().contains("页码须为 1..13")); assertEquals(1, player.messages.size());
        player.messages.clear(); commands.execute(OTHER, DesignKind.PROGRAM, "1", player.messages::add);
        assertEquals("设计目录暂不可用，请联系管理员检查归档与作者信任。", player.text()); assertEquals(1, player.messages.size());
    }

    private String add(DesignKind kind, String id, String version, UUID author, DesignPermissions permissions, String source) throws Exception {
        try (var input = getClass().getResourceAsStream("/examples/" + kind.name().toLowerCase(java.util.Locale.ROOT) + ".json")) {
            assertNotNull(input);
            DesignDocument base = codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            var m = base.metadata(); var metadata = new DesignMetadata(new DesignId(id), m.schemaVersion(), version, author, source, List.of(), "", permissions);
            DesignDocument edited = base instanceof Blueprint b ? new Blueprint(metadata, b.components(), b.connections())
                    : new Program(metadata, ((Program) base).nodes(), ((Program) base).edges(), ((Program) base).maxInstructionsPerStep());
            trust().trust(author, key.getPublic().getEncoded());
            return archive().importSigned(exchange.sign(codec.writeEdited(edited, author), key).encode(), trust()).artifactHash();
        }
    }
    private Path path(String hash) { return directory.resolve("design-library/" + hash + ".sgdesign"); }
    private static String text(Component component) { return ((TextComponent) component).content() + component.children().stream().map(DesignLibraryCatalogTest::text).reduce("", String::concat); }
    private static List<ClickEvent> clicks(Component component) {
        var result = new ArrayList<ClickEvent>(); if (component.clickEvent() != null) result.add(component.clickEvent());
        component.children().forEach(c -> result.addAll(clicks(c))); return result;
    }
    private static final class CapturedPlayer {
        private final List<Component> messages = new ArrayList<>();
        private final Player player;
        private CapturedPlayer(UUID actor, boolean permitted) {
            player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class}, (proxy, method, args) -> {
                if (method.getName().equals("hasPermission")) return permitted;
                if (method.getName().equals("getUniqueId")) return actor;
                if (method.getName().equals("sendMessage") && args.length == 1 && args[0] instanceof Component message) { messages.add(message); return null; }
                if (method.getName().equals("toString")) return "CapturedLibraryPlayer";
                throw new AssertionError("Unexpected player operation: " + method);
            });
        }
        private String text() { return String.join("\n", messages.stream().map(DesignLibraryCatalogTest::text).toList()); }
    }
}
