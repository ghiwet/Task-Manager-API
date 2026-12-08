package com.example.taskmanager.search;

import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.MatchAllQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.MultiMatchQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TermQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.example.taskmanager.tenant.TenantContext;
import org.springframework.data.domain.Pageable;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.query.HighlightQuery;
import org.springframework.data.elasticsearch.core.query.highlight.Highlight;
import org.springframework.data.elasticsearch.core.query.highlight.HighlightField;
import org.springframework.data.elasticsearch.core.query.highlight.HighlightParameters;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Full-text search over indexed tasks. Matches are highlighted. Search is best-effort: if
 * Elasticsearch is unavailable or the index doesn't exist yet, it returns empty rather than erroring.
 *
 * <p>Elasticsearch has no row-level security, so tenant isolation lives here (threat #29). This class
 * is the only code that queries the index ({@code TenantScopeGuardTest} enforces that), callers
 * can't pass a tenant, and every query's filters start from {@link #currentTenantFilter}, the tenant
 * bound in {@link TenantContext}. With no tenant bound that is the unresolved sentinel, which
 * matches no document, so a missing tenant fails closed instead of searching every tenant.
 *
 * <p>Threat #31: the user's text only ever goes into a {@code multi_match} (bool_prefix) query, which
 * treats it as plain words. It never reaches {@code query_string}, so wildcards, regexes, fuzzy
 * operators and field names in it are just text. The controller caps its length, and each search has
 * a server-side {@link #SEARCH_TIMEOUT}: past it ES returns the hits collected so far, which this
 * best-effort search accepts (Spring Data doesn't expose {@code timed_out}). The client's socket timeout
 * stays at its default, since the same client also writes the index and a skipped write isn't retried.
 */
@Service
public class TaskSearchService {

    private static final Logger log = LoggerFactory.getLogger(TaskSearchService.class);
    // ES stops collecting hits after this and returns what it has.
    static final Duration SEARCH_TIMEOUT = Duration.ofSeconds(2);

    private final ElasticsearchOperations operations;

    public TaskSearchService(ElasticsearchOperations operations) {
        this.operations = operations;
    }

    /** Searches the current tenant's tasks; a null owner (admin search) spans every owner in it. */
    public TaskSearchResponse search(String query, Boolean completed, String owner, Pageable pageable) {
        // Exact-match filters use the .keyword sub-field; full-text uses the analyzed text fields.
        List<Query> filters = new ArrayList<>(List.of(currentTenantFilter()));
        if (owner != null && !owner.isBlank()) {
            filters.add(TermQuery.of(t -> t.field("owner.keyword").value(owner))._toQuery());
        }
        if (completed != null) {
            filters.add(TermQuery.of(t -> t.field("completed").value(completed))._toQuery());
        }

        // bool_prefix: the last term matches as a prefix, so "task" finds "task1"/"task2" (search-as-you-type).
        Query matcher = (query == null || query.isBlank())
                ? MatchAllQuery.of(m -> m)._toQuery()
                : MultiMatchQuery.of(m -> m.query(query).fields("title", "description").type(TextQueryType.BoolPrefix))._toQuery();

        Query boolQuery = BoolQuery.of(b -> b.must(matcher).filter(filters))._toQuery();

        // encoder=html so ES escapes the task text; only the <em> match tags stay live, safe to render on the client.
        HighlightParameters params = HighlightParameters.builder().withEncoder("html").build();
        Highlight highlight = new Highlight(params, List.of(new HighlightField("title"), new HighlightField("description")));
        NativeQuery nativeQuery = NativeQuery.builder()
                .withQuery(boolQuery)
                .withPageable(pageable)
                .withTimeout(SEARCH_TIMEOUT)
                .withHighlightQuery(new HighlightQuery(highlight, TaskDocument.class))
                .build();

        try {
            SearchHits<TaskDocument> hits = operations.search(nativeQuery, TaskDocument.class);
            List<TaskSearchResult> results = hits.getSearchHits().stream().map(this::toResult).toList();
            return new TaskSearchResponse(results, hits.getTotalHits());
        } catch (Exception ex) {
            // Class only: an Elasticsearch error can echo the query (threat #35).
            log.warn("Search unavailable ({}); returning empty results", ex.getClass().getName());
            return new TaskSearchResponse(List.of(), 0);
        }
    }

    private static Query currentTenantFilter() {
        String tenantId = TenantContext.getTenantId();
        return TermQuery.of(t -> t.field("tenantId.keyword").value(tenantId))._toQuery();
    }

    private TaskSearchResult toResult(SearchHit<TaskDocument> hit) {
        TaskDocument doc = hit.getContent();
        List<String> highlights = hit.getHighlightFields().values().stream().flatMap(List::stream).toList();
        return new TaskSearchResult(Long.valueOf(doc.getId()), doc.getTitle(), doc.getDescription(), doc.isCompleted(), doc.getOwner(), highlights);
    }
}
