package com.example.taskmanager.tenant;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityTransaction;
import org.hibernate.Session;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.PreparedStatement;

/**
 * Binds the request's tenant ({@link TenantContext}) to {@code app.current_tenant} at the start of
 * every transaction, transaction-scoped ({@code set_config(..., true)}), so PostgreSQL itself drops
 * it at commit or rollback (threat #25). Nothing sets the tenant on the pooled connection's session,
 * so there is nothing for the pool to leak and no clean-up step to forget. JdbcTemplate code inside
 * the transaction shares its connection and sees the same tenant.
 *
 * <p>Statements outside a transaction run with no tenant, which RLS default-denies, so repositories
 * are {@code @Transactional(readOnly = true)} by default.
 */
public class TenantTransactionManager extends JpaTransactionManager {

    private static final String BIND_TENANT = "SELECT set_config('app.current_tenant', ?, true)";

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        super.doBegin(transaction, definition);
        EntityManagerHolder holder = (EntityManagerHolder)
                TransactionSynchronizationManager.getResource(obtainEntityManagerFactory());
        EntityManager entityManager = holder.getEntityManager();
        try {
            entityManager.unwrap(Session.class).doWork(connection -> {
                try (PreparedStatement ps = connection.prepareStatement(BIND_TENANT)) {
                    ps.setString(1, TenantContext.getTenantId());
                    ps.execute();
                }
            });
        } catch (RuntimeException ex) {
            // Never hand out a transaction that runs without its tenant.
            abandon(transaction, entityManager, ex);
            throw new CannotCreateTransactionException("Could not bind the tenant to the transaction", ex);
        }
    }

    // Spring doesn't clean up after a failed doBegin, so unbind and close here even if rollback fails.
    private void abandon(Object transaction, EntityManager entityManager, RuntimeException cause) {
        try {
            EntityTransaction tx = entityManager.getTransaction();
            if (tx.isActive()) {
                tx.rollback();
            }
        } catch (RuntimeException rollbackFailure) {
            cause.addSuppressed(rollbackFailure);
        } finally {
            doCleanupAfterCompletion(transaction);
        }
    }
}
