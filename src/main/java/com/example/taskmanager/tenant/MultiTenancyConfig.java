package com.example.taskmanager.tenant;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizers;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.orm.jpa.JpaTransactionManager;

/**
 * Replaces Boot's JPA transaction manager with {@link TenantTransactionManager}, which binds the
 * tenant for RLS at the start of each transaction. Boot's own is conditional on no other being
 * defined, so this one wins; Boot's customizers are still applied.
 */
@Configuration
public class MultiTenancyConfig {

    @Bean
    JpaTransactionManager transactionManager(ObjectProvider<TransactionManagerCustomizers> customizers) {
        TenantTransactionManager transactionManager = new TenantTransactionManager();
        customizers.ifAvailable(c -> c.customize(transactionManager));
        return transactionManager;
    }
}
