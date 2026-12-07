package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The app image runs as an unprivileged user on a JRE (no compiler or JDK tools), under plain docker and
 * compose as well as in Kubernetes. The user is numeric uid:gid, so Kubernetes' runAsNonRoot can verify it,
 * and the same uid/gid Helm's securityContext sets. No RUN steps: the release builds arm64 without emulation.
 */
class ContainerImageTest {

    private static final Pattern INSTRUCTION = Pattern.compile("(?i)^([a-z]+)\\s+(.*)$");

    // Instructions as [KEYWORD, args], with backslash continuations joined and comments dropped.
    private static List<String[]> instructions() throws IOException {
        String joined = Files.readString(Path.of("Dockerfile")).replaceAll("\\\\\\s*\\n", " ");
        List<String[]> out = new ArrayList<>();
        for (String raw : joined.split("\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Matcher m = INSTRUCTION.matcher(line);
            assertThat(m.matches()).as("Dockerfile instruction: %s", line).isTrue();
            out.add(new String[] {m.group(1).toUpperCase(), m.group(2).trim()});
        }
        return out;
    }

    private static List<String> args(List<String[]> instructions, String keyword) {
        return instructions.stream().filter(i -> i[0].equals(keyword)).map(i -> i[1]).toList();
    }

    @Test
    void baseImageIsAJre() throws IOException {
        List<String> from = args(instructions(), "FROM");
        assertThat(from).hasSize(1);
        assertThat(from.getFirst()).as("base image").contains("eclipse-temurin:").containsPattern(":[^@ ]+-jre@sha256:");
    }

    @Test
    void runsAsTheNonRootUidAndGidHelmSets() throws IOException {
        List<String[]> instructions = instructions();
        List<String> users = args(instructions, "USER");
        assertThat(users).as("USER instructions").isNotEmpty();
        Matcher user = Pattern.compile("(\\d+):(\\d+)").matcher(users.getLast());
        assertThat(user.matches()).as("numeric USER uid:gid (runAsNonRoot can't verify a name)").isTrue();
        assertThat(Integer.parseInt(user.group(1))).as("uid").isPositive();
        assertThat(Integer.parseInt(user.group(2))).as("gid (0 would be the root group)").isPositive();

        int lastUser = -1;
        int start = -1;
        for (int i = 0; i < instructions.size(); i++) {
            String keyword = instructions.get(i)[0];
            if (keyword.equals("USER")) {
                lastUser = i;
            } else if (keyword.equals("ENTRYPOINT") || keyword.equals("CMD")) {
                start = i;
            }
        }
        assertThat(start).as("an ENTRYPOINT or CMD").isNotNegative();
        assertThat(lastUser).as("USER comes before the start command").isLessThan(start);

        String deployment = Files.readString(Path.of("helm/task-manager/templates/deployment.yaml"));
        assertThat(helmValues(deployment, "runAsUser")).as("Helm runAsUser (set once)").containsExactly(user.group(1));
        assertThat(helmValues(deployment, "runAsGroup")).as("Helm runAsGroup (set once)").containsExactly(user.group(2));
    }

    @Test
    void hasNoRunSteps() throws IOException {
        assertThat(args(instructions(), "RUN")).as("RUN steps (would need emulation for the arm64 release build)").isEmpty();
    }

    // Every uncommented "key: value" in the template; set exactly once so the test checks the one that applies.
    private static List<String> helmValues(String template, String key) {
        List<String> values = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^\\s*" + key + ":\\s*(\\S+)").matcher(template);
        while (m.find()) {
            values.add(m.group(1));
        }
        return values;
    }
}
