package dev.stargenesis.sim;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Independent encoder of the three published pre-spatial formats, with an empty reaction catalog. */
final class EcologyLegacyPopulationFixture {
    private EcologyLegacyPopulationFixture() { }

    static byte[] encode(EcologyCheckpoint checkpoint, int version, long births, long deaths) throws Exception {
        if (version < 1 || version > 3 || !checkpoint.settings().reactionSpecies().isEmpty())
            throw new IllegalArgumentException("Expected v1-v3 and an empty reaction catalog");
        var settings = checkpoint.settings();
        var snapshot = checkpoint.snapshot();
        var statistics = snapshot.statistics();
        ByteArrayOutputStream hashBytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(hashBytes)) {
            text(out, "ecology/" + version);
            settings(out, settings, version);
            out.writeLong(snapshot.tick()); out.writeLong(snapshot.nutrient()); out.writeLong(snapshot.waste());
            if (version == 3) out.writeInt(0);
            if (version >= 2) {
                out.writeLong(checkpoint.energyBaseline()); out.writeLong(statistics.availableEnergy());
                out.writeLong(statistics.energyInput()); out.writeLong(statistics.heatReleased());
            }
            // Deliberately permits malformed counters so validators must reject them even with a matching hash.
            out.writeLong(settings.founders().size() + births);
            out.writeLong(births); out.writeLong(deaths);
            out.writeLong(statistics.foodConsumed()); out.writeLong(statistics.decomposed());
            organisms(out, snapshot);
        }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(hashBytes.toByteArray()));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(0x53474543); out.writeInt(version);
            settings(out, settings, version);
            if (version >= 2) out.writeLong(checkpoint.energyBaseline());
            text(out, "ecology/" + version); text(out, settings.worldId()); out.writeLong(settings.seed());
            out.writeLong(snapshot.tick()); out.writeLong(snapshot.nutrient()); out.writeLong(snapshot.waste());
            if (version == 3) out.writeInt(0);
            out.writeInt(statistics.population()); out.writeInt(statistics.speciesCount());
            out.writeLong(statistics.meanEnergy()); out.writeInt(statistics.meanAssimilationPermille());
            out.writeLong(births); out.writeLong(deaths);
            out.writeLong(statistics.foodConsumed()); out.writeLong(statistics.decomposed());
            out.writeLong(statistics.conservedMatter());
            if (version >= 2) {
                out.writeLong(statistics.availableEnergy()); out.writeLong(statistics.energyInput());
                out.writeLong(statistics.organismEnergy()); out.writeLong(statistics.heatReleased());
                out.writeLong(statistics.conservedEnergy());
            }
            text(out, hash);
            organisms(out, snapshot);
        }
        return bytes.toByteArray();
    }

    private static void settings(DataOutputStream out, EcologySettings settings, int version) throws IOException {
        text(out, settings.worldId()); out.writeLong(settings.seed()); out.writeInt(settings.maxPopulation());
        out.writeLong(settings.maxSteps()); out.writeLong(settings.initialNutrient());
        out.writeInt(settings.decompositionPerStep()); out.writeInt(settings.reproductionEnergy());
        if (version >= 2) out.writeInt(settings.energyInputPerStep());
        out.writeInt(settings.mutationPermille()); out.writeInt(settings.founders().size());
        for (var founder : settings.founders()) {
            genome(out, founder.genome()); out.writeLong(founder.initialEnergy());
        }
        if (version == 3) { out.writeInt(0); out.writeInt(0); out.writeInt(0); }
    }

    private static void organisms(DataOutputStream out, EcologySnapshot snapshot) throws IOException {
        out.writeInt(snapshot.organisms().size());
        for (var organism : snapshot.organisms()) {
            out.writeLong(organism.id()); genome(out, organism.genome());
            out.writeLong(organism.age()); out.writeLong(organism.energy());
        }
    }

    private static void genome(DataOutputStream out, EcologyGenome genome) throws IOException {
        out.writeInt(genome.energyPerFood()); out.writeInt(genome.maintenanceEnergy());
        out.writeInt(genome.lifespanTicks()); out.writeInt(genome.maturityTicks());
    }

    private static void text(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
    }
}
