package dev.stargenesis.paper.factory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.stargenesis.api.sim.EvidenceId;
import dev.stargenesis.api.sim.EventRecord;
import dev.stargenesis.sim.FactoryAction;
import dev.stargenesis.sim.FactoryInput;
import dev.stargenesis.sim.FactoryReplay;
import dev.stargenesis.sim.FactoryWorld;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Conservative serialized replay bound for the fixed v1/v2 factory engines. */
final class FactoryMatchStorageBudget {
    private FactoryMatchStorageBudget() { }

    static Estimate estimate(FactoryReplay replay, ObjectMapper mapper) throws IOException {
        if (!List.of(FactoryWorld.LEGACY_ENGINE_VERSION, FactoryWorld.ENGINE_VERSION).contains(replay.engineVersion()))
            throw new IOException("No storage bound is defined for this Factory engine");
        var empty = new FactoryReplay(replay.schemaVersion(), replay.engineVersion(), replay.matchId(),
                replay.participants(), replay.seed(), replay.config(), replay.initialStateHash(), List.of(), replay.runId());
        // Storage omits runId for v1; retaining its null here only increases the bound.
        long envelopeBytes = mapper.writeValueAsBytes(new FactoryPersistence.MatchReplay(1, empty)).length;
        long lastTick = replay.config().maxTicks() - 1;
        var actor = replay.participants().getFirst();
        long frameBytes = 0;
        for (var action : List.of(FactoryAction.pass(actor),
                new FactoryAction(actor, FactoryAction.Type.BID, "ore_1", 100_000),
                new FactoryAction(actor, FactoryAction.Type.PLACE_ORDER, "o".repeat(40), 4))) {
            var frame = new FactoryReplay.Frame(new FactoryInput(lastTick, action), "f".repeat(64), List.of(), "f".repeat(64));
            frameBytes = Math.max(frameBytes, mapper.writeValueAsBytes(frame).length + 1L);
        }
        // All engine events have at most four ASCII data fields. The longest key is
        // "organization" (12), longest value org_cedar:<40-char order ID> (50).
        // This synthetic payload dominates every event, including fault compensation.
        Map<String, String> payload = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) payload.put("k".repeat(11) + i, "v".repeat(50));
        var event = new EventRecord(new EvidenceId(replay.matchId(), lastTick, FactoryWorld.MAX_EVENTS_PER_TICK - 1),
                "factory.compensation_consumed_ore_refunded", payload);
        long eventBytes = mapper.writeValueAsBytes(event).length + 1L;
        // One pass/tick, <=2 events/bid before auction close, <=4 settlement events,
        // <=4 placement +9 completion/compensation events per order. Double-counting
        // pass slots occupied by bids/orders is intentional. Match finish emits none.
        long eventCount = replay.config().maxTicks() + 2L * replay.config().auctionCloseTick()
                + 13L * replay.config().maxOrders() + 4;
        long maxBytes = Math.addExact(envelopeBytes, Math.addExact(
                Math.multiplyExact(replay.config().maxTicks(), frameBytes), Math.multiplyExact(eventCount, eventBytes)));
        return new Estimate(envelopeBytes, frameBytes, eventBytes, eventCount, maxBytes);
    }

    static long reservedBytes(FactoryReplay replay, long actualBytes, ObjectMapper mapper) throws IOException {
        // Both engines stop exactly at maxTicks; completed factory history has no mutable viewers or pending inputs.
        if (replay.frames().size() == replay.config().maxTicks()) return actualBytes;
        return Math.max(actualBytes, Math.min(FactoryPersistence.MAX_FILE_BYTES, estimate(replay, mapper).maxBytes()));
    }

    record Estimate(long envelopeBytes, long frameBytes, long eventBytes, long eventCount, long maxBytes) { }
}
