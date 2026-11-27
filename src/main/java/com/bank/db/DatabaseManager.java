package com.bank.db;

import com.bank.config.AppConfig;
import com.bank.repository.MongoAuditRepository;
import com.bank.repository.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Coordinates dual-database connectivity (SQL Ledger + MongoDB Audit Store).
 */
public class DatabaseManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseManager.class);

    private final SqlConnectionManager sqlManager;
    private final MongoConnectionManager mongoManager;
    private OutboxRepository outboxRepository;
    private MongoAuditRepository mongoAuditRepository;

    public DatabaseManager(AppConfig config) {
        this.sqlManager = new SqlConnectionManager(config);
        this.mongoManager = new MongoConnectionManager(config);
    }

    public DatabaseManager(SqlConnectionManager sqlManager, MongoConnectionManager mongoManager) {
        this.sqlManager = sqlManager;
        this.mongoManager = mongoManager;
    }

    public SqlConnectionManager getSqlManager() {
        return sqlManager;
    }

    public MongoConnectionManager getMongoManager() {
        return mongoManager;
    }

    public synchronized OutboxRepository getOutboxRepository() {
        if (outboxRepository == null && sqlManager != null && sqlManager.getDataSource() != null) {
            outboxRepository = new OutboxRepository(sqlManager.getDataSource());
        }
        return outboxRepository;
    }

    public synchronized MongoAuditRepository getMongoAuditRepository() {
        if (mongoAuditRepository == null && mongoManager != null && mongoManager.getDatabase() != null) {
            try {
                mongoAuditRepository = new MongoAuditRepository(mongoManager.getDatabase());
            } catch (Exception e) {
                logger.warn("Could not initialize MongoAuditRepository: {}", e.getMessage());
            }
        }
        return mongoAuditRepository;
    }

    /**
     * Executes health checks for both databases and returns a map of results.
     */
    public Map<String, HealthCheckResult> checkHealth() {
        Map<String, HealthCheckResult> results = new LinkedHashMap<>();
        results.put("sql", sqlManager.checkHealth());
        results.put("mongo", mongoManager.checkHealth());
        return results;
    }

    /**
     * Returns true if both databases passed health checks.
     */
    public boolean isAllHealthy() {
        Map<String, HealthCheckResult> health = checkHealth();
        return health.values().stream().allMatch(HealthCheckResult::healthy);
    }

    @Override
    public void close() {
        logger.info("Shutting down DatabaseManager resources...");
        try {
            sqlManager.close();
        } catch (Exception e) {
            logger.error("Error closing SQL connection manager: {}", e.getMessage());
        }

        try {
            mongoManager.close();
        } catch (Exception e) {
            logger.error("Error closing MongoDB connection manager: {}", e.getMessage());
        }
    }
}

