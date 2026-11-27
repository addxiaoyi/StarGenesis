package dev.stargenesis.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Read-only queries over the durable review archive, available to players and console. */
final class ArenaReviewCommands {
    private static final String PERMISSION = "stargenesis.arena.review";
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

    void execute(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            message(sender, "StarGenesis: permission denied (" + PERMISSION + ")");
            return;
        }
        try {
            if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("review")) {
                pending(sender, args.length == 3 ? page(args[2]) : 1);
            } else if ((args.length == 3 || args.length == 4) && args[1].equalsIgnoreCase("candidate")) {
                candidate(sender, args[2], args.length == 4 ? page(args[3]) : 1);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("decisions")) {
                String page = args.length == 3 ? args[2] : "1";
                if (!page.matches("[1-9][0-9]{0,2}"))
                    throw new IllegalArgumentException("Arena decision page must be a positive integer");
                list(sender, Integer.parseInt(page));
            } else if (args.length == 3 && args[1].equalsIgnoreCase("decision")) {
                inspect(sender, args[2]);
            } else {
                message(sender, "Usage: /genesis arena review [page] | candidate <sha256> [page] | decisions [page] | decision <sha256>");
            }
        } catch (IOException failure) {
            message(sender, args.length >= 2 && (args[1].equalsIgnoreCase("review") || args[1].equalsIgnoreCase("candidate"))
                    ? "Arena review queue could not be read; no candidate state is available."
                    : "Arena review archive could not be read; no decision state is available.");
        } catch (IllegalArgumentException failure) {
            message(sender, failure.getMessage());
        }
    }

    private static int page(String text) {
        if (!text.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("Arena review page must be a positive integer");
        return Integer.parseInt(text);
    }

    private void pending(CommandSender sender, int page) throws IOException {
        var result = reviews.listPending(page);
        message(sender, "待审核竞技规则集 | records=" + result.totalRecords() + " | page=" + result.page() + "/" + result.totalPages());
        for (var item : result.submissions()) sender.sendMessage(Component.text(item.hash() + " | " + item.designId()
                + "@" + item.version() + " | author=" + item.author() + " | submitter=" + item.submitter()
                + (item.keyFingerprint().isEmpty() ? " | unsigned" : " | Ed25519=" + item.keyFingerprint()) + " [详情]")
                .clickEvent(ClickEvent.runCommand("/genesis arena candidate " + item.hash())));
        navigation(sender, "/genesis arena review", result.page(), result.totalPages());
    }

    private void candidate(CommandSender sender, String hash, int page) throws IOException {
        var match = reviews.inspectCandidate(hash);
        if (match.isEmpty()) {
            message(sender, "Unknown arena review candidate. Decided records use /genesis arena decision " + hash);
            return;
        }
        var inspection = match.get();
        var submission = inspection.submission();
        var details = ArenaCandidateDetails.page(inspection.ruleset(), page);
        message(sender, "Arena review candidate | " + hash + " | " + submission.designId() + "@" + submission.version()
                + " | rows=" + details.totalRows() + " | page=" + details.page() + "/" + details.totalPages());
        message(sender, "author=" + submission.author() + " | submitter=" + submission.submitter()
                + " | submitted=" + Instant.ofEpochMilli(submission.submittedAtMillis()));
        message(sender, "author-key=" + (submission.keyFingerprint().isEmpty() ? "unsigned-submission" : submission.keyFingerprint())
                + " | decision=" + inspection.decision().map(decision -> decision.approved() ? "APPROVE" : "REJECT").orElse("NONE"));
        details.rows().forEach(row -> message(sender, row));
        if (inspection.decision().isPresent()) sender.sendMessage(Component.text("[查看已有决议与发布状态]")
                .clickEvent(ClickEvent.runCommand("/genesis arena decision " + hash)));
        navigation(sender, "/genesis arena candidate " + hash, details.page(), details.totalPages());
    }

    private static void navigation(CommandSender sender, String command, int page, int pages) {
        Component links = Component.empty();
        if (page > 1) links = links.append(Component.text("[上一页] ").clickEvent(ClickEvent.runCommand(command + " " + (page - 1))));
        if (page < pages) links = links.append(Component.text("[下一页]").clickEvent(ClickEvent.runCommand(command + " " + (page + 1))));
        if (pages > 1) sender.sendMessage(links);
    }

    private void list(CommandSender sender, int page) throws IOException {
        ArenaReviewQueue.DecisionPage result = reviews.listDecisions(page);
        message(sender, "Arena review decisions | records=" + result.totalRecords()
                + " | page=" + result.page() + "/" + result.totalPages());
        for (ArenaReviewQueue.DecisionView decision : result.decisions()) message(sender, summary(decision));
    }

    private void inspect(CommandSender sender, String hash) throws IOException {
        var match = reviews.inspectDecision(hash);
        if (match.isEmpty()) {
            message(sender, "Unknown arena review decision.");
            return;
        }
        ArenaReviewQueue.DecisionInspection inspection = match.get();
        ArenaReviewQueue.DecisionView decision = inspection.decision();
        message(sender, summary(decision));
        message(sender, "submitter=" + decision.submitter() + " | publication=" + inspection.publication());
        message(sender, "author-key=" + (decision.keyFingerprint().isEmpty() ? "unsigned-submission" : decision.keyFingerprint()));
        if (!decision.reason().isEmpty()) message(sender, "reason=" + decision.reason());
        if (decision.signed()) {
            message(sender, "reviewer-key=" + decision.reviewerFingerprint());
            message(sender, "publicKeyBase64=" + decision.reviewerPublicKeyBase64());
            message(sender, "signatureBase64=" + decision.reviewerSignatureBase64());
        }
    }

    private static String summary(ArenaReviewQueue.DecisionView decision) {
        return decision.hash() + " | " + (decision.approved() ? "APPROVE" : "REJECT")
                + " | reviewer=" + decision.reviewer() + " | at=" + Instant.ofEpochMilli(decision.decidedAtMillis())
                + " | signature=" + (decision.signed() ? "Ed25519-valid" : "legacy-unsigned");
    }

    private static void message(CommandSender sender, String text) { sender.sendMessage(Component.text(text)); }
}
