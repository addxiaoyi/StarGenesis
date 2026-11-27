package dev.stargenesis.paper;

import dev.stargenesis.api.design.DesignDependency;
import dev.stargenesis.api.design.DesignDocument;
import dev.stargenesis.api.design.DesignKind;
import dev.stargenesis.api.design.DesignMetadata;
import dev.stargenesis.design.ArenaRuleset;
import dev.stargenesis.design.ArenaRulesetValidator;
import dev.stargenesis.design.DesignCodec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/** Immutable, content-verified releases for player-authored designs. */
final class PublishedDesignStore {
    static final int MAX_RELEASES = 10_000;
    private static final int MAX_VERSIONS_PER_DESIGN = 256;

    private final Path root;
    private final DesignCodec codec;

    PublishedDesignStore(Path directory, DesignCodec codec) {
        root = directory.toAbsolutePath().normalize();
        this.codec = codec;
    }

    synchronized DesignDocument publish(DesignDocument candidate, UUID actor) throws IOException {
        Publication publication = preparePublication(candidate, actor);
        return publication.existing() ? publication.document()
                : writeImmutable(publication.document(), publication.json());
    }

    /** Performs the same identity, version, ACL and dependency checks without publishing. */
    synchronized void validatePublication(ArenaRuleset candidate, UUID actor) throws IOException {
        preparePublication(candidate, actor);
    }

    private Publication preparePublication(DesignDocument candidate, UUID actor) throws IOException {
        if (!(candidate instanceof ArenaRuleset arena))
            throw new IllegalArgumentException("This release store currently accepts arena rulesets only");
        new ArenaRulesetValidator().requireValid(arena);
        Optional<ArenaRuleset> latest = latestArenaRelease(candidate.metadata().id().value());
        if (latest.isEmpty()) {
            if (!candidate.metadata().author().equals(actor))
                throw new SecurityException("A new design must be published by its declared author");
        } else {
            ArenaRuleset current = latest.get();
            if (!candidate.metadata().author().equals(current.metadata().author()))
                throw new SecurityException("A published design cannot change its author");
            if (!current.metadata().permissions().mayEdit(actor, current.metadata().author()))
                throw new SecurityException("Actor is not authorized by the latest published arena release");
            if (!actor.equals(current.metadata().author())
                    && !candidate.metadata().permissions().equals(current.metadata().permissions()))
                throw new SecurityException("Only the design author can change published editor permissions");
            if (candidate.metadata().version().equals(current.metadata().version())
                    && candidate.metadata().hash().equals(current.metadata().hash())) {
                verifyDependencies(current);
                return new Publication(current, "", true);
            }
            if (compareVersions(candidate.metadata().version(), current.metadata().version()) <= 0)
                throw new IOException("A changed arena release must use a version newer than the latest published version");
        }
        String encoded = codec.writeEdited(candidate, actor);
        DesignDocument sealed = codec.load(encoded);
        verifyDependencies(sealed);
        return new Publication(sealed, encoded, false);
    }

    synchronized void seedBundled(ArenaRuleset ruleset) throws IOException {
        if (!ruleset.metadata().dependencies().isEmpty())
            throw new IllegalArgumentException("Bundled arena seed cannot have dependencies");
        new ArenaRulesetValidator().requireValid(ruleset);
        String encoded = codec.write(ruleset);
        writeImmutable(ruleset, encoded);
    }

    synchronized Optional<DesignDocument> findExact(DesignDependency dependency) throws IOException {
        if (!catalogPresent() || !identityPresent(identityDirectory(dependency.id().value())))
            return Optional.empty();
        Path path = releasePath(dependency.id().value(), dependency.version(), dependency.hash());
        if (BoundedFileReader.isAbsent(path)) return Optional.empty();
        DesignDocument document = read(path);
        if (!document.metadata().id().equals(dependency.id())
                || !document.metadata().version().equals(dependency.version())
                || !document.metadata().hash().equals(dependency.hash()))
            throw new IOException("Published release identity does not match its path");
        return Optional.of(document);
    }

    synchronized Optional<ArenaRuleset> findArenaByHash(String hash) throws IOException {
        for (DesignDocument document : list(DesignKind.ARENA_RULESET)) {
            if (document instanceof ArenaRuleset arena && arena.metadata().hash().equals(hash))
                return Optional.of(arena);
        }
        return Optional.empty();
    }

    /** Start collaborative edits only from the current immutable release and its current ACL. */
    synchronized ArenaRuleset editableArena(UUID actor, String id, String version) throws IOException {
        new dev.stargenesis.api.design.DesignId(id);
        DesignMetadata.requireVersion(version);
        ArenaRuleset current = latestArenaRelease(id)
                .orElseThrow(() -> new IllegalArgumentException("找不到指定的已发布竞技规则集。"));
        if (!current.metadata().permissions().mayEdit(actor, current.metadata().author()))
            throw new SecurityException("最新发布版本未授权你编辑此竞技规则集。");
        if (!current.metadata().version().equals(version))
            throw new IllegalStateException("请从最新发布版本 " + current.metadata().version() + " 开始编辑。");
        return current;
    }

    synchronized Optional<ArenaRuleset> personalArena(UUID actor) throws IOException {
        String id = "genesis:arena/player/" + actor.toString().replace("-", "");
        Optional<ArenaRuleset> latest = latestArenaRelease(id);
        if (latest.isPresent() && !latest.get().metadata().author().equals(actor))
            throw new SecurityException("Personal arena identity belongs to another author");
        return latest;
    }

    /** Public reuse, like dependencies, is licensed by the exact immutable version. */
    synchronized ArenaRuleset cloneableArena(String id, String version) throws IOException {
        new dev.stargenesis.api.design.DesignId(id);
        DesignMetadata.requireVersion(version);
        Path identity = identityDirectory(id);
        if (!catalogPresent() || !identityPresent(identity))
            throw new IllegalArgumentException("找不到指定的已发布规则版本。");
        ArenaRuleset selected = null;
        UUID author = null;
        var versions = new java.util.HashSet<String>();
        for (Path path : versionPaths(identity)) {
            DesignDocument document = read(path);
            if (!(document instanceof ArenaRuleset arena) || !arena.metadata().id().value().equals(id))
                throw new IOException("Published design directory contains an unexpected document");
            if (!versions.add(arena.metadata().version())
                    || author != null && !author.equals(arena.metadata().author()))
                throw new IOException("Published design history has conflicting authors or versions");
            author = arena.metadata().author();
            if (arena.metadata().version().equals(version)) selected = arena;
        }
        if (selected == null) throw new IllegalArgumentException("找不到指定的已发布规则版本。");
        if (!selected.metadata().permissions().publicRead() || !selected.metadata().permissions().allowClone())
            throw new SecurityException("此发布版本未开放公开读取和复制。");
        return selected;
    }

    synchronized void requireCanEdit(ArenaRuleset candidate, UUID actor) throws IOException {
        Optional<ArenaRuleset> latest = latestArenaRelease(candidate.metadata().id().value());
        if (latest.isEmpty()) {
            if (!candidate.metadata().author().equals(actor))
                throw new SecurityException("An unpublished design can only be edited by its declared author");
            return;
        }
        ArenaRuleset current = latest.get();
        if (!current.metadata().author().equals(candidate.metadata().author())
                || !current.metadata().permissions().mayEdit(actor, current.metadata().author()))
            throw new SecurityException("Actor is not authorized by the latest published arena release");
    }

    synchronized void validateSubmission(ArenaRuleset candidate, UUID actor) throws IOException {
        new ArenaRulesetValidator().requireValid(candidate);
        requireCanEdit(candidate, actor);
        verifyDependencies(candidate);
    }

    synchronized List<DesignDocument> list(DesignKind kind) throws IOException {
        if (!catalogPresent()) return List.of();
        List<Path> identities;
        try (Stream<Path> files = Files.list(root)) {
            identities = files.limit(MAX_RELEASES + 1L).sorted(Comparator.comparing(Path::toString)).toList();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (identities.size() > MAX_RELEASES)
            throw new IOException("Published release catalog exceeds its finite directory budget");
        List<DesignDocument> result = new ArrayList<>();
        int records = 0;
        for (Path identity : identities) {
            if (!identity.getFileName().toString().matches("[0-9a-f]{64}") || !identityPresent(identity))
                throw new IOException("Published design identity directory is invalid or disappeared");
            for (Path path : versionPaths(identity)) {
                if (++records > MAX_RELEASES)
                    throw new IOException("Published release catalog exceeds its finite file budget");
                DesignDocument document = read(path);
                if (document.kind() == kind) result.add(document);
            }
        }
        return List.copyOf(result);
    }

    synchronized ArenaReleaseCatalog.Page arenaPage(UUID actor, int page) throws IOException {
        return ArenaReleaseCatalog.page(list(DesignKind.ARENA_RULESET).stream()
                .map(ArenaRuleset.class::cast).toList(), actor, page);
    }

    private DesignDocument writeImmutable(DesignDocument document, String encoded) throws IOException {
        catalogPresent();
        Path identityDirectory = identityDirectory(document.metadata().id().value());
        if (identityPresent(identityDirectory)) {
            List<Path> versions = versionPaths(identityDirectory);
            for (Path versionPath : versions) {
                DesignDocument existing = read(versionPath);
                if (!existing.metadata().version().equals(document.metadata().version())) continue;
                if (existing.metadata().hash().equals(document.metadata().hash())) return existing;
                throw new IOException("Published versions are immutable; increment the patch version before publishing changes");
            }
            if (versions.size() >= MAX_VERSIONS_PER_DESIGN)
                throw new IOException("Published design has reached its version limit");
        }

        Path target = releasePath(document.metadata().id().value(), document.metadata().version(), document.metadata().hash());
        Files.createDirectories(target.getParent());
        if (!catalogPresent() || !identityPresent(identityDirectory))
            throw new IOException("Published release directory disappeared during publication");
        if (!BoundedFileReader.isAbsent(target)) {
            DesignDocument existing = read(target);
            if (existing.metadata().hash().equals(document.metadata().hash())) return existing;
            throw new IOException("Published release path is already occupied");
        }
        Path temporary = Files.createTempFile(target.getParent(), "release-", ".tmp");
        try {
            byte[] bytes = encoded.getBytes(StandardCharsets.UTF_8);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Release filesystem does not support atomic publication", failure);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        return document;
    }

    private void verifyDependencies(DesignDocument document) throws IOException {
        for (DesignDependency dependency : document.metadata().dependencies()) {
            DesignDocument target = findExact(dependency)
                    .orElseThrow(() -> new IllegalArgumentException("Missing exact published dependency " + dependency.id().value()
                            + "@" + dependency.version()));
            if (!target.metadata().permissions().publicRead() || !target.metadata().permissions().allowClone())
                throw new SecurityException("Dependency does not permit public use and cloning: " + dependency.id().value());
        }
    }

    private Optional<ArenaRuleset> latestArenaRelease(String id) throws IOException {
        if (!catalogPresent()) return Optional.empty();
        Path identityDirectory = identityDirectory(id);
        if (!identityPresent(identityDirectory)) return Optional.empty();
        List<Path> versions = versionPaths(identityDirectory);
        ArenaRuleset latest = null;
        for (Path path : versions) {
            DesignDocument document = read(path);
            if (!(document instanceof ArenaRuleset arena) || !arena.metadata().id().value().equals(id))
                throw new IOException("Published design directory contains an unexpected document");
            if (latest == null || compareVersions(arena.metadata().version(), latest.metadata().version()) > 0)
                latest = arena;
        }
        return Optional.ofNullable(latest);
    }

    private boolean catalogPresent() throws IOException {
        if (BoundedFileReader.isAbsent(root)) return false;
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Published release catalog is not a directory");
        return true;
    }

    private static boolean identityPresent(Path path) throws IOException {
        if (BoundedFileReader.isAbsent(path)) return false;
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Published design identity path is not a directory");
        return true;
    }

    private static List<Path> versionPaths(Path identityDirectory) throws IOException {
        List<Path> versions;
        try (Stream<Path> files = Files.list(identityDirectory)) {
            versions = files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .limit(MAX_VERSIONS_PER_DESIGN + 1L).sorted(Comparator.comparing(Path::toString)).toList();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (versions.size() > MAX_VERSIONS_PER_DESIGN)
            throw new IOException("Published design has exceeded its finite version budget");
        return versions;
    }

    static int compareVersions(String first, String second) {
        String[] left = first.split("\\.");
        String[] right = second.split("\\.");
        for (int index = 0; index < 3; index++) {
            int comparison = Integer.compare(Integer.parseInt(left[index]), Integer.parseInt(right[index]));
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    private DesignDocument read(Path path) throws IOException {
        byte[] bytes = BoundedFileReader.readIfPresent(path, 2, DesignCodec.MAX_DOCUMENT_BYTES, "Published release")
                .orElseThrow(() -> new IOException("Published release disappeared during the read"));
        String json = new String(bytes, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(bytes, json.getBytes(StandardCharsets.UTF_8)))
            throw new IOException("Published release contains invalid UTF-8");
        try {
            DesignDocument document = codec.load(json);
            if (!path.equals(releasePath(document.metadata().id().value(), document.metadata().version(),
                    document.metadata().hash())))
                throw new IOException("Published release identity does not match its path");
            return document;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Published release failed design validation", failure);
        }
    }

    private Path identityDirectory(String id) {
        return root.resolve(sha256(id));
    }

    private Path releasePath(String id, String version, String hash) {
        return identityDirectory(id).resolve(version + "-" + hash + ".json");
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private record Publication(DesignDocument document, String json, boolean existing) { }
}
