package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.design.DesignExchange;
import dev.stargenesis.design.DesignSigningTrust;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Player discovery uses current author trust and the exact artifact's read permission. */
final class DesignLibraryCatalog {
    static final int PAGE_SIZE = 20;
    static final int MAX_PAGES = Math.ceilDiv(SignedDesignArchiveStore.MAX_ARCHIVED_DESIGNS, PAGE_SIZE);
    private final SignedDesignArchiveStore archive;
    private final DesignSigningTrust trust;

    DesignLibraryCatalog(SignedDesignArchiveStore archive, DesignSigningTrust trust) {
        this.archive = Objects.requireNonNull(archive, "archive");
        this.trust = Objects.requireNonNull(trust, "trust");
    }

    static int parsePage(String value) {
        if (value == null || !value.matches("[1-9][0-9]?"))
            throw new IllegalArgumentException("设计目录页码须为 1.." + MAX_PAGES + " 的整数。");
        int page = Integer.parseInt(value);
        requirePage(page);
        return page;
    }

    Page page(UUID actor, DesignKind kind, int number) throws IOException {
        Objects.requireNonNull(actor, "actor");
        command(kind);
        requirePage(number);
        // Validate the whole bounded archive before returning any rows, including other pages.
        var imported = archive.list();
        var fingerprints = new HashMap<UUID, Optional<String>>();
        var visible = new ArrayList<SignedDesignArchiveStore.ImportedDesign>();
        for (var artifact : imported) {
            var document = artifact.document();
            var metadata = document.metadata();
            if (document.kind() != kind || !(metadata.permissions().publicRead()
                    || metadata.permissions().mayEdit(actor, metadata.author()))) continue;
            var pinned = fingerprints.computeIfAbsent(metadata.author(), author -> trust.publicKey(author).map(key -> {
                DesignExchange.parsePublicKey(key);
                return DesignExchange.fingerprint(key);
            }));
            if (pinned.isEmpty() || !pinned.get().equals(artifact.keyFingerprint())) continue;
            visible.add(artifact);
        }
        visible.sort(Comparator.comparing((SignedDesignArchiveStore.ImportedDesign artifact) -> artifact.document().metadata().id().value())
                .thenComparing(artifact -> artifact.document().metadata().version(),
                        (first, second) -> PublishedDesignStore.compareVersions(second, first))
                .thenComparing(artifact -> artifact.document().metadata().author().toString())
                .thenComparing(SignedDesignArchiveStore.ImportedDesign::artifactHash));
        int pages = Math.max(1, Math.ceilDiv(visible.size(), PAGE_SIZE));
        if (number > pages) throw new PageOutOfRangeException(pages);
        int start = (number - 1) * PAGE_SIZE;
        List<Entry> entries = new ArrayList<>(PAGE_SIZE);
        for (int index = start; index < Math.min(start + PAGE_SIZE, visible.size()); index++) {
            var artifact = visible.get(index);
            var metadata = artifact.document().metadata();
            entries.add(new Entry(metadata.id().value(), metadata.version(), metadata.author(), metadata.hash(),
                    artifact.artifactHash(), metadata.permissions().publicRead(), metadata.permissions().allowClone()));
        }
        return new Page(number, pages, visible.size(), entries);
    }

    static String command(DesignKind kind) {
        if (kind == DesignKind.BLUEPRINT) return "blueprint";
        if (kind == DesignKind.PROGRAM) return "program";
        throw new IllegalArgumentException("设计目录只支持蓝图和行为图。");
    }

    private static void requirePage(int page) {
        if (page < 1 || page > MAX_PAGES)
            throw new IllegalArgumentException("设计目录页码须为 1.." + MAX_PAGES + " 的整数。");
    }

    record Page(int number, int pages, int total, List<Entry> entries) {
        Page { entries = List.copyOf(entries); }
    }

    static final class PageOutOfRangeException extends IllegalArgumentException {
        PageOutOfRangeException(int pages) { super("设计目录页码须在 1.." + pages + " 之间。"); }
    }

    record Entry(String id, String version, UUID author, String contentHash, String artifactHash,
                 boolean publicRead, boolean cloneable) {
        String label() {
            return id + "@" + version + " | author=" + author + " | artifact=" + artifactHash
                    + " | " + (publicRead ? "公开" : "私有") + " | " + (cloneable ? "允许复制" : "只读");
        }
        String cloneCommand(DesignKind kind) { return "/genesis " + command(kind) + " clone " + artifactHash; }
    }
}
