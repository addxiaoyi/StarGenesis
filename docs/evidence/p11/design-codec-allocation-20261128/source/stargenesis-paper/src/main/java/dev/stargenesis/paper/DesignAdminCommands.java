package dev.stargenesis.paper;

import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.DesignExchange;
import dev.stargenesis.design.SignedDesignArtifact;
import net.kyori.adventure.text.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** Shared trust, archive and signed-import operations; no server sender access. */
final class DesignAdminCommands {
    private final DesignSigningTrustFileStore designTrust;
    private final ArenaReviewTrustFileStore arenaReviewTrust;
    private final DesignExchange designExchange;
    private final SignedDesignArchiveStore importedDesigns;
    private final Path signedDesignImports;
    private final ArenaReviewQueue reviews;

    DesignAdminCommands(DesignSigningTrustFileStore designTrust, ArenaReviewTrustFileStore arenaReviewTrust,
                        DesignExchange designExchange, SignedDesignArchiveStore importedDesigns,
                        Path signedDesignImports, ArenaReviewQueue reviews) {
        this.designTrust = designTrust; this.arenaReviewTrust = arenaReviewTrust;
        this.designExchange = designExchange; this.importedDesigns = importedDesigns;
        this.signedDesignImports = signedDesignImports; this.reviews = reviews;
    }

    void execute(String[] args, java.util.function.Consumer<Component> output) {
        try {
            if (args.length == 2 && args[1].equalsIgnoreCase("keys")) {
                List<DesignSigningTrustFileStore.TrustedKey> keys = designTrust.loadAll();
                message(output,"Trusted design publishers | count=" + keys.size());
                for (DesignSigningTrustFileStore.TrustedKey key : keys)
                    message(output,key.author() + " | Ed25519=" + key.fingerprint());
            } else if (args.length == 4 && args[1].equalsIgnoreCase("trust")) {
                UUID author = parseDesignAuthor(args[2]);
                byte[] publicKey = Base64.getDecoder().decode(args[3]);
                designTrust.trust(author, publicKey);
                message(output,"Trusted Ed25519 publisher " + author + " | key="
                        + DesignExchange.fingerprint(publicKey));
            } else if (args.length == 3 && args[1].equalsIgnoreCase("revoke")) {
                UUID author = parseDesignAuthor(args[2]);
                message(output,designTrust.revoke(author)
                        ? "Revoked design signing trust for " + author : "No trusted design key for " + author);
            } else if (args.length == 3 && args[1].equalsIgnoreCase("reviewers")
                    && args[2].equalsIgnoreCase("list")) {
                List<ArenaReviewTrustFileStore.TrustedReviewer> reviewers = arenaReviewTrust.loadAll();
                message(output,"Trusted arena reviewers | count=" + reviewers.size());
                for (ArenaReviewTrustFileStore.TrustedReviewer reviewer : reviewers)
                    message(output,reviewer.reviewer() + " | Ed25519=" + reviewer.fingerprint());
            } else if (args.length == 5 && args[1].equalsIgnoreCase("reviewers")
                    && args[2].equalsIgnoreCase("trust")) {
                UUID reviewer = parseDesignAuthor(args[3]);
                byte[] publicKey = Base64.getDecoder().decode(args[4]);
                arenaReviewTrust.trust(reviewer, publicKey);
                message(output,"Trusted arena reviewer " + reviewer + " | key="
                        + DesignExchange.fingerprint(publicKey));
            } else if (args.length == 4 && args[1].equalsIgnoreCase("reviewers")
                    && args[2].equalsIgnoreCase("revoke")) {
                UUID reviewer = parseDesignAuthor(args[3]);
                message(output,arenaReviewTrust.revoke(reviewer)
                        ? "Revoked arena reviewer signing trust for " + reviewer
                        : "No trusted arena reviewer key for " + reviewer);
            } else if ((args.length == 2 || args.length == 3) && args[1].equalsIgnoreCase("imports")) {
                int page = 1;
                if (args.length == 3) {
                    if (!args[2].matches("[1-9][0-9]{0,1}"))
                        throw new IllegalArgumentException("Import page must be a positive integer");
                    page = Integer.parseInt(args[2]);
                }
                listImportedDesigns(output, page);
            } else if (args.length == 3 && args[1].equalsIgnoreCase("inspect")) {
                inspectImportedDesign(output, args[2]);
            } else if (args.length == 3 && args[1].equalsIgnoreCase("import")) {
                importSignedDesign(output, args[2]);
            } else {
                message(output,"Usage: /genesis design keys | trust <author-uuid> <base64-ed25519-key>"
                        + " | revoke <author-uuid> | reviewers list | reviewers trust <reviewer-uuid> <base64-ed25519-key>"
                        + " | reviewers revoke <reviewer-uuid> | import <file-key> | imports [page] | inspect <artifact-sha256>");
            }
        } catch (IOException | IllegalArgumentException | SecurityException | IllegalStateException failure) {
            message(output,"Design signing operation failed: " + failure.getMessage());
        }
    }

    private void importSignedDesign(java.util.function.Consumer<Component> output, String fileKey) throws IOException {
        if (fileKey == null || !fileKey.matches("[a-z0-9][a-z0-9._-]{0,63}"))
            throw new IllegalArgumentException("Use a file key with up to 64 lowercase letters, digits, dots, dashes or underscores");
        Path target = signedDesignImports.resolve(fileKey + ".sgdesign").normalize();
        if (!target.getParent().equals(signedDesignImports) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Place a regular .sgdesign file in the plugin design-imports directory first");
        byte[] encoded;
        try (var input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            encoded = input.readNBytes(SignedDesignArtifact.MAX_ARTIFACT_BYTES + 1);
        }
        var verified = designExchange.verify(encoded, designTrust);
        if (verified.document() instanceof ArenaRuleset ruleset) {
            ArenaRuleset submitted = reviews.submitSigned(ruleset, ruleset.metadata().author(), verified.keyFingerprint());
            message(output, "签名已验证，规则集已提交审核，SHA-256 " + submitted.metadata().hash()
                    + "。审核者需用其已固定 Ed25519 密钥签名；命令见 docs/DESIGN_EXCHANGE.md。");
            return;
        }
        var archived = importedDesigns.importSigned(encoded, designTrust);
        message(output,Component.text("签名已验证，设计已归档 | kind=" + archived.document().kind()
                + " | artifact-sha256=" + archived.artifactHash()));
    }

    private void listImportedDesigns(java.util.function.Consumer<Component> output, int page) throws IOException {
        List<SignedDesignArchiveStore.ImportedDesign> imported = importedDesigns.list();
        int pageCount = Math.max(1, (imported.size() + 19) / 20);
        if (page > pageCount) throw new IllegalArgumentException("Import page must be in 1.." + pageCount);
        message(output,"Signed design archive | records=" + imported.size() + " | page=" + page + "/" + pageCount);
        int start = (page - 1) * 20;
        for (int index = start; index < Math.min(start + 20, imported.size()); index++) {
            var entry = imported.get(index);
            var metadata = entry.document().metadata();
            message(output,entry.artifactHash() + " | " + entry.document().kind() + " | "
                    + metadata.id().value() + "@" + metadata.version() + " | author=" + metadata.author());
        }
    }

    private void inspectImportedDesign(java.util.function.Consumer<Component> output, String artifactHash) throws IOException {
        var imported = importedDesigns.find(artifactHash);
        if (imported.isEmpty()) {
            message(output,"No signed design matches that artifact hash.");
            return;
        }
        var entry = imported.get();
        var metadata = entry.document().metadata();
        message(output,"Signed design | artifact-sha256=" + entry.artifactHash());
        message(output,entry.document().kind() + " | " + metadata.id().value() + "@" + metadata.version()
                + " | author=" + metadata.author());
        message(output,"content-sha256=" + metadata.hash() + " | Ed25519=" + entry.keyFingerprint()
                + " | dependencies=" + metadata.dependencies().size());
    }

    private static UUID parseDesignAuthor(String value) {
        UUID author = UUID.fromString(value);
        if (!author.toString().equalsIgnoreCase(value))
            throw new IllegalArgumentException("Supply the complete canonical author UUID");
        return author;
    }

    private static void message(Consumer<Component> output, String text) { output.accept(Component.text(text)); }
    private static void message(Consumer<Component> output, Component text) { output.accept(text); }
}
