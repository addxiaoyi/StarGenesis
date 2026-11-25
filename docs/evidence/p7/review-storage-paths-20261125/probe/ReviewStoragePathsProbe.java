package dev.stargenesis.paper;

import dev.stargenesis.design.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyPair;
import java.util.*;

public final class ReviewStoragePathsProbe {
    private static final UUID AUTHOR = new UUID(0, 901), REVIEWER = new UUID(0, 902);
    public static void main(String[] args) throws Exception {
        boolean fixed = args.length > 0 && args[0].equals("fixed");
        for (String name : List.of("data-list", "reviews-list", "pending-resubmit", "decisions-inspect",
                "pending-cleanup", "record-link-cleanup", "record-directory-cleanup")) {
            Path temporary = Files.createTempDirectory("sg-review-path-probe-");
            try {
                Fixture f = new Fixture(temporary.resolve("data"));
                Path path = switch (name) {
                    case "data-list" -> f.data;
                    case "reviews-list" -> f.data.resolve("arena-reviews");
                    case "pending-resubmit", "pending-cleanup" -> f.pending.getParent();
                    case "decisions-inspect" -> f.decision.getParent();
                    default -> f.pending;
                };
                boolean cleanup = name.endsWith("cleanup");
                if (name.equals("decisions-inspect") || cleanup) {
                    byte[] submission = Files.readAllBytes(f.pending);
                    f.queue.approve(f.hash, REVIEWER, f.proof);
                    Files.write(f.pending, submission);
                }
                Path saved = temporary.resolve("saved");
                Files.move(path, saved);
                boolean directory = name.equals("record-directory-cleanup");
                if (directory) Files.createDirectory(path); else Files.createSymbolicLink(path, saved);
                byte[] original = Files.readAllBytes(cleanup && !name.startsWith("record-")
                        ? saved.resolve(f.pending.getFileName()) : cleanup ? saved : f.pending);
                boolean rejected = false;
                try {
                    switch (name) {
                        case "data-list", "reviews-list" -> f.queue.listPending();
                        case "pending-resubmit" -> f.queue.submit(f.candidate, AUTHOR);
                        case "decisions-inspect" -> f.queue.inspectDecision(f.hash);
                        default -> f.queue.recoverSignedApproval(f.hash, REVIEWER, f.proof);
                    }
                } catch (IOException expected) { rejected = true; }
                boolean pathPreserved = Files.exists(path, LinkOption.NOFOLLOW_LINKS);
                boolean targetPreserved = !cleanup || name.startsWith("record-")
                        ? Arrays.equals(original, Files.readAllBytes(cleanup ? saved : f.pending))
                        : Files.exists(saved.resolve(f.pending.getFileName()));
                System.out.println(name + " rejected=" + rejected + " pathPreserved=" + pathPreserved
                        + " targetPreserved=" + targetPreserved);
                if (fixed && !(rejected && pathPreserved && targetPreserved))
                    throw new AssertionError("Invalid path was not preserved: " + name);
            } finally {
                try (var paths = Files.walk(temporary)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                }
                if (Files.exists(temporary)) throw new AssertionError("Temporary fixture remains");
            }
        }
        System.out.println("temporaryFixturesRemoved=true");
    }
    private static final class Fixture {
        final Path data, pending, decision;
        final DesignCodec codec = new DesignCodec();
        final ArenaReviewQueue queue;
        final ArenaRuleset candidate;
        final String hash, proof;
        Fixture(Path data) throws Exception {
            this.data = data;
            ArenaRuleset starter;
            try (var input = ReviewStoragePathsProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
                starter = (ArenaRuleset) codec.load(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            PublishedDesignStore releases = new PublishedDesignStore(data.resolve("published-designs"), codec);
            releases.seedBundled(starter);
            var editor = ArenaRulesetEditorSession.create(AUTHOR, starter); editor.preview();
            candidate = (ArenaRuleset) codec.load(editor.save(codec)); hash = candidate.metadata().hash();
            KeyPair keys = DesignExchange.newSigningKey();
            var trust = new ArenaReviewTrustFileStore(data); trust.trust(REVIEWER, keys.getPublic().getEncoded());
            queue = new ArenaReviewQueue(data, codec, releases, trust); queue.submit(candidate, AUTHOR);
            pending = data.resolve("arena-reviews/pending/" + hash + ".submission");
            decision = data.resolve("arena-reviews/decisions/" + hash + ".decision");
            proof = Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(hash, REVIEWER,
                    ArenaReviewSignature.Outcome.APPROVE, "", keys));
        }
    }
}
