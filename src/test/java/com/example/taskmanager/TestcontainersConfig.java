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

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfig {

    // pgvector image (PG18 + the vector extension) so the V6 migration's CREATE EXTENSION works.
    public static final DockerImageName POSTGRES_IMAGE =
            DockerImageName.parse(composeImage("postgres")).asCompatibleSubstituteFor("postgres");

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
    public static final String ES_IMAGE = composeImage("elasticsearch");
    public static final String REDIS_IMAGE = composeImage("redis");

    /**
     * Redis started the way docker-compose and the kind cluster start it, through the same
     * redis/start-with-acl.sh (threat #28): default user off, the app's user may run everything but
     * the dangerous commands. Unauthenticated clients get NOAUTH.
     */
    public static GenericContainer<?> securedRedis() {
        return new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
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
     * 401 to a login as the built-in {@code elastic} user (anonymous requests are refused earlier).
     * A plain container, not Testcontainers' ElasticsearchContainer,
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
                // Ready once a reserved-user login is refused too: under load, anonymous requests get 401 while
                // the reserved realm still answers 503 (BackingServiceAuthTest hit it when it started the container).
                .waitingFor(Wait.forHttp("/").forPort(9200).withBasicCredentials("elastic", "changeme")
                        .forStatusCode(401).withStartupTimeout(Duration.ofMinutes(3)));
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

    /**
     * The image docker-compose.yml pins for a service (threat #48: compose is the one source of image pins,
     * kept current by Dependabot; Terraform reads it too). Returned as {@code repository@sha256:...}:
     * Testcontainers treats {@code repository:tag@digest} as a repository named {@code repository:tag},
     * which {@code DockerImageName.assertValid()} rejects.
     */
    public static String composeImage(String service) {
        String image = composeImages().get(service);
        if (image == null || !image.matches("[^@\\s]+:[^@\\s]+@sha256:[0-9a-f]{64}")) {
            throw new IllegalStateException(service + " image in docker-compose.yml is not repository:tag@sha256:<digest>: " + image);
        }
        return digestOnly(image);
    }

    private static volatile Map<String, String> composeImages;

    /**
     * Every service's image as docker-compose.yml writes it, parsed once. The image constants above call
     * this during class init, so a broken compose file fails that init (Java keeps the original exception
     * as the cause of later NoClassDefFoundErrors).
     */
    public static Map<String, String> composeImages() {
        Map<String, String> images = composeImages;
        if (images == null) {
            synchronized (TestcontainersConfig.class) {
                if (composeImages == null) {
                    composeImages = loadComposeImages();
                }
                images = composeImages;
            }
        }
        return images;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> loadComposeImages() {
        try {
            Map<String, Object> compose = new Yaml().load(Files.readString(composeFile()));
            Map<String, String> images = new LinkedHashMap<>();
            ((Map<String, Map<String, Object>>) compose.get("services")).forEach((name, svc) -> {
                if (svc.get("image") != null) {
                    images.put(name, svc.get("image").toString());
                }
            });
            return Collections.unmodifiableMap(images);
        } catch (IOException e) {
            throw new IllegalStateException("can't read docker-compose.yml for the test images", e);
        }
    }

    /** {@code [registry[:port]/]name:tag@sha256:...} to {@code [registry[:port]/]name@sha256:...}. */
    public static String digestOnly(String image) {
        int at = image.indexOf('@');
        String name = image.substring(0, at);
        int tag = name.lastIndexOf(':');
        return (tag > name.lastIndexOf('/') ? name.substring(0, tag) : name) + image.substring(at);
    }

    // Maven's basedir, else the working directory or the nearest parent holding docker-compose.yml (IDE runs).
    private static Path composeFile() {
        String basedir = System.getProperty("basedir");
        Path dir = (basedir != null ? Path.of(basedir) : Path.of("")).toAbsolutePath();
        for (Path d = dir; d != null; d = d.getParent()) {
            if (Files.isRegularFile(d.resolve("docker-compose.yml"))) {
                return d.resolve("docker-compose.yml");
            }
        }
        throw new IllegalStateException("docker-compose.yml not found from " + dir + " (it pins the test images)");
    }
}
