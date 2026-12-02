package com.example.taskmanager.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

// Declared queries get a transaction too, so the tenant is bound (TenantTransactionManager).
@Transactional(readOnly = true)
public interface OutboxRepository extends JpaRepository<OutboxEvent, UUID> {

    /**
     * Claims a batch of unpublished rows (oldest first) through the owner-run {@code outbox_claim_batch}
     * (V14): app_rls can't read the outbox directly. FOR UPDATE SKIP LOCKED inside it lets several
     * instances relay concurrently without publishing a row twice. Must be called within a transaction.
     */
    @Transactional
    @Query(value = "SELECT * FROM outbox_claim_batch(:limit)", nativeQuery = true)
    List<OutboxEvent> claimUnpublishedBatch(@Param("limit") int limit);

    @Transactional
    @Query(value = "SELECT outbox_mark_published(:id)", nativeQuery = true)
    boolean markPublished(@Param("id") UUID id);

    // Deletes published rows past the retention fixed in the function (72h).
    @Transactional
    @Query(value = "SELECT outbox_prune_published()", nativeQuery = true)
    int prunePublished();
}
