package com.bank.server;

import com.bank.config.AppConfig;
import com.bank.db.DatabaseManager;
import com.bank.db.DatabaseSchemaInitializer;
import com.bank.model.Account;
import com.bank.repository.AccountRepository;
import com.bank.repository.TransferRepository;
import com.bank.service.TransferService;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransferApiTest {

    private MongoServer inMemoryMongoServer;
    private InetSocketAddress mongoAddr;
    private String mongoUri;
    private DatabaseManager databaseManager;
    private HttpServerManager serverManager;
    private AccountRepository accountRepository;
    private TransferService transferService;
    private HttpClient httpClient;
    private int boundPort;

    @BeforeAll
    void setupServer() throws IOException, SQLException {
        inMemoryMongoServer = new MongoServer(new MemoryBackend());
        mongoAddr = inMemoryMongoServer.bind();
        mongoUri = "mongodb://" + mongoAddr.getHostString() + ":" + mongoAddr.getPort();

        String dbName = "mem:api_test_" + UUID.randomUUID().toString().replace("-", "");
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
                .mongoDatabase("api_audit_db")
                .mongoConnectTimeoutMs(2000)
                .mongoServerSelectionTimeoutMs(2000)
                .build();

        databaseManager = new DatabaseManager(config);
        DatabaseSchemaInitializer.initialize(databaseManager.getSqlManager().getDataSource());

        accountRepository = new AccountRepository(databaseManager.getSqlManager().getDataSource());
        TransferRepository transferRepository = new TransferRepository(databaseManager.getSqlManager().getDataSource());
        transferService = new TransferService(databaseManager.getSqlManager().getDataSource(), accountRepository, transferRepository);

        serverManager = new HttpServerManager(config, databaseManager, transferService, accountRepository);
        serverManager.start();

        boundPort = serverManager.getPort();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    void tearDown() {
        if (serverManager != null) serverManager.stop();
        if (databaseManager != null) databaseManager.close();
        if (inMemoryMongoServer != null) inMemoryMongoServer.shutdown();
    }

    @Test
    @DisplayName("POST /api/transfer successfully executes transfer and returns 200 OK")
    void testSuccessfulHttpTransfer() throws IOException, InterruptedException, SQLException {
        accountRepository.createAccount("alice", new BigDecimal("200.00"));
        accountRepository.createAccount("bob", new BigDecimal("100.00"));

        String payload = """
                {
                    "sourceAccountId": "alice",
                    "destinationAccountId": "bob",
                    "amount": 75.50
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"success\":true"));
        assertTrue(response.body().contains("\"status\":\"COMPLETED\""));
        assertTrue(response.body().contains("\"sourceBalance\":124.50"));
        assertTrue(response.body().contains("\"destinationBalance\":175.50"));
        assertTrue(response.body().contains("\"transferId\""));
    }

    @Test
    @DisplayName("POST /api/transfer returns 400 Bad Request when balance is insufficient")
    void testHttpTransferInsufficientFunds() throws IOException, InterruptedException, SQLException {
        accountRepository.createAccount("charlie", new BigDecimal("25.00"));
        accountRepository.createAccount("david", new BigDecimal("10.00"));

        String payload = """
                {
                    "sourceAccountId": "charlie",
                    "destinationAccountId": "david",
                    "amount": 50.00
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("\"error\":\"INSUFFICIENT_FUNDS\""));
        assertTrue(response.body().contains("insufficient funds"));
    }

    @Test
    @DisplayName("POST /api/transfer returns 404 Not Found when account does not exist")
    void testHttpTransferMissingAccount() throws IOException, InterruptedException, SQLException {
        accountRepository.createAccount("emma", new BigDecimal("100.00"));

        String payload = """
                {
                    "sourceAccountId": "emma",
                    "destinationAccountId": "ghost-account",
                    "amount": 10.00
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode());
        assertTrue(response.body().contains("\"error\":\"ACCOUNT_NOT_FOUND\""));
    }

    @Test
    @DisplayName("POST /api/transfer returns 400 Bad Request for validation error (negative amount)")
    void testHttpTransferNegativeAmount() throws IOException, InterruptedException {
        String payload = """
                {
                    "sourceAccountId": "alice",
                    "destinationAccountId": "bob",
                    "amount": -20.00
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("\"error\":\"VALIDATION_ERROR\""));
    }

    @Test
    @DisplayName("POST /api/transfer returns 400 Bad Request for malformed JSON")
    void testHttpTransferMalformedJson() throws IOException, InterruptedException {
        String payload = "{ broken json: 123 ";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("\"error\":\"INVALID_JSON\""));
    }

    @Test
    @DisplayName("GET /api/transfer returns 405 Method Not Allowed")
    void testHttpTransferMethodNotAllowed() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
        assertTrue(response.body().contains("\"error\":\"METHOD_NOT_ALLOWED\""));
    }

    @Test
    @DisplayName("Concurrent HTTP transfers against POST /api/transfer correctly protect against overdrafts")
    void testConcurrentHttpTransfers() throws Exception {
        accountRepository.createAccount("concurrent-sender", new BigDecimal("50.00"));
        accountRepository.createAccount("concurrent-receiver", new BigDecimal("0.00"));

        int totalRequests = 15;
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(totalRequests);
        java.util.concurrent.CountDownLatch readyLatch = new java.util.concurrent.CountDownLatch(totalRequests);
        java.util.concurrent.CountDownLatch startLatch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch doneLatch = new java.util.concurrent.CountDownLatch(totalRequests);

        java.util.concurrent.atomic.AtomicInteger status200 = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger status400 = new java.util.concurrent.atomic.AtomicInteger(0);

        String payload = """
                {
                    "sourceAccountId": "concurrent-sender",
                    "destinationAccountId": "concurrent-receiver",
                    "amount": 10.00
                }
                """;

        for (int i = 0; i < totalRequests; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(payload))
                            .build();

                    HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() == 200) {
                        status200.incrementAndGet();
                    } else if (resp.statusCode() == 400 && resp.body().contains("INSUFFICIENT_FUNDS")) {
                        status400.incrementAndGet();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertTrue(readyLatch.await(10, java.util.concurrent.TimeUnit.SECONDS));
        startLatch.countDown(); // Simultaneous trigger
        assertTrue(doneLatch.await(30, java.util.concurrent.TimeUnit.SECONDS));
        executor.shutdown();

        // 5 transfers of $10 exhaust $50, remaining 10 must fail
        assertEquals(5, status200.get(), "Exactly 5 transfers should succeed");
        assertEquals(10, status400.get(), "Exactly 10 transfers should fail with 400 INSUFFICIENT_FUNDS");

        Account sender = accountRepository.findById("concurrent-sender").orElseThrow();
        Account receiver = accountRepository.findById("concurrent-receiver").orElseThrow();

        assertEquals(new BigDecimal("0.00"), sender.balance());
        assertEquals(new BigDecimal("50.00"), receiver.balance());
    }

    @Test
    @DisplayName("HTTP POST /api/transfer with Authorization header and sensitive payload persists sanitized audit log")
    void testHttpTransferWithSensitiveHeadersAndPayloadIsSanitized() throws Exception {
        accountRepository.createAccount("audit-sender", new BigDecimal("100.00"));
        accountRepository.createAccount("audit-receiver", new BigDecimal("50.00"));

        String payload = """
                {
                    "sourceAccountId": "audit-sender",
                    "destinationAccountId": "audit-receiver",
                    "amount": 20.00,
                    "password": "myTransferPassword123"
                }
                """;

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer topSecretJwtToken.1234567890.abcdef")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());

        // Check MongoDB request audit logs
        var mongoRepo = databaseManager.getMongoAuditRepository();
        assertNotNull(mongoRepo);
        var requestLogs = mongoRepo.findRequestLogs();
        assertFalse(requestLogs.isEmpty());

        // Find the log for this transfer
        org.bson.Document matchingLog = null;
        for (org.bson.Document log : requestLogs) {
            if (log.getString("body") != null && log.getString("body").contains("audit-sender")) {
                matchingLog = log;
                break;
            }
        }

        assertNotNull(matchingLog, "Expected a matching sanitized request log in MongoDB");
        String logJson = matchingLog.toJson();

        // 1. Authorization header must NEVER be persisted
        org.bson.Document headersDoc = (org.bson.Document) matchingLog.get("headers");
        assertNotNull(headersDoc);
        assertFalse(headersDoc.containsKey("Authorization"));
        assertFalse(headersDoc.containsKey("authorization"));
        assertFalse(logJson.contains("topSecretJwtToken.1234567890.abcdef"));

        // 2. Sensitive fields in payload must be redacted
        assertFalse(logJson.contains("myTransferPassword123"));
        assertTrue(logJson.contains("[REDACTED]"));
    }

    @Test
    @DisplayName("HTTP POST /api/transfer succeeds with 200 OK during MongoDB outage due to SQL outbox guarantee")
    void testHttpTransferSucceedsDuringMongoOutage() throws Exception {
        accountRepository.createAccount("mongo-outage-sender", new BigDecimal("100.00"));
        accountRepository.createAccount("mongo-outage-receiver", new BigDecimal("50.00"));

        try {
            // Shut down MongoDB
            inMemoryMongoServer.shutdownNow();

            String payload = """
                    {
                        "sourceAccountId": "mongo-outage-sender",
                        "destinationAccountId": "mongo-outage-receiver",
                        "amount": 25.00
                    }
                    """;

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + boundPort + "/api/transfer"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

            // Returns HTTP 200 OK because the ledger state and durable SQL outbox committed
            assertEquals(200, resp.statusCode());
            assertTrue(resp.body().contains("\"success\":true"));

            // Verify balances were updated accurately
            assertEquals(new BigDecimal("75.00"), accountRepository.findById("mongo-outage-sender").orElseThrow().balance());
            assertEquals(new BigDecimal("75.00"), accountRepository.findById("mongo-outage-receiver").orElseThrow().balance());

            // Verify outbox event exists in SQL with status PENDING
            var outboxRepo = new com.bank.repository.OutboxRepository(databaseManager.getSqlManager().getDataSource());
            assertTrue(outboxRepo.countByStatus("PENDING") >= 1);
        } finally {
            // Restore MongoDB so any subsequent operations or teardown succeed
            inMemoryMongoServer = new MongoServer(new MemoryBackend());
            inMemoryMongoServer.bind(mongoAddr);
        }
    }
}

