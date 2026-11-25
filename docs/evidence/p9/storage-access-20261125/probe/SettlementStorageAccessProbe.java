package dev.stargenesis.paper;

import dev.stargenesis.integrations.*;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class SettlementStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    private static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (IOException failure) { System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName()); }
    }
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("sg-settlement-storage-access-");
        Path journal = data.resolve("settlement-sagas");
        UUID saga = new UUID(0, 41);
        SettlementPlan plan = new SettlementPlan(saga, new UUID(0, 42), "test.provider",
                List.of(new SettlementTransfer("buyer", "seller", "token", 4)));
        SettlementSagaFileStore store = new SettlementSagaFileStore(data);
        var prepared = new SettlementCheckpoint(plan, SettlementCheckpoint.State.PREPARED, 0, 0, "");
        store.save(prepared);
        Path record = journal.resolve(saga + ".saga");
        byte[] saved = Files.readAllBytes(record);
        var dataMode = Files.getPosixFilePermissions(data);
        var journalMode = Files.getPosixFilePermissions(journal);
        try {
            Files.setPosixFilePermissions(journal, PosixFilePermissions.fromString("rw-------"));
            System.out.println("journal_fault_effective=" + !Files.isReadable(record));
            observe("find_under_journal_fault", () -> store.find(saga).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("list_under_journal_fault", () -> store.loadAll().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            Files.setPosixFilePermissions(journal, journalMode);
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rw-------"));
            System.out.println("parent_fault_effective=" + !Files.isReadable(record));
            observe("find_under_parent_fault", () -> store.find(saga).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("list_under_parent_fault", () -> store.loadAll().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
        } finally {
            Files.setPosixFilePermissions(data, dataMode);
            Files.setPosixFilePermissions(journal, journalMode);
        }
        System.out.println("record_preserved=" + Arrays.equals(saved, Files.readAllBytes(record)));
        System.out.println("read_after_repair=" + store.find(saga).orElseThrow().equals(prepared));
        try (var paths = Files.walk(data)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
