package com.example.taskmanager.supplychain;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Threat #49: Argo CD can deploy anything cluster-wide, so the task-manager Application runs in a project
 * that allows only this repo, only the task-manager namespace and only the namespaced kinds it renders (no
 * cluster-scoped resources, no plain Secrets); the built-in default project allows nothing.
 */
class ArgoCdProjectTest {

    private static final String REPO = "https://github.com/ghiwet/Task-Manager-API";

    @Test
    @SuppressWarnings("unchecked")
    void applicationUsesTheScopedProject() throws IOException {
        Map<String, Object> app = load(Path.of("argocd/applications/task-manager.yaml"));
        Map<String, Object> spec = (Map<String, Object>) app.get("spec");
        assertThat(spec.get("project")).isEqualTo("task-manager");
        Map<String, Object> destination = (Map<String, Object>) spec.get("destination");
        for (Map<String, Object> source : (List<Map<String, Object>>) spec.get("sources")) {
            assertThat(source.get("repoURL")).isEqualTo(REPO);
        }
        assertThat(destination.get("namespace")).isEqualTo("task-manager");
    }

    @Test
    @SuppressWarnings("unchecked")
    void taskManagerProjectIsScopedToThisRepoNamespaceAndNamespacedKinds() throws Exception {
        Map<String, Object> spec = (Map<String, Object>) load(Path.of("argocd/projects/task-manager.yaml")).get("spec");
        assertThat((List<Object>) spec.get("sourceRepos")).containsExactly(REPO);
        assertThat((List<Object>) spec.get("destinations"))
                .containsExactly(Map.of("server", "https://kubernetes.default.svc", "namespace", "task-manager"));
        assertThat((List<Object>) spec.getOrDefault("clusterResourceWhitelist", List.of())).as("cluster-scoped kinds").isEmpty();
        assertThat(spec).as("no blacklists standing in for a whitelist")
                .doesNotContainKeys("clusterResourceBlacklist", "namespaceResourceBlacklist");

        Set<String> allowed = new TreeSet<>();
        for (Map<String, Object> kind : (List<Map<String, Object>>) spec.get("namespaceResourceWhitelist")) {
            assertThat(String.valueOf(kind.get("kind"))).as("no wildcard kinds").doesNotContain("*");
            assertThat(String.valueOf(kind.get("group"))).as("no wildcard groups").doesNotContain("*");
            allowed.add(kind.get("group") + "/" + kind.get("kind"));
        }
        assertThat(allowed).as("plain Secrets come from SealedSecrets only").doesNotContain("/Secret");
        // Everything the Application can render must be allowed: the chart (HPA and ingress switched on so
        // they count too) at the commit Argo CD deploys and at HEAD (the next release), and the SealedSecrets.
        Set<String> rendered = new TreeSet<>(renderedKinds(Path.of("helm/task-manager")));
        rendered.addAll(renderedKinds(chartAtPinnedCommit()));
        try (Stream<Path> secrets = Files.list(Path.of("argocd/secrets"))) {
            for (Path f : secrets.filter(p -> p.toString().endsWith(".yaml")).toList()) {
                rendered.addAll(kinds(Files.readString(f)));
            }
        }
        assertThat(rendered).as("rendered kinds").contains("apps/Deployment", "bitnami.com/SealedSecret");
        assertThat(allowed).as("allowed kinds cover everything rendered").containsAll(rendered);
    }

    @Test
    @SuppressWarnings("unchecked")
    void defaultProjectAllowsNothing() throws IOException {
        Map<String, Object> project = load(Path.of("argocd/projects/default.yaml"));
        assertThat(((Map<String, Object>) project.get("metadata")).get("name")).isEqualTo("default");
        Map<String, Object> spec = (Map<String, Object>) project.get("spec");
        for (String key : List.of("sourceRepos", "destinations", "clusterResourceWhitelist", "namespaceResourceWhitelist")) {
            assertThat((List<Object>) spec.get(key)).as("default project %s", key).isEmpty();
        }
    }

    private static Map<String, Object> load(Path file) throws IOException {
        return new Yaml().load(Files.readString(file));
    }

    // "group/Kind" of every manifest; the core group is "".
    @SuppressWarnings("unchecked")
    private static List<String> kinds(String yaml) {
        List<String> kinds = new ArrayList<>();
        for (Object doc : new Yaml().loadAll(yaml)) {
            if (doc instanceof Map<?, ?> m && m.get("kind") != null) {
                String apiVersion = String.valueOf(m.get("apiVersion"));
                String group = apiVersion.contains("/") ? apiVersion.substring(0, apiVersion.indexOf('/')) : "";
                kinds.add(group + "/" + m.get("kind"));
            }
        }
        return kinds;
    }

    // The chart as Argo CD syncs it: helm/task-manager at the Application's chart targetRevision.
    @SuppressWarnings("unchecked")
    private static Path chartAtPinnedCommit() throws Exception {
        Map<String, Object> spec = (Map<String, Object>) load(Path.of("argocd/applications/task-manager.yaml")).get("spec");
        String sha = ((List<Map<String, Object>>) spec.get("sources")).stream()
                .filter(src -> "helm/task-manager".equals(src.get("path"))).findFirst().orElseThrow()
                .get("targetRevision").toString();
        Path dir = Files.createTempDirectory("chart-at-" + sha.substring(0, 7));
        // CI's build checkout has full history (fetch-depth: 0), so the pinned commit is present.
        Process archive = new ProcessBuilder("sh", "-c", "git archive " + sha + " helm/task-manager | tar -x -C \"$1\"", "sh",
                dir.toString()).redirectErrorStream(true).start();
        String out = new String(archive.getInputStream().readAllBytes());
        assertThat(archive.waitFor(60, TimeUnit.SECONDS)).as("git archive finished").isTrue();
        assertThat(archive.exitValue()).as("git archive %s: %s", sha, out).isZero();
        return dir.resolve("helm/task-manager");
    }

    private static List<String> renderedKinds(Path chart) throws Exception {
        List<String> cmd = List.of("helm", "template", "t", chart.toString(), "--set", "secrets.create=false",
                "--set", "autoscaling.enabled=true", "--set", "ingress.enabled=true");
        Process p;
        try {
            p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        } catch (IOException e) {
            if (System.getenv("CI") != null) {
                throw new AssertionError("helm is required in CI to render the chart", e);
            }
            assumeTrue(false, "helm not installed");
            throw e;
        }
        Process helm = p;
        CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(helm.getInputStream().readAllBytes());
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("helm template timed out");
        }
        assertThat(p.exitValue()).as("helm template %s", chart).isZero();
        return kinds(out.get(10, TimeUnit.SECONDS));
    }
}
