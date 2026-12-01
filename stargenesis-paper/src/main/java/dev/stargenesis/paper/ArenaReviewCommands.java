package dev.stargenesis.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;

/** Read-only queries over the durable review archive, available to players and console. */
final class ArenaReviewCommands {
    static final String PERMISSION = "stargenesis.arena.review";
    private final ArenaReviewQueue reviews;

    ArenaReviewCommands(ArenaReviewQueue reviews) {
        this.reviews = Objects.requireNonNull(reviews, "arena review queue");
    }

    static boolean requiresReviewPermission(String operation) {
        return List.of("review", "candidate", "approve", "reject", "decisions", "decision", "recover")
                .contains(operation.toLowerCase(Locale.ROOT));
    }

    static boolean isQuery(String[] args) {
        return args.length >= 2 && List.of("review", "candidate", "decisions", "decision").contains(args[1].toLowerCase(Locale.ROOT));
    }

    void execute(Consumer<Component> output, String[] args) {
        try {
            if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("review")) {
                pending(output, args.length == 3 ? page(args[2]) : 1);
            } else if ((args.length == 3 || args.length == 4) && args[1].equalsIgnoreCase("candidate")) {
                candidate(output, args[2], args.length == 4 ? page(args[3]) : 1);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("decisions")) {
                String page = args.length == 3 ? args[2] : "1";
                if (!page.matches("[1-9][0-9]{0,2}"))
                    throw new IllegalArgumentException("Arena decision page must be a positive integer");
                list(output, Integer.parseInt(page));
            } else if (args.length == 3 && args[1].equalsIgnoreCase("decision")) {
                inspect(output, args[2]);
            } else {
                message(output, "Usage: /genesis arena review [page] | candidate <sha256> [page] | decisions [page] | decision <sha256>");
            }
        } catch (IOException failure) {
            message(output, args.length >= 2 && (args[1].equalsIgnoreCase("review") || args[1].equalsIgnoreCase("candidate"))
                    ? "Arena review queue could not be read; no candidate state is available."
                    : "Arena review archive could not be read; no decision state is available.");
        } catch (IllegalArgumentException failure) {
            message(output, failure.getMessage());
        }
    }

    private static int page(String text) {
        if (!text.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("Arena review page must be a positive integer");
        return Integer.parseInt(text);
    }

    private void pending(Consumer<Component> output, int page) throws IOException {
        var result = reviews.listPending(page);
        message(output, "待审核竞技规则集 | records=" + result.totalRecords() + " | page=" + result.page() + "/" + result.totalPages());
        for (var item : result.submissions()) output.accept(Component.text(item.hash() + " | " + item.designId()
                + "@" + item.version() + " | author=" + item.author() + " | submitter=" + item.submitter()
                + (item.keyFingerprint().isEmpty() ? " | unsigned" : " | Ed25519=" + item.keyFingerprint()) + " [详情]")
                .clickEvent(ClickEvent.runCommand("/genesis arena candidate " + item.hash())));
        navigation(output, "/genesis arena review", result.page(), result.totalPages());
    }

    private void candidate(Consumer<Component> output, String hash, int page) throws IOException {
        var match = reviews.inspectCandidate(hash);
        if (match.isEmpty()) {
            message(output, "Unknown arena review candidate. Decided records use /genesis arena decision " + hash);
            return;
        }
        var inspection = match.get();
        var submission = inspection.submission();
        var details = ArenaCandidateDetails.page(inspection.ruleset(), page);
        message(output, "Arena review candidate | " + hash + " | " + submission.designId() + "@" + submission.version()
                + " | rows=" + details.totalRows() + " | page=" + details.page() + "/" + details.totalPages());
        message(output, "author=" + submission.author() + " | submitter=" + submission.submitter()
                + " | submitted=" + Instant.ofEpochMilli(submission.submittedAtMillis()));
        message(output, "新批准须由作者与本次提交者之外的其他受信审核者作出。");
        message(output, "author-key=" + (submission.keyFingerprint().isEmpty() ? "unsigned-submission" : submission.keyFingerprint())
                + " | decision=" + inspection.decision().map(decision -> decision.approved() ? "APPROVE" : "REJECT").orElse("NONE"));
        details.rows().forEach(row -> message(output, row));
        if (inspection.decision().isPresent()) output.accept(Component.text("[查看已有决议与发布状态]")
                .clickEvent(ClickEvent.runCommand("/genesis arena decision " + hash)));
        navigation(output, "/genesis arena candidate " + hash, details.page(), details.totalPages());
    }

    private static void navigation(Consumer<Component> output, String command, int page, int pages) {
        Component links = Component.empty();
        if (page > 1) links = links.append(Component.text("[上一页] ").clickEvent(ClickEvent.runCommand(command + " " + (page - 1))));
        if (page < pages) links = links.append(Component.text("[下一页]").clickEvent(ClickEvent.runCommand(command + " " + (page + 1))));
        if (pages > 1) output.accept(links);
    }

    private void list(Consumer<Component> output, int page) throws IOException {
        ArenaReviewQueue.DecisionPage result = reviews.listDecisions(page);
        message(output, "Arena review decisions | records=" + result.totalRecords()
                + " | page=" + result.page() + "/" + result.totalPages());
        for (ArenaReviewQueue.DecisionView decision : result.decisions()) message(output, summary(decision));
    }

    private void inspect(Consumer<Component> output, String hash) throws IOException {
        var match = reviews.inspectDecision(hash);
        if (match.isEmpty()) {
            message(output, "Unknown arena review decision.");
            return;
        }
        ArenaReviewQueue.DecisionInspection inspection = match.get();
        ArenaReviewQueue.DecisionView decision = inspection.decision();
        message(output, summary(decision));
        message(output, "submitter=" + decision.submitter() + " | publication=" + inspection.publication());
        message(output, "author-key=" + (decision.keyFingerprint().isEmpty() ? "unsigned-submission" : decision.keyFingerprint()));
        if (!decision.reason().isEmpty()) message(output, "reason=" + decision.reason());
        if (decision.signed()) {
            message(output, "reviewer-key=" + decision.reviewerFingerprint());
            message(output, "publicKeyBase64=" + decision.reviewerPublicKeyBase64());
            message(output, "signatureBase64=" + decision.reviewerSignatureBase64());
        }
    }

    private static String summary(ArenaReviewQueue.DecisionView decision) {
        return decision.hash() + " | " + (decision.approved() ? "APPROVE" : "REJECT")
                + " | reviewer=" + decision.reviewer() + " | at=" + Instant.ofEpochMilli(decision.decidedAtMillis())
                + " | signature=" + (decision.signed() ? "Ed25519-valid" : "legacy-unsigned");
    }

    private static void message(Consumer<Component> output, String text) { output.accept(Component.text(text)); }
}
