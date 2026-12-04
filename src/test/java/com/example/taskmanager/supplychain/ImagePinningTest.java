package com.example.taskmanager.supplychain;

import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.example.taskmanager.supplychain.WorkflowHardeningTest.DIGEST_PINNED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Threat #48: a tag can be re-pushed, so every image that runs is pinned by digest
 * ({@code repository:tag@sha256:...}, the tag kept for readability and for Dependabot):
 * <ul>
 *   <li>docker-compose.yml's services and the Dockerfile's base image (Dependabot bumps both);</li>
 *   <li>Terraform's backing services and the Testcontainers images, which read compose's pins (one
 *       source, so a Dependabot bump moves the kind cluster, the tests and local dev together);</li>
 *   <li>the app itself: the chart renders {@code image.digest} as {@code repository:tag@digest} (and names
 *       the migration Job after it); the GitOps Application sets it from the next release on.</li>
 * </ul>
 * CI workflow containers are checked by {@link WorkflowHardeningTest}.
 */
class ImagePinningTest {

    private static final Pattern TF_IMAGE_DEFAULT =
            Pattern.compile("variable \"(\\w+_image)\"\\s*\\{[^}]*?default\\s*=\\s*\"?([^\"\\s]+)\"?", Pattern.DOTALL);

    @Test
    void composeServicesArePinnedByDigest() {
        Map<String, String> images = composeImages();
        assertThat(images).as("compose services").containsKeys("postgres", "redis", "elasticsearch", "keycloak", "kafka");
        images.forEach((service, image) -> assertPinned("docker-compose.yml " + service, image));
    }

    @Test
    void dockerfileBaseImageIsPinnedByDigest() throws IOException {
        List<String> from = Files.readAllLines(Path.of("Dockerfile")).stream()
                .map(String::trim).filter(l -> l.toUpperCase().startsWith("FROM ")).toList();
        assertThat(from).isNotEmpty();
        for (String line : from) {
            String image = line.split("\\s+")[1];
            assertPinned("Dockerfile " + line, image);
        }
    }

    @Test
    void terraformTakesItsImagesFromCompose() throws IOException {
        String vars = Files.readString(Path.of("terraform/modules/backing-services/variables.tf"));
        Matcher m = TF_IMAGE_DEFAULT.matcher(vars);
        List<String> overrides = new java.util.ArrayList<>();
        while (m.find()) {
            overrides.add(m.group(1));
            assertThat(m.group(2)).as("terraform %s default (null = docker-compose.yml's pin)", m.group(1)).isEqualTo("null");
        }
        assertThat(overrides).as("terraform image variables").contains("postgres_image", "redis_image", "kafka_image",
                "keycloak_image", "elasticsearch_image");

        String module = Files.readString(Path.of("terraform/modules/backing-services/main.tf"));
        assertThat(module).contains("yamldecode(file(var.compose_file)).services");
        for (String image : Pattern.compile("^\\s*image\\s*=\\s*(\\S+)", Pattern.MULTILINE).matcher(module).results()
                .map(r -> r.group(1)).toList()) {
            assertThat(image).as("module container image").startsWith("local.images.");
        }
        assertThat(Files.readString(Path.of("terraform/main.tf")))
                .contains("compose_file       = \"${path.root}/../docker-compose.yml\"");
    }

    @Test
    void testcontainersTakeTheirImagesFromCompose() {
        Map<String, String> compose = composeImages();
        // Same repository and digest as compose's pin, only the tag dropped.
        assertSameImage("postgres", TestcontainersConfig.POSTGRES_IMAGE.asCanonicalNameString(), compose.get("postgres"));
        assertSameImage("redis", TestcontainersConfig.REDIS_IMAGE, compose.get("redis"));
        assertSameImage("elasticsearch", TestcontainersConfig.ES_IMAGE, compose.get("elasticsearch"));
        // The form Testcontainers itself accepts (it rejects repository:tag@digest).
        TestcontainersConfig.POSTGRES_IMAGE.assertValid();
        DockerImageName.parse(TestcontainersConfig.REDIS_IMAGE).assertValid();
        DockerImageName.parse(TestcontainersConfig.ES_IMAGE).assertValid();
    }

    @Test
    @SuppressWarnings("unchecked")
    void gitOpsApplicationDigestIsWellFormedWhenSet() throws IOException {
        Map<String, Object> app = new Yaml().load(Files.readString(Path.of("argocd/applications/task-manager.yaml")));
        List<Map<String, Object>> sources = (List<Map<String, Object>>) ((Map<String, Object>) app.get("spec")).get("sources");
        Map<String, Object> chart = sources.stream().filter(s -> "helm/task-manager".equals(s.get("path"))).findFirst().orElseThrow();
        Map<String, Object> image = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) chart.get("helm"))
                .get("valuesObject")).get("image");
        assertThat(image.get("tag")).as("image.tag").isNotNull();
        // Pinned from the next (multi-arch) release on; 1.1.1 is amd64-only.
        if (image.get("digest") != null) {
            assertThat(String.valueOf(image.get("digest"))).as("image.digest").matches("sha256:[0-9a-f]{64}");
        }
    }

    @Test
    void chartRendersTheDigest() throws Exception {
        String digest = "sha256:" + "ab".repeat(32);
        String pinned = helmTemplate("--set", "image.tag=9.9.9", "--set", "image.digest=" + digest);
        assertThat(Pattern.compile("image: \"([^\"]+)\"").matcher(pinned).results().map(r -> r.group(1)).toList())
                .as("app and migration Job images").hasSize(2)
                .allMatch(i -> i.equals("ghcr.io/ghiwet/task-manager-api:9.9.9@" + digest));
        assertThat(pinned).as("Job name carries the digest").contains("-migrate-9-9-9-abababab-r");
        assertThat(helmTemplate("--set", "image.tag=9.9.9")).contains("image: \"ghcr.io/ghiwet/task-manager-api:9.9.9\"");
        assertThat(helmTemplateFails("--set", "image.tag=9.9.9", "--set", "image.digest=sha256:abc")).as("malformed digest").isTrue();
        assertThat(helmTemplateFails("--set", "image.digest=" + digest)).as("digest without tag").isTrue();
        // A long tag can't push the revision out of the 63-character Job name.
        String longTag = helmTemplate("--set", "image.tag=1.20.0-rc.12-hotfix", "--set", "image.digest=" + digest,
                "--set", "secrets.revision=7");
        String jobName = Pattern.compile("name: (\\S+-migrate-\\S+)").matcher(longTag).results().findFirst().orElseThrow().group(1);
        assertThat(jobName).hasSizeLessThanOrEqualTo(63).endsWith("-r7");
    }

    private static String helmTemplate(String... args) throws Exception {
        Process p = helm(args);
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as("helm template %s", String.join(" ", args)).isZero();
        return out;
    }

    private static boolean helmTemplateFails(String... args) throws Exception {
        Process p = helm(args);
        p.getInputStream().readAllBytes();
        return p.waitFor() != 0;
    }

    // helm is preinstalled on GitHub's ubuntu runners; locally it's skipped without helm, never in CI.
    private static Process helm(String... args) throws IOException {
        List<String> cmd = new java.util.ArrayList<>(List.of("helm", "template", "t", "helm/task-manager", "--set", "secrets.create=false"));
        cmd.addAll(List.of(args));
        try {
            return new ProcessBuilder(cmd).redirectErrorStream(true).start();
        } catch (IOException e) {
            if (System.getenv("CI") != null) {
                throw new AssertionError("helm is required in CI to render the chart", e);
            }
            assumeTrue(false, "helm not installed");
            throw e;
        }
    }

    // compose's "name:tag@digest" with the tag removed (none of compose's registries carry a port).
    private static void assertSameImage(String service, String testImage, String composeImage) {
        String[] nameTag = composeImage.substring(0, composeImage.indexOf('@')).split(":");
        assertThat(nameTag).as("compose %s is name:tag@digest", service).hasSize(2);
        assertThat(testImage).as("Testcontainers %s", service)
                .isEqualTo(nameTag[0] + composeImage.substring(composeImage.indexOf('@')));
    }

    @Test
    void tagStrippingKeepsRegistryPorts() {
        String d = "@sha256:" + "0".repeat(64);
        assertThat(TestcontainersConfig.digestOnly("redis:7.4.12-alpine" + d)).isEqualTo("redis" + d);
        assertThat(TestcontainersConfig.digestOnly("registry.local:5000/team/app:1.0" + d)).isEqualTo("registry.local:5000/team/app" + d);
        assertThat(TestcontainersConfig.digestOnly("registry.local:5000/team/app" + d)).isEqualTo("registry.local:5000/team/app" + d);
    }

    @Test
    void promtoolInCiMatchesComposePrometheus() throws IOException {
        assertThat(Files.readString(Path.of(".github/workflows/ci.yml")))
                .as("ci.yml promtool image equals docker-compose.yml's prometheus pin")
                .contains(composeImages().get("prometheus") + " ");
    }

    private static void assertPinned(String where, String image) {
        assertThat(DIGEST_PINNED.matcher(image).matches()).as("%s (%s) is repository:tag@sha256:<digest>", where, image).isTrue();
        assertThat(image).as(where).doesNotContain(":latest@");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> composeImages() {
        try {
            Map<String, Object> compose = new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
            Map<String, String> images = new LinkedHashMap<>();
            ((Map<String, Map<String, Object>>) compose.get("services")).forEach((name, service) -> {
                if (service.get("image") != null) {
                    images.put(name, service.get("image").toString());
                }
            });
            return images;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
