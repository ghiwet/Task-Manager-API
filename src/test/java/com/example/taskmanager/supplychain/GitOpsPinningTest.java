package com.example.taskmanager.supplychain;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #42: a stolen GitHub account must not be able to deploy by pushing. Argo CD syncs every source at
 * a commit SHA, never a branch (a push to main) or a tag (a moved tag): the chart at the commit of the
 * release whose image the Application pins ({@link ImagePinningTest}), the SealedSecrets at the commit that
 * holds the current ones (a rotation moves only that). Terraform -- not Argo CD -- applies the Application,
 * so no Application may sync argocd/applications from Git.
 */
class GitOpsPinningTest {

    private static final Path APPLICATION = Path.of("argocd/applications/task-manager.yaml");

    @Test
    @SuppressWarnings("unchecked")
    void sourcesArePinnedToCommits() throws Exception {
        Map<String, Object> app = new Yaml().load(Files.readString(APPLICATION));
        List<Map<String, Object>> sources = (List<Map<String, Object>>) ((Map<String, Object>) app.get("spec")).get("sources");
        assertThat(sources).as("Application sources").extracting(s -> s.get("path")).contains("helm/task-manager", "argocd/secrets");
        for (Map<String, Object> source : sources) {
            assertThat(String.valueOf(source.get("targetRevision"))).as("%s targetRevision is a full commit SHA, not a branch or tag",
                    source.get("path")).matches("[0-9a-f]{40}");
        }

        Map<String, Object> chart = sources.stream().filter(s -> "helm/task-manager".equals(s.get("path"))).findFirst().orElseThrow();
        Object tag = ((Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) chart.get("helm"))
                .get("valuesObject")).get("image")).get("tag");
        assertThat(tag).as("image.tag").isNotNull();
        // CI's Build & Test checkout fetches tags (fetch-depth: 0), so a missing tag is a failure, not a skip.
        String tagCommit = git("rev-parse", "--verify", "--quiet", "v" + tag + "^{commit}");
        assertThat(tagCommit).as("commit of tag v%s (fetch tags?)", tag).isNotNull();
        assertThat(chart.get("targetRevision")).as("chart targetRevision is the commit of v%s", tag).isEqualTo(tagCommit);
    }

    @Test
    @SuppressWarnings("unchecked")
    void noApplicationSyncsTheApplicationsFromGit() throws IOException {
        List<String> paths = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("argocd"))) {
            for (Path f : files.filter(p -> p.toString().matches(".*\\.ya?ml")).toList()) {
                for (Object doc : new Yaml().loadAll(Files.readString(f))) {
                    if (doc instanceof Map<?, ?> manifest && String.valueOf(manifest.get("kind")).matches("Application(Set)?")) {
                        collectPaths(manifest, paths);
                    }
                }
            }
        }
        assertThat(paths).as("Application source paths").isNotEmpty();
        for (String path : paths) {
            String normalized = path.replaceAll("^\\./|/+$", "");
            // argocd itself (recursively) or argocd/applications would make a push the deploy again.
            assertThat(normalized).as("source path %s", path).isNotIn("argocd", "argocd/applications", "", ".");
        }
    }

    // Every "path" value under a manifest (sources, source, ApplicationSet templates and generators).
    @SuppressWarnings("unchecked")
    private static void collectPaths(Object node, List<String> paths) {
        if (node instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                if ("path".equals(k) && v instanceof String s) {
                    paths.add(s);
                } else {
                    collectPaths(v, paths);
                }
            });
        } else if (node instanceof List<?> list) {
            list.forEach(item -> collectPaths(item, paths));
        }
    }

    private static String git(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new AssertionError("git is needed to check the release commit", e);
        }
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).as("git finished").isTrue();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        return p.exitValue() == 0 && out.matches("[0-9a-f]{40}") ? out : null;
    }
}
