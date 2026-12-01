package com.example.taskmanager.security;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import com.example.taskmanager.enumration.Role;
import com.example.taskmanager.model.AppUser;
import com.example.taskmanager.model.Task;
import com.example.taskmanager.repository.AppUserRepository;
import com.example.taskmanager.repository.TaskRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Threat #10: intra-tenant authorization for every task and user endpoint, called as the resource's
 * owner, another user in the same tenant, and a tenant admin. RLS can't help here (same tenant), so
 * these outcomes come from the service-layer ownership checks. Each case gets a fresh owner, task and
 * account, so destructive calls don't affect other cases.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class AuthorizationMatrixTest extends AbstractIntegrationTest {

    private static final String TENANT = "tenant-test";
    private static final String PASSWORD = "Owner1!pass";
    private static final AtomicInteger SEQ = new AtomicInteger();

    enum Actor { OWNER, OTHER_USER, ADMIN }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    static Stream<Arguments> matrix() {
        return Stream.of(
                // Tasks: only the owner reads or edits; admins may delete any task in the tenant.
                Arguments.of("GET task", Actor.OWNER, 200),
                Arguments.of("GET task", Actor.OTHER_USER, 404),
                Arguments.of("GET task", Actor.ADMIN, 404),
                Arguments.of("PUT task", Actor.OWNER, 200),
                Arguments.of("PUT task", Actor.OTHER_USER, 404),
                Arguments.of("PUT task", Actor.ADMIN, 404),
                Arguments.of("DELETE task", Actor.OWNER, 204),
                Arguments.of("DELETE task", Actor.OTHER_USER, 404),
                Arguments.of("DELETE task", Actor.ADMIN, 204),
                // Users: self or admin updates; only admins list or delete.
                Arguments.of("PUT user", Actor.OWNER, 200),
                Arguments.of("PUT user", Actor.OTHER_USER, 403),
                Arguments.of("PUT user", Actor.ADMIN, 200),
                Arguments.of("DELETE user", Actor.OWNER, 403),
                Arguments.of("DELETE user", Actor.OTHER_USER, 403),
                Arguments.of("DELETE user", Actor.ADMIN, 204),
                Arguments.of("GET users", Actor.OWNER, 403),
                Arguments.of("GET users", Actor.OTHER_USER, 403),
                Arguments.of("GET users", Actor.ADMIN, 200));
    }

    @ParameterizedTest(name = "{0} as {1} -> {2}")
    @MethodSource("matrix")
    void endpointEnforcesOwnership(String endpoint, Actor actor, int expectedStatus) throws Exception {
        String owner = "owner-" + SEQ.incrementAndGet();
        Long taskId = seedTaskAndAccount(owner);

        MockHttpServletRequestBuilder request = switch (endpoint) {
            case "GET task" -> get("/api/v1/tasks/" + taskId);
            case "PUT task" -> put("/api/v1/tasks/" + taskId).contentType("application/json")
                    .content("{\"title\":\"edited\",\"description\":\"d\",\"completed\":true}");
            case "DELETE task" -> delete("/api/v1/tasks/" + taskId);
            case "PUT user" -> put("/api/v1/users/" + owner).contentType("application/json")
                    .content("{\"currentPassword\":\"" + PASSWORD + "\",\"password\":\"Changed1!pass\"}");
            case "DELETE user" -> delete("/api/v1/users/" + owner);
            case "GET users" -> get("/api/v1/users");
            default -> throw new IllegalArgumentException(endpoint);
        };

        mockMvc.perform(request.with(as(actor, owner))).andExpect(status().is(expectedStatus));
    }

    private Long seedTaskAndAccount(String owner) {
        AppUser user = new AppUser();
        user.setUsername(owner);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setTenantId(TENANT);
        user.setRoles(Set.of(Role.ROLE_USER));
        userRepository.save(user);

        Task task = new Task();
        task.setTitle("owned by " + owner);
        task.setOwner(owner);
        task.setTenantId(TENANT);
        return taskRepository.save(task).getId();
    }

    private static RequestPostProcessor as(Actor actor, String owner) {
        String name = switch (actor) {
            case OWNER -> owner;
            case OTHER_USER -> owner + "-colleague";
            case ADMIN -> "tenant-admin";
        };
        List<GrantedAuthority> roles = actor == Actor.ADMIN
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_ADMIN"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER"));
        return jwt().jwt(j -> j.subject(name).claim("preferred_username", name).claim("tenant_id", TENANT))
                .authorities(roles);
    }
}
