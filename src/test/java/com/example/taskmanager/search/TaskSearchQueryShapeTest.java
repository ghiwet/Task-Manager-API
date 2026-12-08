package com.example.taskmanager.search;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import com.example.taskmanager.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Threat #31: the user's text only goes into a multi_match (bool_prefix) query, never into query_string or
 * another query type that parses wildcards, regexes or fuzzy syntax, and every search carries a timeout.
 */
class TaskSearchQueryShapeTest {

    private static final String SYNTAX = "*a* /.*/ title:x~2 OR (b AND c)";

    @Test
    void userTextIsOnlyEverAMultiMatchQueryWithATimeout() {
        ElasticsearchOperations operations = mock(ElasticsearchOperations.class);
        TenantContext.setTenantId("tenant-a");
        try {
            new TaskSearchService(operations).search(SYNTAX, null, "alice", PageRequest.of(0, 10));
        } finally {
            TenantContext.clear();
        }
        var captor = forClass(NativeQuery.class);
        verify(operations).search(captor.capture(), eq(TaskDocument.class));
        NativeQuery query = captor.getValue();

        // Structure, not toString(): a bool whose only scoring clause is the multi_match; filters are exact terms.
        var bool = query.getQuery().bool();
        assertThat(bool.must()).hasSize(1);
        assertThat(bool.should()).isEmpty();
        assertThat(bool.mustNot()).isEmpty();
        Query must = bool.must().getFirst();
        assertThat(must.isMultiMatch()).isTrue();
        assertThat(must.multiMatch().query()).isEqualTo(SYNTAX);
        assertThat(must.multiMatch().type()).isEqualTo(TextQueryType.BoolPrefix);
        assertThat(bool.filter()).isNotEmpty().allMatch(Query::isTerm);
        assertThat(query.getTimeout()).isEqualTo(TaskSearchService.SEARCH_TIMEOUT);
    }
}
