package com.example.taskmanager.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #35: application.properties pins every capture switch off. Spring Boot silently ignores an
 * unknown key, so a switch renamed by a library upgrade would leave its pin doing nothing; this test
 * fails if a pinned key is not in the dependencies' configuration metadata, or isn't false.
 */
class PinnedCapturePropertiesTest {

    static final List<String> PINNED_OFF = List.of(
            "jdbc.datasource-proxy.include-parameter-values",
            "jdbc.datasource-proxy.query.enable-logging",
            "spring.ai.chat.observations.log-prompt",
            "spring.ai.chat.observations.log-completion",
            "spring.ai.chat.client.observations.log-prompt",
            "spring.ai.chat.client.observations.log-completion",
            "spring.ai.vectorstore.observations.log-query-response",
            "spring.ai.tools.observations.include-content");

    @Test
    void everyCaptureSwitchIsAKnownPropertyPinnedOff() throws Exception {
        Properties app = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/application.properties")) {
            app.load(in);
        }
        Set<String> known = new HashSet<>();
        JsonMapper json = JsonMapper.builder().build();
        for (Resource metadata : new PathMatchingResourcePatternResolver()
                .getResources("classpath*:META-INF/spring-configuration-metadata.json")) {
            try (InputStream in = metadata.getInputStream()) {
                for (JsonNode property : json.readTree(in).path("properties")) {
                    known.add(property.path("name").asString());
                }
            }
        }

        for (String key : PINNED_OFF) {
            assertThat(known).as("%s exists in the dependencies' configuration metadata", key).contains(key);
            assertThat(app.getProperty(key)).as("%s is pinned off", key).isEqualTo("false");
        }
    }
}
