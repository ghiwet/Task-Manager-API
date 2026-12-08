package com.example.taskmanager.deploy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #38: no command in the docs puts a secret on a command line, where it lands in shell history and
 * {@code ps}. Commands read secrets from a gitignored values or env file instead, and those files stay out of git.
 */
class SecretsOffTheCommandLineTest {

    // In a code block: a --set/--set-string/--set-file argument naming secrets.* (quoted or in a comma list), or any --from-literal.
    private static final Pattern SECRET_ON_COMMAND_LINE = Pattern.compile("--set(-string|-file)?[ =].*\\bsecrets\\.|--from-literal");
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "target", "dist");

    @Test
    void docsKeepSecretsOffTheCommandLine() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path file : markdownFiles()) {
            boolean inCode = false;
            List<String> lines = Files.readAllLines(file);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.strip().startsWith("```")) {
                    inCode = !inCode;
                } else if (inCode && SECRET_ON_COMMAND_LINE.matcher(line).find()) {
                    offenders.add(file + ":" + (i + 1));
                }
            }
        }
        assertThat(offenders).as("commands passing secrets on the command line").isEmpty();
    }

    @Test
    void secretInputFilesAreGitignored() throws IOException {
        assertThat(Files.readAllLines(Path.of(".gitignore"))).contains("*.secrets.yaml", "*.secrets.env");
    }

    // Prunes dependency/build/VCS trees instead of listing them first.
    private static List<Path> markdownFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(Path.of("."), new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return dir.getFileName() != null && SKIPPED_DIRS.contains(dir.getFileName().toString())
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.toString().endsWith(".md")) {
                    files.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        assertThat(files).as("markdown files scanned").contains(Path.of("./README.md"));
        return files;
    }
}
