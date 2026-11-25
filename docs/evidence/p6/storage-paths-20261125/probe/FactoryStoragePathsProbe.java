package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public final class FactoryStoragePathsProbe {
    @FunctionalInterface interface Operation { void run() throws Exception; }
    static void linkedWrite(String label, Path path, Operation write) throws Exception {
        Path saved = path.resolveSibling(path.getFileName() + ".saved");
        byte[] before = Files.readAllBytes(path);
        Files.move(path, saved);
        try {
            Files.createSymbolicLink(path, saved.getFileName());
            try { write.run(); System.out.println(label + "=" + (Files.isSymbolicLink(path) ? "LINK_REMAINS" : "REPLACED_LINK")); }
            catch (IOException failure) { System.out.println(label + "=REJECTED:" + failure.getClass().getSimpleName()); }
            if (!Arrays.equals(before, Files.readAllBytes(saved))) throw new AssertionError("Linked target changed");
        } finally { Files.deleteIfExists(path); Files.move(saved, path); }
    }
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("sg-factory-storage-paths-");
        var members = List.of(1, 2, 3, 4).stream().map(i -> new UUID(0, i)).toList();
        var before = FactorySession.start(members);
        var after = before.command(members.getFirst(), new String[]{"advance", "0", "1"}).session();
        var factory = new FactoryCheckpointStore(directory);
        var organizations = new FactoryOrganizationStore(directory);
        var roster = new FactoryOrganization("saved_team", members.getFirst(), List.of(members.getFirst()));
        var receipts = new FactoryRelayReceiptStore(directory);
        UUID previous = new UUID(0, 80), next = new UUID(0, 81);
        factory.save(before.checkpoint()); organizations.save(roster);
        receipts.begin(previous, "a".repeat(64)); receipts.complete(previous, "a".repeat(64), "saved response");
        try {
            linkedWrite("factory_record_write", directory.resolve("factory-v1.checkpoint"), () -> factory.save(after.checkpoint()));
            linkedWrite("organization_record_write", directory.resolve("factory-organization-v1.checkpoint"), () -> organizations.save(roster.addMember(members.get(1))));
            linkedWrite("receipt_record_write", directory.resolve("factory-relay/inbox-v1.checkpoint"), () -> receipts.begin(next, "b".repeat(64)));
            Path relay = directory.resolve("factory-relay"), saved = directory.resolve("relay.saved");
            Files.move(relay, saved);
            try {
                Files.createSymbolicLink(relay, saved.getFileName());
                try { new FactoryRelayReceiptStore(directory); System.out.println("relay_directory_load=FOLLOWED_LINK"); }
                catch (IOException failure) { System.out.println("relay_directory_load=REJECTED:" + failure.getClass().getSimpleName()); }
                try { new FactoryRelayTransactionStore(directory).prepare(before.checkpoint(), after.checkpoint(), next, "b".repeat(64), "saved transaction"); System.out.println("relay_directory_prepare=CREATED_IN_LINK_TARGET"); }
                catch (IOException failure) { System.out.println("relay_directory_prepare=REJECTED:" + failure.getClass().getSimpleName()); }
            } finally { Files.delete(relay); Files.deleteIfExists(saved.resolve("transaction-v1.checkpoint")); Files.move(saved, relay); }
            System.out.println("fixture_restored=" + (factory.load().orElseThrow().equals(before.checkpoint()) && organizations.load().orElseThrow().equals(roster) && new FactoryRelayReceiptStore(directory).size() == 1));
        } finally {
            try (var paths = Files.walk(directory)) { for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path); }
        }
    }
}
