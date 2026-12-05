package com.example.taskmanager.exception;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A request the client got wrong is a 4xx with a generic problem detail, never the catch-all 500: an
 * unreadable body, the wrong content type or method, or a path variable of the wrong type. The detail
 * never echoes the body or a rejected value (they may carry task text, threat #35), and none of it is
 * logged as an error.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
@ExtendWith(OutputCaptureExtension.class)
class MalformedRequestTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void nullForPrimitiveFieldIsBadRequest(CapturedOutput output) throws Exception {
        mockMvc.perform(post("/api/v1/tasks").with(user()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"secret plan\",\"description\":\"d\",\"completed\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Malformed request body"))
                .andExpect(content().string(not(containsString("secret plan"))))
                .andExpect(content().string(not(containsString("boolean"))));
        assertThat(output).doesNotContain("Unhandled exception").doesNotContain("Request failed");
    }

    @Test
    void unparsableJsonIsBadRequestWithoutEchoingIt() throws Exception {
        mockMvc.perform(post("/api/v1/tasks").with(user()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"secret plan\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Malformed request body"))
                .andExpect(content().string(not(containsString("secret plan"))));
    }

    @Test
    void validationErrorsStillListTheFields() throws Exception {
        mockMvc.perform(post("/api/v1/tasks").with(user()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"\",\"description\":\"d\",\"completed\":false}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Validation failed"))
                .andExpect(jsonPath("$.errors.title").exists());
    }

    @Test
    void wrongContentTypeIsUnsupportedMediaType() throws Exception {
        mockMvc.perform(post("/api/v1/tasks").with(user()).contentType(MediaType.TEXT_PLAIN).content("title"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void wrongMethodIsMethodNotAllowed() throws Exception {
        mockMvc.perform(patch("/api/v1/tasks/1").with(user()))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void nonNumericIdIsBadRequest(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/api/v1/tasks/secret-plan").with(user()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Invalid value for 'id'"));
        assertThat(output).doesNotContain("Unhandled exception").doesNotContain("Request failed");
    }

    @Test
    void unknownPathIsNotFound() throws Exception {
        mockMvc.perform(get("/api/v2/secret-plan").with(user()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Resource not found"));
    }

    private static RequestPostProcessor user() {
        return jwt().jwt(j -> j.subject("alice").claim("preferred_username", "alice").claim("tenant_id", "tenant-malformed"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
    }
}
