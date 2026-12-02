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

import java.util.ArrayList;
import java.util.List;

/**
 * Full-text search over indexed tasks. Matches are highlighted. Search is best-effort: if
 * Elasticsearch is unavailable or the index doesn't exist yet, it returns empty rather than erroring.
 *
 * <p>Elasticsearch has no row-level security, so tenant isolation lives here (threat #29). This class
 * is the only code that queries the index ({@code SearchIsolationGuardTest} enforces that), callers
 * can't pass a tenant, and every query goes through {@link #inCurrentTenant}, which filters on the
 * tenant bound in {@link TenantContext}. With no tenant bound that is the unresolved sentinel, which
 * matches no document, so a missing tenant fails closed instead of searching every tenant.
 */
@Service
public class TaskSearchService {

    private static final Logger log = LoggerFactory.getLogger(TaskSearchService.class);

    private final ElasticsearchOperations operations;

    public TaskSearchService(ElasticsearchOperations operations) {
        this.operations = operations;
    }

    /** Searches the current tenant's tasks; a null owner (admin search) spans every owner in it. */
    public TaskSearchResponse search(String query, Boolean completed, String owner, Pageable pageable) {
        // Exact-match filters use the .keyword sub-field; full-text uses the analyzed text fields.
        List<Query> filters = new ArrayList<>();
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
                .withQuery(inCurrentTenant(boolQuery))
                .withPageable(pageable)
                .withHighlightQuery(new HighlightQuery(highlight, TaskDocument.class))
                .build();

        try {
            SearchHits<TaskDocument> hits = operations.search(nativeQuery, TaskDocument.class);
            List<TaskSearchResult> results = hits.getSearchHits().stream().map(this::toResult).toList();
            return new TaskSearchResponse(results, hits.getTotalHits());
        } catch (Exception ex) {
            log.warn("Search unavailable ({}); returning empty results", ex.getMessage());
            return new TaskSearchResponse(List.of(), 0);
        }
    }

    private static Query inCurrentTenant(Query query) {
        String tenantId = TenantContext.getTenantId();
        Query tenantFilter = TermQuery.of(t -> t.field("tenantId.keyword").value(tenantId))._toQuery();
        return BoolQuery.of(b -> b.must(query).filter(tenantFilter))._toQuery();
    }

    private TaskSearchResult toResult(SearchHit<TaskDocument> hit) {
        TaskDocument doc = hit.getContent();
        List<String> highlights = hit.getHighlightFields().values().stream().flatMap(List::stream).toList();
        return new TaskSearchResult(Long.valueOf(doc.getId()), doc.getTitle(), doc.getDescription(), doc.isCompleted(), doc.getOwner(), highlights);
    }
}
