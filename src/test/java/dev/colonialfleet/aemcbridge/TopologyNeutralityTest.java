package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Phase F -- the bridge must be blind to AE2 topology.
 * <p>
 * The rule it enforces is the one that keeps the device ordinary: if the normal grid storage service
 * can see an item, the bridge may try to extract it subject to the device ACL; if the normal grid
 * cannot see it, neither can the bridge. Whether an item is reachable over local cable, through a
 * P2P tunnel, or across a quantum link is not the bridge's business, and there must be no code path
 * that asks.
 * <p>
 * This duplicates the {@code auditTopologyNeutrality} Gradle task on purpose: the Gradle task guards
 * {@code build}, this guards {@code test}, and the invariant is important enough to be checked from
 * both directions.
 */
class TopologyNeutralityTest {

    private static final List<String> FORBIDDEN = List.of(
            "QuantumRoutingService", "QuantumTopologyRegistry", "QuantumLaneId", "QuantumCredentialId",
            "CapacityTier", "QuantumBridge", "appeng.me.quantum", "appeng.parts.p2p", "P2PTunnel");

    /**
     * The unit-test harness runs with its working directory inside {@code build/}, so the project
     * root is passed in explicitly by the Gradle test task rather than guessed from the CWD.
     */
    private static Path sourceRoot() {
        String projectDir = System.getProperty("aemcbridge.projectDir");
        if (projectDir != null && !projectDir.isBlank()) {
            Path fromProperty = Path.of(projectDir, "src", "main", "java");
            if (Files.isDirectory(fromProperty)) {
                return fromProperty;
            }
        }
        Path fromCwd = Path.of("src/main/java");
        if (Files.isDirectory(fromCwd)) {
            return fromCwd;
        }
        return Path.of(System.getProperty("user.dir"), "src", "main", "java");
    }

    @Test
    @DisplayName("F: production source contains no Quantum/P2P/CapacityTier reference")
    void noTopologySpecialCases() throws IOException {
        Path root = sourceRoot();
        assertTrue(Files.isDirectory(root), "cannot locate src/main/java from " + root.toAbsolutePath());

        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    for (String symbol : FORBIDDEN) {
                        if (lines.get(i).contains(symbol)) {
                            violations.add(file + ":" + (i + 1) + " -> " + symbol);
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), violations,
                "the bridge must never branch on how an item became reachable");
    }

    @Test
    @DisplayName("F: the storage port's whole vocabulary is exact keys and amounts")
    void storagePortHasNoTopologyVocabulary() {
        var methodNames = java.util.Arrays.stream(StoragePort.class.getDeclaredMethods())
                .map(java.lang.reflect.Method::getName)
                .sorted()
                .toList();
        assertEquals(
                List.of("extract", "extractPermittedForStatusReport", "insert", "isCraftable", "simulateExtract"),
                methodNames,
                "no method here may describe where an item lives, only what it is");
    }

    @Test
    @DisplayName("F: no production class imports anything outside the two public API surfaces")
    void onlyPublicApisAreImported() throws IOException {
        Path root = sourceRoot();
        List<String> offending = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                for (String line : Files.readAllLines(file)) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("import ")) {
                        continue;
                    }
                    String imported = trimmed.substring("import ".length()).replace(";", "").trim();
                    if (imported.startsWith("appeng.") && !imported.startsWith("appeng.api.")) {
                        offending.add(file.getFileName() + ": " + imported);
                    }
                    if (imported.startsWith("com.minecolonies.")
                            && !imported.startsWith("com.minecolonies.api.")) {
                        offending.add(file.getFileName() + ": " + imported);
                    }
                }
            }
        }
        assertEquals(List.of(), offending,
                "the bridge depends on appeng.api.* and com.minecolonies.api.* only");
    }
}
