package com.example.taskmanager.security;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Least privilege, deny by default: a token with a tenant but no role gets 403 everywhere; ROLE_USER reaches
 * the personal endpoints and no admin one; an ADMIN-only account reaches every admin endpoint (also guarded
 * by {@code @PreAuthorize}) and nothing personal.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class ApiRoleRequiredTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @ParameterizedTest(name = "{0} {1} without a role")
    @CsvSource({
            "GET,    /api/v1/tasks",
            "POST,   /api/v1/tasks",
            "PUT,    /api/v1/tasks/1",
            "DELETE, /api/v1/tasks/1",
            "GET,    /api/v1/tasks/search?q=x",
            "POST,   /api/v1/users/register",
            "PUT,    /api/v1/users/someone",
            "GET,    /api/v1/audit",
            "POST,   /api/v1/assistant/query",
            "GET,    /api/v1/not-mapped"
    })
    void tokenWithoutARoleIsForbidden(String method, String path) throws Exception {
        mockMvc.perform(request(HttpMethod.valueOf(method), path).with(token(List.of()))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    // ADMIN-only: every admin endpoint, nothing personal.
    @ParameterizedTest(name = "ADMIN-only {0} {1} -> allowed={2}")
    @CsvSource({
            "GET,    /api/v1/tasks/all,            true",
            "GET,    /api/v1/tasks/search/all?q=x, true",
            "GET,    /api/v1/users,                true",
            "GET,    /api/v1/audit,                true",
            "DELETE, /api/v1/users/nobody,         true",
            "GET,    /api/v1/tasks,                false",
            "POST,   /api/v1/tasks,                false",
            "GET,    /api/v1/tasks/search?q=x,     false",
            "GET,    /api/v1/users/me,             false",
            "POST,   /api/v1/assistant/query,      false"
    })
    void adminOnlyAccountGetsTheAdminEndpointsOnly(String method, String path, boolean allowed) throws Exception {
        assertAccess(token(List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))), method, path, allowed);
    }

    // USER: everything personal, no admin endpoint.
    @ParameterizedTest(name = "USER {0} {1} -> allowed={2}")
    @CsvSource({
            "GET,    /api/v1/tasks,                true",
            "GET,    /api/v1/users/me,             true",
            "GET,    /api/v1/tasks/all,            false",
            "GET,    /api/v1/tasks/search/all?q=x, false",
            "GET,    /api/v1/users,                false",
            "GET,    /api/v1/audit,                false",
            "DELETE, /api/v1/users/nobody,         false"
    })
    void userGetsPersonalEndpointsOnly(String method, String path, boolean allowed) throws Exception {
        assertAccess(token(List.of(new SimpleGrantedAuthority("ROLE_USER"))), method, path, allowed);
    }

    private void assertAccess(RequestPostProcessor token, String method, String path, boolean allowed) throws Exception {
        int status = mockMvc.perform(request(HttpMethod.valueOf(method), path).with(token)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus();
        if (allowed) {
            assertThat(status).as("%s %s", method, path).isNotIn(401, 403);
        } else {
            assertThat(status).as("%s %s", method, path).isEqualTo(403);
        }
    }

    private static RequestPostProcessor token(List<GrantedAuthority> authorities) {
        return jwt().jwt(j -> j.subject("role-test").claim("preferred_username", "role-test").claim("tenant_id", "tenant-roles"))
                .authorities(authorities);
    }
}
