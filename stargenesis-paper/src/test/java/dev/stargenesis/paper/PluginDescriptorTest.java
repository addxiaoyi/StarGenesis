package dev.stargenesis.paper;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
class PluginDescriptorTest {
    @Test void descriptorHasRealEntrypointAndPermissionBoundary() throws IOException {
        String descriptor;
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input); descriptor = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(descriptor.contains("main: dev.stargenesis.paper.StarGenesisPlugin"));
        assertTrue(descriptor.contains("api-version: '1.21.11'"));
        assertTrue(descriptor.contains("stargenesis.debug:"));
        assertTrue(descriptor.contains("stargenesis.blueprint:"));
        assertTrue(descriptor.contains("stargenesis.program:"));
        assertTrue(descriptor.contains("stargenesis.radio:"));
        assertTrue(descriptor.contains("stargenesis.ecology:"));
        assertTrue(descriptor.contains("stargenesis.factory:"));
        assertTrue(descriptor.contains("stargenesis.arena:"));
        assertTrue(descriptor.contains("stargenesis.import:"));
        assertTrue(descriptor.contains("stargenesis.publishers:"));
        assertTrue(descriptor.contains("default: op"));
        assertFalse(descriptor.contains("${project.version}"));
    }
    @Test void configFailsClosedForRealSettlement() throws IOException {
        try (var input = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(input);
            assertTrue(new String(input.readAllBytes(), StandardCharsets.UTF_8).contains("allow-real-settlement: false"));
        }
    }
    @Test void optionalUpstreamsHaveIndependentPermissionsAndNoRequiredDependency() throws IOException {
        try (var input = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(input);
            var yaml = new org.bukkit.configuration.file.YamlConfiguration();
            try { yaml.loadFromString(new String(input.readAllBytes(), StandardCharsets.UTF_8)); }
            catch (org.bukkit.configuration.InvalidConfigurationException invalid) { throw new AssertionError(invalid); }
            assertTrue(yaml.getStringList("softdepend").containsAll(java.util.List.of(
                    "KaleidoscopeCookeryPlugin", "Farmersdelight-Plugin-Pro", "QLInstruments", "NodeMCTextEffects")));
            assertFalse(yaml.getStringList("depend").contains("QLInstruments"));
            assertEquals("false", yaml.getString("permissions.stargenesis.instruments.default"));
            for (String permission : java.util.List.of("cookery", "farmersdelight", "culinary", "textfx"))
                assertEquals("op", yaml.getString("permissions.stargenesis." + permission + ".default"));
        }
    }
}
