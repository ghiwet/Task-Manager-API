package com.example.taskmanager.search;

import com.example.taskmanager.web.Pages;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tasks")
public class TaskSearchController {

    // Bounds the query's size (threat #31); longer is a 400. ES's max_clause_count bounds the term count.
    static final int MAX_QUERY_LENGTH = 200;

    private final TaskSearchService searchService;

    public TaskSearchController(TaskSearchService searchService) {
        this.searchService = searchService;
    }

    // GET /api/v1/tasks/search?q=milk&completed=false — the caller's tasks (tenant from TenantContext).
    @GetMapping("/search")
    public TaskSearchResponse search(
            @RequestParam(name = "q", required = false) @Size(max = MAX_QUERY_LENGTH) String q,
            @RequestParam(name = "completed", required = false) Boolean completed,
            @PageableDefault(size = 20) Pageable pageable,
            Authentication authentication) {
        return searchService.search(q, completed, authentication.getName(), Pages.bounded(pageable));
    }

    // GET /api/v1/tasks/search/all?q=... — admin search across all owners in the tenant (owner filter
    // dropped; still tenant-scoped).
    @GetMapping("/search/all")
    @PreAuthorize("hasRole('ADMIN')")
    public TaskSearchResponse searchAll(
            @RequestParam(name = "q", required = false) @Size(max = MAX_QUERY_LENGTH) String q,
            @RequestParam(name = "completed", required = false) Boolean completed,
            @PageableDefault(size = 20) Pageable pageable) {
        return searchService.search(q, completed, null, Pages.bounded(pageable));
    }
}
