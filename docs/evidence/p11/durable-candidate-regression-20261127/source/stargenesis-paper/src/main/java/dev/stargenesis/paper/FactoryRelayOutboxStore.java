package dev.stargenesis.paper;

import java.nio.file.Path;

/** Retains the existing P6 directory and packet budget. */
final class FactoryRelayOutboxStore extends PeerCommandOutboxStore {
    FactoryRelayOutboxStore(Path dataDirectory) {
        super(dataDirectory, "factory-relay", FactoryRelayPacketCodec.MAX_PACKET_BYTES);
    }

    FactoryRelayOutboxStore(Path dataDirectory, RelayStoragePaths.FileOperations operations) {
        super(dataDirectory, "factory-relay", FactoryRelayPacketCodec.MAX_PACKET_BYTES, operations);
    }
}
