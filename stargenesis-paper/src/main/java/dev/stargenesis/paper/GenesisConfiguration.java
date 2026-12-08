package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import dev.stargenesis.paper.communication.RadioProfile;
import dev.stargenesis.paper.settlement.SettlementExecutionController;
import dev.stargenesis.paper.settlement.SettlementMigrationController;
import dev.stargenesis.paper.settlement.SettlementReviewController;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Validate exact configuration values before constructing any controller or worker. */
record GenesisConfiguration(SimulationBudget budget, long stepDuration,
                            SettlementExecutionController.Settings execution,
                            SettlementMigrationController.Settings migration,
                            SettlementReviewController.Settings review,
                            RadioProfile.Settings radio, String notificationEffectId) {
    static YamlConfiguration load(Path file, InputStream bundled) throws IOException, InvalidConfigurationException {
        if (bundled == null) throw new IOException("Missing bundled config.yml");
        var defaults = new YamlConfiguration();
        try (var reader = new InputStreamReader(bundled, StandardCharsets.UTF_8)) { defaults.load(reader); }
        var config = new YamlConfiguration();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { config.load(reader); }
        config.setDefaults(defaults);
        from(config);
        return config;
    }

    static GenesisConfiguration from(ConfigurationSection config) {
        Object version = config.get("config-version", null);
        if (!integral(version) || ((Number) version).longValue() != 1)
            throw new IllegalArgumentException("Unsupported config-version; expected integer 1, migrate explicitly");
        for (String path : new String[]{"simulation", "integrations", "radio", "radio.signed-profile", "text-effects"}) {
            Object value = config.get(path, null);
            if (value != null && !(value instanceof ConfigurationSection))
                throw new IllegalArgumentException(path + " must be a configuration section");
        }
        var budget = new SimulationBudget(integer(config, "simulation.nodes-per-agent-step"), integer(config, "simulation.max-agents"),
                integer(config, "simulation.path-requests-per-step"), whole(config, "simulation.max-steps"),
                integer(config, "simulation.sensor-radius"), integer(config, "simulation.messages-per-step"));
        long stepDuration = whole(config, "simulation.step-duration-millis");
        if (stepDuration < 50 || stepDuration > 1000)
            throw new IllegalArgumentException("step-duration-millis must be 50..1000");
        return new GenesisConfiguration(budget, stepDuration, SettlementExecutionController.Settings.from(config),
                SettlementMigrationController.Settings.from(config), SettlementReviewController.Settings.from(config),
                RadioProfile.Settings.from(config), notificationEffect(config));
    }
    private static String notificationEffect(ConfigurationSection config) {
        Object enabled = config.get("text-effects.enabled", false);
        Object effect = config.get("text-effects.notification-effect", "");
        if (!(enabled instanceof Boolean active) || !(effect instanceof String id)
                || (!id.isEmpty() && !id.matches("[a-z][a-z0-9_]{0,31}")))
            throw new IllegalArgumentException("Invalid text-effects enabled flag or effect ID");
        if (active && id.isEmpty()) throw new IllegalArgumentException("Enabled text effects require an effect ID");
        return active ? id : null;
    }
    private static boolean integral(Object value) {
        return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long;
    }
    private static long whole(ConfigurationSection config, String path) {
        Object value = config.get(path);
        if (!integral(value)) throw new IllegalArgumentException(path + " must be an integer");
        return ((Number) value).longValue();
    }
    private static int integer(ConfigurationSection config, String path) {
        long value = whole(config, path);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE)
            throw new IllegalArgumentException(path + " is outside integer range");
        return (int) value;
    }
}
