package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Admin accounts of the deployed platform (threats #8 and #49): Keycloak's master-realm bootstrap admin
 * takes its password from a Secret fed by gitignored tfvars (never a literal), and compose's dev admin is
 * reachable from this machine only; Argo CD's built-in admin login is off and no default role is granted.
 */
class AdminAccessTest {

    private static final Path BACKING = Path.of("terraform/modules/backing-services/main.tf");

    @Test
    void kindKeycloakAdminPasswordComesFromASecret() throws IOException {
        String keycloak = deploymentBlock(Files.readString(BACKING), "keycloak");
        assertThat(keycloak).as("deprecated KEYCLOAK_ADMIN variables").doesNotContain("\"KEYCLOAK_ADMIN");
        // Every key of the keycloak-admin Secret becomes an env var through a secret_key_ref.
        assertThat(keycloak).as("Keycloak env built from the Secret's keys").containsPattern(
                "dynamic\\s+\"env\"\\s*\\{[^}]*for_each\\s*=\\s*nonsensitive\\(toset\\(keys\\(kubernetes_secret\\.keycloak_admin\\.data\\)\\)\\)[^}]*value_from\\s*\\{\\s*secret_key_ref");
        String secretData = block(Files.readString(BACKING), Files.readString(BACKING).indexOf("resource \"kubernetes_secret\" \"keycloak_admin\""));
        assertThat(secretData).containsPattern("KC_BOOTSTRAP_ADMIN_PASSWORD\\s*=\\s*var\\.keycloak_admin_password");
        // The demo admin's password is its own: knowing a regular demo user's mustn't grant admin.
        assertThat(secretData).containsPattern("REALM_ADMIN1_PASSWORD\\s*=\\s*var\\.keycloak_demo_admin_password")
                .containsPattern("REALM_USER1_PASSWORD\\s*=\\s*var\\.keycloak_demo_password");
        assertThat(keycloak).as("no literal admin password").doesNotContainPattern("KC_BOOTSTRAP_ADMIN_PASSWORD\"\\s*value\\s*=");

        String rootVars = Files.readString(Path.of("terraform/variables.tf"));
        String variable = block(rootVars, rootVars.indexOf("variable \"keycloak_admin_password\""));
        assertThat(variable).as("keycloak_admin_password").containsPattern("sensitive\\s*=\\s*true").doesNotContainPattern("(?m)^\\s*default\\s*=");
        assertThat(Files.readString(Path.of("terraform/main.tf"))).containsPattern("keycloak_admin_password\\s*=\\s*var\\.keycloak_admin_password");
    }

    @Test
    @SuppressWarnings("unchecked")
    void composePublishesEveryPortOnLoopbackOnly() throws IOException {
        // Threat #36: the UIs have no real login and the data stores' dev credentials are committed, so no
        // service may listen beyond this machine (kind pods still reach them via host.docker.internal).
        Map<String, Object> compose = new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) compose.get("services");
        List<String> exposed = new ArrayList<>();
        services.forEach((name, service) -> {
            if ("host".equals(service.get("network_mode"))) {
                exposed.add(name + " network_mode: host");
            }
            for (Object port : (List<Object>) service.getOrDefault("ports", List.of())) {
                if (!loopbackOnly(port)) {
                    exposed.add(name + " " + port);
                }
            }
        });
        assertThat(exposed).as("ports reachable beyond this machine").isEmpty();
        assertThat(services.keySet()).contains("grafana", "prometheus", "alertmanager", "tempo", "postgres", "kafka");
    }

    // Short syntax "127.0.0.1:3000:3000" / "[::1]:3000:3000", or long syntax with host_ip.
    private static boolean loopbackOnly(Object port) {
        String hostIp = port instanceof Map<?, ?> longSyntax ? String.valueOf(longSyntax.get("host_ip")) + ":" : String.valueOf(port);
        return hostIp.startsWith("127.0.0.1:") || hostIp.startsWith("[::1]:") || hostIp.startsWith("::1:");
    }

    @Test
    @SuppressWarnings("unchecked")
    void composeKeycloakDevAdminIsLocalOnly() throws IOException {
        Map<String, Object> compose = new Yaml().load(Files.readString(Path.of("docker-compose.yml")));
        Map<String, Object> keycloak = (Map<String, Object>) ((Map<String, Object>) compose.get("services")).get("keycloak");
        assertThat((Map<String, Object>) keycloak.get("environment")).containsKeys("KC_BOOTSTRAP_ADMIN_USERNAME", "KC_BOOTSTRAP_ADMIN_PASSWORD")
                .doesNotContainKeys("KEYCLOAK_ADMIN", "KEYCLOAK_ADMIN_PASSWORD");
    }

    @Test
    void argoCdAdminLoginIsOffAndGrantsNoDefaultRole() throws IOException {
        String argocd = Files.readString(Path.of("terraform/modules/argocd/main.tf"));
        assertThat(argocd).containsPattern("name\\s*=\\s*\"configs\\.cm\\.admin\\\\\\\\\\.enabled\"\\s*value\\s*=\\s*\"false\"");
        assertThat(argocd).containsPattern("name\\s*=\\s*\"configs\\.rbac\\.policy\\\\\\\\\\.default\"\\s*value\\s*=\\s*\"\"");
        assertThat(argocd).as("initial admin secret still deleted").contains("kubectl delete secret argocd-initial-admin-secret");
    }

    private static String deploymentBlock(String tf, String name) {
        int start = tf.indexOf("resource \"kubernetes_deployment\" \"" + name + "\"");
        assertThat(start).as("deployment %s", name).isNotNegative();
        return block(tf, start);
    }

    // From the first "{" at or after start to its matching "}" (this module has no braces in strings).
    private static String block(String text, int start) {
        assertThat(start).isNotNegative();
        int open = text.indexOf('{', start);
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return text.substring(open + 1, i);
            }
        }
        throw new IllegalStateException("unbalanced braces from " + start);
    }
}
