package dev.stargenesis.paper.communication;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A local warmed-filesystem observation; never a production capacity claim. */
public class RadioSaveCostProbe {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectory(root);
        var store = new RadioPersistence(root.resolve("radio-state.json"), RadioProtocol.protocol(),
                ServiceContractDefinition.protocol(), ServiceContractDefinition.contract());
        var references = new ArrayList<RadioPersistence.ArchiveReference>();
        long tick = 0;
        var installed = Set.of(RadioProtocol.key(), ServiceContractDefinition.key());
        var endpoint = new VirtualMessageBus.Endpoint("cost", 0, 0, 0, 16);
        var payload = Map.of("sequence", Long.toString(Long.MIN_VALUE), "channel", "c".repeat(64), "value", "v".repeat(64));
        measure(store, new VirtualMessageBus(0, 1024), references);
        for (int generation = 1; generation <= 16; generation++) {
            var bus = new VirtualMessageBus(tick, 1024);
            var sender = new UUID(91, generation);
            bus.register(sender, endpoint, installed);
            for (int index = 0; index < 4096; index++) {
                UUID recipient = new UUID(generation, index);
                bus.register(recipient, endpoint, installed);
                bus.sendNow(sender, RadioProtocol.protocol(), recipient, index, payload);
                bus.unregister(recipient);
                if ((index + 1) % 1024 == 0) bus.advance(bus.tick() + 1);
            }
            for (int index = 0; index < 4096; index++) {
                UUID recipient = new UUID(generation, index);
                bus.register(recipient, endpoint, installed);
                bus.acknowledge(recipient, bus.poll(recipient, 1).getFirst());
                bus.unregister(recipient);
            }
            tick = bus.tick();
            store.saveJournal(bus, contracts(tick), references);
            var snapshot = store.load().orElseThrow();
            references.add(store.archive(snapshot));
            var active = bus.rotated();
            store.saveJournal(active, contracts(tick), references);
            if (List.of(1, 4, 8, 16).contains(generation)) measure(store, active, references);
        }
        var restored = new RadioService(store, 1024);
        if (restored.archiveCount() != 16 || restored.tick() != tick) throw new AssertionError("Fixture did not recover");
        System.out.println("RECOVERY_OK archives=16 tick=" + tick);
    }
    static ContractRuntime contracts(long tick) {
        return new ContractRuntime(ServiceContractDefinition.contract(), ServiceContractDefinition.protocol(), tick, 256);
    }
    static void measure(RadioPersistence store, VirtualMessageBus active, List<RadioPersistence.ArchiveReference> refs) throws Exception {
        store.saveJournal(active, contracts(active.tick()), refs);
        long bytes = refs.stream().mapToLong(RadioPersistence.ArchiveReference::bytes).sum();
        var samples = new ArrayList<Long>();
        for (int sample = 0; sample < 5; sample++) {
            long start = System.nanoTime();
            store.saveJournal(active, contracts(active.tick()), refs);
            samples.add(System.nanoTime() - start);
        }
        System.out.println("RADIO_SAVE archives=" + refs.size() + " archiveBytes=" + bytes + " samplesNanos=" + samples);
    }
}
