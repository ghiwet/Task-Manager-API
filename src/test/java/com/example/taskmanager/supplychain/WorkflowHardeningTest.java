package com.example.taskmanager.supplychain;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #47: a compromised third-party action, or one run with a broad token, must not be able to
 * push images, releases or code. Checks every workflow in {@code .github/workflows}:
 * <ul>
 *   <li>actions and reusable workflows are local or pinned to a full commit SHA (a tag can be moved);</li>
 *   <li>the workflow-level token is read-only, and a job may only hold the write scopes listed in
 *       {@link #ALLOWED_WRITES} (publishing lives in release.yml's publish-image job alone);</li>
 *   <li>no {@code pull_request_target}/{@code workflow_run} triggers (they run with secrets on
 *       untrusted code);</li>
 *   <li>checkout never leaves the token in {@code .git/config} for later steps;</li>
 *   <li>no {@code ${{ }}} expression inside a {@code run:} script (values go through env, so nothing
 *       is spliced into the shell);</li>
 *   <li>container images (job containers, services, {@code docker run}) are pinned by digest.</li>
 * </ul>
 */
class WorkflowHardeningTest {

    private static final Path WORKFLOWS = Path.of(".github/workflows");
    private static final Pattern SHA_PINNED = Pattern.compile("[\\w.-]+/[\\w.-]+(/[\\w./-]+)?@[0-9a-f]{40}");
    static final Pattern DIGEST_PINNED = Pattern.compile("[a-z0-9.-]+(?::\\d+)?(/[a-z0-9._-]+)*:[\\w.-]+@sha256:[0-9a-f]{64}");
    // An image reference in a "docker run" line: registry/name:tag, optionally with a digest.
    private static final Pattern DOCKER_RUN_IMAGE = Pattern.compile("(?<![\\w\"/$-])[a-z0-9.-]+(/[a-z0-9._-]+)+:[\\w.-]+(@sha256:[0-9a-f]{64})?(?=\\s|$)");

    // "workflow file:job" -> write scopes it may hold.
    private static final Map<String, Set<String>> ALLOWED_WRITES = Map.of(
            "release.yml:publish-image", Set.of("contents", "packages", "id-token"),
            "security.yml:codeql", Set.of("security-events"),
            "security.yml:semgrep", Set.of("security-events"),
            "pr-security.yml:codeql", Set.of("security-events"),
            "pr-security.yml:semgrep", Set.of("security-events"));

    @Test
    void actionsAreLocalOrPinnedToCommitSha() {
        List<String> checked = new ArrayList<>();
        forEachWorkflow((file, wf) -> forEachJob(wf, (jobName, job) -> {
            Object reusable = job.get("uses");
            if (reusable != null) {
                checked.add(reusable.toString());
                assertThat(reusable.toString()).as("%s:%s reusable workflow", file, jobName)
                        .matches(u -> u.startsWith("./") || SHA_PINNED.matcher(u).matches(), "local or SHA-pinned");
            }
            for (Map<String, Object> step : steps(job)) {
                Object uses = step.get("uses");
                if (uses == null) {
                    continue;
                }
                String ref = uses.toString();
                checked.add(ref);
                boolean pinned = ref.startsWith("./")
                        || (ref.startsWith("docker://") && DIGEST_PINNED.matcher(ref.substring(9)).matches())
                        || SHA_PINNED.matcher(ref).matches();
                assertThat(pinned).as("%s:%s uses %s", file, jobName, ref).isTrue();
            }
        }));
        assertThat(checked).as("workflows were read").anyMatch(u -> u.startsWith("actions/checkout@"));
    }

    @Test
    void tokenIsReadOnlyByDefaultAndWritesAreScopedToJobs() {
        forEachWorkflow((file, wf) -> {
            Object top = wf.get("permissions");
            assertThat(top).as("%s must declare top-level permissions", file).isNotNull();
            if (top instanceof Map<?, ?> scopes) {
                scopes.forEach((scope, access) -> assertThat(access).as("%s top-level %s", file, scope).isIn("read", "none"));
            } else {
                assertThat(top).as("%s top-level permissions", file).isEqualTo("read-all");
            }
            forEachJob(wf, (jobName, job) -> {
                Object perms = job.get("permissions");
                if (perms == null) {
                    return;
                }
                if (!(perms instanceof Map)) {
                    assertThat(perms).as("%s:%s permissions", file, jobName).isEqualTo("read-all");
                    return;
                }
                Set<String> allowed = ALLOWED_WRITES.getOrDefault(file + ":" + jobName, Set.of());
                ((Map<?, ?>) perms).forEach((scope, access) -> {
                    if ("write".equals(access)) {
                        assertThat(allowed).as("%s:%s may not hold %s: write", file, jobName, scope).contains(scope.toString());
                    }
                });
            });
        });
    }

    @Test
    void noTriggersThatRunUntrustedCodeWithSecrets() {
        forEachWorkflow((file, wf) -> {
            // YAML 1.1 reads a bare "on" key as boolean true.
            Object on = wf.containsKey("on") ? wf.get("on") : wf.get(Boolean.TRUE);
            assertThat(on).as("%s triggers", file).isNotNull();
            List<String> triggers = on instanceof Map<?, ?> map ? map.keySet().stream().map(Object::toString).toList()
                    : on instanceof List<?> list ? list.stream().map(Object::toString).toList() : List.of(on.toString());
            assertThat(triggers).as("%s triggers", file).doesNotContain("pull_request_target", "workflow_run");
        });
    }

    @Test
    void checkoutDoesNotPersistCredentials() {
        forEachWorkflow((file, wf) -> forEachJob(wf, (jobName, job) -> {
            for (Map<String, Object> step : steps(job)) {
                if (step.getOrDefault("uses", "").toString().startsWith("actions/checkout@")) {
                    Object with = step.get("with");
                    Object persist = with instanceof Map<?, ?> w ? w.get("persist-credentials") : null;
                    assertThat(persist).as("%s:%s checkout persist-credentials", file, jobName).isEqualTo(Boolean.FALSE);
                }
            }
        }));
    }

    @Test
    void runScriptsHaveNoExpressions() {
        forEachWorkflow((file, wf) -> forEachJob(wf, (jobName, job) -> {
            for (Map<String, Object> step : steps(job)) {
                Object run = step.get("run");
                if (run != null) {
                    assertThat(run.toString()).as("%s:%s step '%s' run script", file, jobName, step.get("name"))
                            .doesNotContain("${{");
                }
            }
        }));
    }

    @Test
    void containerImagesArePinnedByDigest() {
        List<String> images = new ArrayList<>();
        forEachWorkflow((file, wf) -> forEachJob(wf, (jobName, job) -> {
            List<Object> declared = new ArrayList<>();
            declared.add(job.get("container"));
            if (job.get("services") instanceof Map<?, ?> services) {
                declared.addAll(services.values());
            }
            for (Object c : declared) {
                Object image = c instanceof Map<?, ?> m ? m.get("image") : c;
                if (image != null) {
                    images.add(file + ":" + jobName + " " + image);
                }
            }
            for (Map<String, Object> step : steps(job)) {
                Object run = step.get("run");
                if (run == null) {
                    continue;
                }
                // Join backslash continuations so a multi-line docker run is one line.
                String script = run.toString().replace("\\\n", " ");
                for (String line : script.split("\n")) {
                    if (line.contains("docker run")) {
                        // Every docker run names a digest (catches images this pattern can't spot, e.g. "alpine").
                        assertThat(line).as("%s:%s docker run is digest-pinned", file, jobName).contains("@sha256:");
                        DOCKER_RUN_IMAGE.matcher(line).results().forEach(m -> images.add(file + ":" + jobName + " " + m.group()));
                    }
                }
            }
        }));
        assertThat(images).as("container images were found").anyMatch(i -> i.contains("semgrep/semgrep"))
                .anyMatch(i -> i.contains("trufflehog")).anyMatch(i -> i.contains("prom/prometheus"));
        for (String entry : images) {
            String image = entry.substring(entry.indexOf(' ') + 1);
            assertThat(DIGEST_PINNED.matcher(image).matches()).as("%s is pinned by digest", entry).isTrue();
        }
    }

    // Every ./mvnw job bootstraps the wrapper through the local action (cached download, retries). A job
    // holding any write scope (publishing, or security-events for the CodeQL merge gate) restores no cache:
    // an entry any run on main can write must not become code it runs.
    @Test
    void mavenRunsBootstrapTheWrapperAndWriteScopedJobsUseNoCache() {
        List<String> jobs = new ArrayList<>();
        List<String> writeScoped = new ArrayList<>();
        forEachWorkflow((file, wf) -> forEachJob(wf, (jobName, job) -> {
            boolean writes = hasWriteScope(job.containsKey("permissions") ? job.get("permissions") : wf.get("permissions"));
            if (writes) {
                writeScoped.add(file + ":" + jobName);
            }
            boolean bootstrapped = false;
            for (Map<String, Object> step : steps(job)) {
                String uses = String.valueOf(step.getOrDefault("uses", ""));
                Map<?, ?> with = step.get("with") instanceof Map<?, ?> w ? w : Map.of();
                if (uses.equals("./.github/actions/maven-wrapper")) {
                    if (writes) {
                        assertThat(String.valueOf(with.get("restore-cache"))).as("%s:%s restore-cache", file, jobName).isEqualTo("false");
                    }
                    bootstrapped = true;
                } else if (writes) {
                    assertThat(uses).as("%s:%s restores no cache", file, jobName).doesNotStartWith("actions/cache");
                    // cache, cache-from, cache-dependency-path...: any cache input of setup-* or build actions.
                    assertThat(with.keySet().stream().map(Object::toString).toList()).as("%s:%s step '%s' cache inputs",
                            file, jobName, step.get("name")).noneMatch(k -> k.toLowerCase().contains("cache"));
                }
                if (step.get("run") != null && step.get("run").toString().contains("./mvnw") && !jobs.contains(file + ":" + jobName)) {
                    jobs.add(file + ":" + jobName);
                    assertThat(bootstrapped).as("%s:%s bootstraps the Maven wrapper before ./mvnw", file, jobName).isTrue();
                }
            }
        }));
        assertThat(jobs).as("jobs running ./mvnw").contains("ci.yml:build-test", "release.yml:publish-image", "pr-security.yml:codeql");
        assertThat(writeScoped).as("write-scoped jobs").contains("release.yml:publish-image", "pr-security.yml:codeql");
    }

    // Effective permissions: a scope map, or a string such as read-all/write-all.
    private static boolean hasWriteScope(Object permissions) {
        if (permissions instanceof Map<?, ?> scopes) {
            return scopes.values().stream().anyMatch("write"::equals);
        }
        return permissions != null && permissions.toString().startsWith("write");
    }

    // Local composite actions get the workflows' rules: pinned actions, no expressions in run scripts.
    @Test
    @SuppressWarnings("unchecked")
    void compositeActionsArePinnedAndTheWrapperCacheIsGated() throws IOException {
        List<Path> actions;
        try (Stream<Path> dirs = Files.list(Path.of(".github/actions"))) {
            actions = dirs.map(d -> d.resolve("action.yml")).filter(Files::exists).sorted().toList();
        }
        assertThat(actions).as("local actions").contains(Path.of(".github/actions/maven-wrapper/action.yml"));
        for (Path action : actions) {
            Map<String, Object> composite = new Yaml().load(Files.readString(action));
            List<Map<String, Object>> steps = (List<Map<String, Object>>) ((Map<String, Object>) composite.get("runs")).get("steps");
            int cacheSteps = 0;
            for (Map<String, Object> step : steps) {
                Object uses = step.get("uses");
                if (uses != null) {
                    assertThat(uses.toString().startsWith("./") || SHA_PINNED.matcher(uses.toString()).matches())
                            .as("%s uses %s", action, uses).isTrue();
                    if (uses.toString().startsWith("actions/cache")) {
                        cacheSteps++;
                        assertThat(((Map<String, Object>) step.get("with")).get("path")).as("%s cached path", action).isEqualTo("~/.m2/wrapper");
                        assertThat(String.valueOf(step.get("if"))).as("%s cache step gated on restore-cache", action)
                                .contains("inputs.restore-cache == 'true'");
                    }
                }
                if (step.get("run") != null) {
                    assertThat(step.get("run").toString()).as("%s run script", action).doesNotContain("${{");
                }
            }
            if (action.endsWith("maven-wrapper/action.yml")) {
                assertThat(cacheSteps).as("restore + save").isEqualTo(2);
            }
        }
    }

    private interface WorkflowCheck {
        void check(String file, Map<String, Object> workflow);
    }

    private interface JobCheck {
        void check(String jobName, Map<String, Object> job);
    }

    @SuppressWarnings("unchecked")
    private static void forEachWorkflow(WorkflowCheck check) {
        List<Path> files;
        try (Stream<Path> s = Files.list(WORKFLOWS)) {
            files = s.filter(p -> p.toString().endsWith(".yml") || p.toString().endsWith(".yaml")).sorted().toList();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        assertThat(files).as("workflow files").isNotEmpty();
        for (Path p : files) {
            try {
                check.check(p.getFileName().toString(), (Map<String, Object>) new Yaml().load(Files.readString(p)));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void forEachJob(Map<String, Object> workflow, JobCheck check) {
        Map<String, Object> jobs = (Map<String, Object>) workflow.getOrDefault("jobs", new LinkedHashMap<>());
        jobs.forEach((name, job) -> check.check(name, (Map<String, Object>) job));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> steps(Map<String, Object> job) {
        return (List<Map<String, Object>>) job.getOrDefault("steps", List.of());
    }
}
