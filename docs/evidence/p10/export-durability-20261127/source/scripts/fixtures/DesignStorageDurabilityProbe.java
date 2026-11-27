package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.ArenaReviewSignature;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetEditorSession;
import dev.stargenesis.design.DesignCodec;
import dev.stargenesis.design.DesignExchange;
import dev.stargenesis.design.DesignSigningTrust;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Packaged production review/publication/archive fault checks using a public RFC 8032 test identity. */
public final class DesignStorageDurabilityProbe {
    private static final UUID AUTHOR = new UUID(0, 81), REVIEWER = new UUID(0, 82), NEXT = new UUID(0, 83);
    private final DesignCodec codec = new DesignCodec();
    private final DesignExchange exchange = new DesignExchange(codec);
    private final KeyPair keys;
    private final DesignSigningTrust publisher;
    private final ArenaReviewTrustFileStore trust;
    private final PublishedDesignStore releases;
    private final ArenaReviewQueue queue;
    private final SignedDesignArchiveStore archive;
    private final ArenaRuleset starter, candidate, fresh;
    private final byte[] blueprint, program;
    private final String blueprintHash, programHash;

    private DesignStorageDurabilityProbe(Path data) throws Exception {
        // These are intentionally public RFC 8032 vector #1 bytes, never a production credential.
        var factory = KeyFactory.getInstance("Ed25519");
        keys = new KeyPair(factory.generatePublic(new X509EncodedKeySpec(HexFormat.of().parseHex(
                "302a300506032b6570032100d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"))),
                factory.generatePrivate(new PKCS8EncodedKeySpec(HexFormat.of().parseHex(
                "302e020100300506032b6570042204209d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"))));
        publisher = id -> Optional.of(keys.getPublic().getEncoded());
        starter = (ArenaRuleset) codec.load(example("arena_ruleset-v2.json"));
        candidate = candidate(AUTHOR); fresh = candidate(NEXT);
        blueprint = exchange.sign(example("blueprint.json"), keys).encode();
        program = exchange.sign(example("program.json"), keys).encode();
        blueprintHash = digest(blueprint); programHash = digest(program);
        releases = new PublishedDesignStore(data.resolve("published-designs"), codec);
        trust = new ArenaReviewTrustFileStore(data);
        queue = new ArenaReviewQueue(data, codec, releases, trust);
        archive = new SignedDesignArchiveStore(data, exchange);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("MODE OPERATION DATA_DIRECTORY STAGE");
        String mode = args[0], operation = args[1], stage = args[3];
        var probe = new DesignStorageDurabilityProbe(Path.of(args[2]));
        switch (mode) {
            case "seed" -> {
                probe.releases.seedBundled(probe.starter);
                probe.trust.trust(REVIEWER, probe.keys.getPublic().getEncoded());
                probe.queue.submit(probe.candidate, AUTHOR);
                probe.archive.importSigned(probe.blueprint, probe.publisher);
            }
            case "run" -> probe.apply(operation);
            case "retry" -> {
                IOException first = failure(() -> probe.apply(operation));
                check(!(first instanceof DesignStorage.CommitUncertainException), "Precommit failure caused a pause");
                probe.apply(operation);
            }
            case "fence" -> {
                IOException first = failure(() -> probe.apply(operation));
                check(first instanceof DesignStorage.CommitUncertainException, "Uncertain commit did not pause storage");
                check(first.getMessage().contains("paused") && first.getMessage().contains("uncertain"), "Missing uncertainty feedback");
                List<Operation> calls = stage.equals("release") ? List.of(
                        () -> probe.releases.list(DesignKind.ARENA_RULESET), () -> probe.releases.findArenaByHash(probe.candidate.metadata().hash()),
                        () -> probe.releases.seedBundled(probe.starter), () -> probe.releases.publish(probe.fresh, NEXT))
                        : stage.equals("archive") ? List.of(probe.archive::list, () -> probe.archive.find(probe.blueprintHash),
                        () -> probe.archive.find("0".repeat(64)), () -> probe.archive.importSigned(probe.blueprint, probe.publisher))
                        : List.of(probe.queue::listPending, () -> probe.queue.listDecisions(1),
                        () -> probe.queue.inspectCandidate(probe.candidate.metadata().hash()), () -> probe.queue.submit(probe.fresh, NEXT));
                for (Operation call : calls) check(failure(call) == first, "Storage call bypassed original pause");
                check(failure(() -> probe.apply(operation)) == first, "Retry bypassed pause");
            }
            case "inspect" -> probe.inspect(operation, stage);
            case "recover" -> { probe.apply(operation); probe.inspect(operation, "complete"); }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode + " " + operation);
    }

    private void apply(String operation) throws IOException {
        switch (operation) {
            case "submit" -> queue.submit(fresh, NEXT);
            case "approve" -> queue.approve(candidate.metadata().hash(), REVIEWER, signature(true));
            case "reject" -> queue.reject(candidate.metadata().hash(), REVIEWER, "Revise", signature(false));
            case "publish" -> releases.publish(fresh, NEXT);
            case "archive" -> archive.importSigned(program, publisher);
            case "read" -> { queue.listPending(); queue.listDecisions(1); releases.list(DesignKind.ARENA_RULESET); archive.list(); }
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private void inspect(String operation, String stage) throws IOException {
        boolean complete = stage.equals("complete"), applied = stage.endsWith(":applied");
        String boundary = stage.split(":")[0];
        boolean decision = List.of("approve", "reject").contains(operation)
                && (complete || List.of("release", "cleanup").contains(boundary) || boundary.equals("decision") && applied);
        boolean published = operation.equals("approve") && (complete || boundary.equals("cleanup") || boundary.equals("release") && applied);
        boolean pending = !List.of("approve", "reject").contains(operation) || !(complete || boundary.equals("cleanup") && applied);
        var inspection = queue.inspectDecision(candidate.metadata().hash());
        check(inspection.isPresent() == decision, "Wrong recovered decision presence");
        if (decision) {
            var view = inspection.orElseThrow().decision();
            check(view.approved() == operation.equals("approve") && view.reviewer().equals(REVIEWER)
                    && view.submitter().equals(AUTHOR) && view.reviewerSignatureBase64().equals(signature(operation.equals("approve"))),
                    "Wrong recovered immutable decision proof");
        }
        check(queue.inspectCandidate(candidate.metadata().hash()).isPresent() == pending, "Pending candidate lost or resurrected");
        check(releases.findArenaByHash(candidate.metadata().hash()).isPresent() == published, "Wrong recovered publication");
        boolean freshPending = operation.equals("submit") && (complete || applied);
        check(queue.inspectCandidate(fresh.metadata().hash()).isPresent() == freshPending, "Wrong new submission");
        boolean freshPublished = operation.equals("publish") && (complete || applied);
        check(releases.findArenaByHash(fresh.metadata().hash()).isPresent() == freshPublished, "Wrong direct publication");
        check(releases.findArenaByHash(starter.metadata().hash()).orElseThrow().equals(starter), "Bundled release changed");
        check(archive.find(blueprintHash).orElseThrow().document().equals(codec.load(example("blueprint.json"))), "Original signed artifact changed");
        boolean imported = operation.equals("archive") && (complete || applied);
        check(archive.find(programHash).isPresent() == imported && archive.list().size() == (imported ? 2 : 1), "Wrong archive recovery");
    }

    private ArenaRuleset candidate(UUID author) {
        var editor = ArenaRulesetEditorSession.create(author, starter); editor.preview();
        return (ArenaRuleset) codec.load(editor.save(codec));
    }
    private String signature(boolean approved) {
        return Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(candidate.metadata().hash(), REVIEWER,
                approved ? ArenaReviewSignature.Outcome.APPROVE : ArenaReviewSignature.Outcome.REJECT,
                approved ? "" : "Revise", keys));
    }
    private static String example(String name) throws IOException {
        try (var input = DesignStorageDurabilityProbe.class.getResourceAsStream("/examples/" + name)) {
            if (input == null) throw new IOException("Missing bundled design");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
    private static String digest(byte[] value) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value));
    }
    private static IOException failure(Operation action) throws IOException {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
