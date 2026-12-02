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
 * Keeps tenant isolation in the few places that enforce it, so new code can't quietly skip it. Scans
 * main sources, so it needs no containers.
 *
 * <ul>
 *   <li>Threat #29: Elasticsearch and the Redis task cache have no row-level security. Only
 *       {@code TaskSearchService} may touch an Elasticsearch API (any package, imported or fully
 *       qualified, so reactive and low-level clients count too), and its filters always start from the
 *       current tenant. The search repository has no finders, and every cache entry is keyed through
 *       {@code TaskService.cacheKey} (tenant first).</li>
 *   <li>Threat #25: the tenant is only ever transaction-scoped ({@code TenantTransactionManager}), so
 *       nothing may set it on a pooled connection's session, where it could outlive the transaction.</li>
 * </ul>
 */
class TenantScopeGuardTest {

    private static final Path MAIN = Path.of("src/main/java");
    // Any Elasticsearch client or Spring Data Elasticsearch API, except the mapping annotations.
    private static final Pattern ES_API = Pattern.compile(
            "\\b(co\\.elastic\\.clients|org\\.elasticsearch|org\\.springframework\\.data\\.elasticsearch\\.(?!annotations\\.))");
    private static final Pattern PUBLIC_METHOD_PARAMS = Pattern.compile("public\\s+[\\w<>\\[\\], ]+\\s+\\w+\\s*\\(([^)]*)\\)");
    private static final Pattern CACHE_ANNOTATION = Pattern.compile("@Cache(able|Put)\\s*\\(([^)]*)\\)");
    private static final Pattern SESSION_SCOPED_TENANT = Pattern.compile(
            "(?is)set_config\\(\\s*'app\\.current_tenant'\\s*,[^;]*?,\\s*false\\s*\\)|\\bSET\\s+(SESSION\\s+)?app\\.current_tenant");

    private static final Pattern ANY_TENANT_SETTING = Pattern.compile(
            "(?is)set_config\\(\\s*'app\\.current_tenant'|\\bSET\\s+(LOCAL\\s+|SESSION\\s+)?app\\.current_tenant");

    private static Map<String, String> sources() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            return files.filter(f -> f.toString().endsWith(".java"))
                    .collect(Collectors.toMap(f -> MAIN.relativize(f).toString(), TenantScopeGuardTest::read));
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String fileName(String path) {
        return Path.of(path).getFileName().toString();
    }

    private static String source(Map<String, String> sources, String fileName) {
        return sources.entrySet().stream().filter(e -> fileName(e.getKey()).equals(fileName))
                .map(Map.Entry::getValue).findFirst().orElseThrow();
    }

    private static List<String> filesMatching(Map<String, String> sources, Pattern pattern) {
        return sources.entrySet().stream().filter(e -> pattern.matcher(e.getValue()).find())
                .map(e -> fileName(e.getKey())).sorted().toList();
    }

    @Test
    void onlyTheSearchServiceAndItsRepositoryTouchElasticsearch() throws IOException {
        assertThat(filesMatching(sources(), ES_API))
                .as("classes using an Elasticsearch API")
                .containsExactly("TaskSearchRepository.java", "TaskSearchService.java");
    }

    @Test
    void searchServiceAlwaysAppliesTheCurrentTenant() throws IOException {
        String service = source(sources(), "TaskSearchService.java");
        assertThat(service).contains("new ArrayList<>(List.of(currentTenantFilter()))")
                .contains("TenantContext.getTenantId()");
        assertThat(service).as("the tenant-first filters reach the executed query")
                .contains("BoolQuery.of(b -> b.must(matcher).filter(filters))")
                .contains(".withQuery(boolQuery)");
        assertThat(service.split("\\.filter\\(filters\\)", -1)).as("the filters are applied once").hasSize(2);
        assertThat(service.split("NativeQuery\\.builder\\(", -1)).as("one query builder").hasSize(2);
        assertThat(service.split("\\.withQuery\\(", -1)).as("one query entry point").hasSize(2);
        Matcher m = PUBLIC_METHOD_PARAMS.matcher(service);
        while (m.find()) {
            assertThat(m.group(1)).as("callers must not supply the tenant: %s", m.group()).doesNotContainIgnoringCase("tenant");
        }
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
                .as("derived finders or @Query methods would be unscoped queries")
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

    @Test
    void nothingSetsTheTenantOnAConnectionSession() throws IOException {
        Map<String, String> sources = sources();
        assertThat(filesMatching(sources, SESSION_SCOPED_TENANT)).as("session-scoped tenant settings").isEmpty();
        assertThat(filesMatching(sources, ANY_TENANT_SETTING))
                .as("only the transaction manager sets the tenant; others use TenantContext.runAs")
                .containsExactly("TenantTransactionManager.java");
        assertThat(source(sources, "TenantTransactionManager.java"))
                .contains("set_config('app.current_tenant', ?, true)");
    }
}
