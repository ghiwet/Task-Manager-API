package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every container (and init container) of the chart's Deployments and Jobs (the app and its migration
 * Job) has memory requests and limits. A
 * pod without requests is BestEffort: the first one a node under memory pressure kills (the migration Job
 * was OOM-killed twice on kind before it had any).
 */
class ChartResourcesTest {

    @Test
    @SuppressWarnings("unchecked")
    void everyRenderedContainerHasMemoryRequestsAndLimits() throws Exception {
        List<String> checked = new ArrayList<>();
        for (Object doc : new Yaml().loadAll(helmTemplate())) {
            if (!(doc instanceof Map<?, ?> manifest) || !List.of("Deployment", "Job").contains(manifest.get("kind"))) {
                continue;
            }
            Map<String, Object> template = (Map<String, Object>) ((Map<String, Object>) manifest.get("spec")).get("template");
            Map<String, Object> podSpec = (Map<String, Object>) template.get("spec");
            List<Map<String, Object>> containers = new ArrayList<>((List<Map<String, Object>>) podSpec.get("containers"));
            containers.addAll((List<Map<String, Object>>) podSpec.getOrDefault("initContainers", List.of()));
            for (Map<String, Object> c : containers) {
                String where = manifest.get("kind") + "/" + c.get("name");
                checked.add(where);
                Map<String, Object> resources = (Map<String, Object>) c.get("resources");
                assertThat(resources).as("%s resources", where).isNotNull();
                assertThat((Map<String, Object>) resources.get("requests")).as("%s requests", where).containsKey("memory");
                assertThat((Map<String, Object>) resources.get("limits")).as("%s limits", where).containsKey("memory");
            }
        }
        assertThat(checked).as("rendered containers").contains("Deployment/task-manager", "Job/migrate");
    }

    // helm is preinstalled on GitHub's ubuntu runners; locally it's skipped without helm, never in CI.
    private static String helmTemplate() throws Exception {
        List<String> cmd = List.of("helm", "template", "t", "helm/task-manager", "--set", "secrets.create=false");
        Process p;
        try {
            // stdout only: a helm warning on stderr would break the YAML parse.
            p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        } catch (IOException e) {
            if (System.getenv("CI") != null) {
                throw new AssertionError("helm is required in CI to render the chart", e);
            }
            assumeTrue(false, "helm not installed");
            throw e;
        }
        Process helm = p;
        // Read concurrently, so the timeout below also covers a helm that never closes its output.
        CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(helm.getInputStream().readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("helm template timed out");
        }
        assertThat(p.exitValue()).as("helm template").isZero();
        return out.get(10, TimeUnit.SECONDS);
    }
}
