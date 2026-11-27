package com.bank.server;

import com.bank.config.AppConfig;
import com.bank.db.DatabaseManager;
import com.bank.db.HealthCheckResult;
import com.bank.repository.AccountRepository;
import com.bank.repository.TransferRepository;
import com.bank.service.TransferService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight HTTP server using Core Java SE's built-in HttpServer
 * (com.sun.net.httpserver).
 * Uses Java 21 Virtual Threads (Project Loom) for high-concurrency request
 * handling.
 */
public class HttpServerManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(HttpServerManager.class);

    private final HttpServer server;
    private final ExecutorService executorService;
    private final DatabaseManager databaseManager;
    private final TransferService transferService;
    private final AccountRepository accountRepository;
    private final com.bank.service.AuthService authService;
    private final com.bank.stream.LogStreamManager logStreamManager;
    private final com.bank.service.TimelineService timelineService;
    private final int port;
    private final String host;

    public HttpServerManager(AppConfig config, DatabaseManager databaseManager) throws IOException {
        this(config, databaseManager, createDefaultTransferService(databaseManager),
                createDefaultAccountRepository(databaseManager), createDefaultAuthService(databaseManager));
    }

    public HttpServerManager(
            AppConfig config,
            DatabaseManager databaseManager,
            TransferService transferService,
            AccountRepository accountRepository) throws IOException {
        this(config, databaseManager, transferService, accountRepository, createDefaultAuthService(databaseManager));
    }

    public HttpServerManager(
            AppConfig config,
            DatabaseManager databaseManager,
            TransferService transferService,
            AccountRepository accountRepository,
            com.bank.service.AuthService authService) throws IOException {
        this(config, databaseManager, transferService, accountRepository, authService,
                createDefaultLogStreamManager(databaseManager));
    }

    public HttpServerManager(
            AppConfig config,
            DatabaseManager databaseManager,
            TransferService transferService,
            AccountRepository accountRepository,
            com.bank.service.AuthService authService,
            com.bank.stream.LogStreamManager logStreamManager) throws IOException {
        this.port = config.getServerPort();
        this.host = config.getServerHost();
        this.databaseManager = databaseManager;
        this.transferService = transferService;
        this.accountRepository = accountRepository;
        this.authService = authService;
        this.logStreamManager = logStreamManager;

        TransferRepository txRepo = (databaseManager != null && databaseManager.getSqlManager() != null)
                ? new TransferRepository(databaseManager.getSqlManager().getDataSource())
                : null;
        com.bank.repository.OutboxRepository outboxRepo = (databaseManager != null
                && databaseManager.getSqlManager() != null)
                        ? new com.bank.repository.OutboxRepository(databaseManager.getSqlManager().getDataSource())
                        : null;
        this.timelineService = (txRepo != null && databaseManager != null
                && databaseManager.getMongoAuditRepository() != null)
                        ? new com.bank.service.TimelineService(txRepo, outboxRepo,
                                databaseManager.getMongoAuditRepository())
                        : null;

        InetSocketAddress address = new InetSocketAddress(host, port);
        this.server = HttpServer.create(address, 500);

        // Core Java 21 feature: Virtual Threads for lightweight, massive concurrency
        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executorService);

        registerEndpoints();
    }

    private static TransferService createDefaultTransferService(DatabaseManager databaseManager) {
        if (databaseManager == null || databaseManager.getSqlManager() == null)
            return null;
        DataSource ds = databaseManager.getSqlManager().getDataSource();
        AccountRepository accRepo = new AccountRepository(ds);
        TransferRepository txRepo = new TransferRepository(ds);
        com.bank.repository.OutboxRepository outboxRepo = new com.bank.repository.OutboxRepository(ds);
        return new TransferService(ds, accRepo, txRepo, outboxRepo);
    }

    private static AccountRepository createDefaultAccountRepository(DatabaseManager databaseManager) {
        if (databaseManager == null || databaseManager.getSqlManager() == null)
            return null;
        return new AccountRepository(databaseManager.getSqlManager().getDataSource());
    }

    private static com.bank.service.AuthService createDefaultAuthService(DatabaseManager databaseManager) {
        if (databaseManager != null && databaseManager.getSqlManager() != null
                && databaseManager.getSqlManager().getDataSource() != null) {
            DataSource ds = databaseManager.getSqlManager().getDataSource();
            return new com.bank.service.AuthService(ds, new com.bank.repository.RefreshTokenRepository(ds));
        }
        return null;
    }

    private static com.bank.stream.LogStreamManager createDefaultLogStreamManager(DatabaseManager databaseManager) {
        if (databaseManager != null && databaseManager.getMongoAuditRepository() != null) {
            return new com.bank.stream.LogStreamManager(databaseManager.getMongoAuditRepository());
        }
        return null;
    }

    private void registerEndpoints() {
        // System Health Check
        server.createContext("/health", new HealthHandler(databaseManager));
        logger.info("Registered endpoint: GET /health");

        // Financial Transfers API
        if (transferService != null) {
            server.createContext("/api/transfer", new TransferHandler(transferService,
                    databaseManager != null ? databaseManager.getMongoAuditRepository() : null));
            logger.info("Registered endpoint: POST /api/transfer");
        }

        // Account Management API
        if (accountRepository != null) {
            server.createContext("/api/accounts", new AccountHandler(accountRepository));
            logger.info("Registered endpoint: GET /api/accounts/{id}, POST /api/accounts");
        }

        // Authentication API (Login & Token Rotation)
        if (authService != null) {
            AuthHandler authHandler = new AuthHandler(authService,
                    databaseManager != null ? databaseManager.getMongoAuditRepository() : null);
            server.createContext("/auth/login", authHandler);
            server.createContext("/auth/refresh", authHandler);
            logger.info("Registered endpoints: POST /auth/login, POST /auth/refresh");
        }

        // Live Log Streaming API (SSE)
        if (logStreamManager != null) {
            server.createContext("/api/logs/stream", new LogStreamHandler(logStreamManager));
            logger.info("Registered endpoint: GET /api/logs/stream");
        }

        // Unified Timeline API (combining SQL and MongoDB events)
        if (timelineService != null) {
            server.createContext("/api/timeline", new TimelineHandler(timelineService));
            logger.info("Registered endpoint: GET /api/timeline");
        }
    }

    public void start() {
        server.start();
        logger.info("HTTP Server started on http://{}:{}", host, port);
    }

    public void stop() {
        logger.info("Stopping HTTP Server...");
        if (logStreamManager != null) {
            try {
                logStreamManager.closeAll();
            } catch (Exception e) {
                logger.debug("Error closing log stream manager: {}", e.getMessage());
            }
        }
        server.stop(1); // 1-second grace period
        executorService.shutdown();
        logger.info("HTTP Server stopped.");
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    public com.bank.stream.LogStreamManager getLogStreamManager() {
        return logStreamManager;
    }

    public com.bank.service.TimelineService getTimelineService() {
        return timelineService;
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Handler for /health checks.
     */
    static class HealthHandler implements HttpHandler {

        private final DatabaseManager databaseManager;

        public HealthHandler(DatabaseManager databaseManager) {
            this.databaseManager = databaseManager;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1); // Method Not Allowed
                return;
            }

            Map<String, HealthCheckResult> health = databaseManager.checkHealth();
            boolean allHealthy = health.values().stream().allMatch(HealthCheckResult::healthy);

            int statusCode = allHealthy ? 200 : 503;

            StringBuilder json = new StringBuilder("{");
            json.append("\"status\":\"").append(allHealthy ? "UP" : "DEGRADED").append("\",");
            json.append("\"components\":{");

            boolean first = true;
            for (Map.Entry<String, HealthCheckResult> entry : health.entrySet()) {
                if (!first)
                    json.append(",");
                first = false;
                HealthCheckResult res = entry.getValue();
                json.append("\"").append(entry.getKey()).append("\":{")
                        .append("\"healthy\":").append(res.healthy()).append(",")
                        .append("\"latencyMs\":").append(res.latencyMs()).append(",")
                        .append("\"message\":\"").append(escapeJson(res.message())).append("\"");
                if (res.details() != null) {
                    json.append(",\"details\":\"").append(escapeJson(res.details())).append("\"");
                }
                json.append("}");
            }
            json.append("}}");

            byte[] responseBytes = json.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(statusCode, responseBytes.length);

            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            }
        }

        private String escapeJson(String s) {
            if (s == null)
                return "";
            return s.replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
        }
    }
}
