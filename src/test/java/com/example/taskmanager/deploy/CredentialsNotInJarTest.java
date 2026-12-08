package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #18: credentials are never in the jar, so a published image or jar leaks none. The packaged
 * application*.properties/.yml (any depth) may only reference a credential (${...}, at most an empty
 * default), never hold one; every credential the
 * Helm chart renders is required (no empty or demo default), except the optional OpenAI key.
 */
class CredentialsNotInJarTest {

    // Property names that end in a credential word (not e.g. password-change.max-attempts).
    private static final Pattern CREDENTIAL_KEY = Pattern.compile("(?i).*(password|secret|api-key|jaas\\.config|credentials)$");
    // Optional by design: the assistant degrades gracefully without an OpenAI key.
    private static final Set<String> OPTIONAL_HELM_SECRETS = Set.of("OPENAI_API_KEY");

    @Test
    void packagedConfigHoldsNoCredentials() throws IOException {
        List<String> literals = new ArrayList<>();
        List<String> checked = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/resources"))) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("application.*\\.(properties|ya?ml)")).toList()) {
                for (Map.Entry<String, String> e : flatten(file).entrySet()) {
                    if (!CREDENTIAL_KEY.matcher(e.getKey()).matches()) {
                        continue;
                    }
                    checked.add(e.getKey());
                    // Only a reference, with at most an empty default: ${X} or ${X:}, never ${X:literal}.
                    String value = e.getValue().trim();
                    if (!value.isEmpty() && !value.matches("\\$\\{[^:}]+:?}")) {
                        literals.add(file + ": " + e.getKey());
                    }
                }
            }
        }
        assertThat(checked).as("credential properties found").contains("spring.security.oauth2.client.registration.keycloak.client-secret");
        assertThat(literals).as("credential properties with a literal value in the jar").isEmpty();
    }

    // key -> value of a properties file, or of a YAML file with nested keys joined by dots.
    @SuppressWarnings("unchecked")
    private static Map<String, String> flatten(Path file) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (file.toString().endsWith(".properties")) {
            Properties props = new Properties();
            try (var in = Files.newBufferedReader(file)) {
                props.load(in);
            }
            props.stringPropertyNames().forEach(k -> out.put(k, props.getProperty(k)));
        } else {
            for (Object doc : new Yaml().loadAll(Files.readString(file))) {
                if (doc instanceof Map<?, ?> map) {
                    flattenYaml("", (Map<String, Object>) map, out);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void flattenYaml(String prefix, Map<String, Object> map, Map<String, String> out) {
        map.forEach((k, v) -> {
            String key = prefix.isEmpty() ? String.valueOf(k) : prefix + "." + k;
            if (v instanceof Map<?, ?> nested) {
                flattenYaml(key, (Map<String, Object>) nested, out);
            } else {
                out.put(key, String.valueOf(v));
            }
        });
    }

    @Test
    void everyHelmSecretIsRequired() throws IOException {
        String template = Files.readString(Path.of("helm/task-manager/templates/secret.yaml"));
        Matcher entry = Pattern.compile("(?m)^\\s+([A-Z][A-Z0-9_]+):\\s*\\{\\{(.*)}}\\s*$").matcher(template);
        List<String> keys = new ArrayList<>();
        while (entry.find()) {
            keys.add(entry.group(1));
            if (!OPTIONAL_HELM_SECRETS.contains(entry.group(1))) {
                assertThat(entry.group(2)).as("Helm secret %s", entry.group(1)).contains("required ");
            }
        }
        assertThat(keys).as("Helm secret keys").contains("KEYCLOAK_CLIENT_SECRET", "SPRING_DATASOURCE_PASSWORD");
    }
}
