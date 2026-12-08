package com.example.taskmanager.security;

import com.example.taskmanager.tenant.TenantFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Three filter chains, most specific first:
 * <ol>
 *   <li>{@code actuator} — the management port and {@code /actuator/**}: stateless, no login, no rate limit.</li>
 *   <li>{@code api} — {@code /api/**}: stateless, Bearer-JWT only, so session cookies can't call it (threat #55).</li>
 *   <li>{@code browser} — everything else: oauth2Login sessions with CSRF on.</li>
 * </ol>
 * Not loaded in the {@code migrate} profile (Helm migration Job, threat #18): oauth2Login's client
 * registration does OIDC discovery at startup, which would block that Job on Keycloak.
 */
@Profile("!migrate")
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableScheduling
public class WebSecurityConfig {

    private static final String[] PUBLIC_ACTUATOR_PATHS = {
            "/actuator/health", "/actuator/health/**", "/actuator/info", "/actuator/prometheus"};

    // Plain http only where no network attacker sits between browser and page.
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    /**
     * No {@code 'unsafe-inline'} anywhere scripts can run: the Thymeleaf pages load only external scripts and
     * styles (R9b). Swagger UI sets one inline style, draws data: SVG icons and fetches tokens from Keycloak,
     * so its pages alone allow inline styles, data: images and a connection to the token endpoint's origin;
     * its scripts are still {@code 'self'} only.
     */
    static final String STRICT_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; object-src 'none'; "
            + "base-uri 'self'; frame-ancestors 'none'; form-action 'self'";
    private static final RequestMatcher SWAGGER_UI = PathPatternRequestMatcher.withDefaults().matcher("/swagger-ui/**");

    private final RateLimitFilter rateLimitFilter;
    private final TenantFilter tenantFilter;
    private final String swaggerUiCsp;

    public WebSecurityConfig(RateLimitFilter rateLimitFilter, TenantFilter tenantFilter,
                             @Value("${springdoc.oAuthFlow.tokenUrl:}") String swaggerTokenUrl) {
        this.rateLimitFilter = rateLimitFilter;
        this.tenantFilter = tenantFilter;
        this.swaggerUiCsp = swaggerUiCsp(swaggerTokenUrl);
    }

    /** Swagger UI's policy: the strict one plus inline styles, data: icons and the token endpoint's origin. */
    static String swaggerUiCsp(String tokenUrl) {
        String tokenOrigin = "";
        if (tokenUrl != null && !tokenUrl.isBlank()) {
            URI uri = URI.create(tokenUrl);
            tokenOrigin = " " + uri.getScheme() + "://" + uri.getRawAuthority();
        }
        return STRICT_CSP.replace("style-src 'self';", "style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                + "connect-src 'self'" + tokenOrigin + ";");
    }

    /**
     * Actuator: probes and the Prometheus scrape. Only health/info/prometheus are reachable; anything else
     * gets a plain 403 (no login redirect, no session). Exempt from rate limiting, so kubelet probes sharing
     * a node IP can't throttle themselves into restart loops. Matches every request on the management port,
     * not just {@code /actuator/**}, so nothing there falls through to the browser login chain.
     */
    @Bean
    @Order(0)
    public SecurityFilterChain actuatorSecurityFilterChain(HttpSecurity http, Environment environment) throws Exception {
        http
                .securityMatcher(managementRequests(environment))
                // Exempt, not disabled: stateless, read-only endpoints, no cookie auth.
                .csrf(csrf -> csrf.ignoringRequestMatchers(managementRequests(environment)))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(this::securityHeaders)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC_ACTUATOR_PATHS).permitAll()
                        .anyRequest().denyAll()
                )
                // Set 403 directly: sendError would forward to /error, which the browser chain redirects to /login.
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.FORBIDDEN))
                        .accessDeniedHandler((request, response, denied) -> response.setStatus(HttpStatus.FORBIDDEN.value()))
                );

        return http.build();
    }

    /**
     * The REST API: stateless and Bearer-token-only. With no oauth2Login and no session, a browser's
     * JSESSIONID authenticates nothing here (401), so CSRF protection has nothing to protect (threat #55).
     */
    @Bean
    @Order(1)
    public SecurityFilterChain apiSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher("/api/**")
                // Exempt, not disabled: stateless, Authorization header only (no cookies to forge).
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/**"))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(Customizer.withDefaults())
                .headers(this::securityHeaders)
                .addFilterAfter(tenantFilter, BearerTokenAuthenticationFilter.class)
                .addFilterAfter(rateLimitFilter, BearerTokenAuthenticationFilter.class)
                // Least privilege, deny by default: a token without a role gets nothing. Admin endpoints need
                // ROLE_ADMIN here and in @PreAuthorize; personal endpoints (own tasks, search, /me, the assistant)
                // need ROLE_USER, so an ADMIN-only account reaches the admin endpoints and nothing personal.
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/api/v1/tasks/all", "/api/v1/tasks/search/all", "/api/v1/users")
                                .hasAuthority("ROLE_ADMIN")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/users/**").hasAuthority("ROLE_ADMIN")
                        .requestMatchers("/api/v1/audit/**").hasAuthority("ROLE_ADMIN")
                        // Own task or (admin) any in the tenant; self-service or (admin) another user's account.
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/tasks/**").hasAnyAuthority("ROLE_USER", "ROLE_ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/users/register").hasAnyAuthority("ROLE_USER", "ROLE_ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/users/**").hasAnyAuthority("ROLE_USER", "ROLE_ADMIN")
                        .anyRequest().hasAuthority("ROLE_USER")
                )
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .jwtAuthenticationConverter(jwtAuthenticationConverter())
                        )
                );

        return http.build();
    }

    /**
     * Everything else: the cookie-session browser flow (oauth2Login, /dashboard, /logout) and Swagger UI,
     * with CSRF protection on.
     */
    @Bean
    @Order(2)
    public SecurityFilterChain browserSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .headers(this::securityHeaders)
                .addFilterAfter(rateLimitFilter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(SWAGGER_UI).permitAll()
                        .requestMatchers("/v3/api-docs/**").permitAll()
                        // The login page's own stylesheet; without this it redirected to /login and never loaded.
                        .requestMatchers(HttpMethod.GET, "/css/**").permitAll()
                        .anyRequest().authenticated()
                )
                .oauth2Login(oauth -> oauth
                        .loginPage("/login")
                        .defaultSuccessUrl("/dashboard", true)
                        .permitAll()
                )
                .logout(logout -> logout
                        .logoutSuccessUrl("/login?logout")
                );

        return http.build();
    }

    /**
     * Requests on the management port (resolved lazily: it's only known once that server starts), plus
     * {@code /actuator/**} on any port so the API port answers it without the login chain.
     */
    private static RequestMatcher managementRequests(Environment environment) {
        return request -> isManagementPort(request, environment) || isActuatorPath(request);
    }

    private static boolean isManagementPort(HttpServletRequest request, Environment environment) {
        Integer managementPort = environment.getProperty("local.management.port", Integer.class);
        return managementPort != null && managementPort == request.getLocalPort();
    }

    private static boolean isActuatorPath(HttpServletRequest request) {
        String path = RequestPaths.withinApplication(request);
        return path.equals("/actuator") || path.startsWith("/actuator/");
    }

    // Disable Boot's global servlet registration of these @Component filters; they run only in the chains.
    @Bean
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitFilter filter) {
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<TenantFilter> tenantFilterRegistration(TenantFilter filter) {
        FilterRegistrationBean<TenantFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    private void securityHeaders(HeadersConfigurer<HttpSecurity> headers) {
        headers
                .httpStrictTransportSecurity(hsts -> hsts
                        .includeSubDomains(true)
                        .preload(true)
                        .maxAgeInSeconds(31536000))
                .contentTypeOptions(Customizer.withDefaults())
                .frameOptions(frame -> frame.deny())
                // One CSP per request: Swagger UI's own pages get its policy, everything else the strict one (R9b).
                .addHeaderWriter((request, response) -> response.setHeader("Content-Security-Policy",
                        SWAGGER_UI.matches(request) ? swaggerUiCsp : STRICT_CSP))
                .referrerPolicy(referrer -> referrer
                        .policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                .permissionsPolicyHeader(permissions -> permissions
                        .policy("camera=(), microphone=(), geolocation=()"));
    }

    /**
     * Maps a Keycloak JWT to an authentication: principal = {@code preferred_username} (also the task
     * owner, rather than the opaque {@code sub}), authorities = {@code realm_access.roles} with a
     * {@code ROLE_} prefix. A token without realm roles yields no authorities.
     */
    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setPrincipalClaimName("preferred_username");
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            Map<String, Object> realmAccess = jwt.getClaim("realm_access");
            if (realmAccess == null || !(realmAccess.get("roles") instanceof Collection<?> roles)) {
                return List.of();
            }
            return roles.stream()
                    .map(String::valueOf)
                    .map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                    .collect(Collectors.toList());
        });
        return converter;
    }

    /**
     * Lets the React SPA (another origin) call the API (threat #39). Bearer tokens need no cookies, so
     * credentials stay off and only the methods and headers the SPA uses are allowed. Origins come from
     * {@code app.cors.allowed-origins} per environment and must pass {@link #requireExactOrigin}: a
     * wildcard, a pattern, {@code null} (sandboxed iframes, file: pages) or a non-loopback http origin
     * fails startup, so a deployment can't open the API to every site by configuration.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${app.cors.allowed-origins:http://localhost:5173}") List<String> allowedOrigins) {
        allowedOrigins.forEach(WebSecurityConfig::requireExactOrigin);
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.setAllowCredentials(false);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        config.setExposedHeaders(List.of("X-Rate-Limit-Remaining", "Retry-After"));
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }

    /**
     * Requires an origin exactly as a browser sends it: {@code https://host[:port]}, or {@code http} for a
     * loopback host only (a network attacker who can inject into a plain-http page could use the API with
     * that page's tokens). No path, query, user info, wildcard, pattern or {@code null}. Also applied to
     * the Keycloak clients' web origins by {@code KeycloakRealmExportTest}.
     */
    static void requireExactOrigin(String origin) {
        URI uri;
        try {
            uri = new URI(origin);
        } catch (URISyntaxException ex) {
            throw invalidOrigin(origin);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        boolean exact = host != null
                && ("https".equals(scheme) || ("http".equals(scheme) && LOOPBACK_HOSTS.contains(host)))
                && (port == -1 || (port > 0 && port <= 65535))
                // Browsers omit the scheme's default port from Origin, so ":443"/":80" would never match.
                && !("https".equals(scheme) && port == 443) && !("http".equals(scheme) && port == 80)
                && origin.equals(origin.toLowerCase(Locale.ROOT))
                // Browsers send exactly this form, so it also rules out a path, query, user info or "host:".
                && origin.equals(scheme + "://" + host + (port == -1 ? "" : ":" + port));
        if (!exact) {
            throw invalidOrigin(origin);
        }
    }

    private static IllegalStateException invalidOrigin(String origin) {
        return new IllegalStateException("app.cors.allowed-origins entries must be exact https://host[:port] "
                + "(http only for localhost), got: " + origin);
    }
}
