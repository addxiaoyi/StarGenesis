package dev.stargenesis.paper;

import dev.stargenesis.sim.FactoryCheckpointCodec;
import dev.stargenesis.sim.FactoryWorld;
import dev.stargenesis.api.sim.AgentId;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

public final class FactoryStorageRuntimeReview {
    private static UUID offline(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }
    public static void main(String[] args) throws Exception {
        var members = List.of("SgRelaySource", "SgRelayTarget", "SgFactoryOne", "SgFactoryTwo")
                .stream().map(FactoryStorageRuntimeReview::offline).toList();
        FactorySession expected = FactorySession.start(members);
        int[] actors = {0, 2, 0, 3, 0, 2, 0};
        String[] commands = {"station queue factory:frame 1 1", "advance 0 2", "station collect 2 2",
                "advance 2 1", "station queue factory:frame 3 1", "advance 3 2", "station collect 4 2"};
        for (int i = 0; i < commands.length; i++)
            expected = expected.command(members.get(actors[i]), commands[i].split(" ")).session();
        byte[] actual = Files.readAllBytes(Path.of(args[0]));
        var decoded = FactoryCheckpointCodec.decode(actual);
        if (!Arrays.equals(expected.encode(), actual)) throw new AssertionError("Runtime checkpoint differs from exact seven-command replay");
        long components = decoded.ledger().balances().get(FactoryWorld.playerAccount(new AgentId(members.getFirst())))
                .get(FactoryWorld.COMPONENT_RESOURCE);
        if (components != 28 || decoded.tick() != 5 || !decoded.stationJobs().isEmpty() || decoded.productionActions().size() != 2)
            throw new AssertionError("Unexpected recovered production history");
        System.out.println("{\"exact_replay_equal\":true,\"commands\":7,\"tick\":" + decoded.tick()
                + ",\"production_actions\":" + decoded.productionActions().size()
                + ",\"member_components\":" + components + ",\"station_jobs\":0,\"state_hash\":\"" + decoded.stateHash()
                + "\",\"checkpoint_sha256\":\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(actual)) + "\"}");
    }
}
