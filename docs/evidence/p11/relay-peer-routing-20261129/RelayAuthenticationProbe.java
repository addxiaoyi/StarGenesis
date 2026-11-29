package dev.stargenesis.paper;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.*;

/** Measures complete authentication; it never treats an unauthenticated route as a result. */
public final class RelayAuthenticationProbe {
    private static final long NOW = 1_800_000_000_000L;
    private static final UUID ID = new UUID(0, 1), ACTOR = new UUID(0, 2), RECIPIENT = new UUID(0, 3);
    private static final String[] NAMES = {"protocol-in", "protocol-out", "ack-in", "factory-in", "factory-out", "arena-in", "arena-out"};
    private static volatile Object sink;

    public static void main(String[] args) {
        String variant = args[0];
        int count = Integer.parseInt(args[1]);
        Map<String, byte[]> peers = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            byte[] key = new byte[32]; Arrays.fill(key, (byte) (i + 1)); peers.put("peer_" + i, key);
        }
        ProtocolRelaySettings settings = new ProtocolRelaySettings(true, "local", peers);
        String[] order = settings.trustedServers().toArray(String[]::new);
        System.out.printf(Locale.ROOT, "{\"type\":\"environment\",\"variant\":\"%s\",\"peers\":%d,\"java\":\"%s\",\"order\":\"%s\"}%n",
                variant, count, System.getProperty("java.version"), String.join(",", order));
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("Allocation counters unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);
        for (int kind = 0; kind < NAMES.length; kind++) {
            byte[][] valid = new byte[count][];
            byte[][] rejected = new byte[count][];
            for (int i = 0; i < count; i++) {
                valid[i] = packet(kind, order[i], settings.secretFor(order[i]), i);
                rejected[i] = valid[i].clone(); rejected[i][rejected[i].length - 1] ^= 1;
                Object expected = original(kind, valid[i], settings);
                if (variant.equals("selected") && !expected.equals(selected(kind, valid[i], settings)))
                    throw new AssertionError("Decoded packet differs");
                try { decode(variant, kind, rejected[i], settings); throw new AssertionError("Bad HMAC accepted"); }
                catch (IllegalArgumentException expectedRejection) { }
            }
            for (boolean reject : new boolean[] {false, true}) {
                byte[][] packets = reject ? rejected : valid;
                measure(bean, variant, kind, packets, settings, reject, 400_000_000L, -1);
                for (int sample = 0; sample < 5; sample++)
                    measure(bean, variant, kind, packets, settings, reject, 200_000_000L, sample);
            }
        }
    }

    private static void measure(ThreadMXBean bean, String variant, int kind, byte[][] packets,
                                ProtocolRelaySettings settings, boolean reject, long duration, int sample) {
        long thread = Thread.currentThread().threadId();
        long bytes = bean.getThreadAllocatedBytes(thread), start = System.nanoTime(), operations = 0, elapsed;
        do {
            // Each batch visits every peer equally, including the first and last configured key.
            for (int batch = 0; batch < 32; batch++) {
                byte[] packet = packets[batch % packets.length];
                try {
                    Object result = decode(variant, kind, packet, settings);
                    if (reject) throw new AssertionError("Expected signature rejection");
                    sink = result;
                } catch (IllegalArgumentException failure) {
                    if (!reject) throw failure;
                    sink = failure;
                }
            }
            operations += 32; elapsed = System.nanoTime() - start;
        } while (elapsed < duration || operations < 128);
        long allocated = bean.getThreadAllocatedBytes(thread) - bytes;
        if (sample >= 0) System.out.printf(Locale.ROOT,
                "{\"type\":\"sample\",\"variant\":\"%s\",\"peers\":%d,\"operation\":\"%s\",\"rejected\":%s,\"sample\":%d,\"operations\":%d,\"elapsed_ns\":%d,\"allocated_bytes\":%d}%n",
                variant, packets.length, NAMES[kind], reject, sample, operations, elapsed, allocated);
    }

    private static Object decode(String variant, int kind, byte[] bytes, ProtocolRelaySettings settings) {
        return variant.equals("original") ? original(kind, bytes, settings) : selected(kind, bytes, settings);
    }

    private static Object original(int kind, byte[] bytes, ProtocolRelaySettings settings) {
        boolean outgoing = kind == 1 || kind == 4 || kind == 6;
        for (String peer : settings.trustedServers()) {
            try {
                String target = outgoing ? peer : settings.serverId();
                Set<String> sources = Set.of(outgoing ? settings.serverId() : peer);
                return switch (kind) {
                    case 0, 1 -> ProtocolRelayPacketCodec.decode(bytes, settings.secretFor(peer), target, sources, NOW);
                    case 2 -> ProtocolRelayAcknowledgementCodec.decode(bytes, settings.secretFor(peer), target, sources, NOW);
                    case 3, 4 -> FactoryRelayPacketCodec.decode(bytes, settings.secretFor(peer), target, sources);
                    case 5, 6 -> ArenaRelayPacketCodec.decode(bytes, settings.secretFor(peer), target, sources);
                    default -> throw new AssertionError(kind);
                };
            } catch (IllegalArgumentException rejected) { }
        }
        throw new IllegalArgumentException("No configured peer authenticated the packet");
    }

    private static Object selected(int kind, byte[] bytes, ProtocolRelaySettings settings) {
        try { return switch (kind) {
            case 0 -> RelayPacketAuthentication.protocolIncoming(bytes, settings, NOW);
            case 1 -> RelayPacketAuthentication.protocolOutgoing(bytes, settings, NOW);
            case 2 -> RelayPacketAuthentication.acknowledgement(bytes, settings, NOW);
            case 3 -> RelayPacketAuthentication.factoryIncoming(bytes, settings);
            case 4 -> RelayPacketAuthentication.factoryOutgoing(bytes, settings);
            case 5 -> RelayPacketAuthentication.arenaIncoming(bytes, settings);
            case 6 -> RelayPacketAuthentication.arenaOutgoing(bytes, settings);
            default -> throw new AssertionError(kind);
        }; } catch (IllegalArgumentException rejected) { }
        throw new IllegalArgumentException("No configured peer authenticated the packet");
    }

    private static byte[] packet(int kind, String peer, byte[] key, int index) {
        boolean outgoing = kind == 1 || kind == 4 || kind == 6;
        String source = outgoing ? "local" : peer, target = outgoing ? peer : "local";
        return switch (kind) {
            case 0, 1 -> ProtocolRelayPacketCodec.encode(new ProtocolRelayPacket(source, target, ID, ACTOR,
                    "Player", RECIPIENT, "genesis:protocol", "8:sequence=1:7", NOW, NOW + 120_000), key);
            case 2 -> ProtocolRelayAcknowledgementCodec.encode(new ProtocolRelayAcknowledgement(source, target, ID,
                    ProtocolRelayRequestDigest.of(new byte[] {1}), true, NOW), key);
            case 3, 4 -> FactoryRelayPacketCodec.encode(FactoryRelayPacket.request(source, target, ID, ACTOR, List.of("status")), key);
            case 5, 6 -> {
                var arena = ArenaRelayPacket.request(source, target, ID, ACTOR, List.of("list"), NOW,
                        NOW + ArenaRelayPacket.MAX_LIFETIME_MILLIS);
                arena = index % 3 == 2 ? arena.inCluster("cluster") : index % 3 == 1 ? arena.coordinatedBy(target) : arena;
                yield ArenaRelayPacketCodec.encode(arena, key);
            }
            default -> throw new AssertionError(kind);
        };
    }
}
