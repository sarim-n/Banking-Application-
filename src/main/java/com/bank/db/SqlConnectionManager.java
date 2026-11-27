package com.bank.db;

import com.bank.config.AppConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Manages the SQL Connection Pool (using HikariCP) for the Primary Ledger.
 */
public class SqlConnectionManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(SqlConnectionManager.class);

    private final HikariDataSource dataSource;
    private final String jdbcUrl;
    private final String initError;

    public SqlConnectionManager(AppConfig config) {
        this.jdbcUrl = config.getSqlJdbcUrl();
        HikariDataSource ds = null;
        String err = null;

        try {
            HikariConfig hikariConfig = new HikariConfig();
            hikariConfig.setPoolName("SQL-Primary-Ledger-Pool");
            hikariConfig.setJdbcUrl(config.getSqlJdbcUrl());
            hikariConfig.setUsername(config.getSqlUser());
            hikariConfig.setPassword(config.getSqlPassword());
            hikariConfig.setMaximumPoolSize(config.getSqlMaxPoolSize());
            hikariConfig.setMinimumIdle(config.getSqlMinIdle());
            hikariConfig.setConnectionTimeout(config.getSqlConnectionTimeoutMs());
            hikariConfig.setInitializationFailTimeout(1500);

            // Recommended PostgreSQL HikariCP properties
            hikariConfig.addDataSourceProperty("cachePrepStmts", "true");
            hikariConfig.addDataSourceProperty("prepStmtCacheSize", "250");
            hikariConfig.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");

            ds = new HikariDataSource(hikariConfig);
            logger.info("Initialized SQL Connection Pool for URL: {}", jdbcUrl);
        } catch (Exception e) {
            logger.warn("Could not initialize SQL Connection Pool for URL {}: {}", jdbcUrl, e.getMessage());
            err = e.getMessage();
        }

        this.dataSource = ds;
        this.initError = err;
    }

    public SqlConnectionManager(HikariDataSource customDataSource, String jdbcUrl) {
        this.dataSource = customDataSource;
        this.jdbcUrl = jdbcUrl;
        this.initError = null;
    }

    public Connection getConnection() throws SQLException {
        if (dataSource == null) {
            throw new SQLException("SQL Connection Pool is not initialized: " + (initError != null ? initError : "DataSource is null"));
        }
        return dataSource.getConnection();
    }

    public DataSource getDataSource() {
        return dataSource;
    }

    /**
     * Executes a lightweight health check query (SELECT 1).
     */
    public HealthCheckResult checkHealth() {
        long start = System.currentTimeMillis();

        if (dataSource == null || dataSource.isClosed()) {
            long latency = System.currentTimeMillis() - start;
            return HealthCheckResult.failure(
                    "SQL-Ledger",
                    latency,
                    "SQL pool unavailable: " + (initError != null ? initError : "DataSource is closed/null"),
                    "PoolUnavailableException"
            );
        }

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT 1");
             ResultSet rs = stmt.executeQuery()) {

            if (rs.next()) {
                long latency = System.currentTimeMillis() - start;
                return HealthCheckResult.success("SQL-Ledger", latency, "Connected successfully to " + sanitizeUrl(jdbcUrl));
            } else {
                long latency = System.currentTimeMillis() - start;
                return HealthCheckResult.failure("SQL-Ledger", latency, "Query executed but returned no rows", null);
            }
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            logger.warn("SQL health check failed: {}", e.getMessage());
            return HealthCheckResult.failure("SQL-Ledger", latency, "Connection failed: " + e.getMessage(), e.getClass().getName());
        }
    }

    private String sanitizeUrl(String url) {
        if (url == null) return "unknown";
        int q = url.indexOf('?');
        return q > 0 ? url.substring(0, q) : url;
    }

    @Override
    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            logger.info("Closing SQL Connection Pool");
            dataSource.close();
        }
    }
}
