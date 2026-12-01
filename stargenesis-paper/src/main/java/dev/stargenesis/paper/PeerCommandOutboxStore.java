package dev.stargenesis.paper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

class PeerCommandOutboxStore {
    static final int MAX_PENDING = 4096;
    private static final Pattern RECORD_NAME = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.bin");
    private final RelayStoragePaths storagePaths;
    private final Path directory;
    private final int maximumPacketBytes;

    PeerCommandOutboxStore(Path dataDirectory, String relayName, int maximumPacketBytes) {
        this(dataDirectory, relayName, maximumPacketBytes, new RelayStoragePaths.FileOperations());
    }

    PeerCommandOutboxStore(Path dataDirectory, String relayName, int maximumPacketBytes,
                          RelayStoragePaths.FileOperations operations) {
        storagePaths = new RelayStoragePaths(dataDirectory, relayName, operations);
        directory = storagePaths.outbox();
        if (maximumPacketBytes < 1 || maximumPacketBytes > 8192) throw new IllegalArgumentException("Invalid packet byte limit");
        this.maximumPacketBytes = maximumPacketBytes;
    }

    synchronized void save(UUID requestId, byte[] packet) throws IOException {
        if (requestId == null || packet == null || packet.length < 1
                || packet.length > maximumPacketBytes)
            throw new IllegalArgumentException("Invalid peer command outbox record");
        ensureDirectory();
        Path target = recordPath(requestId);
        Optional<byte[]> existing = readRecord(target);
        if (existing.isPresent()) {
            if (Arrays.equals(existing.orElseThrow(), packet)) return;
            throw new IOException("Peer command request identity already has different content");
        }
        if (count() >= MAX_PENDING) throw new IllegalStateException("Peer command outbox is full");
        storagePaths.writeRecord(target, packet);
    }

    synchronized List<PendingRequest> loadAll() throws IOException {
        ensureDirectory();
        List<Path> paths;
        try (Stream<Path> files = Files.list(directory)) {
            paths = files.filter(path -> RECORD_NAME.matcher(path.getFileName().toString()).matches())
                    .limit(MAX_PENDING + 1L)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (paths.size() > MAX_PENDING) throw new IOException("Peer command outbox exceeds its record budget");
        List<PendingRequest> records = new ArrayList<>(paths.size());
        for (Path path : paths) {
            String name = path.getFileName().toString();
            UUID requestId = UUID.fromString(name.substring(0, name.length() - 4));
            records.add(new PendingRequest(requestId, readRecord(path).orElseThrow(
                    () -> new IOException("Peer command outbox record disappeared during listing"))));
        }
        return List.copyOf(records);
    }

    synchronized Optional<PendingRequest> load(UUID requestId) throws IOException {
        if (requestId == null) throw new IllegalArgumentException("Missing peer command request identity");
        ensureDirectory();
        Path path = recordPath(requestId);
        return readRecord(path).map(packet -> new PendingRequest(requestId, packet));
    }

    synchronized boolean remove(UUID requestId) throws IOException {
        if (requestId == null) throw new IllegalArgumentException("Missing peer command request identity");
        ensureDirectory();
        return storagePaths.removeRecord(recordPath(requestId));
    }

    boolean isPaused() { return storagePaths.isPaused(); }

    private void ensureDirectory() throws IOException {
        storagePaths.ensureDirectories();
    }

    private long count() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> RECORD_NAME.matcher(path.getFileName().toString()).matches())
                    .limit(MAX_PENDING + 1L).count();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private Path recordPath(UUID requestId) {
        Path path = directory.resolve(requestId + ".bin").normalize();
        if (!path.getParent().equals(directory)) throw new IllegalArgumentException("Invalid peer request identity");
        return path;
    }

    private Optional<byte[]> readRecord(Path path) throws IOException {
        return BoundedFileReader.readIfPresent(path, 1, maximumPacketBytes, "Peer command outbox record");
    }

    record PendingRequest(UUID requestId, byte[] packet) {
        PendingRequest { packet = packet.clone(); }
        @Override public byte[] packet() { return packet.clone(); }
    }
}
