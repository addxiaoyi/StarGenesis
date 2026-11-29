package dev.stargenesis.api;
import dev.stargenesis.api.design.*;
import dev.stargenesis.api.sim.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class ContractTest {
    @Test void idsRejectPathsAndUnboundedValues() {
        assertEquals("public:starter", new DesignId("public:starter").value());
        for (String id : List.of("../escape", "x:../escape", "X:a", "x:")) assertThrows(IllegalArgumentException.class, () -> new DesignId(id));
        assertEquals("sg:v1:lab-1:2:3", new EvidenceId("lab-1", 2, 3).toString());
        assertThrows(IllegalArgumentException.class, () -> new EvidenceId("a:b", 0, 0));
    }
    @Test void commandOrderAndDuplicateRejection() {
        AgentId agent = new AgentId(new UUID(0, 1));
        var a = new StepInput.Command(agent, 2, "move", Map.of());
        var b = new StepInput.Command(agent, 1, "stop", Map.of());
        assertEquals(List.of(b, a), new StepInput(0, List.of(a, b)).commands());
        assertThrows(IllegalArgumentException.class, () -> new StepInput(0, List.of(a, a)));
    }
    @Test void metadataAndCollectionsAreImmutable() {
        assertDoesNotThrow(() -> DesignMetadata.requireVersion("1.0.0"));
        var source = new HashSet<UUID>(); source.add(new UUID(0, 1));
        var permissions = new DesignPermissions(true, true, source); source.clear();
        assertEquals(1, permissions.editors().size());
        assertThrows(UnsupportedOperationException.class, () -> permissions.editors().clear());
        assertThrows(IllegalArgumentException.class, () -> new DesignMetadata(new DesignId("public:x"), 1, "latest", UUID.randomUUID(), "local", List.of(), "", permissions));
    }
    @Test void runtimeBudgetsHaveHardCeilings() {
        assertEquals(128, SimulationBudget.defaults().nodesPerAgentStep());
        assertThrows(IllegalArgumentException.class, () -> new SimulationBudget(1, Integer.MAX_VALUE, 0, 1, 1, 0));
    }
    @Test void designIdBoundariesKeepAsciiNamespaceAndPathRestrictions() {
        for (String id : List.of("a:b", "a_b-c:d/e.f_g-h", "a".repeat(32) + ":" + "b".repeat(95)))
            assertEquals(id, new DesignId(id).value());
        for (String id : List.of("a".repeat(33) + ":b", "a:" + "b".repeat(96), "a:../b", "a:b/",
                "a:B", "a:界", "a:b\n", " a:b", "a:b:c", "a:" + (char) 0xd800))
            assertThrows(IllegalArgumentException.class, () -> new DesignId(id));
        assertThrows(NullPointerException.class, () -> new DesignId(null));
    }
    @Test void semanticVersionBoundsRejectLeadingZerosUnicodeAndSuffixes() {
        for (String version : List.of("0.0.0", "1.2.3", "999999.999999.999999"))
            assertDoesNotThrow(() -> DesignMetadata.requireVersion(version));
        for (String version : List.of("", "01.0.0", "1.00.0", "1.0.00", "1000000.0.0", "1.2",
                "1.2.3.4", "-1.0.0", "1.0.0-alpha", "1.0.0\n", " 1.0.0", "١.0.0"))
            assertThrows(IllegalArgumentException.class, () -> DesignMetadata.requireVersion(version));
        assertThrows(IllegalArgumentException.class, () -> DesignMetadata.requireVersion(null));
    }
    @Test void unsignedMetadataAndPinnedDependenciesHaveDistinctHashRequirements() {
        DesignId id = new DesignId("test:hash");
        var permissions = new DesignPermissions(false, false, Set.of());
        java.util.function.Function<String, DesignMetadata> metadata = hash -> new DesignMetadata(id, 1,
                "1.0.0", new UUID(0, 1), "contract", List.of(), hash, permissions);
        String valid = "0123456789abcdef".repeat(4);
        assertEquals(valid, metadata.apply(valid).hash());
        assertEquals("", metadata.apply("").hash());
        assertEquals(valid, new DesignDependency(id, "1.0.0", valid).hash());
        assertThrows(IllegalArgumentException.class, () -> new DesignDependency(id, "1.0.0", ""));
        for (String hash : Arrays.asList(null, "0".repeat(63), "0".repeat(65), valid.toUpperCase(Locale.ROOT),
                "０".repeat(64), "0".repeat(63) + "\n", "0".repeat(63) + (char) 0xd800)) {
            assertThrows(IllegalArgumentException.class, () -> metadata.apply(hash));
            assertThrows(IllegalArgumentException.class, () -> new DesignDependency(id, "1.0.0", hash));
        }
    }
}
