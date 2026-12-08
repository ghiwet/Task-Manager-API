package com.example.taskmanager.security;

import com.example.taskmanager.TestcontainersConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.ExecConfig;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * redis/start-with-acl.sh survives a restart of the same container (docker compose stop/start keeps its
 * filesystem). The ACL config lives in a private directory owned by redis (mode 700) that each start
 * recreates, so the previous start's file can't block the next one and only one copy of the password
 * exists. The restart reproduces the old failure only where the host kernel enforces protected_regular;
 * the location and single-copy checks hold on any host.
 */
class RedisRestartTest {

    static final GenericContainer<?> redis = TestcontainersConfig.securedRedis();

    @BeforeAll
    static void start() {
        redis.start();
    }

    @AfterAll
    static void stop() {
        redis.stop();
    }

    @Test
    void secureRedisComesBackAfterARestartInPlace() throws Exception {
        assertThat(ping().getStdout()).contains("PONG");

        redis.getDockerClient().restartContainerCmd(redis.getContainerId()).exec();

        await().atMost(Duration.ofSeconds(30)).ignoreExceptions()
                .untilAsserted(() -> assertThat(ping().getStdout()).as(() -> "logs: " + redis.getLogs()).contains("PONG"));
        // Exactly one copy of the password-bearing config, at the expected place, none left over.
        assertThat(redis.execInContainer("find", "/tmp", "-name", "redis.conf").getStdout().trim())
                .isEqualTo("/tmp/redis-acl/redis.conf");
    }

    @Test
    void configSitsInAPrivateRedisOwnedDirectory() throws Exception {
        // The running server's config file (Redis reports it in INFO), then its directory's owner and mode.
        String conf = cli("info", "server").getStdout().lines().filter(l -> l.startsWith("config_file:"))
                .findFirst().orElseThrow().substring("config_file:".length()).trim();
        assertThat(conf).isEqualTo("/tmp/redis-acl/redis.conf");
        String dir = conf.substring(0, conf.lastIndexOf('/'));
        assertThat(redis.execInContainer("stat", "-c", "%U %a", dir).getStdout().trim()).isEqualTo("redis 700");
        assertThat(redis.execInContainer("stat", "-c", "%U %a", conf).getStdout().trim()).isEqualTo("redis 600");
    }

    // Inside the container, so a restart's new host port doesn't matter; the password goes through the
    // exec's environment, never its command line.
    private static ExecResult ping() throws Exception {
        return cli("ping");
    }

    private static ExecResult cli(String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "redis-cli";
        command[1] = "--user";
        command[2] = "taskmanager-app";
        System.arraycopy(args, 0, command, 3, args.length);
        return redis.execInContainer(ExecConfig.builder()
                .command(command)
                .envVars(Map.of("REDISCLI_AUTH", TestcontainersConfig.REDIS_PASSWORD))
                .build());
    }
}
