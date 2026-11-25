package dev.stargenesis.paper;

import java.nio.file.Path;

/** Retains the existing P6 directory and packet budget. */
final class FactoryRelayOutboxStore extends PeerCommandOutboxStore {
    FactoryRelayOutboxStore(Path dataDirectory) {
        super(dataDirectory.resolve("factory-relay").resolve("outbox"), FactoryRelayPacketCodec.MAX_PACKET_BYTES);
    }
}
