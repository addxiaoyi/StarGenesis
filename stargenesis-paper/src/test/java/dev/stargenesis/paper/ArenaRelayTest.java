package dev.stargenesis.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ArenaRelayTest {
    private static final byte[] SECRET = new byte[32];
    private static final String ROOM = "00000000-0000-0000-0000-000000000001";

    @Test
    void requestAndResponseBindPeerActorLifetimeAndCommand() {
        ArenaRelayPacket request = request(List.of("act", ROOM, "5", "east"));
        byte[] encoded = ArenaRelayPacketCodec.encode(request, SECRET);
        assertTrue(ArenaRelayPacketCodec.isPacket(encoded));
        assertFalse(FactoryRelayPacketCodec.isPacket(encoded));
        assertEquals(request, ArenaRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_a")));
        assertArrayEquals(encoded, ProtocolRelayProxyFrame.decode(ProtocolRelayProxyFrame.encode(encoded)));
        assertFalse(request.expired(1_000));
        assertFalse(request.expired(30_999));
        assertTrue(request.expired(31_000));
        assertTrue(request.expired(-4_001));
        ArenaRelayPacket response = ArenaRelayPacket.response("hub_b", "hub_a", request.requestId(),
                request.actorId(), "已提交动作", request.createdAtMillis(), request.expiresAtMillis());
        assertEquals(response, ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(response, SECRET),
                SECRET, "hub_a", Set.of("hub_b")));
    }

    @Test
    void wrongDomainKeyPeerTargetAndTamperedOrOversizedPacketsAreRejected() {
        byte[] encoded = ArenaRelayPacketCodec.encode(request(List.of("match", ROOM)), SECRET);
        byte[] wrongKey = SECRET.clone(); wrongKey[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(encoded, wrongKey, "hub_b", Set.of("hub_a")));
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(encoded, SECRET, "hub_c", Set.of("hub_a")));
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_c")));
        assertThrows(IllegalArgumentException.class, () -> FactoryRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_a")));
        for (int offset : new int[] {0, 8, 40, 60, encoded.length - 1}) {
            byte[] tampered = encoded.clone(); tampered[offset] ^= 1;
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(tampered, SECRET, "hub_b", Set.of("hub_a")));
        }
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(Arrays.copyOf(encoded, 63), SECRET, "hub_b", Set.of("hub_a")));
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacketCodec.decode(new byte[8193], SECRET, "hub_b", Set.of("hub_a")));
        assertThrows(IllegalArgumentException.class, () -> ArenaRelayPacket.request("hub_a", "hub_b", UUID.randomUUID(),
                UUID.randomUUID(), List.of("rooms"), 1_000, 31_001));
    }

    @Test
    void commandGrammarRequiresRevisionForRosterAndTickForAction() {
        assertEquals(7, ArenaRelayCommand.parse(List.of("join", ROOM, "7", "red:1")).expected());
        assertEquals(5, ArenaRelayCommand.parse(List.of("act", ROOM, "5", "east")).expected());
        assertEquals(32, ArenaRelayCommand.parse(List.of("rooms", "32")).page());
        for (List<String> invalid : List.of(List.of("join", ROOM, "red:1"), List.of("ready", ROOM),
                List.of("stop", ROOM, "-1"), List.of("act", ROOM, "72001", "wait"),
                List.of("act", ROOM, "1", "execute"), List.of("rooms", "33"),
                List.of("approve", ROOM), List.of("play", "genesis:arena_ruleset", "1.1.0"),
                List.of("join", "0-0-0-0-1", "7", "red:1"), List.of("leave", ROOM, "0001")))
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayCommand.parse(invalid), invalid.toString());
    }

    @Test
    void spectatorCoordinatesAreOptionalBoundedAndPreservedAcrossSignedTransport() {
        assertNull(ArenaRelayCommand.parse(List.of("spectate", ROOM)).viewport());
        for (List<String> args : List.of(List.of("spectate", ROOM, "0", "127"),
                List.of("spectate", ROOM, "127", "0"))) {
            ArenaRelayCommand command = ArenaRelayCommand.parse(args);
            assertEquals(Integer.parseInt(args.get(2)), command.viewport().x());
            assertEquals(Integer.parseInt(args.get(3)), command.viewport().y());
            ArenaRelayPacket decoded = ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(request(args), SECRET),
                    SECRET, "hub_b", Set.of("hub_a"));
            assertEquals(command, ArenaRelayCommand.parse(decoded.arguments()));
        }
        for (List<String> args : List.of(List.of("spectate", ROOM, "0"), List.of("spectate", ROOM, "0", "0", "0"),
                List.of("spectate", ROOM, "-1", "0"), List.of("spectate", ROOM, "0", "128"),
                List.of("spectate", ROOM, "00", "1"), List.of("spectate", ROOM, "1.5", "0"),
                List.of("match", ROOM, "0", "0")))
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayCommand.parse(args));
    }

    @Test
    void rosterPagesAreOptionalBoundedAndPreservedInAllTransportModes() {
        assertEquals(1, ArenaRelayCommand.parse(List.of("roster", ROOM)).page());
        for (int page = 1; page <= 8; page++) {
            List<String> args = List.of("roster", ROOM, Integer.toString(page));
            ArenaRelayCommand command = ArenaRelayCommand.parse(args);
            assertEquals(page, command.page());
            assertEquals(UUID.fromString(ROOM), command.roomId());
            for (ArenaRelayPacket packet : List.of(request(args), request(args).coordinatedBy("hub_b"),
                    request(args).inCluster("test_network"))) {
                ArenaRelayPacket decoded = ArenaRelayPacketCodec.decode(ArenaRelayPacketCodec.encode(packet, SECRET),
                        SECRET, "hub_b", Set.of("hub_a"));
                assertEquals(command, ArenaRelayCommand.parse(decoded.arguments()));
            }
        }
        for (List<String> args : List.of(List.of("roster"), List.of("roster", "0-0-0-0-1"),
                List.of("roster", ROOM, "0"), List.of("roster", ROOM, "9"), List.of("roster", ROOM, "01"),
                List.of("roster", ROOM, "-1"), List.of("roster", ROOM, "1.0"), List.of("roster", ROOM, "1", "2")))
            assertThrows(IllegalArgumentException.class, () -> ArenaRelayCommand.parse(args), args.toString());
    }

    @Test
    void arenaOutboxSurvivesRestartWithoutSharingFactoryRecords(@TempDir Path data) throws IOException {
        PeerCommandOutboxStore arena = new PeerCommandOutboxStore(data, "arena-relay", 8192);
        FactoryRelayOutboxStore factory = new FactoryRelayOutboxStore(data);
        ArenaRelayPacket packet = request(List.of("rooms"));
        byte[] encoded = ArenaRelayPacketCodec.encode(packet, SECRET);
        arena.save(packet.requestId(), encoded);
        assertTrue(factory.loadAll().isEmpty());
        PeerCommandOutboxStore restored = new PeerCommandOutboxStore(data, "arena-relay", 8192);
        assertArrayEquals(encoded, restored.load(packet.requestId()).orElseThrow().packet());
        assertThrows(IOException.class, () -> restored.save(packet.requestId(), new byte[] {1}));
        assertTrue(restored.remove(packet.requestId()));
        assertTrue(restored.loadAll().isEmpty());
    }

    private static ArenaRelayPacket request(List<String> arguments) {
        return ArenaRelayPacket.request("hub_a", "hub_b", UUID.randomUUID(), UUID.randomUUID(), arguments, 1_000, 31_000);
    }
}
