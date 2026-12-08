package com.example.taskmanager.web;

import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bounds how deep a client can page. The page size is already capped (spring.data.web.pageable.max-page-size),
 * but {@code ?page=} wasn't: a huge page made the database walk and discard millions of rows for OFFSET, and
 * one near Integer.MAX_VALUE overflowed the offset into a 500. Elasticsearch refuses from+size past its
 * 10,000-hit window, which search's fail-open turned into an empty result. One limit for both, as a 400.
 */
public final class Pages {

    /** Elasticsearch's default index.max_result_window. */
    public static final long MAX_WINDOW = 10_000;

    private Pages() {
    }

    public static Pageable bounded(Pageable pageable) {
        if (pageable.isPaged() && pageable.getOffset() + pageable.getPageSize() > MAX_WINDOW) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Page too deep: page * size + size must be at most " + MAX_WINDOW);
        }
        return pageable;
    }
}
