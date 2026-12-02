package com.example.taskmanager.tenant;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EntityTransaction;
import jakarta.persistence.PersistenceException;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// If binding the tenant fails, and even the rollback fails (a dead connection), the transaction must
// still be unbound from the thread and its EntityManager closed, or the worker thread stays poisoned.
class TenantTransactionManagerTest {

    @Test
    void failedTenantBindLeavesNothingBoundToTheThread() {
        EntityManagerFactory emf = mock(EntityManagerFactory.class);
        EntityManager em = mock(EntityManager.class);
        EntityTransaction tx = mock(EntityTransaction.class);
        Session session = mock(Session.class);
        when(emf.createEntityManager()).thenReturn(em);
        when(em.getTransaction()).thenReturn(tx);
        when(em.isOpen()).thenReturn(true);
        when(em.unwrap(Session.class)).thenReturn(session);
        when(tx.isActive()).thenReturn(true);
        doThrow(new PersistenceException("connection lost")).when(session).doWork(any());
        doThrow(new PersistenceException("rollback on dead connection")).when(tx).rollback();

        TenantTransactionManager manager = new TenantTransactionManager();
        manager.setEntityManagerFactory(emf);
        manager.afterPropertiesSet();

        assertThatThrownBy(() -> manager.getTransaction(new DefaultTransactionDefinition()))
                .isInstanceOf(CannotCreateTransactionException.class)
                .satisfies(ex -> assertThat(ex.getCause().getSuppressed()).hasSize(1));
        assertThat(TransactionSynchronizationManager.getResource(emf)).isNull();
        assertThat(TransactionSynchronizationManager.getResourceMap()).isEmpty();
        verify(em).close();
    }
}
