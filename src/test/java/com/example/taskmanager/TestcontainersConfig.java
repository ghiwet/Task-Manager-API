package com.example.taskmanager;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.time.Duration;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfig {

    // pgvector image (PG18 + the vector extension) so the V6 migration's CREATE EXTENSION works.
    public static final DockerImageName POSTGRES_IMAGE =
            DockerImageName.parse("pgvector/pgvector:pg18").asCompatibleSubstituteFor("postgres");

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>(POSTGRES_IMAGE);
    }

    // Point Flyway at the test container's superuser (the prod "taskuser" role doesn't exist here).
    // The datasource password feeds R__app_rls_password; set here so tests don't depend on the
    // working directory's config/application.properties.
    @Bean
    DynamicPropertyRegistrar flywayCredentials(PostgreSQLContainer<?> postgres) {
        return registry -> {
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
            registry.add("spring.datasource.password", () -> "app_rls_pass");
        };
    }

    // Redis for distributed rate limiting (and caching), password-protected like every deployment.
    @Bean
    GenericContainer<?> redis() {
        return securedRedis();
    }

    @Bean
    DynamicPropertyRegistrar redisProperties(@Qualifier("redis") GenericContainer<?> redis) {
        return registry -> {
            registry.add("spring.data.redis.host", redis::getHost);
            registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
            registry.add("spring.data.redis.username", () -> REDIS_USER);
            registry.add("spring.data.redis.password", () -> REDIS_PASSWORD);
        };
    }

    public static final String REDIS_USER = "taskmanager-app";
    public static final String REDIS_PASSWORD = "test-redis-password";
    public static final String ES_APP_USER = "taskmanager-app";
    public static final String ES_APP_PASSWORD = "test-es-app-password";
    public static final String ES_IMAGE = "docker.elastic.co/elasticsearch/elasticsearch:9.4.2";

    /**
     * Redis started the way docker-compose and the kind cluster start it, through the same
     * redis/start-with-acl.sh (threat #28): default user off, the app's user may run everything but
     * the dangerous commands. Unauthenticated clients get NOAUTH.
     */
    public static GenericContainer<?> securedRedis() {
        return new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                .withEnv("REDIS_PASSWORD", REDIS_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath("redis/start-with-acl.sh", 0755),
                        "/usr/local/bin/start-with-acl.sh")
                .withCommand("/usr/local/bin/start-with-acl.sh")
                .withExposedPorts(6379);
    }

    /**
     * Elasticsearch with security on, started through the same script and role file as
     * docker-compose and the kind cluster (threat #30): the app's file-realm user has only the
     * taskmanager_app role. Plain HTTP, as in those deployments (threat #40). Ready once it answers
     * 401 to an anonymous request. A plain container, not Testcontainers' ElasticsearchContainer,
     * which would set a default {@code elastic} superuser password the deployments don't have.
     */
    public static GenericContainer<?> securedElasticsearch() {
        return new GenericContainer<>(DockerImageName.parse(ES_IMAGE))
                .withEnv("discovery.type", "single-node")
                .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                .withEnv("xpack.security.enabled", "true")
                .withEnv("xpack.security.http.ssl.enabled", "false")
                .withEnv("xpack.security.transport.ssl.enabled", "false")
                .withEnv("ES_APP_PASSWORD", ES_APP_PASSWORD)
                .withCopyFileToContainer(MountableFile.forHostPath("elasticsearch/roles.yml"),
                        "/usr/share/elasticsearch/config/roles.yml")
                .withCopyFileToContainer(MountableFile.forHostPath("elasticsearch/start-with-app-user.sh", 0755),
                        "/usr/local/bin/start-with-app-user.sh")
                .withCommand("/usr/local/bin/start-with-app-user.sh")
                .withExposedPorts(9200)
                .waitingFor(Wait.forHttp("/").forPort(9200).forStatusCode(401).withStartupTimeout(Duration.ofMinutes(3)));
    }

    public static String elasticsearchUrl(GenericContainer<?> elasticsearch) {
        return "http://" + elasticsearch.getHost() + ":" + elasticsearch.getMappedPort(9200);
    }

    private static GenericContainer<?> sharedElasticsearch;

    /**
     * One secured Elasticsearch for the whole test run (search, indexing and auth tests), since each
     * boot costs ~20s and a 512MB heap. Never stopped by a test; Testcontainers removes it at JVM
     * exit. Tests reset the {@code tasks} index's documents themselves.
     */
    public static synchronized GenericContainer<?> sharedElasticsearch() {
        if (sharedElasticsearch == null) {
            GenericContainer<?> container = securedElasticsearch();
            container.start();
            sharedElasticsearch = container;
        }
        return sharedElasticsearch;
    }

    /** Connects the app to {@code elasticsearch} as its least-privilege user. */
    public static void registerElasticsearch(DynamicPropertyRegistry registry, GenericContainer<?> elasticsearch) {
        registry.add("spring.elasticsearch.uris", () -> elasticsearchUrl(elasticsearch));
        registry.add("spring.elasticsearch.username", () -> ES_APP_USER);
        registry.add("spring.elasticsearch.password", () -> ES_APP_PASSWORD);
    }
}
