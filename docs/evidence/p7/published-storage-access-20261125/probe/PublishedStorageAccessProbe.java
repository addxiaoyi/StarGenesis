package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class PublishedStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (Exception failure) { System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName()); }
    }
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("sg-published-storage-access-");
        var codec = new DesignCodec(); ArenaRuleset starter;
        try (var in = PublishedStorageAccessProbe.class.getResourceAsStream("/examples/arena_ruleset-v2.json")) {
            starter = (ArenaRuleset) codec.load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        Path catalog = data.resolve("published-designs");
        var releases = new PublishedDesignStore(catalog, codec); releases.seedBundled(starter);
        var dependency = new DesignDependency(starter.metadata().id(), starter.metadata().version(), starter.metadata().hash());
        Path record;
        try (var files = Files.walk(catalog)) { record = files.filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow(); }
        byte[] original = Files.readAllBytes(record);
        var mode = Files.getPosixFilePermissions(data);
        try {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rw-------"));
            if (Files.isReadable(record)) throw new IllegalStateException("Permission fault ineffective");
            System.out.println("parent_fault_effective=true");
            observe("release_list", () -> releases.list(DesignKind.ARENA_RULESET).isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("release_by_hash", () -> releases.findArenaByHash(starter.metadata().hash()).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("exact_dependency", () -> releases.findExact(dependency).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
        } finally { Files.setPosixFilePermissions(data, mode); }
        Path identity = record.getParent(); var identityMode = Files.getPosixFilePermissions(identity);
        try {
            Files.setPosixFilePermissions(identity, PosixFilePermissions.fromString("---------"));
            observe("identity_directory_denied", () -> "COUNT:" + releases.list(DesignKind.ARENA_RULESET).size());
        } finally { Files.setPosixFilePermissions(identity, identityMode); }
        Path backup = data.resolve("catalog-backup"); Files.move(catalog, backup);
        try {
            Files.writeString(catalog, "not a directory");
            observe("root_regular_file", () -> releases.list(DesignKind.ARENA_RULESET).isEmpty() ? "FALSE_EMPTY" : "PRESENT");
        } finally { Files.delete(catalog); Files.move(backup, catalog); }
        Path saved = data.resolve("identity-backup"); Files.move(identity, saved);
        try {
            Files.createSymbolicLink(identity, saved);
            observe("identity_link_list", () -> releases.list(DesignKind.ARENA_RULESET).isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("identity_link_dependency", () -> releases.findExact(dependency).isPresent() ? "FOLLOWED_LINK" : "ABSENT");
        } finally { Files.delete(identity); Files.move(saved, identity); }
        Path renamed = record.resolveSibling("0.0.0-" + "0".repeat(64) + ".json"); Files.move(record, renamed);
        try {
            observe("renamed_release", () -> releases.list(DesignKind.ARENA_RULESET).equals(List.of(starter)) ? "ACCEPTED_WRONG_PATH" : "OTHER");
        } finally { Files.move(renamed, record); }
        System.out.println("release_preserved=" + Arrays.equals(original, Files.readAllBytes(record)));
        System.out.println("release_restored=" + releases.findExact(dependency).orElseThrow().equals(starter));
        try (var paths = Files.walk(data)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
