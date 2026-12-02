package com.example.taskmanager.search;

import org.springframework.data.elasticsearch.NoSuchIndexException;

/** Helpers for tests on the shared Elasticsearch container (TestcontainersConfig.sharedElasticsearch). */
final class SearchTestSupport {

    private SearchTestSupport() {
    }

    /** Starts a test class from an empty tasks index; fine if no test has created it yet. */
    static void clearTasksIndex(TaskSearchRepository repository) {
        try {
            repository.deleteAll();
        } catch (NoSuchIndexException ex) {
            // Nothing indexed yet in this run.
        }
    }
}
