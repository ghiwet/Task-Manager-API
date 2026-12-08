package com.example.taskmanager;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A caller can't make one request read thousands of rows: every paged endpoint caps the page size at 100
 * (spring.data.web.pageable.max-page-size; Spring Data's default ceiling is 2000) -- a larger size is
 * clamped, the default of 20 unchanged -- and a page deeper than 10,000 rows (page * size + size), or an
 * unknown sort property, is a 400 rather than a deep OFFSET scan, an overflow or a 500.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PageSizeLimitTest extends AbstractIntegrationTest {

    private static final String TENANT = "tenant-paging";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    // More rows than the cap, so the tests can check what's actually returned, not just the echoed size.
    @BeforeAll
    void seedMoreThanOnePageOfTasks() {
        jdbc.update("DELETE FROM tasks WHERE tenant_id = ?", TENANT);
        for (int i = 0; i < 105; i++) {
            jdbc.update("INSERT INTO tasks (title, description, completed, owner, tenant_id) VALUES (?, 'd', false, 'pager', ?)",
                    "task " + i, TENANT);
        }
    }

    @Test
    void cappedPagesReturnAtMostOneHundredRows() throws Exception {
        mockMvc.perform(get("/api/v1/tasks").param("size", "5000").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(100))
                .andExpect(jsonPath("$.totalElements").value(105));
        // Tests connect as the superuser (RLS bypassed), so /all also sees other test classes' tasks: >= 105.
        mockMvc.perform(get("/api/v1/tasks/all").param("size", "5000").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(100));
    }

    @ParameterizedTest(name = "{0}?page={1}&size={2} -> 400")
    @CsvSource({
            "/api/v1/tasks,             100,        100",
            "/api/v1/tasks,             2147483647, 100",
            "/api/v1/tasks/all,         1000,       20",
            "/api/v1/tasks/search,      100,        100",
            "/api/v1/tasks/search/all,  100,        100",
            "/api/v1/audit,             500,        20"
    })
    void pagesBeyondTenThousandRowsAreRejected(String path, long page, int size) throws Exception {
        mockMvc.perform(get(path).param("page", String.valueOf(page)).param("size", String.valueOf(size)).param("q", "x")
                        .with(admin()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void lastPageInsideTheWindowIsAllowed() throws Exception {
        // page 99 * size 100 + 100 = 10,000: exactly at the limit.
        mockMvc.perform(get("/api/v1/tasks").param("page", "99").param("size", "100").with(admin()))
                .andExpect(status().isOk());
    }

    @Test
    void unknownSortPropertyIsBadRequest() throws Exception {
        mockMvc.perform(get("/api/v1/tasks").param("sort", "noSuchField").with(admin()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Unknown sort property"));
    }

    @ParameterizedTest(name = "{0}?size={1} -> page size {2}")
    @CsvSource({
            "/api/v1/tasks,     5000, 100",
            "/api/v1/tasks,     101,  100",
            "/api/v1/tasks,     50,   50",
            "/api/v1/tasks/all, 5000, 100",
            "/api/v1/audit,     5000, 100"
    })
    void pageSizeIsCappedAtOneHundred(String path, int requested, int applied) throws Exception {
        mockMvc.perform(get(path).param("size", String.valueOf(requested)).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(applied));
    }

    @ParameterizedTest(name = "{0} default page size")
    @CsvSource({"/api/v1/tasks", "/api/v1/tasks/all", "/api/v1/audit"})
    void defaultPageSizeIsUnchanged(String path) throws Exception {
        mockMvc.perform(get(path).with(admin())).andExpect(status().isOk()).andExpect(jsonPath("$.size").value(20));
    }

    private static RequestPostProcessor admin() {
        return jwt().jwt(j -> j.subject("pager").claim("preferred_username", "pager").claim("tenant_id", TENANT))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_ADMIN"));
    }
}
