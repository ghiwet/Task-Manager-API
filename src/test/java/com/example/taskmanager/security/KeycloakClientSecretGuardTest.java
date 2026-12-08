package com.example.taskmanager.security;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// A missing client secret fails startup instead of becoming the literal "${KEYCLOAK_CLIENT_SECRET}".
class KeycloakClientSecretGuardTest {

    private static StandardEnvironment env(Map<String, Object> props) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", props));
        return environment;
    }

    private static final String REF = "${KEYCLOAK_CLIENT_SECRET}";

    @Test
    void unresolvedPlaceholderFailsStartup() {
        assertThatThrownBy(() -> KeycloakClientSecretGuard.check(env(Map.of(KeycloakClientSecretGuard.PROPERTY, REF))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("KEYCLOAK_CLIENT_SECRET");
    }

    @Test
    void blankOrAbsentSecretFailsStartup() {
        assertThatThrownBy(() -> KeycloakClientSecretGuard.check(env(Map.of(KeycloakClientSecretGuard.PROPERTY, REF,
                "KEYCLOAK_CLIENT_SECRET", " ")))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> KeycloakClientSecretGuard.check(env(Map.of()))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void suppliedSecretPasses() {
        assertThatCode(() -> KeycloakClientSecretGuard.check(env(Map.of(KeycloakClientSecretGuard.PROPERTY, REF,
                "KEYCLOAK_CLIENT_SECRET", "a-real-secret")))).doesNotThrowAnyException();
    }
}
