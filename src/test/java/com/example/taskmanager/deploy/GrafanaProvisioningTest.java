package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Every datasource a provisioned dashboard (or datasource) points at must be one Grafana provisions, by
 * uid and type. The main dashboard pointed at an exported instance's auto-generated uid, so every panel
 * showed "datasource not found" on a fresh Grafana even though the queries were fine.
 */
class GrafanaProvisioningTest {

    private static final Path GRAFANA = Path.of("observability/grafana");
    private static final JsonMapper JSON = new JsonMapper();
    // Grafana's built-in pseudo datasources: annotations & alerts, mixed queries, reuse of another panel.
    private static final Set<String> BUILT_IN_UIDS = Set.of("-- Grafana --", "grafana", "-- Mixed --", "-- Dashboard --");

    @Test
    void dashboardsReferenceOnlyProvisionedDatasources() throws IOException {
        Map<String, String> provisioned = uidToType(datasources());
        AtomicInteger checked = new AtomicInteger();
        for (Path dashboard : dashboards()) {
            JsonNode root = JSON.readTree(dashboard.toFile());
            Set<String> datasourceVariables = datasourceVariables(root);
            String name = dashboard.getFileName().toString();
            collectDatasourceRefs(root, ref -> {
                checked.incrementAndGet();
                if (ref.isString()) {
                    // A bare name or a ${DS_...} placeholder only resolves on the instance it was exported from.
                    fail("%s references a datasource by name: %s", name, ref.asString());
                }
                String uid = ref.path("uid").asString("");
                String type = ref.path("type").asString("");
                if (BUILT_IN_UIDS.contains(uid)) {
                    return;
                }
                if (uid.startsWith("$")) {
                    assertThat(datasourceVariables).as("%s datasource variable %s is defined", name, uid)
                            .contains(uid.replaceAll("^\\$\\{?|}$", ""));
                    return;
                }
                if (uid.isEmpty()) {
                    // Grafana resolves a type-only reference to the provisioned datasource of that type.
                    assertThat(provisioned).as("%s type-only datasource reference %s (no uid)", name, type).containsValue(type);
                    return;
                }
                assertThat(provisioned).as("%s datasource uid %s is provisioned", name, uid).containsKey(uid);
                if (!type.isEmpty()) {
                    assertThat(type).as("%s datasource %s type", name, uid).isEqualTo(provisioned.get(uid));
                }
            });
        }
        assertThat(checked.get()).as("datasource references found").isPositive();
    }

    @Test
    void provisionedDatasourcesHaveUniqueUidsOneDefaultAndValidLinks() throws IOException {
        List<Map<String, Object>> datasources = datasources();
        // Fixed, unique uids are what dashboards can reference; panels with no datasource use the single default.
        Set<String> uids = new HashSet<>();
        for (Map<String, Object> ds : datasources) {
            assertThat(ds.get("uid")).as("%s uid", ds.get("name")).isNotNull();
            assertThat(uids.add(String.valueOf(ds.get("uid")))).as("uid %s is unique", ds.get("uid")).isTrue();
        }
        assertThat(datasources.stream().filter(ds -> Boolean.TRUE.equals(ds.get("isDefault")))).hasSize(1);
        // Links between datasources (traces to metrics, service map, exemplars...) name a datasourceUid.
        for (Map<String, Object> ds : datasources) {
            List<String> links = new ArrayList<>();
            collectDatasourceUids(ds.get("jsonData"), links);
            assertThat(uids).as("%s jsonData datasourceUid links", ds.get("name")).containsAll(links);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> datasources() throws IOException {
        Map<String, Object> file = new Yaml().load(Files.readString(GRAFANA.resolve("provisioning/datasources/datasource.yml")));
        return (List<Map<String, Object>>) file.get("datasources");
    }

    private static Map<String, String> uidToType(List<Map<String, Object>> datasources) {
        Map<String, String> uids = new LinkedHashMap<>();
        datasources.forEach(ds -> uids.put(String.valueOf(ds.get("uid")), String.valueOf(ds.get("type"))));
        return uids;
    }

    private static List<Path> dashboards() throws IOException {
        try (Stream<Path> files = Files.list(GRAFANA.resolve("dashboards"))) {
            List<Path> found = files.filter(p -> p.toString().endsWith(".json")).sorted().toList();
            assertThat(found).as("dashboards").isNotEmpty();
            return found;
        }
    }

    private static Set<String> datasourceVariables(JsonNode dashboard) {
        Set<String> names = new HashSet<>();
        dashboard.path("templating").path("list").values().forEach(v -> {
            if ("datasource".equals(v.path("type").asString(""))) {
                names.add(v.path("name").asString());
            }
        });
        return names;
    }

    // Every non-null "datasource" value anywhere in the dashboard (panels, targets, annotations, variables).
    private static void collectDatasourceRefs(JsonNode node, Consumer<JsonNode> check) {
        if (node.isObject()) {
            JsonNode ds = node.get("datasource");
            if (ds != null && !ds.isNull()) {
                check.accept(ds);
            }
            node.values().forEach(child -> collectDatasourceRefs(child, check));
        } else if (node.isArray()) {
            node.values().forEach(child -> collectDatasourceRefs(child, check));
        }
    }

    private static void collectDatasourceUids(Object node, List<String> found) {
        if (node instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                if ("datasourceUid".equals(k)) {
                    found.add(String.valueOf(v));
                } else {
                    collectDatasourceUids(v, found);
                }
            });
        } else if (node instanceof List<?> list) {
            list.forEach(item -> collectDatasourceUids(item, found));
        }
    }
}
