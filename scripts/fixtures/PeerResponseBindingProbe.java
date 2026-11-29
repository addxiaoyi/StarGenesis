package dev.stargenesis.paper;

import java.lang.reflect.Method;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Standalone wire compatibility probe; compiled against the previous artifact as well as the candidate. */
public final class PeerResponseBindingProbe {
    private static final UUID ID = new UUID(0, 1), ACTOR = new UUID(0, 2);
    private static final byte[] SECRET = new byte[32];

    public static void main(String[] arguments) throws Exception {
        List<List<String>> cases = List.of(List.of("status"), List.of("orders", "2"),
                List.of("中文😀", "a\nb\tc"), List.of("x".repeat(512)), List.of("😀".repeat(128)),
                List.of("x".repeat(512), "y".repeat(512), "z".repeat(512), "a".repeat(512)),
                List.of("a", "b", "c", "d", "e", "f", "g", "h"), List.of("x".repeat(513)),
                List.of("x".repeat(512), "y".repeat(512), "z".repeat(512), "a".repeat(512), "x"),
                List.of("a", "b", "c", "d", "e", "f", "g", "h", "i"), List.of("\u0001"),
                List.of("x\ud800y"), List.of("x\udc00y"), List.of("x?y"));
        for (int mode = 0; mode < 4; mode++) {
            for (int index = 0; index < cases.size(); index++) {
                String label = mode + "-" + index;
                try {
                    Object request;
                    if (mode == 0) request = FactoryRelayPacket.request("hub_a", "hub_b", ID, ACTOR, cases.get(index));
                    else {
                        var packet = ArenaRelayPacket.request("hub_a", "hub_b", ID, ACTOR, cases.get(index), 1000, 31000);
                        request = mode == 2 ? packet.coordinatedBy("hub_b") : mode == 3 ? packet.inCluster("network") : packet;
                    }
                    byte[] encoded = encode(request);
                    Object decoded = mode == 0 ? FactoryRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_a"))
                            : ArenaRelayPacketCodec.decode(encoded, SECRET, "hub_b", Set.of("hub_a"));
                    System.out.println(label + "\trequest\t" + Base64.getEncoder().encodeToString(encoded) + "\t" + request.equals(decoded));
                    for (String responseText : List.of("ok", "😀".repeat(1024))) {
                        Object response = response(request, responseText);
                        byte[] reply = encode(response);
                        Object restored = mode == 0 ? FactoryRelayPacketCodec.decode(reply, SECRET, "hub_a", Set.of("hub_b"))
                                : ArenaRelayPacketCodec.decode(reply, SECRET, "hub_a", Set.of("hub_b"));
                        System.out.println(label + "\tresponse\t" + Base64.getEncoder().encodeToString(reply) + "\t" + response.equals(restored));
                    }
                } catch (IllegalArgumentException invalid) {
                    System.out.println(label + "\trejected\t" + invalid.getClass().getSimpleName());
                }
            }
        }
    }

    private static Object response(Object request, String text) throws Exception {
        try {
            Method method = request.getClass().getDeclaredMethod("response", request.getClass(), String.class);
            method.setAccessible(true); return method.invoke(null, request, text);
        } catch (NoSuchMethodException legacy) {
            if (request instanceof FactoryRelayPacket f)
                return FactoryRelayPacket.response(f.targetServer(), f.sourceServer(), f.requestId(), f.actorId(), text);
            ArenaRelayPacket a = (ArenaRelayPacket) request;
            var result = ArenaRelayPacket.response(a.targetServer(), a.sourceServer(), a.requestId(), a.actorId(), text,
                    a.createdAtMillis(), a.expiresAtMillis());
            return a.clustered() ? result.inCluster(a.authorityServer()) : result.coordinatedBy(a.authorityServer());
        }
    }

    private static byte[] encode(Object packet) {
        return packet instanceof FactoryRelayPacket f ? FactoryRelayPacketCodec.encode(f, SECRET)
                : ArenaRelayPacketCodec.encode((ArenaRelayPacket) packet, SECRET);
    }
}
