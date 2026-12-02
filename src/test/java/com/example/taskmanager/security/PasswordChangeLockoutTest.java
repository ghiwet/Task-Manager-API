package com.example.taskmanager.security;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import com.example.taskmanager.audit.AuditAction;
import com.example.taskmanager.audit.AuditLog;
import com.example.taskmanager.audit.AuditLogRepository;
import com.example.taskmanager.enumration.Role;
import com.example.taskmanager.model.AppUser;
import com.example.taskmanager.repository.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Threat #12 follow-up: a stolen token must not be usable to guess the current password. Wrong
 * current passwords are counted per account in Redis; after the limit, self-service changes are
 * refused (429) even with the right password until the window ends, and each miss is audited.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false",
        "security.password-change.max-failures=3"
})
class PasswordChangeLockoutTest extends AbstractIntegrationTest {

    private static final String TENANT = "tenant-lockout";
    private static final String PASSWORD = "Current1!pass";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AppUserRepository userRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void repeatedWrongCurrentPasswordsLockTheAccountAndAreAudited() throws Exception {
        String user = seedUser();
        for (int i = 0; i < 3; i++) {
            change(user, "Wrong" + i + "!pass").andExpect(status().isForbidden());
        }

        change(user, PASSWORD).andExpect(status().isTooManyRequests());
        assertThat(passwordEncoder.matches(PASSWORD, userRepository.findByUsername(user).orElseThrow().getPassword()))
                .as("locked: the password is unchanged").isTrue();
        assertThat(auditLogRepository.findAll()).filteredOn(e -> e.getTargetId().equals(user))
                .extracting(AuditLog::getAction, AuditLog::getActor, AuditLog::getTenantId)
                .containsOnly(tuple(AuditAction.PASSWORD_CHANGE_REJECTED, user, TENANT))
                .hasSize(3);
    }

    @Test
    void lockoutEndsWhenTheWindowExpires() throws Exception {
        String user = seedUser();
        for (int i = 0; i < 3; i++) {
            change(user, "Wrong" + i + "!pass").andExpect(status().isForbidden());
        }
        assertThat(redis.getExpire("password-change-failures:" + user)).as("the counter always expires").isPositive();

        redis.delete("password-change-failures:" + user);

        change(user, PASSWORD).andExpect(status().isOk());
    }

    @Test
    void aSuccessfulChangeResetsTheCount() throws Exception {
        String user = seedUser();
        change(user, "Wrong0!pass").andExpect(status().isForbidden());
        change(user, "Wrong1!pass").andExpect(status().isForbidden());

        change(user, PASSWORD).andExpect(status().isOk());

        assertThat(redis.hasKey("password-change-failures:" + user)).isFalse();
    }

    private ResultActions change(String user, String currentPassword) throws Exception {
        return mockMvc.perform(put("/api/v1/users/" + user).contentType("application/json")
                .content("{\"currentPassword\":\"" + currentPassword + "\",\"password\":\"" + PASSWORD + "\"}")
                .with(as(user)));
    }

    private String seedUser() {
        String name = "lockout-" + SEQ.incrementAndGet();
        AppUser user = new AppUser();
        user.setUsername(name);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setTenantId(TENANT);
        user.setRoles(Set.of(Role.ROLE_USER));
        userRepository.save(user);
        return name;
    }

    private static RequestPostProcessor as(String user) {
        return jwt().jwt(j -> j.subject(user).claim("preferred_username", user).claim("tenant_id", TENANT))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
    }
}
