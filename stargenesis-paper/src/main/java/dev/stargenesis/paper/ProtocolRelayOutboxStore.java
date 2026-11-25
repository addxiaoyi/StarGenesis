package dev.stargenesis.paper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

final class ProtocolRelayOutboxStore {
    static final int MAX_PENDING = 4096;
    private final RelayStoragePaths storagePaths;
    private final Path directory;

    ProtocolRelayOutboxStore(Path dataDirectory) {
        storagePaths = new RelayStoragePaths(dataDirectory, "protocol-relay");
        directory = storagePaths.outbox();
    }

    synchronized void save(UUID messageId, byte[] packet) throws IOException {
        if (messageId == null || packet == null || packet.length < 1
                || packet.length > ProtocolRelayPacketCodec.MAX_PACKET_BYTES)
            throw new IllegalArgumentException("Invalid protocol relay outbox record");
        ensureDirectory();
        Path target = recordPath(messageId);
        Optional<byte[]> existing = readRecord(target);
        if (existing.isPresent()) {
            if (Arrays.equals(existing.orElseThrow(), packet)) return;
            throw new IOException("Protocol relay message identity already has different content");
        }
        if (count() >= MAX_PENDING)
            throw new IllegalStateException("Protocol relay outbox is full");
        Path temporary = Files.createTempFile(directory, messageId + ".", ".tmp");
        try {
            writeAndForce(temporary, packet);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException failure) {
                throw new IOException("Protocol relay outbox filesystem does not support atomic creation", failure);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    synchronized List<PendingRelay> loadAll() throws IOException {
        ensureDirectory();
        List<Path> paths;
        try (Stream<Path> files = Files.list(directory)) {
            paths = files.filter(path -> path.getFileName().toString().matches(
                            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.bin"))
                    .limit(MAX_PENDING + 1L)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
        if (paths.size() > MAX_PENDING) throw new IOException("Protocol relay outbox exceeds its record budget");
        List<PendingRelay> records = new ArrayList<>(paths.size());
        for (Path path : paths) {
            String name = path.getFileName().toString();
            UUID id = UUID.fromString(name.substring(0, name.length() - 4));
            records.add(new PendingRelay(id, readRecord(path).orElseThrow(
                    () -> new IOException("Protocol relay outbox record disappeared during listing"))));
        }
        return List.copyOf(records);
    }

    synchronized Optional<PendingRelay> load(UUID messageId) throws IOException {
        if (messageId == null) throw new IllegalArgumentException("Missing relay message identity");
        ensureDirectory();
        Path path = recordPath(messageId);
        return readRecord(path).map(packet -> new PendingRelay(messageId, packet));
    }

    synchronized boolean remove(UUID messageId) throws IOException {
        if (messageId == null) throw new IllegalArgumentException("Missing relay message identity");
        ensureDirectory();
        return RelayStoragePaths.removeRecord(recordPath(messageId));
    }

    private void ensureDirectory() throws IOException {
        storagePaths.ensureDirectories();
    }

    private long count() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().matches(
                    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.bin"))
                    .limit(MAX_PENDING + 1L).count();
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private Path recordPath(UUID id) {
        Path path = directory.resolve(id + ".bin").normalize();
        if (!path.getParent().equals(directory)) throw new IllegalArgumentException("Invalid relay message identity");
        return path;
    }

    private static Optional<byte[]> readRecord(Path path) throws IOException {
        return BoundedFileReader.readIfPresent(path, 1, ProtocolRelayPacketCodec.MAX_PACKET_BYTES,
                "Protocol relay outbox record");
    }

    private static void writeAndForce(Path path, byte[] data) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    record PendingRelay(UUID messageId, byte[] packet) {
        PendingRelay { packet = packet.clone(); }
        @Override public byte[] packet() { return packet.clone(); }
    }
}
