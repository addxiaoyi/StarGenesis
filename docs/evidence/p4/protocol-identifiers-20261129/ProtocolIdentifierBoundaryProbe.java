package dev.stargenesis.paper;

import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.AgentId;
import dev.stargenesis.design.Protocol;
import dev.stargenesis.sim.*;
import java.util.*;

/** Runs unchanged on both published baseline and candidate classes. */
public final class ProtocolIdentifierBoundaryProbe {
    private static final UUID OWNER = new UUID(0, 1), OTHER = new UUID(0, 2);
    private static final AgentId A = new AgentId(OWNER), B = new AgentId(OTHER);
    public static void main(String[] args) {
        for (int length : new int[] {126, 127, 128}) {
            String id = "a".repeat(32) + ":" + "b".repeat(length - 33);
            check(length, "definition", () -> new Protocol(new DesignMetadata(new DesignId(id), 1, "1.0.0",
                    OWNER, "probe", List.of(), "0".repeat(64), new DesignPermissions(true, true, Set.of())),
                    List.of(new Protocol.Field("value", Protocol.FieldType.INTEGER, true)), 128));
            check(length, "chip-model", () -> ProtocolChipState.empty(OWNER).unlock(id).equip(id));
            check(length, "chip-encode", () -> ProtocolChipStateCodec.encode(ProtocolChipState.empty(OWNER).unlock(id).equip(id)));
            check(length, "message-model", () -> new ProtocolMessage(0, 0, 10, A, B, id, "hello"));
            check(length, "mailbox-encode", () -> {
                var hub = new ProtocolMailboxHub(Set.of(A, B), Map.of(A, Set.of(id), B, Set.of(id)));
                hub.send(A, B, id, "hello", 10);
                return ProtocolMailboxCheckpointCodec.encode(hub.checkpoint());
            });
            check(length, "inbox-encode", () -> ProtocolInboxCheckpointCodec.encode(new ProtocolInboxCheckpoint(OTHER,
                    List.of(new ProtocolInboxEntry(new ProtocolMessage(0, 0, 10, A, B, id, "hello"), "Sender", OWNER)))));
            check(length, "relay-model", () -> packet(id));
            check(length, "relay-encode", () -> ProtocolRelayPacketCodec.encode(packet(id), new byte[32]));
            var hub = new ProtocolMailboxHub(Set.of(A, B), Map.of());
            var before = hub.checkpoint();
            check(length, "register", () -> { hub.register(A, Set.of(id)); return hub.checkpoint(); });
            System.out.printf("{\"length\":%d,\"operation\":\"register-mutated\",\"value\":%s}%n", length, !before.equals(hub.checkpoint()));
        }
    }
    private static ProtocolRelayPacket packet(String id) {
        return new ProtocolRelayPacket("hub_a", "hub_b", new UUID(0, 3), OWNER, "Sender", OTHER, id, "hello", 1, 100);
    }
    private static void check(int length, String operation, java.util.function.Supplier<?> action) {
        try { action.get(); System.out.printf("{\"length\":%d,\"operation\":\"%s\",\"accepted\":true}%n", length, operation); }
        catch (IllegalArgumentException rejected) {
            System.out.printf("{\"length\":%d,\"operation\":\"%s\",\"accepted\":false,\"reason\":\"%s\"}%n", length, operation, rejected.getMessage());
        }
    }
}
