package com.example.taskmanager.deploy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The threat counts quoted in SECURITY.md and the README match the Threat Dragon model, so they can't drift. */
class ThreatModelSummaryTest {

    @Test
    void quotedCountsMatchTheModel() throws IOException {
        JsonNode model = new ObjectMapper().readTree(
                Path.of("ThreatDragonModels/Task_manager_threat_model/Task_manager_threat_model.json").toFile());
        Map<Integer, String> statusByNumber = new HashMap<>();
        collect(model, statusByNumber);
        long mitigated = statusByNumber.values().stream().filter("Mitigated"::equals).count();
        long open = statusByNumber.values().stream().filter("Open"::equals).count();
        assertThat(mitigated + open).isEqualTo(statusByNumber.size());

        String summary = "%d threats, %d mitigated, %d accepted".formatted(statusByNumber.size(), mitigated, open);
        assertThat(Files.readString(Path.of("SECURITY.md"))).contains(summary);
        assertThat(Files.readString(Path.of("README.md"))).contains(summary);
    }

    // Threats sit on the diagram cells at varying depths; a threat may be listed on more than one cell.
    private static void collect(JsonNode node, Map<Integer, String> out) {
        if (node.has("threats")) {
            node.get("threats").forEach(t -> out.put(t.get("number").asInt(), t.get("status").asText()));
        }
        node.forEach(child -> collect(child, out));
    }
}
