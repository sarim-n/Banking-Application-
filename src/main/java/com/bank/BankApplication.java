package com.bank;

import com.bank.config.AppConfig;
import com.bank.db.DatabaseManager;
import com.bank.db.HealthCheckResult;
import com.bank.server.HttpServerManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;

/**
 * Application Entry Point for the Financial Audit & Multi-Channel Notification Engine.
 */
public class BankApplication {

    private static final Logger logger = LoggerFactory.getLogger(BankApplication.class);

    private final AppConfig config;
    private DatabaseManager databaseManager;
    private HttpServerManager serverManager;
    private com.bank.service.OutboxWorker outboxWorker;

    public BankApplication(AppConfig config) {
        this.config = config;
    }

    public void start() throws IOException {
        logger.info("================================================================================");
        logger.info("Starting Financial Audit Engine [Core Java 21 LTS]");
        logger.info("Environment: {}", config.getAppEnv());
        logger.info("Configuration: {}", config.toSafeString());
        logger.info("================================================================================");

        // 1. Initialize Database Manager (SQL + MongoDB)
        logger.info("Connecting to databases...");
        this.databaseManager = new DatabaseManager(config);

        // 2. Perform Startup Health Check
        performStartupHealthCheck();

        // 3. Initialize SQL Schema (Accounts, Transfers & Outbox)
        try {
            com.bank.db.DatabaseSchemaInitializer.initialize(databaseManager.getSqlManager().getDataSource());
        } catch (Exception e) {
            logger.warn("Could not auto-initialize SQL schema: {}", e.getMessage());
        }

        // 4. Start Resilient Outbox Worker for Asynchronous Audit Delivery to MongoDB
        try {
            var outboxRepo = databaseManager.getOutboxRepository();
            var mongoAuditRepo = databaseManager.getMongoAuditRepository();
            if (outboxRepo != null && mongoAuditRepo != null) {
                this.outboxWorker = new com.bank.service.OutboxWorker(outboxRepo, mongoAuditRepo);
                this.outboxWorker.start();
                logger.info("Transactional Outbox Worker started successfully.");
            }
        } catch (Exception e) {
            logger.warn("Could not start Transactional Outbox Worker: {}", e.getMessage());
        }

        // 5. Start Embedded HTTP Server
        logger.info("Initializing HTTP Server on port {}...", config.getServerPort());
        this.serverManager = new HttpServerManager(config, databaseManager);
        this.serverManager.start();

        // 6. Register Shutdown Hook for Graceful Teardown
        Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "shutdown-hook"));

        logger.info("Bank Application successfully initialized and ready for requests.");
        logger.info("Health check endpoint available at: http://{}:{}/health", config.getServerHost(), config.getServerPort());
    }

    public void performStartupHealthCheck() {
        logger.info("Performing startup health check across databases...");
        Map<String, HealthCheckResult> health = databaseManager.checkHealth();

        for (Map.Entry<String, HealthCheckResult> entry : health.entrySet()) {
            HealthCheckResult res = entry.getValue();
            if (res.healthy()) {
                logger.info("  [✓] {} is HEALTHY ({} ms) - {}", res.component(), res.latencyMs(), res.message());
            } else {
                logger.warn("  [✗] {} is UNHEALTHY ({} ms) - {}", res.component(), res.latencyMs(), res.message());
            }
        }
    }

    public void stop() {
        logger.info("Initiating graceful shutdown...");
        if (outboxWorker != null) {
            try {
                outboxWorker.stop();
            } catch (Exception e) {
                logger.error("Error stopping OutboxWorker: {}", e.getMessage());
            }
        }
        if (serverManager != null) {
            try {
                serverManager.stop();
            } catch (Exception e) {
                logger.error("Error stopping HTTP Server: {}", e.getMessage());
            }
        }
        if (databaseManager != null) {
            try {
                databaseManager.close();
            } catch (Exception e) {
                logger.error("Error closing databases: {}", e.getMessage());
            }
        }
        logger.info("Application shutdown complete.");
    }

    public DatabaseManager getDatabaseManager() {
        return databaseManager;
    }

    public HttpServerManager getServerManager() {
        return serverManager;
    }

    public com.bank.service.OutboxWorker getOutboxWorker() {
        return outboxWorker;
    }

    public static void main(String[] args) {
        try {
            AppConfig config = AppConfig.load();
            BankApplication app = new BankApplication(config);
            app.start();
        } catch (Exception e) {
            logger.error("Fatal error during application startup: {}", e.getMessage(), e);
            System.exit(1);
        }
    }
}

