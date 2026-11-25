package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class ProtocolStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    private static void observe(String label, Operation operation) throws Exception {
        try { System.out.println(label + "=" + operation.run()); }
        catch (IOException failure) { System.out.println(label + "=REJECTED:" + failure.getClass().getSimpleName()); }
    }
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("sg-protocol-storage-access-");
        UUID id = new UUID(0, 51);
        ProtocolRelayOutboxStore store = new ProtocolRelayOutboxStore(data);
        byte[] packet = ProtocolRelayPacketCodec.encode(new ProtocolRelayPacket("hub_a", "hub_b", id,
                new UUID(0, 52), "sender", new UUID(0, 53), "genesis:protocol", "8:sequence=1:7",
                1_800_000_000_000L, 1_800_000_060_000L), new byte[32]);
        store.save(id, packet);
        Path outbox = data.resolve("protocol-relay/outbox"), record = outbox.resolve(id + ".bin");
        var mode = Files.getPosixFilePermissions(outbox);
        try {
            Files.setPosixFilePermissions(outbox, PosixFilePermissions.fromString("rw-------"));
            if (Files.isReadable(record)) throw new IllegalStateException("Permission fault ineffective");
            System.out.println("directory_fault_effective=true");
            observe("ack_lookup_under_fault", () -> store.load(id).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("dispatch_listing_under_fault", () -> store.loadAll().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("same_packet_save_under_fault", () -> { store.save(id, packet); return "SUCCEEDED"; });
            observe("remove_under_fault", () -> store.remove(id) ? "REMOVED" : "FALSE_ABSENT");
        } finally { Files.setPosixFilePermissions(outbox, mode); }
        System.out.println("packet_preserved=" + Arrays.equals(packet, Files.readAllBytes(record)));
        System.out.println("lookup_after_repair=" + store.load(id).isPresent());
        try (var paths = Files.walk(data)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
