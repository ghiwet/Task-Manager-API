package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every container Terraform runs on the kind node has a memory limit equal to its request, and every
 * JVM caps its heap at or under half that limit (the rest is metaspace, threads and direct buffers).
 * Without a limit a JVM sizes its heap from the whole node (Keycloak's launcher takes 70% of it), and
 * the kernel OOM-killed Keycloak, taking the app down with it.
 */
class BackingServiceResourcesTest {

    private static final Path MODULE = Path.of("terraform/modules/backing-services/main.tf");
    // JVM services -> the env var that caps the heap.
    private static final Map<String, String> JVM_HEAP_ENV = Map.of(
            "elasticsearch", "ES_JAVA_OPTS",
            "kafka", "KAFKA_HEAP_OPTS",
            "keycloak", "JAVA_OPTS_KC_HEAP");

    @Test
    void everyContainerHasAMemoryLimitEqualToItsRequest() throws IOException {
        String tf = Files.readString(MODULE);
        Map<String, String> containers = containers(tf);
        assertThat(containers).as("containers in the module")
                .containsKeys("postgres", "redis", "elasticsearch", "kafka", "kafka-init", "keycloak");
        containers.keySet().forEach(name -> memoryLimit(tf, containers, name));
    }

    @Test
    void jvmHeapsAreAtMostHalfTheLimit() throws IOException {
        String tf = Files.readString(MODULE);
        Map<String, String> containers = containers(tf);
        JVM_HEAP_ENV.forEach((name, env) -> {
            assertThat(containers).as("JVM containers").containsKey(name);
            long limit = memoryLimit(tf, containers, name);
            String opts = envValue(containers.get(name), env);
            assertThat(opts).as("%s sets %s", name, env).isNotNull();
            long heap = maxHeap(opts, limit);
            assertThat(heap).as("%s max heap (%s) vs limit %d bytes", name, opts, limit).isPositive().isLessThanOrEqualTo(limit / 2);
            // A direct-memory cap shares the rest with metaspace and threads: keep a quarter of the limit free.
            Matcher direct = Pattern.compile("MaxDirectMemorySize=(\\d+)([kKmMgG])").matcher(opts);
            if (direct.find()) {
                long cap = Long.parseLong(direct.group(1)) * unit(direct.group(2));
                assertThat(heap + cap).as("%s heap + direct memory vs limit", name).isLessThanOrEqualTo(limit * 3 / 4);
            }
        });
        // The shared Kafka env reaches kafka-init too (its tool JVM defaults to -Xmx256M under a 512Mi
        // limit) and would bypass the literal env block checked above.
        assertThat(kafkaCommonEnv(tf)).as("kafka_common_env").doesNotContain("HEAP_OPTS");
    }

    @Test
    void redisCapsItsMemoryBelowTheLimit() throws IOException {
        String tf = Files.readString(MODULE);
        Map<String, String> containers = containers(tf);
        long limit = memoryLimit(tf, containers, "redis");
        String maxmemory = envValue(containers.get("redis"), "REDIS_MAXMEMORY");
        assertThat(maxmemory).as("redis REDIS_MAXMEMORY").isNotNull().matches("\\d+mb");
        assertThat(Long.parseLong(maxmemory.replace("mb", "")) * (1L << 20)).as("maxmemory vs limit").isLessThan(limit);
    }

    private static String kafkaCommonEnv(String tf) {
        Matcher m = Pattern.compile("(?m)^\\s*kafka_common_env\\s*=\\s*\\{").matcher(tf);
        assertThat(m.find()).as("local.kafka_common_env").isTrue();
        return block(tf, m.end() - 1);
    }

    // The container's memory limit in bytes, after checking it equals the request.
    private static long memoryLimit(String tf, Map<String, String> containers, String name) {
        Matcher ref = Pattern.compile("resources\\s*\\{\\s*requests\\s*=\\s*local\\.resources\\.(\\w+)\\.requests\\s*"
                + "limits\\s*=\\s*local\\.resources\\.\\1\\.limits\\s*}").matcher(containers.get(name));
        assertThat(ref.find()).as("%s has resources from local.resources", name).isTrue();
        String entry = resourcesLocal(tf).get(ref.group(1));
        assertThat(entry).as("local.resources.%s", ref.group(1)).isNotNull();
        String request = memory(entry, "requests");
        String limit = memory(entry, "limits");
        assertThat(limit).as("%s memory limit", name).isNotNull();
        assertThat(request).as("%s memory request equals its limit", name).isEqualTo(limit);
        return bytes(limit);
    }

    private static String memory(String entry, String key) {
        Matcher m = Pattern.compile(key + "\\s*=\\s*\\{[^}]*memory\\s*=\\s*\"([^\"]+)\"").matcher(entry);
        return m.find() ? m.group(1) : null;
    }

    // The JVM's max heap: the last -Xmx wins; otherwise MaxRAMPercentage of the limit.
    private static long maxHeap(String opts, long limit) {
        Matcher xmx = Pattern.compile("-Xmx(\\d+)([kKmMgG])").matcher(opts);
        long heap = -1;
        while (xmx.find()) {
            heap = Long.parseLong(xmx.group(1)) * unit(xmx.group(2));
        }
        if (heap > 0) {
            return heap;
        }
        Matcher pct = Pattern.compile("MaxRAMPercentage=(\\d+(?:\\.\\d+)?)").matcher(opts);
        assertThat(pct.find()).as("heap cap in %s", opts).isTrue();
        return (long) (limit * Double.parseDouble(pct.group(1)) / 100);
    }

    private static long bytes(String quantity) {
        Matcher m = Pattern.compile("(\\d+)(Ki|Mi|Gi)").matcher(quantity);
        assertThat(m.matches()).as("memory quantity %s (Ki/Mi/Gi)", quantity).isTrue();
        return Long.parseLong(m.group(1)) * unit(m.group(2).substring(0, 1));
    }

    private static long unit(String u) {
        return switch (u.toLowerCase()) {
            case "k" -> 1L << 10;
            case "m" -> 1L << 20;
            case "g" -> 1L << 30;
            default -> throw new IllegalArgumentException(u);
        };
    }

    // The value of the one literal env block with this name, attributes in any order.
    private static String envValue(String container, String env) {
        Matcher m = Pattern.compile("(?m)^\\s*env\\s*\\{").matcher(container);
        String found = null;
        int count = 0;
        while (m.find()) {
            String body = topLevel(block(container, m.end() - 1));
            if (Pattern.compile("\\bname\\s*=\\s*\"" + env + "\"").matcher(body).find()) {
                count++;
                Matcher value = Pattern.compile("\\bvalue\\s*=\\s*\"([^\"]+)\"").matcher(body);
                found = value.find() ? value.group(1) : null;
            }
        }
        assertThat(count).as("env %s defined at most once", env).isLessThanOrEqualTo(1);
        return found;
    }

    // A block's own attributes, with nested blocks blanked out.
    private static String topLevel(String body) {
        StringBuilder out = new StringBuilder();
        int depth = 0;
        for (char c : body.toCharArray()) {
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString();
    }

    // Entries of the "resources = { ... }" local, keyed by name.
    private static Map<String, String> resourcesLocal(String tf) {
        Matcher start = Pattern.compile("(?m)^\\s*resources\\s*=\\s*\\{").matcher(tf);
        assertThat(start.find()).as("local.resources").isTrue();
        String body = block(tf, start.end() - 1);
        Map<String, String> entries = new LinkedHashMap<>();
        Matcher key = Pattern.compile("(\\w+)\\s*=\\s*\\{").matcher(body);
        int from = 0;
        while (key.find(from)) {
            int open = key.end() - 1;
            String entry = block(body, open);
            entries.put(key.group(1), entry);
            from = open + entry.length() + 2;
        }
        return entries;
    }

    // container/init_container blocks in the Deployments, keyed by their name attribute.
    private static Map<String, String> containers(String tf) {
        Map<String, String> found = new LinkedHashMap<>();
        Matcher m = Pattern.compile("(?m)^\\s*(container|init_container)\\s*\\{").matcher(tf);
        while (m.find()) {
            String body = block(tf, m.end() - 1);
            Matcher name = Pattern.compile("(?m)^\\s*name\\s*=\\s*\"([^\"]+)\"").matcher(topLevel(body));
            assertThat(name.find()).as("container name").isTrue();
            assertThat(found.put(name.group(1), body)).as("container %s defined once", name.group(1)).isNull();
        }
        return found;
    }

    // Text between the brace at {@code open} and its match (this module has no braces in strings).
    private static String block(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return text.substring(open + 1, i);
            }
        }
        throw new IllegalStateException("unbalanced braces from " + open);
    }
}
