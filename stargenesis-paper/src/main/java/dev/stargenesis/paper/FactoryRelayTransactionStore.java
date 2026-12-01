package dev.stargenesis.paper;

import dev.stargenesis.sim.FactoryCheckpoint;
import dev.stargenesis.sim.FactoryCheckpointCodec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** Write-ahead record joining a factory checkpoint and its remote request receipt. */
final class FactoryRelayTransactionStore {
    private static final int MAGIC = 0x53474654;
    private static final int VERSION = 1;
    private static final int DIGEST_BYTES = 32;
    private static final int MAX_BYTES = FactoryCheckpointCodec.MAX_ENCODED_BYTES + 8192;
    private final FactoryStorage storage;
    private final Path path;

    FactoryRelayTransactionStore(Path dataDirectory) {
        this(new FactoryStorage(dataDirectory));
    }

    FactoryRelayTransactionStore(FactoryStorage storage) {
        this.storage = java.util.Objects.requireNonNull(storage, "storage");
        path = storage.dataDirectory().resolve("factory-relay/transaction-v1.checkpoint");
    }

    void prepare(FactoryCheckpoint before, FactoryCheckpoint after,
                 UUID requestId, String requestDigest, String response) throws IOException {
        prepare(before, after, requestId, requestDigest, response, null);
    }

    /** Uses the complete candidate encoding from the current serial command transaction when provided. */
    void prepare(FactoryCheckpoint before, FactoryCheckpoint after,
                 UUID requestId, String requestDigest, String response, byte[] encodedAfter) throws IOException {
        storage.checkDirectories(true, false);
        if (!BoundedFileReader.isAbsent(path))
            throw new IOException("A factory relay transaction still requires recovery");
        FactoryRelayReceiptStore.Receipt receipt = new FactoryRelayReceiptStore.Receipt(
                requestId, requestDigest, FactoryRelayReceiptStore.State.DONE, response);
        byte[] afterBytes = encodedAfter == null ? FactoryCheckpointCodec.encode(after) : encodedAfter;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeLong(receipt.requestId().getMostSignificantBits());
            output.writeLong(receipt.requestId().getLeastSignificantBits());
            output.writeUTF(receipt.digest());
            output.writeUTF(receipt.response());
            output.write(digest(FactoryCheckpointCodec.encode(before)));
            output.writeInt(afterBytes.length);
            output.write(afterBytes);
        }
        byte[] payload = bytes.toByteArray();
        bytes.write(digest(payload));
        byte[] encoded = bytes.toByteArray();
        if (encoded.length > MAX_BYTES) throw new IOException("Factory relay transaction exceeds its size limit");
        storage.write(path, encoded, false);
    }

    Optional<FactoryCheckpoint> recover(FactoryCheckpointStore factory,
                                        FactoryRelayReceiptStore receipts) throws IOException {
        return recoverAndEncode(factory, receipts).map(RecoveryResult::checkpoint);
    }

    Optional<RecoveryResult> recoverAndEncode(FactoryCheckpointStore factory,
                                             FactoryRelayReceiptStore receipts) throws IOException {
        if (!storage.checkDirectories(true, false)) return Optional.empty();
        Optional<byte[]> encoded = BoundedFileReader.readIfPresent(path, 64, MAX_BYTES,
                "Factory relay transaction file");
        if (encoded.isEmpty()) return Optional.empty();
        Transaction transaction = decode(encoded.orElseThrow());
        FactoryCheckpoint current = factory.load().orElseThrow(
                () -> new IOException("Factory relay transaction has no factory checkpoint"));
        byte[] currentBytes = FactoryCheckpointCodec.encode(current);
        byte[] afterBytes = FactoryCheckpointCodec.encode(transaction.after());
        boolean alreadyCommitted = Arrays.equals(currentBytes, afterBytes);
        if (!alreadyCommitted && !MessageDigest.isEqual(digest(currentBytes), transaction.beforeDigest()))
            throw new IOException("Factory state conflicts with its pending relay transaction");
        try {
            FactoryRelayReceiptStore.Receipt receipt = transaction.receipt();
            FactoryRelayReceiptStore.Receipt existing = receipts.begin(receipt.requestId(), receipt.digest());
            if (existing.state() == FactoryRelayReceiptStore.State.DONE && !existing.equals(receipt))
                throw new IOException("Factory relay transaction conflicts with its completed receipt");
            if (!alreadyCommitted) factory.saveEncoded(afterBytes);
            receipts.complete(receipt.requestId(), receipt.digest(), receipt.response());
            storage.removeJournal(path);
            return Optional.of(new RecoveryResult(transaction.after(), afterBytes));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            throw new IOException("Cannot reconcile factory relay transaction", failure);
        }
    }

    private static Transaction decode(byte[] encoded) throws IOException {
        int payloadLength = encoded.length - DIGEST_BYTES;
        byte[] payload = Arrays.copyOf(encoded, payloadLength);
        byte[] checksum = Arrays.copyOfRange(encoded, payloadLength, encoded.length);
        if (!MessageDigest.isEqual(digest(payload), checksum))
            throw new IOException("Factory relay transaction checksum mismatch");
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(payload))) {
            if (input.readInt() != MAGIC || input.readInt() != VERSION)
                throw new IOException("Unsupported factory relay transaction format");
            UUID requestId = new UUID(input.readLong(), input.readLong());
            FactoryRelayReceiptStore.Receipt receipt = new FactoryRelayReceiptStore.Receipt(
                    requestId, input.readUTF(), FactoryRelayReceiptStore.State.DONE, input.readUTF());
            byte[] beforeDigest = input.readNBytes(DIGEST_BYTES);
            int size = input.readInt();
            if (beforeDigest.length != DIGEST_BYTES || size < 8
                    || size > FactoryCheckpointCodec.MAX_ENCODED_BYTES || size != input.available())
                throw new IOException("Invalid factory relay transaction checkpoint length");
            FactoryCheckpoint after = FactoryCheckpointCodec.decode(input.readNBytes(size));
            return new Transaction(receipt, beforeDigest, after);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid factory relay transaction data", failure);
        }
    }

    private static byte[] digest(byte[] payload) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    record RecoveryResult(FactoryCheckpoint checkpoint, byte[] encodedCheckpoint) { }

    private record Transaction(FactoryRelayReceiptStore.Receipt receipt, byte[] beforeDigest,
                               FactoryCheckpoint after) { }
}
