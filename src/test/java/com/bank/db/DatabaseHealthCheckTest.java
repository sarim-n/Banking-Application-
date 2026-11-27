package com.bank.db;

import com.bank.config.AppConfig;
import com.bank.server.HttpServerManager;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseHealthCheckTest {

    private MongoServer inMemoryMongoServer;
    private String inMemoryMongoUri;

    @BeforeAll
    void setupInMemoryDatabases() {
        inMemoryMongoServer = new MongoServer(new MemoryBackend());
        InetSocketAddress serverAddress = inMemoryMongoServer.bind();
        inMemoryMongoUri = "mongodb://" + serverAddress.getHostString() + ":" + serverAddress.getPort();
    }

    @AfterAll
    void tearDown() {
        if (inMemoryMongoServer != null) {
            inMemoryMongoServer.shutdown();
        }
    }

    @Test
    @DisplayName("SQL Connection Manager connects and reports healthy")
    void testSqlConnectionHealthy() {
        AppConfig testConfig = new AppConfig.Builder()
                .sqlJdbcUrl("jdbc:h2:mem:sql_healthy_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                .sqlUser("sa")
                .sqlPassword("")
                .sqlMaxPoolSize(3)
                .sqlMinIdle(1)
                .sqlConnectionTimeoutMs(2000)
                .build();

        try (SqlConnectionManager sqlManager = new SqlConnectionManager(testConfig)) {
            HealthCheckResult result = sqlManager.checkHealth();
            assertTrue(result.healthy(), "SQL should report healthy");
            assertEquals("SQL-Ledger", result.component());
            assertTrue(result.latencyMs() >= 0);
            assertNotNull(result.message());
        }
    }

    @Test
    @DisplayName("MongoDB Connection Manager connects and reports healthy")
    void testMongoConnectionHealthy() {
        AppConfig testConfig = new AppConfig.Builder()
                .mongoUri(inMemoryMongoUri)
                .mongoDatabase("test_audit_db")
                .mongoConnectTimeoutMs(2000)
                .mongoServerSelectionTimeoutMs(2000)
                .build();

        try (MongoConnectionManager mongoManager = new MongoConnectionManager(testConfig)) {
            HealthCheckResult result = mongoManager.checkHealth();
            assertTrue(result.healthy(), "MongoDB should report healthy");
            assertEquals("MongoDB-AuditStore", result.component());
            assertTrue(result.latencyMs() >= 0);
        }
    }

    @Test
    @DisplayName("DatabaseManager coordinates both SQL and MongoDB health checks")
    void testDatabaseManagerCombinedHealth() {
        AppConfig testConfig = new AppConfig.Builder()
                .sqlJdbcUrl("jdbc:h2:mem:combined_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                .sqlUser("sa")
                .sqlPassword("")
                .sqlMaxPoolSize(3)
                .sqlMinIdle(1)
                .sqlConnectionTimeoutMs(2000)
                .mongoUri(inMemoryMongoUri)
                .mongoDatabase("combined_audit_db")
                .mongoConnectTimeoutMs(2000)
                .mongoServerSelectionTimeoutMs(2000)
                .build();

        try (DatabaseManager dbManager = new DatabaseManager(testConfig)) {
            Map<String, HealthCheckResult> health = dbManager.checkHealth();
            assertEquals(2, health.size());
            assertTrue(health.get("sql").healthy());
            assertTrue(health.get("mongo").healthy());
            assertTrue(dbManager.isAllHealthy());
        }
    }

    @Test
    @DisplayName("SQL health check gracefully catches failure when database is unreachable")
    void testSqlUnreachableFailure() {
        AppConfig testConfig = new AppConfig.Builder()
                .sqlJdbcUrl("jdbc:postgresql://127.0.0.1:54329/nonexistent") // Non-listening port
                .sqlUser("user")
                .sqlPassword("pass")
                .sqlMaxPoolSize(2)
                .sqlMinIdle(1)
                .sqlConnectionTimeoutMs(1000)
                .build();

        try (SqlConnectionManager sqlManager = new SqlConnectionManager(testConfig)) {
            HealthCheckResult result = sqlManager.checkHealth();
            assertFalse(result.healthy(), "Should report unhealthy when database is unreachable");
            assertNotNull(result.message());
        }
    }

    @Test
    @DisplayName("MongoDB health check gracefully catches failure when database is unreachable")
    void testMongoUnreachableFailure() {
        AppConfig testConfig = new AppConfig.Builder()
                .mongoUri("mongodb://127.0.0.1:54328/test")
                .mongoDatabase("nonexistent")
                .mongoConnectTimeoutMs(1000)
                .mongoServerSelectionTimeoutMs(1000)
                .build();

        try (MongoConnectionManager mongoManager = new MongoConnectionManager(testConfig)) {
            HealthCheckResult result = mongoManager.checkHealth();
            assertFalse(result.healthy(), "Should report unhealthy when MongoDB is unreachable");
            assertNotNull(result.message());
        }
    }

    @Test
    @DisplayName("HTTP /health endpoint returns 200 and healthy JSON when databases are up")
    void testHttpHealthEndpoint() throws IOException, InterruptedException {
        AppConfig testConfig = new AppConfig.Builder()
                .serverPort(0) // Random available ephemeral port
                .serverHost("127.0.0.1")
                .sqlJdbcUrl("jdbc:h2:mem:http_test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
                .sqlUser("sa")
                .sqlPassword("")
                .sqlMaxPoolSize(3)
                .sqlMinIdle(1)
                .sqlConnectionTimeoutMs(2000)
                .mongoUri(inMemoryMongoUri)
                .mongoDatabase("http_audit_db")
                .mongoConnectTimeoutMs(2000)
                .mongoServerSelectionTimeoutMs(2000)
                .build();

        try (DatabaseManager dbManager = new DatabaseManager(testConfig);
             HttpServerManager server = new HttpServerManager(testConfig, dbManager)) {

            server.start();
            int boundPort = server.getPort();

            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + boundPort + "/health"))
                    .GET()
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"UP\""));
            assertTrue(response.body().contains("\"sql\""));
            assertTrue(response.body().contains("\"mongo\""));
        }
    }
}
