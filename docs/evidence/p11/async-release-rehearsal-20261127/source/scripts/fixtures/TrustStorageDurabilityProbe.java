package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Uses packaged production trust registries under external Linux syscall faults. */
public final class TrustStorageDurabilityProbe {
    private static final UUID ID = new UUID(0, 71), OTHER = new UUID(0, 72), NEW = new UUID(0, 73);
    // Public keys from RFC 8032 test vectors; no signing secret is needed or stored.
    private static final byte[] ORIGINAL = HexFormat.of().parseHex("302a300506032b6570032100"
            + "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
    private static final byte[] ROTATED = HexFormat.of().parseHex("302a300506032b6570032100"
            + "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");

    public static void main(String[] args) throws IOException {
        if (args.length != 5) throw new IllegalArgumentException("MODE KIND OPERATION DATA_DIRECTORY EXPECT_UPDATED");
        String mode = args[0], operation = args[2];
        Store store = new Store(Path.of(args[3]), TrustStorage.Kind.valueOf(args[1]));
        store.count();
        switch (mode) {
            case "seed" -> { store.trust(ID, ORIGINAL); store.trust(OTHER, ORIGINAL); }
            case "run" -> apply(store, operation);
            case "retry" -> {
                IOException first = failure(() -> apply(store, operation));
                check(!(first instanceof TrustStorage.CommitUncertainException), "Precommit failure fenced trust");
                apply(store, operation);
            }
            case "read-retry" -> {
                IOException first = failure(store::loadAll);
                check(!(first instanceof TrustStorage.CommitUncertainException), "Recovery failure fenced trust");
                check(store.loadAll() == 2, "Recovery retry changed pins");
            }
            case "fence" -> {
                IOException first = failure(() -> apply(store, operation));
                check(first instanceof TrustStorage.CommitUncertainException, "Missing uncertain-commit pause");
                check(first.getMessage().contains("paused") && first.getMessage().contains("uncertain"), "Missing uncertainty feedback");
                for (Operation action : List.<Operation>of(store::count, store::loadAll, () -> store.trust(ID, ORIGINAL),
                        () -> store.trust(NEW, ROTATED), () -> store.revoke(ID), () -> store.revoke(OTHER), () -> store.revoke(NEW)))
                    check(failure(action) == first, "Trust command bypassed pause");
                for (UUID id : List.of(ID, OTHER, NEW)) {
                    try { store.publicKey(id); throw new AssertionError("Lookup bypassed pause"); }
                    catch (IllegalStateException expected) { check(expected.getCause() == first, "Lookup lost original pause"); }
                }
            }
            case "restart" -> {
                boolean updated = Boolean.parseBoolean(args[4]);
                int expectedCount = 2 + (updated && operation.equals("create") ? 1 : 0)
                        - (updated && operation.equals("revoke") ? 1 : 0);
                check(store.count() == expectedCount && store.loadAll() == expectedCount, "Wrong recovered trust count");
                check(Arrays.equals(ORIGINAL, store.publicKey(OTHER).orElseThrow()), "Unrelated pin changed");
                if (updated && operation.equals("revoke")) check(store.publicKey(ID).isEmpty(), "Revoked pin resurrected");
                else check(Arrays.equals(updated && operation.equals("rotate") ? ROTATED : ORIGINAL,
                        store.publicKey(ID).orElseThrow()), "Wrong recovered key");
                if (updated && operation.equals("create")) check(Arrays.equals(ROTATED, store.publicKey(NEW).orElseThrow()), "New pin lost");
                else check(store.publicKey(NEW).isEmpty(), "Unexpected new pin");
            }
            default -> throw new IllegalArgumentException("Unknown mode");
        }
        System.out.println("PASS " + mode + " " + args[1] + " " + operation);
    }

    private static void apply(Store store, String operation) throws IOException {
        switch (operation) {
            case "create" -> store.trust(NEW, ROTATED);
            case "rotate" -> store.trust(ID, ROTATED);
            case "revoke" -> check(store.revoke(ID), "Existing pin was not revoked");
            case "read" -> check(store.loadAll() == 2, "Wrong pin count");
            default -> throw new IllegalArgumentException("Unknown operation");
        }
    }

    private static final class Store {
        final DesignSigningTrustFileStore publisher;
        final ArenaReviewTrustFileStore reviewer;
        Store(Path data, TrustStorage.Kind kind) {
            publisher = kind == TrustStorage.Kind.PUBLISHER ? new DesignSigningTrustFileStore(data) : null;
            reviewer = kind == TrustStorage.Kind.REVIEWER ? new ArenaReviewTrustFileStore(data) : null;
        }
        int count() throws IOException { return publisher != null ? publisher.count() : reviewer.count(); }
        int loadAll() throws IOException { return publisher != null ? publisher.loadAll().size() : reviewer.loadAll().size(); }
        Optional<byte[]> publicKey(UUID id) { return publisher != null ? publisher.publicKey(id) : reviewer.publicKey(id); }
        void trust(UUID id, byte[] key) throws IOException { if (publisher != null) publisher.trust(id, key); else reviewer.trust(id, key); }
        boolean revoke(UUID id) throws IOException { return publisher != null ? publisher.revoke(id) : reviewer.revoke(id); }
    }
    private static IOException failure(Operation action) throws IOException {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    @FunctionalInterface private interface Operation { void run() throws IOException; }
}
