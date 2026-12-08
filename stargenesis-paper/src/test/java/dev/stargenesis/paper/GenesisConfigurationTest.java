package dev.stargenesis.paper;

import dev.stargenesis.api.sim.SimulationBudget;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GenesisConfigurationTest {
    @TempDir Path directory;
    private static final List<String> NUMERIC = List.of("nodes-per-agent-step", "max-agents", "path-requests-per-step",
            "max-steps", "sensor-radius", "messages-per-step", "step-duration-millis");
    @Test void bundledConfigurationUsesExpectedBudgetAndDisabledOptionalModes() throws Exception {
        var value = GenesisConfiguration.from(defaults()); assertEquals(SimulationBudget.defaults(), value.budget());
        assertEquals(100, value.stepDuration()); assertFalse(value.execution().enabled()); assertFalse(value.review().enabled());
        assertFalse(value.migration().enabled()); assertFalse(value.radio().enabled());
        assertNull(value.notificationEffectId());
    }
    @Test void everyNumericFieldRejectsFractionalValues() throws Exception {
        for (String key : NUMERIC) { var config = defaults(); config.set("simulation." + key, 1.5); assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config), key); }
    }
    @Test void everyNumericFieldRejectsIntegerLookingFloatingPointValues() throws Exception {
        for (String key : NUMERIC) { var config = defaults(); config.set("simulation." + key, 100.0); assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config), key); }
    }
    @Test void everyNumericFieldRejectsTextBooleanListAndNonFiniteValues() throws Exception {
        for (String key : NUMERIC) for (Object value : List.of("100", true, List.of(100), Double.NaN, Double.POSITIVE_INFINITY)) {
            var config = defaults(); config.set("simulation." + key, value);
            assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config), key + "=" + value);
        }
    }
    @Test void overflowingValuesCannotWrapForAnyIntegerBudget() throws Exception {
        for (String key : List.of("nodes-per-agent-step", "max-agents", "path-requests-per-step", "sensor-radius", "messages-per-step")) {
            var config = defaults(); config.set("simulation." + key, (1L << 32) + config.getInt("simulation." + key));
            assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config), key);
        }
    }
    @Test void configVersionRequiresAnExplicitExactIntegerOne() throws Exception {
        for (Object version : new Object[]{null, "1", 1.0, 1.5, true, 0, 2, (1L << 32) + 1}) {
            var config = defaults(); config.set("config-version", version);
            assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config), String.valueOf(version));
        }
    }
    @Test void longTypedWholeBudgetsWithinRangeAreAccepted() throws Exception {
        var config = defaults(); config.set("config-version", 1L);
        for (String key : NUMERIC) config.set("simulation." + key, (long) config.getInt("simulation." + key));
        assertEquals(SimulationBudget.defaults(), GenesisConfiguration.from(config).budget());
    }
    @Test void simulationHardLimitsRemainEnforced() throws Exception {
        var config = defaults(); config.set("simulation.nodes-per-agent-step", 4097);
        assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config));
        var tooLong = defaults(); tooLong.set("simulation.max-steps", 100001L);
        assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(tooLong));
    }
    @Test void stepDurationAcceptsBothEndpointsAndRejectsNeighbors() throws Exception {
        for (int value : new int[]{50, 1000}) { var config = defaults(); config.set("simulation.step-duration-millis", value); assertEquals(value, GenesisConfiguration.from(config).stepDuration()); }
        for (int value : new int[]{49, 1001}) { var config = defaults(); config.set("simulation.step-duration-millis", value); assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config)); }
    }
    @Test void scalarSectionsCannotHideBehindDefaults() throws Exception {
        for (String key : List.of("simulation", "integrations", "radio", "radio.signed-profile", "text-effects")) {
            var config = defaults(); config.set(key, "wrong-section");
            assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config), key);
        }
    }
    @Test void olderVersionOneConfigurationCanUseMissingOptionalDefaults() throws Exception {
        Path file = directory.resolve("config.yml"); Files.writeString(file, "config-version: 1\n");
        var loaded = GenesisConfiguration.load(file, resource()); var settings = GenesisConfiguration.from(loaded);
        assertEquals(SimulationBudget.defaults(), settings.budget()); assertFalse(settings.execution().enabled()); assertFalse(settings.radio().enabled());
        assertEquals("config-version: 1\n", Files.readString(file));
    }
    @Test void absentVersionIsRejectedEvenIfTheBundledFileHasIt() throws Exception {
        Path file = directory.resolve("config.yml"); Files.writeString(file, "simulation: {}\n");
        assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.load(file, resource()));
    }
    @Test void missingConfigurationFileDoesNotSilentlyUseDefaults() {
        assertThrows(IOException.class, () -> GenesisConfiguration.load(directory.resolve("missing.yml"), resource()));
    }
    @Test void syntaxFailureClosesBundledStreamAndPreservesInputBytes() throws Exception {
        Path file = directory.resolve("config.yml"); byte[] bytes = "simulation: [broken\n".getBytes(StandardCharsets.UTF_8); Files.write(file, bytes);
        TrackedInput stream;
        try (var bundled = resource()) { stream = new TrackedInput(bundled.readAllBytes()); }
        assertThrows(InvalidConfigurationException.class, () -> GenesisConfiguration.load(file, stream));
        assertTrue(stream.closed); assertArrayEquals(bytes, Files.readAllBytes(file));
    }
    @Test void invalidUtf8DoesNotSilentlyBecomeReplacementCharacters() throws Exception {
        Path file = directory.resolve("config.yml"); Files.write(file, new byte[]{(byte) 0xc3, 0x28});
        assertThrows(IOException.class, () -> GenesisConfiguration.load(file, resource()));
    }
    @Test void missingOrMalformedBundledDefaultsRejectConfiguration() throws Exception {
        Path file = directory.resolve("config.yml"); Files.writeString(file, "config-version: 1\n");
        assertThrows(IOException.class, () -> GenesisConfiguration.load(file, null));
        var stream = new TrackedInput("bad: [\n".getBytes(StandardCharsets.UTF_8));
        assertThrows(InvalidConfigurationException.class, () -> GenesisConfiguration.load(file, stream)); assertTrue(stream.closed);
    }
    @Test void settingsSnapshotIsNotChangedByLaterMutableConfigEdits() throws Exception {
        var config = defaults(); var snapshot = GenesisConfiguration.from(config);
        config.set("simulation.max-agents", 1); config.set("integrations.allow-real-settlement", true);
        assertEquals(16, snapshot.budget().maxAgents()); assertFalse(snapshot.execution().enabled());
    }
    @Test void enabledTextEffectsRequireAnExplicitValidEffectId() throws Exception {
        var config = defaults(); config.set("text-effects.enabled", true);
        assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config));
        config.set("text-effects.notification-effect", "wave_1");
        assertEquals("wave_1", GenesisConfiguration.from(config).notificationEffectId());
    }
    @Test void textEffectFlagsAreExactBooleans() throws Exception {
        for (Object value : List.of("true", 1, 1.0, List.of(true))) {
            var config = defaults(); config.set("text-effects.enabled", value);
            assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config));
        }
    }
    @Test void textEffectIdsRejectTemplatesWhitespaceAndOversizedValuesEvenWhenDisabled() throws Exception {
        for (Object value : List.of("<fx:wave>", "Wave", "two words", "a".repeat(33), "wave\n", 1, false)) {
            var config = defaults(); config.set("text-effects.notification-effect", value);
            assertThrows(IllegalArgumentException.class, () -> GenesisConfiguration.from(config));
        }
    }
    @Test void disabledTextEffectSelectionDoesNotEnableMessagesOrChangeExistingSnapshot() throws Exception {
        var config = defaults(); config.set("text-effects.notification-effect", "wave");
        var snapshot = GenesisConfiguration.from(config); assertNull(snapshot.notificationEffectId());
        config.set("text-effects.enabled", true);
        assertEquals("wave", GenesisConfiguration.from(config).notificationEffectId());
        assertNull(snapshot.notificationEffectId());
    }
    private static InputStream resource() { return GenesisConfigurationTest.class.getResourceAsStream("/config.yml"); }
    private static YamlConfiguration defaults() throws Exception {
        var config = new YamlConfiguration(); try (var reader = new InputStreamReader(resource(), StandardCharsets.UTF_8)) { config.load(reader); } return config;
    }
    private static final class TrackedInput extends ByteArrayInputStream {
        boolean closed;
        TrackedInput(byte[] bytes) { super(bytes); }
        @Override public void close() throws IOException { closed = true; super.close(); }
    }
}
