package com.example.taskmanager.security;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R9b: no page lets inline scripts run; only Swagger UI's own pages allow inline styles, data: icons and a
 * connection to Keycloak's token endpoint. The templates carry no inline code, so the strict policy can't
 * silently break them.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class ContentSecurityPolicyTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Value("${springdoc.oAuthFlow.tokenUrl}")
    private String tokenUrl;

    @ParameterizedTest
    @ValueSource(strings = {"/login", "/dashboard", "/api/v1/tasks", "/v3/api-docs"})
    void appPagesGetTheStrictPolicy(String path) throws Exception {
        mockMvc.perform(get(path)).andExpect(header().string("Content-Security-Policy", WebSecurityConfig.STRICT_CSP));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/swagger-ui/index.html", "/swagger-ui/oauth2-redirect.html"})
    void swaggerUiGetsItsOwnPolicy(String path) throws Exception {
        mockMvc.perform(get(path)).andExpect(header().string("Content-Security-Policy", WebSecurityConfig.swaggerUiCsp(tokenUrl)));
    }

    @Test
    void loginStylesheetLoadsWithoutALogin() throws Exception {
        // style-src 'self' allows it, so it must actually be served, not redirected to /login.
        mockMvc.perform(get("/css/style.css"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/css"));
    }

    @Test
    void swaggerUiMayFetchTokensFromKeycloakOnly() {
        assertThat(directive(WebSecurityConfig.swaggerUiCsp("http://localhost:8082/realms/myrealm/protocol/openid-connect/token"), "connect-src"))
                .isEqualTo("'self' http://localhost:8082");
        assertThat(directive(WebSecurityConfig.swaggerUiCsp(""), "connect-src")).isEqualTo("'self'");
    }

    @Test
    void bothPoliciesKeepTheirCoreDirectives() {
        for (String csp : List.of(WebSecurityConfig.STRICT_CSP, WebSecurityConfig.swaggerUiCsp(tokenUrl))) {
            assertThat(directive(csp, "script-src")).as(csp).isEqualTo("'self'");
            assertThat(directive(csp, "default-src")).as(csp).isEqualTo("'self'");
            assertThat(directive(csp, "object-src")).as(csp).isEqualTo("'none'");
            assertThat(directive(csp, "base-uri")).as(csp).isEqualTo("'self'");
            assertThat(directive(csp, "frame-ancestors")).as(csp).isEqualTo("'none'");
            assertThat(directive(csp, "form-action")).as(csp).isEqualTo("'self'");
            assertThat(csp).as(csp).doesNotContain("unsafe-eval", "*");
        }
        assertThat(WebSecurityConfig.STRICT_CSP).doesNotContain("unsafe-", "data:");
    }

    // Inline code the strict policy would block: <style>, style/on* attributes (also th:style, th:onclick),
    // javascript: URLs, th:attr, and <script> tags that aren't an empty external src.
    private static final Pattern INLINE_ATTRIBUTE = Pattern.compile(
            "(?i)<style\\b|[\\s:]style\\s*=|[\\s:]on[a-z]+\\s*=|th:attr\\s*=|javascript:");
    private static final Pattern SCRIPT = Pattern.compile("(?is)<script\\b([^>]*)>(.*?)</script\\s*>");
    private static final Pattern SRC_ATTRIBUTE = Pattern.compile("(?i)(^|\\s)(th:)?src\\s*=\\s*[\"'][^\"']+[\"']");

    @Test
    void templatesHaveNoInlineCode() throws IOException {
        List<Path> templates;
        try (Stream<Path> files = Files.walk(Path.of("src/main/resources/templates"))) {
            templates = files.filter(p -> p.toString().endsWith(".html")).toList();
        }
        assertThat(templates).isNotEmpty();
        for (Path template : templates) {
            String html = Files.readString(template);
            assertThat(html).as("%s", template).doesNotContainPattern(INLINE_ATTRIBUTE);
            Matcher script = SCRIPT.matcher(html);
            while (script.find()) {
                assertThat(script.group(1)).as("%s script must load a src", template).containsPattern(SRC_ATTRIBUTE);
                assertThat(script.group(2)).as("%s script body", template).isBlank();
            }
            assertThat(html.toLowerCase().split("<script\\b", -1).length - 1)
                    .as("%s: every <script> is closed", template).isEqualTo((int) SCRIPT.matcher(html).results().count());
        }
    }

    private static String directive(String csp, String name) {
        for (String part : csp.split(";")) {
            String trimmed = part.trim();
            if (trimmed.startsWith(name + " ")) {
                return trimmed.substring(name.length() + 1).trim();
            }
        }
        return null;
    }
}
