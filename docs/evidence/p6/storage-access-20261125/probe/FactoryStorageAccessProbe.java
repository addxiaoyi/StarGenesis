package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class FactoryStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    private static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (IOException failure) { System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName()); }
    }
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("sg-factory-storage-access-");
        Path relay = directory.resolve("factory-relay");
        var members = List.of(1, 2, 3, 4).stream().map(i -> new UUID(0, i)).toList();
        UUID requestId = new UUID(0, 90);
        var before = FactorySession.start(members);
        var after = before.command(members.getFirst(), new String[]{"advance", "0", "1"}).session();
        var factory = new FactoryCheckpointStore(directory);
        var organization = new FactoryOrganizationStore(directory);
        factory.save(before.checkpoint());
        organization.save(new FactoryOrganization("saved_team", members.getFirst(), members));
        var receipts = new FactoryRelayReceiptStore(directory);
        receipts.begin(requestId, "a".repeat(64));
        receipts.complete(requestId, "a".repeat(64), "persisted receipt");
        var transactions = new FactoryRelayTransactionStore(directory);
        transactions.prepare(before.checkpoint(), after.checkpoint(), new UUID(0, 91), "b".repeat(64), "persisted transaction");
        var permissions = Files.getPosixFilePermissions(directory);
        var relayPermissions = Files.getPosixFilePermissions(relay);
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rw-------"));
            System.out.println("permission_fault_effective=" + !Files.isReadable(directory.resolve("factory-v1.checkpoint")));
            observe("factory_load", () -> factory.load().isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("organization_load", () -> organization.load().isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("receipt_constructor", () -> new FactoryRelayReceiptStore(directory).size() == 0 ? "FALSE_EMPTY" : "PRESENT");
            observe("transaction_recover", () -> transactions.recover(factory, receipts).isEmpty() ? "FALSE_ABSENT" : "RECOVERED");
            Files.setPosixFilePermissions(directory, permissions);
            Files.setPosixFilePermissions(relay, PosixFilePermissions.fromString("rw-------"));
            FactoryRelayReceiptStore[] reloaded = new FactoryRelayReceiptStore[1];
            observe("receipt_reload_relay_fault", () -> { reloaded[0] = new FactoryRelayReceiptStore(directory); return reloaded[0].size() == 0 ? "FALSE_EMPTY" : "PRESENT"; });
            observe("transaction_relay_fault", () -> transactions.recover(factory, receipts).isEmpty() ? "FALSE_ABSENT" : "RECOVERED");
            Files.setPosixFilePermissions(relay, relayPermissions);
            if (reloaded[0] != null) {
                reloaded[0].begin(new UUID(0, 92), "c".repeat(64));
                System.out.println("previous_receipt_after_next_write=" + (new FactoryRelayReceiptStore(directory).find(requestId).isPresent() ? "PRESERVED" : "LOST"));
            } else System.out.println("previous_receipt_after_rejected_reload=" + (new FactoryRelayReceiptStore(directory).find(requestId).isPresent() ? "PRESERVED" : "LOST"));
        } finally {
            Files.setPosixFilePermissions(directory, permissions);
            Files.setPosixFilePermissions(relay, relayPermissions);
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
