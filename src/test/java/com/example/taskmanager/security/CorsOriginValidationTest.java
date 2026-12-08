package com.example.taskmanager.security;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Threat #39: a deployment can't widen CORS by configuration. Anything but an exact origin in
 * {@code app.cors.allowed-origins} fails the bean, and so startup.
 */
class CorsOriginValidationTest {

    private final WebSecurityConfig config = new WebSecurityConfig(null, null, "");

    @ParameterizedTest
    @ValueSource(strings = {"*", "https://*.example.com", "null", "http://localhost:5173/", "http://localhost:5173/app",
            "localhost:5173", "ftp://example.com", "https://example.com:8443/*", " https://example.com", "",
            "http://tasks.example.com", "http://...", "http://-", "https://example.com:99999", "https://example.com:0",
            "https://user@example.com", "https://example.com?x=1", "https://Example.com", "https://example.com:",
            "https://example.com:443", "http://localhost:80"})
    void nonExactOriginsFailStartup(String origin) {
        assertThatThrownBy(() -> config.corsConfigurationSource(List.of("http://localhost:5173", origin)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.cors.allowed-origins");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:5173", "http://127.0.0.1:5173", "http://[::1]:5173", "http://localhost",
            "http://localhost:443", "https://localhost:80",
            "https://tasks.example.com", "https://tasks.example.com:8443"})
    void exactOriginsAreAccepted(String origin) {
        assertThatCode(() -> config.corsConfigurationSource(List.of(origin))).doesNotThrowAnyException();
    }
}
