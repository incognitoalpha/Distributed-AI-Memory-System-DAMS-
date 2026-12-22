package com.aimemory.memory.config;

import com.aimemory.shared.domain.TenantContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Configuration to enhance database connectivity with RLS support.
 * Wraps the default DataSource to automatically set the PostgreSQL session 
 * variable 'app.current_tenant_id' whenever a connection is retrieved, 
 * provided a tenant context is set.
 * 
 * @author agent
 * @since 1.0.0
 */
@Configuration
public class DatabaseConfig {

    /** Sentinel tenant used when no tenant context is present; safe to cast to UUID. */
    private static final String NIL_TENANT_ID = "00000000-0000-0000-0000-000000000000";

    @Bean
    @Primary
    public DataSource dataSource(DataSourceProperties properties) {
        DataSource baseDataSource = properties.initializeDataSourceBuilder().build();
        return new TenantAwareDataSource(baseDataSource);
    }

    /**
     * DataSource wrapper that executes 'SET LOCAL app.current_tenant_id' 
     * on every connection retrieval if TenantContext is available.
     */
    private static class TenantAwareDataSource extends DelegatingDataSource {
        
        public TenantAwareDataSource(DataSource delegate) {
            super(delegate);
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection connection = super.getConnection();
            setTenantContext(connection);
            return connection;
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            Connection connection = super.getConnection(username, password);
            setTenantContext(connection);
            return connection;
        }

        private void setTenantContext(Connection connection) throws SQLException {
            String tenantId = TenantContext.isSet()
                    ? TenantContext.getTenantId().toString()
                    : NIL_TENANT_ID;

            // Use set_config with a bound parameter to avoid SQL injection and to keep
            // the value a valid UUID for RLS policies (an empty string fails ::UUID casts).
            // is_local=false sets it for the session so it sticks outside a transaction;
            // it is overwritten on the next getConnection() call.
            try (PreparedStatement stmt = connection.prepareStatement(
                    "SELECT set_config('app.current_tenant_id', ?, false)")) {
                stmt.setString(1, tenantId);
                stmt.execute();
            }
        }
    }
}
