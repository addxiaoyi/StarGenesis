package dev.stargenesis.paper;

import dev.stargenesis.design.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class ReviewStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (IOException failure) { System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName() + ":" + failure.getMessage()); }
    }
    static ArenaRuleset candidate(DesignCodec codec, ArenaRuleset starter, UUID author) {
        var editor = ArenaRulesetEditorSession.create(author, starter); editor.preview();
        return (ArenaRuleset) codec.load(editor.save(codec));
    }
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("sg-review-storage-access-");
        var codec = new DesignCodec();
        ArenaRuleset starter;
        try (var in = ReviewStorageAccessProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            starter = (ArenaRuleset) codec.load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        var releases = new PublishedDesignStore(data.resolve("published-designs"), codec); releases.seedBundled(starter);
        var trust = new ArenaReviewTrustFileStore(data);
        UUID reviewer = new UUID(0, 81); var key = DesignExchange.newSigningKey(); trust.trust(reviewer, key.getPublic().getEncoded());
        var queue = new ArenaReviewQueue(data, codec, releases, trust);
        ArenaRuleset approved = candidate(codec, starter, new UUID(0, 82));
        queue.submit(approved, approved.metadata().author());
        String hash = approved.metadata().hash();
        String signature = Base64.getEncoder().encodeToString(ArenaReviewSignature.sign(hash, reviewer, ArenaReviewSignature.Outcome.APPROVE, "", key));
        queue.approve(hash, reviewer, signature);
        ArenaRuleset pending = candidate(codec, starter, new UUID(0, 83));
        queue.submit(pending, pending.metadata().author());
        Path decision = data.resolve("arena-reviews/decisions").resolve(hash + ".decision");
        Path submission = data.resolve("arena-reviews/pending").resolve(pending.metadata().hash() + ".submission");
        byte[] decisionBytes = Files.readAllBytes(decision), pendingBytes = Files.readAllBytes(submission);
        Path blocked = data.resolve("arena-reviews"); var mode = Files.getPosixFilePermissions(blocked);
        try {
            Files.setPosixFilePermissions(blocked, PosixFilePermissions.fromString("rw-------"));
            if (Files.isReadable(decision)) throw new IllegalStateException("Permission fault ineffective");
            System.out.println("parent_fault_effective=true");
            observe("pending_list", () -> queue.listPending().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("decision_list", () -> queue.listDecisions(1).decisions().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("decision_lookup", () -> queue.inspectDecision(hash).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("approval_recovery", () -> { queue.recoverSignedApproval(hash, reviewer, signature); return "RECOVERED"; });
        } finally { Files.setPosixFilePermissions(blocked, mode); }
        System.out.println("decision_preserved=" + Arrays.equals(decisionBytes, Files.readAllBytes(decision)));
        System.out.println("pending_preserved=" + Arrays.equals(pendingBytes, Files.readAllBytes(submission)));
        System.out.println("decision_restored=" + queue.inspectDecision(hash).isPresent());
        System.out.println("pending_restored=" + (queue.listPending().size() == 1));
        try (var paths = Files.walk(data)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
