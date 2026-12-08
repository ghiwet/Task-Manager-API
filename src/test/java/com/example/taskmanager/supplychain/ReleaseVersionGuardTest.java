package com.example.taskmanager.supplychain;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A release tag must match pom.xml and the chart's version/appVersion: release.yml's version-check job
 * compares them, and both the test suite and publishing wait for it, so a mismatched tag fails fast and
 * never publishes an image whose contents don't match its tag.
 */
class ReleaseVersionGuardTest {

    @Test
    @SuppressWarnings("unchecked")
    void publishingWaitsForTheVersionCheck() throws IOException {
        Map<String, Object> workflow = new Yaml().load(Files.readString(Path.of(".github/workflows/release.yml")));
        Map<String, Map<String, Object>> jobs = (Map<String, Map<String, Object>>) workflow.get("jobs");

        Map<String, Object> check = jobs.get("version-check");
        assertThat(check).as("version-check job").isNotNull().doesNotContainKey("permissions");
        String steps = String.valueOf(check.get("steps"));
        assertThat(steps).contains("GITHUB_REF_NAME", "pom.xml", "Chart.yaml", "appVersion", "exit 1");

        assertThat(needs(jobs.get("test"))).contains("version-check");
        assertThat(needs(jobs.get("publish-image"))).contains("test", "version-check");
    }

    private static List<String> needs(Map<String, Object> job) {
        Object needs = job.get("needs");
        return needs instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of(String.valueOf(needs));
    }
}
