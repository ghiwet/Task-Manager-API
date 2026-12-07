package com.example.taskmanager.security;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * BCrypt hashes at most 72 bytes, and Spring Security 7's encoder throws above that (it no longer truncates
 * silently). A password longer than 72 bytes -- in UTF-8, so multi-byte characters count more than once --
 * is a 400 at validation, never a 500 from the encoder: registration, the new password and the current one.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class PasswordLengthTest extends AbstractIntegrationTest {

    // Meets the complexity rule; padded to the length a test needs.
    private static final String BASE = "Aa1!";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void registrationRejectsPasswordsOverSeventyTwoBytes() throws Exception {
        String user = unique();
        register(user, password(84)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.password").exists());
        // Multi-byte boundary: "€" is 3 bytes, so these are 72 and 73 bytes in only 28-29 characters.
        String exactly72 = BASE + "€".repeat(22) + "xx";
        String over72 = BASE + "€".repeat(22) + "xxx";
        assertThat(exactly72.getBytes(StandardCharsets.UTF_8)).hasSize(72);
        assertThat(over72.getBytes(StandardCharsets.UTF_8)).hasSize(73);
        register(user, over72).andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.password").exists());
        register(user, exactly72).andExpect(status().isCreated());
    }

    @Test
    void passwordChangeRejectsOversizedNewAndCurrentPasswords() throws Exception {
        String user = unique();
        String current = password(20);
        register(user, current).andExpect(status().isCreated());

        change(user, current, password(73)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors.password").exists());
        change(user, password(80), password(20)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.currentPassword").exists());
        change(user, current, password(72)).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions register(String user, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/users/register").with(as(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(Map.of("username", user, "password", password))));
    }

    private org.springframework.test.web.servlet.ResultActions change(String user, String current, String password) throws Exception {
        return mockMvc.perform(put("/api/v1/users/" + user).with(as(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonMapper.writeValueAsString(Map.of("currentPassword", current, "password", password))));
    }

    private static String password(int bytes) {
        String p = BASE + "x".repeat(bytes - BASE.length());
        assertThat(p.getBytes(StandardCharsets.UTF_8)).hasSize(bytes);
        return p;
    }

    private static String unique() {
        return "pw-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static RequestPostProcessor as(String user) {
        return jwt().jwt(j -> j.subject(user).claim("preferred_username", user).claim("tenant_id", "tenant-pw"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
    }
}
