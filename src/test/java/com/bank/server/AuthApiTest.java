package com.bank.server;

import com.bank.config.AppConfig;
import com.bank.db.DatabaseManager;
import com.bank.db.DatabaseSchemaInitializer;
import com.bank.model.Account;
import com.bank.model.AuthResponse;
import com.bank.model.ErrorResponse;
import com.bank.model.RefreshTokenRecord;
import com.bank.repository.AccountRepository;
import com.bank.repository.RefreshTokenRepository;
import com.bank.repository.TransferRepository;
import com.bank.service.AuthService;
import com.bank.service.TransferService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.bson.Document;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthApiTest {

    private MongoServer inMemoryMongoServer;
    private InetSocketAddress mongoAddr;
    private String mongoUri;
    private DatabaseManager databaseManager;
    private HttpServerManager serverManager;
    private AuthService authService;
    private RefreshTokenRepository tokenRepository;
    private HttpClient httpClient;
    private ObjectMapper objectMapper;
    private int boundPort;

    @BeforeAll
    void setupServer() throws IOException, SQLException {
        inMemoryMongoServer = new MongoServer(new MemoryBackend());
        mongoAddr = inMemoryMongoServer.bind();
        mongoUri = "mongodb://" + mongoAddr.getHostString() + ":" + mongoAddr.getPort();

        String dbName = "mem:auth_api_test_" + UUID.randomUUID().toString().replace("-", "");
        AppConfig config = new AppConfig.Builder()
                .serverPort(0) // dynamic free port
                .serverHost("127.0.0.1")
                .sqlJdbcUrl("jdbc:h2:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DEFAULT_LOCK_TIMEOUT=15000")
                .sqlUser("sa")
                .sqlPassword("")
                .sqlMaxPoolSize(30)
                .sqlMinIdle(5)
                .sqlConnectionTimeoutMs(5000)
                .mongoUri(mongoUri)
                .mongoDatabase("auth_audit_db")
                .mongoConnectTimeoutMs(2000)
                .mongoServerSelectionTimeoutMs(2000)
                .build();

        databaseManager = new DatabaseManager(config);
        DatabaseSchemaInitializer.initialize(databaseManager.getSqlManager().getDataSource());

        tokenRepository = new RefreshTokenRepository(databaseManager.getSqlManager().getDataSource());
        authService = new AuthService(databaseManager.getSqlManager().getDataSource(), tokenRepository);

        AccountRepository accountRepo = new AccountRepository(databaseManager.getSqlManager().getDataSource());
        TransferRepository transferRepo = new TransferRepository(databaseManager.getSqlManager().getDataSource());
        TransferService transferService = new TransferService(databaseManager.getSqlManager().getDataSource(), accountRepo, transferRepo);

        serverManager = new HttpServerManager(config, databaseManager, transferService, accountRepo, authService);
        serverManager.start();

        boundPort = serverManager.getPort();
        httpClient = HttpClient.newHttpClient();
        objectMapper = new ObjectMapper();
    }

    @AfterAll
    void tearDown() {
        if (serverManager != null) serverManager.stop();
        if (databaseManager != null) databaseManager.close();
        if (inMemoryMongoServer != null) inMemoryMongoServer.shutdown();
    }

    @Test
    @DisplayName("POST /auth/login returns 200 OK and valid tokens for new and returning users")
    void testHttpLoginSuccess() throws Exception {
        String payload = """
                {
                    "username": "api_user_1",
                    "password": "Password123!"
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        AuthResponse auth = objectMapper.readValue(response.body(), AuthResponse.class);
        assertTrue(auth.success());
        assertNotNull(auth.accessToken());
        assertNotNull(auth.refreshToken());
        assertNotNull(auth.userId());
        assertEquals("Bearer", auth.tokenType());
    }

    @Test
    @DisplayName("POST /auth/login returns 401 Unauthorized for invalid password")
    void testHttpLoginInvalidCredentials() throws Exception {
        // Register user
        testHttpLoginSuccess();

        // Attempt login with wrong password
        String badPayload = """
                {
                    "username": "api_user_1",
                    "password": "WrongPassword999!"
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(badPayload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
        ErrorResponse err = objectMapper.readValue(response.body(), ErrorResponse.class);
        assertFalse(err.success());
        assertEquals("UNAUTHORIZED", err.error());
    }

    @Test
    @DisplayName("POST /auth/login returns 400 Bad Request for blank username")
    void testHttpLoginBlankUsername() throws Exception {
        String badPayload = """
                {
                    "username": "   ",
                    "password": "ValidPassword123!"
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(badPayload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(400, response.statusCode());
    }

    @Test
    @DisplayName("POST /auth/refresh successfully rotates refresh token and returns 200 OK")
    void testHttpRefreshSuccess() throws Exception {
        // 1. Login
        String loginPayload = """
                {
                    "username": "rotation_user",
                    "password": "SecretPassword123!"
                }
                """;
        HttpRequest loginReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(loginPayload))
                .build();
        HttpResponse<String> loginRes = httpClient.send(loginReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, loginRes.statusCode());
        AuthResponse loginAuth = objectMapper.readValue(loginRes.body(), AuthResponse.class);
        String tokenA = loginAuth.refreshToken();

        // 2. Refresh
        String refreshPayload = "{\"refreshToken\":\"" + tokenA + "\"}";
        HttpRequest refreshReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/refresh"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(refreshPayload))
                .build();
        HttpResponse<String> refreshRes = httpClient.send(refreshReq, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, refreshRes.statusCode());
        AuthResponse refreshAuth = objectMapper.readValue(refreshRes.body(), AuthResponse.class);
        assertTrue(refreshAuth.success());
        assertNotNull(refreshAuth.refreshToken());
        assertNotEquals(tokenA, refreshAuth.refreshToken());
    }

    @Test
    @DisplayName("Assessment Test: Token Replay Detection returns 401 and revokes all user sessions")
    void testHttpReplayDetectionAndSessionRevocation() throws Exception {
        // 1. Login -> receive Token A
        String loginPayload = """
                {
                    "username": "victim_user",
                    "password": "Password123!"
                }
                """;
        HttpRequest loginReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(loginPayload))
                .build();
        HttpResponse<String> loginRes = httpClient.send(loginReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, loginRes.statusCode());
        AuthResponse loginAuth = objectMapper.readValue(loginRes.body(), AuthResponse.class);
        String tokenA = loginAuth.refreshToken();
        String userId = loginAuth.userId();

        // 2. Legitimate Refresh with Token A -> receive Token B
        String refreshPayload1 = "{\"refreshToken\":\"" + tokenA + "\"}";
        HttpRequest refreshReq1 = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/refresh"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(refreshPayload1))
                .build();
        HttpResponse<String> refreshRes1 = httpClient.send(refreshReq1, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, refreshRes1.statusCode());
        AuthResponse refreshAuth1 = objectMapper.readValue(refreshRes1.body(), AuthResponse.class);
        String tokenB = refreshAuth1.refreshToken();

        // 3. Attacker replays Token A!
        String replayPayload = "{\"refreshToken\":\"" + tokenA + "\"}";
        HttpRequest replayReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/refresh"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(replayPayload))
                .build();
        HttpResponse<String> replayRes = httpClient.send(replayReq, HttpResponse.BodyHandlers.ofString());

        // Replay must be rejected with HTTP 401 Unauthorized
        assertEquals(401, replayRes.statusCode());
        ErrorResponse replayErr = objectMapper.readValue(replayRes.body(), ErrorResponse.class);
        assertFalse(replayErr.success());
        assertEquals("UNAUTHORIZED", replayErr.error());
        assertTrue(replayErr.message().toLowerCase().contains("reuse") || replayErr.message().toLowerCase().contains("replay"));

        // 4. Verify all active sessions/tokens for user are revoked
        long activeTokens = tokenRepository.countActiveTokensForUser(userId);
        assertEquals(0, activeTokens, "All tokens for the user must be revoked upon replay detection");

        // 5. Legitimate client tries to refresh using Token B -> MUST FAIL with 401 Unauthorized
        String refreshPayload2 = "{\"refreshToken\":\"" + tokenB + "\"}";
        HttpRequest refreshReq2 = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/refresh"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(refreshPayload2))
                .build();
        HttpResponse<String> refreshRes2 = httpClient.send(refreshReq2, HttpResponse.BodyHandlers.ofString());

        assertEquals(401, refreshRes2.statusCode());
        ErrorResponse revokedErr = objectMapper.readValue(refreshRes2.body(), ErrorResponse.class);
        assertFalse(revokedErr.success());
        assertEquals("UNAUTHORIZED", revokedErr.error());
    }

    @Test
    @DisplayName("Concurrent HTTP Refresh: Race condition on same token allows only 1 success and catches replay")
    void testHttpConcurrentRefreshRaceCondition() throws Exception {
        // Login -> Token A
        String loginPayload = """
                {
                    "username": "concurrent_api_user",
                    "password": "Password123!"
                }
                """;
        HttpRequest loginReq = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(loginPayload))
                .build();
        HttpResponse<String> loginRes = httpClient.send(loginReq, HttpResponse.BodyHandlers.ofString());
        AuthResponse loginAuth = objectMapper.readValue(loginRes.body(), AuthResponse.class);
        String tokenA = loginAuth.refreshToken();

        int numRequests = 2;
        ExecutorService executor = Executors.newFixedThreadPool(numRequests);
        CountDownLatch readyLatch = new CountDownLatch(numRequests);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numRequests);

        AtomicInteger status200 = new AtomicInteger(0);
        AtomicInteger status401 = new AtomicInteger(0);

        for (int i = 0; i < numRequests; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/refresh"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"refreshToken\":\"" + tokenA + "\"}"))
                            .build();
                    HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                    if (res.statusCode() == 200) {
                        status200.incrementAndGet();
                    } else if (res.statusCode() == 401) {
                        status401.incrementAndGet();
                    }
                } catch (Exception ignore) {
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await(5, TimeUnit.SECONDS);
        startLatch.countDown();
        assertTrue(doneLatch.await(10, TimeUnit.SECONDS));
        executor.shutdown();

        assertEquals(1, status200.get(), "Exactly one concurrent HTTP request can succeed");
        assertEquals(1, status401.get(), "The other concurrent request must receive 401 Unauthorized");
    }

    @Test
    @DisplayName("Security & Sanitization: Auth credentials and tokens are sanitized in audit logs")
    void testAuthLogsAndAuditSanitization() throws Exception {
        String testUser = "audit_sanitize_user";
        String testSecretPassword = "MyTopSecretPassword999!";

        String payload = "{\"username\":\"" + testUser + "\",\"password\":\"" + testSecretPassword + "\"}";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/auth/login"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer top-secret-admin-token")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode());

        // Check MongoDB request audit collection
        var mongoAudit = databaseManager.getMongoAuditRepository();
        assertNotNull(mongoAudit);

        List<Document> audits = mongoAudit.findRequestLogs();
        assertFalse(audits.isEmpty());

        Document loginAudit = null;
        for (Document doc : audits) {
            String path = doc.getString("path");
            if (path != null && path.endsWith("/login")) {
                loginAudit = doc;
                break;
            }
        }

        assertNotNull(loginAudit, "Audit record for login must exist in MongoDB");

        // 1. Plain text secret password must NOT appear anywhere in the audit record
        String auditString = loginAudit.toJson();
        assertFalse(auditString.contains(testSecretPassword), "Raw password must NEVER appear in audit logs");

        // 2. Authorization header must NOT be logged
        Document headers = loginAudit.get("headers", Document.class);
        if (headers != null) {
            assertNull(headers.get("Authorization"), "Authorization headers must be dropped");
            assertNull(headers.get("authorization"), "Authorization headers must be dropped");
        }
    }
}