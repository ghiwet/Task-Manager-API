package com.example.taskmanager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Threat #39: only the configured SPA origin may call the API cross-origin, without credentials, and only
 * with the methods and headers the SPA uses. {@code CorsOriginValidationTest} covers the startup check.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class CorsConfigTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void preflightFromSpaOriginIsAllowed() throws Exception {
        mockMvc.perform(options("/api/v1/tasks")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"))
                // Bearer tokens only: the browser never attaches cookies or HTTP auth to API calls.
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));
    }

    @Test
    void preflightWithSpaHeadersIsAllowed() throws Exception {
        mockMvc.perform(options("/api/v1/tasks/1")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "PUT")
                        .header("Access-Control-Request-Headers", "authorization, content-type"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getHeader("Access-Control-Allow-Methods").split(",\\s*"))
                        .containsExactlyInAnyOrder("GET", "POST", "PUT", "DELETE"));
    }

    @Test
    void preflightForUnusedMethodIsRejected() throws Exception {
        mockMvc.perform(options("/api/v1/tasks/1")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "PATCH"))
                .andExpect(status().isForbidden());
    }

    @Test
    void preflightForUnlistedHeaderIsRejected() throws Exception {
        mockMvc.perform(options("/api/v1/tasks")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "x-tenant-id"))
                .andExpect(status().isForbidden());
    }

    @Test
    void nullOriginIsRejected() throws Exception {
        // Sent by sandboxed iframes and file: pages, which any site can create.
        mockMvc.perform(options("/api/v1/tasks")
                        .header("Origin", "null")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest
    // Valid origins that share a prefix with the SPA's: a prefix or pattern match would let them in.
    @ValueSource(strings = {"http://localhost:51730", "http://localhost.evil.example.com:5173", "https://localhost:5173"})
    void lookalikeOriginIsRejected(String origin) throws Exception {
        mockMvc.perform(options("/api/v1/tasks")
                        .header("Origin", origin)
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());
    }

    @Test
    void actualRequestFromUnknownOriginGetsNoCorsGrant() throws Exception {
        // A caller the API would serve (see actualRequestFromSpaOriginIsServed), so the 403 is the CORS refusal.
        mockMvc.perform(get("/api/v1/tasks").with(user())
                        .header("Origin", "http://evil.example.com"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andExpect(content().string("Invalid CORS request"));
    }

    @Test
    void actualRequestFromSpaOriginIsServed() throws Exception {
        mockMvc.perform(get("/api/v1/tasks").with(user())
                        .header("Origin", "http://localhost:5173"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
    }

    @Test
    void preflightFromUnknownOriginIsRejected() throws Exception {
        mockMvc.perform(options("/api/v1/tasks")
                        .header("Origin", "http://evil.example.com")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isForbidden());
    }

    // A caller the API would serve: tenant claim and ROLE_USER.
    private static RequestPostProcessor user() {
        return jwt().jwt(j -> j.subject("alice").claim("preferred_username", "alice").claim("tenant_id", "tenant-cors"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
    }
}
