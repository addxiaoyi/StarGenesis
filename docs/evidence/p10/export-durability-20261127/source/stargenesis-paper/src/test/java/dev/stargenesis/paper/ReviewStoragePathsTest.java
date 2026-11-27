package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaReviewSignature;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class ReviewStoragePathsTest {
    private static final UUID REVIEWER = new UUID(0, 941);
    private static final String REASON = "Please revise the objectives";
    @TempDir Path directory;

    static Stream<Arguments> directoryFaults() {
        return Stream.of("", "arena-reviews", "arena-reviews/pending", "arena-reviews/decisions")
                .flatMap(path -> Stream.of("link", "dangling", "file").map(kind -> Arguments.of(path, kind)));
    }

    static Stream<Arguments> cleanupFaults() {
        return Stream.of(true, false).flatMap(approved -> Stream.of(true, false)
                .flatMap(legacy -> Stream.of("link", "dangling", "directory")
                        .map(kind -> Arguments.of(approved, legacy, kind))));
    }

    static Stream<Arguments> decisions() {
        return Stream.of(true, false).flatMap(approved -> Stream.of(true, false)
                .map(legacy -> Arguments.of(approved, legacy)));
    }

    @ParameterizedTest
    @MethodSource("directoryFaults")
    void directoryFaultsRefuseQueriesWritesAndRecoveryWithoutChangingState(String relative, String kind)
            throws Exception {
        Fixture f = new Fixture();
        Map<String, String> original = tree(f.data);
        Path path = f.data.resolve(relative), saved = directory.resolve("saved");
        Files.move(path, saved);
        try {
            substitute(path, saved, kind);
            boolean pending = !relative.endsWith("decisions"), decisions = !relative.endsWith("pending");
            if (pending) assertThrows(IOException.class, f.queue::listPending);
            if (decisions) {
                assertThrows(IOException.class, () -> f.queue.listDecisions(1));
                assertThrows(IOException.class, () -> f.queue.inspectDecision(f.hash(f.approved)));
                assertThrows(IOException.class, () -> f.queue.inspectDecision("0".repeat(64)));
            }
            assertThrows(IOException.class, () -> f.queue.submit(f.pending, f.pending.metadata().author()));
            assertThrows(IOException.class, () -> f.queue.submit(f.fresh, f.fresh.metadata().author()));
            assertThrows(IOException.class, () -> f.queue.approve(f.hash(f.pending), REVIEWER, f.proof(f.pending, true)));
            assertThrows(IOException.class, () -> f.queue.reject(f.hash(f.pending), REVIEWER, REASON,
                    f.proof(f.pending, false)));
            assertThrows(IOException.class, () -> f.recover(f.awaiting));
            assertThrows(IOException.class, () -> f.recover(f.approved));
            assertThrows(IOException.class, () -> f.queue.reject(f.hash(f.rejected), REVIEWER, REASON,
                    f.proof(f.rejected, false)));
            assertSubstitution(path, kind);
        } finally {
            Files.deleteIfExists(path); Files.move(saved, path);
        }
        assertEquals(original, tree(f.data));
        assertEquals(f.awaiting, f.recover(f.awaiting));
        assertEquals(f.approved, f.recover(f.approved));
        f.queue.reject(f.hash(f.rejected), REVIEWER, REASON, f.proof(f.rejected, false));
        assertEquals(f.pending, f.queue.approve(f.hash(f.pending), REVIEWER, f.proof(f.pending, true)));
        assertTrue(f.queue.listPending().isEmpty());
        assertEquals(4, f.queue.listDecisions(1).totalRecords());
    }

    @ParameterizedTest
    @MethodSource("directoryFaults")
    void firstSubmissionNeverCreatesFilesThroughInvalidDirectoryComponents(String relative, String kind)
            throws Exception {
        DesignCodec codec = new DesignCodec();
        Path data = directory.resolve("fresh-data"), outside = directory.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("marker"), "unrelated data");
        PublishedDesignStore releases = new PublishedDesignStore(directory.resolve("releases"), codec);
        releases.seedBundled(starter(codec));
        ArenaReviewQueue queue = new ArenaReviewQueue(data, codec, releases);
        ArenaRuleset candidate = candidate(codec, 946);
        Path path = data.resolve(relative);
        Files.createDirectories(path.getParent());
        substitute(path, outside, kind);
        Map<String, String> before = tree(outside);
        try {
            assertThrows(IOException.class, () -> queue.submit(candidate, candidate.metadata().author()));
            assertSubstitution(path, kind);
            assertEquals(before, tree(outside));
        } finally { Files.delete(path); }
        assertEquals(candidate, queue.submit(candidate, candidate.metadata().author()));
        assertEquals(1, queue.listPending().size());
        assertEquals(before, tree(outside));
    }

    @ParameterizedTest
    @MethodSource("cleanupFaults")
    void terminalDecisionRetriesPreserveRecordLinksAndDirectories(boolean approved, boolean legacy, String kind)
            throws Exception {
        Fixture f = new Fixture(); ArenaRuleset candidate = approved ? f.approved : f.rejected;
        if (legacy) Files.write(f.decision(candidate), legacyDecision(candidate, approved));
        Map<String, String> original = tree(f.data);
        Path path = f.submission(candidate), saved = directory.resolve("saved");
        byte[] submission = Files.readAllBytes(path);
        Files.move(path, saved);
        try {
            substitute(path, saved, kind);
            assertThrows(IOException.class, () -> f.cleanup(candidate, approved, legacy));
            if (approved) assertThrows(IOException.class, () -> f.queue.approve(f.hash(candidate), REVIEWER,
                    f.proof(candidate, true)));
            else assertThrows(IOException.class, () -> f.queue.reject(f.hash(candidate), REVIEWER, REASON,
                    f.proof(candidate, false)));
            assertSubstitution(path, kind);
            assertArrayEquals(submission, Files.readAllBytes(saved));
        } finally { Files.deleteIfExists(path); Files.move(saved, path); }
        assertEquals(original, tree(f.data));
        byte[] decision = Files.readAllBytes(f.decision(candidate));
        f.cleanup(candidate, approved, legacy);
        f.cleanup(candidate, approved, legacy);
        assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
        assertArrayEquals(decision, Files.readAllBytes(f.decision(candidate)));
        assertEquals(approved, f.releases.findArenaByHash(f.hash(candidate)).isPresent());
    }

    @ParameterizedTest
    @MethodSource("decisions")
    void terminalRetriesAllowAnExplicitlyAbsentPendingDirectoryWithoutRecreatingIt(boolean approved, boolean legacy)
            throws Exception {
        Fixture f = new Fixture(); ArenaRuleset candidate = approved ? f.approved : f.rejected;
        if (legacy) Files.write(f.decision(candidate), legacyDecision(candidate, approved));
        Path pending = f.submission(candidate).getParent(), saved = directory.resolve("saved");
        Files.move(pending, saved);
        byte[] decision = Files.readAllBytes(f.decision(candidate));
        f.cleanup(candidate, approved, legacy);
        f.cleanup(candidate, approved, legacy);
        assertFalse(Files.exists(pending, LinkOption.NOFOLLOW_LINKS));
        assertArrayEquals(decision, Files.readAllBytes(f.decision(candidate)));
        assertEquals(approved, f.releases.findArenaByHash(f.hash(candidate)).isPresent());
    }

    @Test
    void absentQueueReadsDoNotCreateDirectories() throws Exception {
        Path data = directory.resolve("absent"); DesignCodec codec = new DesignCodec();
        ArenaReviewQueue queue = new ArenaReviewQueue(data, codec,
                new PublishedDesignStore(data.resolve("published-designs"), codec));
        assertTrue(queue.listPending().isEmpty());
        assertEquals(0, queue.listDecisions(1).totalRecords());
        assertTrue(queue.inspectDecision("0".repeat(64)).isEmpty());
        assertFalse(Files.exists(data));
    }

    private void substitute(Path path, Path saved, String kind) throws IOException {
        switch (kind) {
            case "link" -> Files.createSymbolicLink(path, saved);
            case "dangling" -> Files.createSymbolicLink(path, directory.resolve("missing"));
            case "directory" -> Files.createDirectory(path);
            case "file" -> Files.writeString(path, "directory location is occupied");
            default -> throw new AssertionError(kind);
        }
    }

    private static void assertSubstitution(Path path, String kind) throws IOException {
        switch (kind) {
            case "link", "dangling" -> assertTrue(Files.isSymbolicLink(path));
            case "directory" -> {
                assertTrue(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
                try (var entries = Files.list(path)) { assertEquals(0, entries.count()); }
            }
            case "file" -> assertEquals("directory location is occupied", Files.readString(path));
            default -> throw new AssertionError(kind);
        }
    }

    private static Map<String, String> tree(Path root) throws Exception {
        Map<String, String> result = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList()) result.put(root.relativize(path).toString(), Files.isDirectory(path)
                    ? "directory" : HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(path))));
        }
        return result;
    }

    private static byte[] legacyDecision(ArenaRuleset candidate, boolean approved) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeInt(0x53475231); output.writeInt(2);
            output.write(HexFormat.of().parseHex(candidate.metadata().hash())); output.writeBoolean(approved);
            for (UUID id : List.of(candidate.metadata().author(), REVIEWER)) {
                output.writeLong(id.getMostSignificantBits()); output.writeLong(id.getLeastSignificantBits());
            }
            output.writeLong(1); output.writeUTF(approved ? "" : REASON); output.writeUTF("");
        }
        byte[] payload = bytes.toByteArray();
        bytes.write(MessageDigest.getInstance("SHA-256").digest(payload));
        return bytes.toByteArray();
    }

    private static ArenaRuleset starter(DesignCodec codec) throws IOException {
        try (var input = ReviewStoragePathsTest.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            assertNotNull(input);
            return (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static ArenaRuleset candidate(DesignCodec codec, long id) throws IOException {
        var editor = ArenaRulesetEditorSession.create(new UUID(0, id), starter(codec)); editor.preview();
        return (ArenaRuleset) codec.load(editor.save(codec));
    }

    private final class Fixture {
        final Path data = directory.resolve("data");
        final DesignCodec codec = new DesignCodec();
        final PublishedDesignStore releases = new PublishedDesignStore(data.resolve("published-designs"), codec);
        final KeyPair keys = DesignExchange.newSigningKey();
        final ArenaReviewTrustFileStore trust = new ArenaReviewTrustFileStore(data);
        final ArenaReviewQueue queue = new ArenaReviewQueue(data, codec, releases, trust);
        final ArenaRuleset pending = candidate(codec, 942), approved = candidate(codec, 943),
                rejected = candidate(codec, 944), awaiting = candidate(codec, 945), fresh = candidate(codec, 946);
        Fixture() throws Exception {
            releases.seedBundled(starter(codec)); trust.trust(REVIEWER, keys.getPublic().getEncoded());
            for (ArenaRuleset candidate : List.of(pending, approved, rejected, awaiting)) {
                queue.submit(candidate, candidate.metadata().author());
                if (candidate.equals(pending)) continue;
                byte[] bytes = Files.readAllBytes(submission(candidate));
                if (candidate.equals(rejected)) queue.reject(hash(candidate), REVIEWER, REASON, proof(candidate, false));
                else queue.approve(hash(candidate), REVIEWER, proof(candidate, true));
                Files.write(submission(candidate), bytes);
            }
            try (var paths = Files.walk(data.resolve("published-designs"))) {
                for (Path path : paths.filter(Files::isRegularFile).toList())
                    if (path.getFileName().toString().contains(hash(awaiting))) Files.delete(path);
            }
            assertTrue(releases.findArenaByHash(hash(awaiting)).isEmpty());
        }
        String hash(ArenaRuleset candidate) { return candidate.metadata().hash(); }
        Path submission(ArenaRuleset candidate) { return data.resolve("arena-reviews/pending/" + hash(candidate) + ".submission"); }
        Path decision(ArenaRuleset candidate) { return data.resolve("arena-reviews/decisions/" + hash(candidate) + ".decision"); }
        String proof(ArenaRuleset candidate, boolean approved) {
            return Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(hash(candidate), REVIEWER,
                    approved ? ArenaReviewSignature.Outcome.APPROVE : ArenaReviewSignature.Outcome.REJECT,
                    approved ? "" : REASON, keys));
        }
        ArenaRuleset recover(ArenaRuleset candidate) throws IOException {
            return queue.recoverSignedApproval(hash(candidate), REVIEWER, proof(candidate, true));
        }
        void cleanup(ArenaRuleset candidate, boolean approved, boolean legacy) throws IOException {
            if (approved) {
                if (legacy) assertEquals(candidate, queue.approve(hash(candidate), REVIEWER));
                else assertEquals(candidate, recover(candidate));
            } else if (legacy) queue.reject(hash(candidate), REVIEWER, REASON);
            else queue.reject(hash(candidate), REVIEWER, REASON, proof(candidate, false));
        }
    }
}
