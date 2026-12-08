package com.example.taskmanager.security;

import com.example.taskmanager.AbstractIntegrationTest;
import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.TestPropertySource;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #57: the stored bcrypt hashes log nobody in. No UserDetailsService or AuthenticationProvider bean
 * exists, and no filter chain contains a Basic or form-login filter.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
class NoPasswordLoginTest extends AbstractIntegrationTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void noPasswordAuthenticationBeansExist() {
        assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
        assertThat(context.getBeanNamesForType(AuthenticationProvider.class)).isEmpty();
    }

    @Test
    void noChainHasAPasswordLoginFilter() {
        // Checked on the real chains, not via requests: /api/** is Bearer-only and /dashboard redirects anyway.
        FilterChainProxy proxy = context.getBean(FilterChainProxy.class);
        assertThat(proxy.getFilterChains()).isNotEmpty();
        for (SecurityFilterChain chain : proxy.getFilterChains()) {
            assertThat(chain.getFilters()).noneMatch(f -> f instanceof BasicAuthenticationFilter
                    || f instanceof UsernamePasswordAuthenticationFilter);
        }
    }
}
