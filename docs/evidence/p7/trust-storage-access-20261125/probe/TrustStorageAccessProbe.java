package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.util.*;

public final class TrustStorageAccessProbe {
    @FunctionalInterface interface Operation { String run() throws Exception; }
    static void observe(String name, Operation operation) throws Exception {
        try { System.out.println(name + "=" + operation.run()); }
        catch (IOException | IllegalStateException failure) {
            System.out.println(name + "=REJECTED:" + failure.getClass().getSimpleName());
        }
    }
    public static void main(String[] args) throws Exception {
        Path data = Files.createTempDirectory("sg-trust-storage-access-");
        UUID id = new UUID(0, 71);
        byte[] key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded();
        DesignSigningTrustFileStore publisher = new DesignSigningTrustFileStore(data);
        ArenaReviewTrustFileStore reviewer = new ArenaReviewTrustFileStore(data);
        publisher.trust(id, key); reviewer.trust(id, key);
        var mode = Files.getPosixFilePermissions(data);
        try {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rw-------"));
            if (Files.isReadable(data.resolve("design-trust").resolve(id + ".key")))
                throw new IllegalStateException("Permission fault ineffective");
            System.out.println("parent_fault_effective=true");
            observe("publisher_list", () -> publisher.loadAll().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("publisher_key", () -> publisher.publicKey(id).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("publisher_revoke", () -> publisher.revoke(id) ? "REVOKED" : "FALSE_ABSENT");
            observe("reviewer_list", () -> reviewer.loadAll().isEmpty() ? "FALSE_EMPTY" : "PRESENT");
            observe("reviewer_key", () -> reviewer.publicKey(id).isEmpty() ? "FALSE_ABSENT" : "PRESENT");
            observe("reviewer_revoke", () -> reviewer.revoke(id) ? "REVOKED" : "FALSE_ABSENT");
        } finally { Files.setPosixFilePermissions(data, mode); }
        System.out.println("publisher_still_trusted_after_repair=" + Arrays.equals(key, publisher.publicKey(id).orElseThrow()));
        System.out.println("reviewer_still_trusted_after_repair=" + Arrays.equals(key, reviewer.publicKey(id).orElseThrow()));
        try (var paths = Files.walk(data)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
