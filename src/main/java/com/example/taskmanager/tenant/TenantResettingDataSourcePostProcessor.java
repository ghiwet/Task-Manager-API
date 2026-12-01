package com.example.taskmanager.tenant;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Clears {@code app.current_tenant} on every connection borrowed from the application's pool
 * (threat #25). {@link TenantConnectionProvider} already clears it when Hibernate releases a
 * connection, but the pool doesn't reset custom session settings, so that clear is the only thing
 * standing between one unit of work and the next. Resetting on borrow means a connection returned
 * with a tenant still set (a skipped or rolled-back clear, or code that borrowed outside Hibernate)
 * can't hand that tenant to the next borrower. Hibernate then sets the caller's tenant as before.
 */
@Component
public class TenantResettingDataSourcePostProcessor implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof DataSource dataSource && !(bean instanceof TenantResettingDataSource)) {
            return new TenantResettingDataSource(dataSource);
        }
        return bean;
    }

    static final class TenantResettingDataSource extends DelegatingDataSource {

        private static final String RESET = "SELECT set_config('app.current_tenant', '', false)";

        TenantResettingDataSource(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return reset(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return reset(super.getConnection(username, password));
        }

        private static Connection reset(Connection connection) throws SQLException {
            try (PreparedStatement ps = connection.prepareStatement(RESET)) {
                ps.execute();
                return connection;
            } catch (SQLException ex) {
                connection.close();
                throw ex;
            }
        }
    }
}
