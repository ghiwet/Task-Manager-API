package com.example.taskmanager.tenant;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Threat #29: Elasticsearch and the Redis task cache have no row-level security, so tenant isolation
 * there exists only in our code. This test keeps that code in one place each, so a new search
 * endpoint or cache can't quietly skip the tenant: only {@code TaskSearchService} queries the index
 * (and it always applies the tenant), the search repository is used only by the indexer and declares
 * no finders, and every cache entry is keyed through {@code TaskService.cacheKey} (tenant first).
 * Scans main sources, so it needs no containers.
 */
class TenantScopeGuardTest {

    private static final Path MAIN = Path.of("src/main/java");
    private static final Pattern ES_QUERY_API = Pattern.compile(
            "\\b(ElasticsearchOperations|SearchOperations|ElasticsearchTemplate|ElasticsearchClient|NativeQuery|CriteriaQuery|StringQuery)\\b");
    private static final Pattern CACHE_ANNOTATION = Pattern.compile("@Cache(able|Put)\\s*\\(([^)]*)\\)");

    private static Map<String, String> sources() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            return files.filter(f -> f.toString().endsWith(".java"))
                    .collect(Collectors.toMap(f -> MAIN.relativize(f).toString(), TenantScopeGuardTest::read));
        }
    }

    private static String fileName(String path) {
        return Path.of(path).getFileName().toString();
    }

    private static String source(Map<String, String> sources, String fileName) {
        return sources.entrySet().stream().filter(e -> fileName(e.getKey()).equals(fileName))
                .map(Map.Entry::getValue).findFirst().orElseThrow();
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void onlyTheSearchServiceQueriesElasticsearch() throws IOException {
        List<String> users = sources().entrySet().stream()
                .filter(e -> ES_QUERY_API.matcher(e.getValue()).find())
                .map(e -> fileName(e.getKey())).toList();
        assertThat(users).as("classes using an Elasticsearch query API").containsExactly("TaskSearchService.java");
    }

    @Test
    void searchServiceAlwaysAppliesTheCurrentTenant() throws IOException {
        String service = source(sources(), "TaskSearchService.java");
        assertThat(service).contains(".withQuery(inCurrentTenant(").contains("TenantContext.getTenantId()");
        assertThat(service.split("\\.withQuery\\(", -1)).as("one query entry point").hasSize(2);
        assertThat(service).as("callers must not supply the tenant").doesNotContain("String tenantId,");
    }

    @Test
    void searchRepositoryIsOnlyUsedByTheIndexerAndHasNoFinders() throws IOException {
        Map<String, String> sources = sources();
        List<String> users = sources.entrySet().stream()
                .filter(e -> !fileName(e.getKey()).equals("TaskSearchRepository.java"))
                .filter(e -> e.getValue().contains("TaskSearchRepository"))
                .map(e -> fileName(e.getKey())).toList();
        assertThat(users).containsExactly("TaskSearchIndexService.java");
        assertThat(source(sources, "TaskSearchRepository.java"))
                .as("derived finders would be unscoped queries")
                .containsPattern("ElasticsearchRepository<TaskDocument, String>\\s*\\{\\s*}");
    }

    @Test
    void everyCacheEntryIsKeyedByTenant() throws IOException {
        Map<String, String> sources = sources();
        int annotations = 0;
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Matcher m = CACHE_ANNOTATION.matcher(e.getValue());
            while (m.find()) {
                annotations++;
                assertThat(m.group(2)).as("%s: %s", e.getKey(), m.group()).containsPattern("\\bkey\\s*=\\s*CACHE_KEY\\b");
                assertThat(e.getValue()).as("%s's CACHE_KEY", e.getKey()).contains("TaskService).cacheKey(");
            }
        }
        assertThat(annotations).as("the guard must see the task cache").isPositive();
        assertThat(source(sources, "TaskService.java"))
                .containsPattern("cacheKey\\(String owner, Long id\\) \\{\\s*return TenantContext\\.getTenantId\\(\\) \\+");
    }
}
