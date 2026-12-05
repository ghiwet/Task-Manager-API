package com.example.taskmanager.security;

import com.example.taskmanager.TestcontainersConfig;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Threats #28 and #30: Redis and Elasticsearch run with authentication, started exactly as in
 * docker-compose and the kind cluster (the shared container factories). Redis refuses unauthenticated
 * clients and the default user, and the app's ACL user can't run dangerous commands; Elasticsearch refuses anonymous requests, has no default superuser password, and the app's
 * user can only work with the {@code tasks} index (elasticsearch/roles.yml).
 */
class BackingServiceAuthTest {

    static final GenericContainer<?> redis = TestcontainersConfig.securedRedis();
    static final GenericContainer<?> elasticsearch = TestcontainersConfig.sharedElasticsearch();
    static final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void start() {
        redis.start();
    }

    @AfterAll
    static void stop() {
        redis.stop();
    }

    @Test
    void redisRefusesUnauthenticatedClientsAndTheDefaultUser() {
        // Lettuce's HELLO handshake is refused before any command runs.
        assertRedisConnectFails(redisUri().build(), "NOAUTH");
        assertRedisConnectFails(redisUri().withAuthentication("default", "anything".toCharArray()).build(), "WRONGPASS");

        try (Redis app = Redis.asApp()) {
            app.commands().set("k", "v");
            assertThat(app.commands().get("k")).isEqualTo("v");
            assertThat(app.commands().info("server")).as("health check").contains("redis_version");
        }
    }

    // The app's own credential can't wipe, reconfigure or enumerate Redis, or list other clients.
    @Test
    void appRedisUserCannotRunDangerousCommands() {
        try (Redis app = Redis.asApp()) {
            assertThatThrownBy(() -> app.commands().flushall()).hasMessageContaining("NOPERM");
            assertThatThrownBy(() -> app.commands().configGet("requirepass")).hasMessageContaining("NOPERM");
            assertThatThrownBy(() -> app.commands().keys("*")).hasMessageContaining("NOPERM");
            assertThatThrownBy(() -> app.commands().clientList()).hasMessageContaining("NOPERM");
        }
    }

    private static RedisURI.Builder redisUri() {
        return RedisURI.builder().withHost(redis.getHost()).withPort(redis.getMappedPort(6379));
    }

    private static void assertRedisConnectFails(RedisURI uri, String error) {
        RedisClient client = RedisClient.create(uri);
        try {
            assertThatThrownBy(client::connect).hasStackTraceContaining(error);
        } finally {
            client.shutdown();
        }
    }

    private record Redis(RedisClient client, StatefulRedisConnection<String, String> connection) implements AutoCloseable {
        static Redis asApp() {
            RedisClient client = RedisClient.create(redisUri()
                    .withAuthentication(TestcontainersConfig.REDIS_USER, TestcontainersConfig.REDIS_PASSWORD.toCharArray()).build());
            return new Redis(client, client.connect());
        }

        RedisCommands<String, String> commands() {
            return connection.sync();
        }

        @Override
        public void close() {
            connection.close();
            client.shutdown();
        }
    }

    @Test
    void elasticsearchRefusesAnonymousAndDefaultCredentials() throws Exception {
        assertThat(status("GET", "/", null)).isEqualTo(401);
        assertThat(status("GET", "/tasks/_search", null)).isEqualTo(401);
        // Waits only while the reserved realm answers 503 (it can't check yet, briefly, just after startup).
        int superuser = await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> status("GET", "/", basic("elastic", "changeme")), code -> code != 503);
        assertThat(superuser).as("no default superuser password").isEqualTo(401);
    }

    @Test
    void appUserCanOnlyWorkWithTheTasksIndex() throws Exception {
        String app = basic(TestcontainersConfig.ES_APP_USER, TestcontainersConfig.ES_APP_PASSWORD);

        assertThat(status("GET", "/_cluster/health", app)).as("health check (cluster monitor)").isEqualTo(200);
        // Its own id, removed again: the tasks index is shared with the search tests.
        assertThat(status("PUT", "/tasks/_doc/auth-probe", app)).as("write a task document").isIn(200, 201);
        assertThat(status("GET", "/tasks/_doc/auth-probe", app)).isEqualTo(200);
        assertThat(status("DELETE", "/tasks/_doc/auth-probe", app)).as("delete a task document").isEqualTo(200);

        assertThat(status("PUT", "/other-index/_doc/1", app)).as("other indices").isEqualTo(403);
        assertThat(status("GET", "/_security/user", app)).as("security administration").isEqualTo(403);
        assertThat(status("PUT", "/_cluster/settings", app)).as("cluster administration").isEqualTo(403);
        assertThat(status("DELETE", "/tasks", app)).as("deleting the index").isEqualTo(403);
    }

    private static int status(String method, String path, String authorization) throws Exception {
        String body = method.equals("PUT") && path.contains("_doc") ? "{\"title\":\"t\"}"
                : method.equals("PUT") ? "{\"persistent\":{\"cluster.routing.allocation.enable\":\"all\"}}" : null;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(TestcontainersConfig.elasticsearchUrl(elasticsearch) + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
