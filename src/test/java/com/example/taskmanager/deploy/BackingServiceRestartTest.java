package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A changed Secret or ConfigMap replaces its backing service in the same {@code terraform apply}:
 * each Deployment lists them in {@code lifecycle.replace_triggered_by}, which Terraform decides at plan
 * time. The previous pattern, a pod annotation holding the Secret's resourceVersion, is only known after
 * an apply, so it needed a second apply, and a hash of a secret in pod metadata could be brute-forced.
 * Triggers name the {@code .data} attribute, so a metadata-only change replaces nothing. Postgres has
 * none (replacing it on kind wipes the database), and Kafka's JAAS file and Keycloak's realm stay manual,
 * since those restarts drop topics or sign every user out.
 */
class BackingServiceRestartTest {

    private static final Path MODULE = Path.of("terraform/modules/backing-services/main.tf");
    private static final Map<String, List<String>> TRIGGERS = Map.of(
            "redis", List.of("kubernetes_secret.redis_auth.data", "kubernetes_config_map.redis_acl.data"),
            "elasticsearch", List.of("kubernetes_secret.elasticsearch_app.data", "kubernetes_config_map.elasticsearch_security.data"),
            "kafka", List.of("kubernetes_secret.kafka_app_scram.data"),
            "keycloak", List.of("kubernetes_secret.keycloak_admin.data"));

    @Test
    void eachBackingServiceIsReplacedWhenItsSecretsOrConfigMapsChange() throws IOException {
        String tf = Files.readString(MODULE);
        TRIGGERS.forEach((service, refs) -> {
            assertThat(triggers(tf, service)).as("%s triggers", service).contains(refs);
        });
    }

    @Test
    void postgresAndTheDisruptiveConfigMapsNeverTriggerAReplacement() throws IOException {
        String tf = Files.readString(MODULE);
        assertThat(deployment(tf, "postgres")).doesNotContain("replace_triggered_by");
        assertThat(triggers(tf, "kafka")).doesNotContain("kafka_jaas");
        assertThat(triggers(tf, "keycloak")).doesNotContain("keycloak_realm");
    }

    // The replace_triggered_by list of one Deployment ("" if it has none).
    private static String triggers(String tf, String service) {
        Matcher m = Pattern.compile("replace_triggered_by\\s*=\\s*\\[([^]]*)]").matcher(deployment(tf, service));
        return m.find() ? m.group(1) : "";
    }

    @Test
    void noPodMetadataIsDerivedFromASecret() throws IOException {
        // resourceVersion annotations need a second apply; hashes of secrets can be brute-forced from pods.
        assertThat(Files.readString(MODULE)).doesNotContain("resource_version").doesNotContainPattern("sha256\\(|md5\\(");
    }

    private static String deployment(String tf, String name) {
        return AdminAccessTest.deploymentBlock(tf, name);
    }
}
