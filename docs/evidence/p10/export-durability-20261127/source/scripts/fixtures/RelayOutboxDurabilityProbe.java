package dev.stargenesis.paper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Exercises packaged outbox implementations; Linux syscall injection is supplied by the driver. */
public final class RelayOutboxDurabilityProbe {
    private static final UUID OLD = new UUID(0, 1), ID = new UUID(0, 2), OTHER = new UUID(0, 3);

    public static void main(String[] args) throws IOException {
        String domain = args[0], mode = args[1];
        Store store = store(domain, Path.of(args[2]));
        byte[] packet = packet(domain, ID);
        switch (mode) {
            case "seed-old" -> store.save(OLD, packet(domain, OLD));
            case "seed-both" -> { store.save(OLD, packet(domain, OLD)); store.save(ID, packet); }
            case "create" -> store.save(ID, packet);
            case "retry-create", "retry-exact", "retry-read" -> {
                Action operation = mode.equals("retry-read") ? () -> store.load(ID) : () -> store.save(ID, packet);
                IOException first = failure(operation);
                check(!(first instanceof RelayStoragePaths.CommitUncertainException), "Precommit failure fenced");
                check(!store.paused(), "Precommit failure paused outbox");
                operation.run();
                check(!store.paused(), "Retry paused outbox");
            }
            case "fence-create", "fence-delete" -> {
                IOException first = failure(mode.equals("fence-delete") ? () -> store.remove(ID) : () -> store.save(ID, packet));
                check(first instanceof RelayStoragePaths.CommitUncertainException, "Missing uncertain commit error");
                check(store.paused(), "Uncertain outbox not paused");
                String message = RelayStoragePaths.failureMessage("未能排队：", first);
                check(message.contains("已暂停") && message.contains("待确认") && !message.contains("未能排队"),
                        "Misleading player feedback");
                for (Action action : List.<Action>of(() -> store.save(ID, packet),
                        () -> store.save(OTHER, new byte[] {9}), () -> store.load(ID), store::loadAll,
                        () -> store.remove(ID), () -> store.remove(OTHER)))
                    check(failure(action) == first, "Fenced operation did not reuse bounded failure");
            }
            case "verify" -> {
                boolean oldPresent = Boolean.parseBoolean(args[3]), targetPresent = Boolean.parseBoolean(args[4]);
                List<Record> records = store.loadAll();
                check(records.size() == (oldPresent ? 1 : 0) + (targetPresent ? 1 : 0), "Wrong record count");
                for (Record record : records) {
                    check(record.id().equals(OLD) && oldPresent || record.id().equals(ID) && targetPresent,
                            "Unexpected record identity");
                    check(Arrays.equals(record.bytes(), packet(domain, record.id())), "Wrong record bytes");
                }
                check(!store.paused(), "Restarted outbox paused");
            }
            default -> throw new IllegalArgumentException("Unknown probe mode");
        }
        System.out.println("PASS " + domain + " " + mode);
    }

    private static byte[] packet(String domain, UUID id) {
        // These are bounded fixture bytes, not authenticated network packets.
        return ("relay-durability:" + domain + ":" + id + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static IOException failure(Action action) {
        try { action.run(); }
        catch (IOException expected) { return expected; }
        throw new AssertionError("Expected I/O failure");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface private interface Action { void run() throws IOException; }
    private record Record(UUID id, byte[] bytes) { }
    private interface Store {
        void save(UUID id, byte[] packet) throws IOException;
        Optional<byte[]> load(UUID id) throws IOException;
        List<Record> loadAll() throws IOException;
        boolean remove(UUID id) throws IOException;
        boolean paused();
    }

    private static Store store(String domain, Path data) {
        if (domain.equals("protocol")) {
            var actual = new ProtocolRelayOutboxStore(data);
            return new Store() {
                public void save(UUID id, byte[] packet) throws IOException { actual.save(id, packet); }
                public Optional<byte[]> load(UUID id) throws IOException { return actual.load(id).map(ProtocolRelayOutboxStore.PendingRelay::packet); }
                public List<Record> loadAll() throws IOException { return actual.loadAll().stream().map(r -> new Record(r.messageId(), r.packet())).toList(); }
                public boolean remove(UUID id) throws IOException { return actual.remove(id); }
                public boolean paused() { return actual.isPaused(); }
            };
        }
        PeerCommandOutboxStore actual = switch (domain) {
            case "factory" -> new FactoryRelayOutboxStore(data);
            case "arena" -> new PeerCommandOutboxStore(data, "arena-relay", ArenaRelayPacketCodec.MAX_PACKET_BYTES);
            default -> throw new IllegalArgumentException("Unknown relay domain");
        };
        return new Store() {
            public void save(UUID id, byte[] packet) throws IOException { actual.save(id, packet); }
            public Optional<byte[]> load(UUID id) throws IOException { return actual.load(id).map(PeerCommandOutboxStore.PendingRequest::packet); }
            public List<Record> loadAll() throws IOException { return actual.loadAll().stream().map(r -> new Record(r.requestId(), r.packet())).toList(); }
            public boolean remove(UUID id) throws IOException { return actual.remove(id); }
            public boolean paused() { return actual.isPaused(); }
        };
    }
}
