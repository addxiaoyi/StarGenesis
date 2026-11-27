package dev.stargenesis.paper;

import dev.stargenesis.integrations.ExtensionGrant;
import dev.stargenesis.integrations.SettlementCheckpoint;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Immutable decisions, persisted before a reconciled saga cursor is written. */
final class SettlementRecoveryAuditStore {
    static final int MAX_RECORDS = 4_096;
    static final int MAX_BYTES = 44 * 1_024;
    private static final int MAGIC = 0x53475231;
    private final Path directory;
    private final SettlementStorage storage;
    static final int PAGE_SIZE = 20;

    record Page(int total, List<Decision> decisions) {
        Page { decisions = List.copyOf(decisions); }
    }

    record Decision(UUID id, String reviewer, String extensionId, String pluginVersion, String artifactSha256,
                    SettlementCheckpoint before, SettlementCheckpoint after) {
        Decision {
            if (id == null || reviewer == null || !(reviewer.equals("CONSOLE")
                    || reviewer.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                    || extensionId == null || !extensionId.matches("extension\\.[a-z0-9][a-z0-9._-]{0,62}")
                    || pluginVersion == null || pluginVersion.isBlank() || pluginVersion.length() > 128
                    || pluginVersion.chars().anyMatch(Character::isISOControl)
                    || artifactSha256 == null || !artifactSha256.matches("[0-9a-f]{64}")
                    || before == null || after == null
                    || (before.state() != SettlementCheckpoint.State.APPLY_REVIEW
                        && before.state() != SettlementCheckpoint.State.COMPENSATION_REVIEW)
                    || after.state() == before.state())
                throw new IllegalArgumentException("Invalid settlement recovery decision");
            try {
                SettlementSagaFileStore.validateNext(before, after);
            } catch (IOException failure) {
                throw new IllegalArgumentException("Invalid settlement recovery transition", failure);
            }
        }
    }

    SettlementRecoveryAuditStore(Path dataDirectory) {
        this(new SettlementStorage(dataDirectory));
    }

    SettlementRecoveryAuditStore(SettlementStorage storage) {
        this.storage = storage;
        directory = storage.dataDirectory().resolve("settlement-recovery");
    }

    /** Validate every record, retaining only one requested page of matching decisions. */
    synchronized Page readPage(UUID sagaId, int page) throws IOException {
        if (sagaId == null || page < 1 || page > Math.ceilDiv(MAX_RECORDS, PAGE_SIZE))
            throw new IllegalArgumentException("Invalid settlement recovery page");
        int[] total = {0};
        int first = (page - 1) * PAGE_SIZE;
        List<Decision> decisions = new ArrayList<>(PAGE_SIZE);
        scan(decision -> {
            if (!decision.before().plan().id().equals(sagaId)) return;
            int index = total[0]++;
            if (index >= first && decisions.size() < PAGE_SIZE) decisions.add(decision);
        });
        return new Page(total[0], decisions);
    }

    private int scan(java.util.function.Consumer<Decision> consumer) throws IOException {
        if (!storage.checkDirectory(directory, false)) return 0;
        List<Path> paths;
        try (var entries = Files.list(directory)) {
            paths = entries.filter(path -> path.getFileName().toString().endsWith(".review"))
                    .limit(MAX_RECORDS + 1L).sorted().toList();
        }
        if (paths.size() > MAX_RECORDS) throw new IOException("Settlement recovery audit exceeds its record limit");
        for (Path path : paths) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Settlement recovery audit entry is not a regular file");
            Decision decision;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                decision = decode(input.readNBytes(MAX_BYTES + 1));
            }
            if (!path.getFileName().toString().equals(decision.id() + ".review"))
                throw new IOException("Settlement recovery audit identity does not match its filename");
            if (consumer != null) consumer.accept(decision);
        }
        return paths.size();
    }

    synchronized void requireCapacity() throws IOException {
        if (scan(null) >= MAX_RECORDS) throw new IOException("Settlement recovery audit is full");
    }

    synchronized UUID record(String reviewer, ExtensionGrant grant, SettlementCheckpoint before,
                             SettlementCheckpoint after) throws IOException {
        requireCapacity();
        Decision decision = new Decision(UUID.randomUUID(), reviewer, grant.id(), grant.providerVersion(),
                grant.artifactSha256(), before, after);
        byte[] bytes = encode(decision);
        Path target = directory.resolve(decision.id() + ".review");
        storage.write(target, bytes, false);
        return decision.id();
    }

    private static byte[] encode(Decision decision) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(MAGIC);
            out.writeUTF(decision.id().toString());
            out.writeUTF(decision.reviewer());
            out.writeUTF(decision.extensionId());
            out.writeUTF(decision.pluginVersion());
            out.writeUTF(decision.artifactSha256());
            for (SettlementCheckpoint checkpoint : List.of(decision.before(), decision.after())) {
                byte[] encoded = SettlementSagaFileStore.encode(checkpoint);
                out.writeInt(encoded.length);
                out.write(encoded);
            }
        }
        byte[] body = bytes.toByteArray();
        bytes.write(digest(body));
        if (bytes.size() > MAX_BYTES) throw new IOException("Settlement recovery decision exceeds its byte limit");
        return bytes.toByteArray();
    }

    private static Decision decode(byte[] bytes) throws IOException {
        if (bytes.length < 100 || bytes.length > MAX_BYTES) throw new IOException("Invalid recovery decision size");
        byte[] body = Arrays.copyOf(bytes, bytes.length - 32);
        if (!MessageDigest.isEqual(digest(body), Arrays.copyOfRange(bytes, body.length, bytes.length)))
            throw new IOException("Settlement recovery decision checksum mismatch");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            if (in.readInt() != MAGIC) throw new IOException("Unknown settlement recovery decision format");
            Decision decision = new Decision(UUID.fromString(in.readUTF()), in.readUTF(), in.readUTF(),
                    in.readUTF(), in.readUTF(), checkpoint(in), checkpoint(in));
            if (in.available() != 0) throw new IOException("Trailing recovery decision bytes");
            return decision;
        } catch (IllegalArgumentException failure) { throw new IOException("Invalid recovery decision", failure); }
    }

    private static SettlementCheckpoint checkpoint(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 64 || size > SettlementSagaFileStore.MAX_FILE_BYTES) throw new IOException("Invalid review checkpoint size");
        return SettlementSagaFileStore.decode(in.readNBytes(size));
    }

    private static byte[] digest(byte[] body) {
        try { return MessageDigest.getInstance("SHA-256").digest(body); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
