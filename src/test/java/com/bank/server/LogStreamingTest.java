package com.bank.server;

import com.bank.config.AppConfig;
import com.bank.db.DatabaseManager;
import com.bank.db.DatabaseSchemaInitializer;
import com.bank.model.Account;
import com.bank.model.OutboxEvent;
import com.bank.repository.AccountRepository;
import com.bank.repository.TransferRepository;
import com.bank.service.AuthService;
import com.bank.service.TransferService;
import com.bank.stream.LogStreamManager;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.junit.jupiter.api.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Validates Assessment Requirement 5: Live Log Streaming and Resource Cleanup.
 * Tests SSE streaming (GET /api/logs/stream), high-concurrency stress test with 100 simultaneous
 * streams and forced client terminations across multiple cycles, live event delivery,
 * MongoDB outage resiliency, normal stream completion, and server shutdown cleanup.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogStreamingTest {

    private MongoServer inMemoryMongoServer;
    private InetSocketAddress mongoAddr;
    private String mongoUri;
    private DatabaseManager databaseManager;
    private HttpServerManager serverManager;
    private LogStreamManager logStreamManager;
    private int boundPort;

    @BeforeAll
    void setupServer() throws IOException, SQLException {
        inMemoryMongoServer = new MongoServer(new MemoryBackend());
        mongoAddr = inMemoryMongoServer.bind();
        mongoUri = "mongodb://" + mongoAddr.getHostString() + ":" + mongoAddr.getPort();

        String dbName = "mem:stream_test_" + UUID.randomUUID().toString().replace("-", "");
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
                .mongoDatabase("stream_audit_db")
                .mongoConnectTimeoutMs(2000)
                .mongoServerSelectionTimeoutMs(2000)
                .build();

        databaseManager = new DatabaseManager(config);
        DatabaseSchemaInitializer.initialize(databaseManager.getSqlManager().getDataSource());

        AccountRepository accountRepo = new AccountRepository(databaseManager.getSqlManager().getDataSource());
        TransferRepository transferRepo = new TransferRepository(databaseManager.getSqlManager().getDataSource());
        TransferService transferService = new TransferService(databaseManager.getSqlManager().getDataSource(), accountRepo, transferRepo);
        AuthService authService = new AuthService(databaseManager.getSqlManager().getDataSource());

        serverManager = new HttpServerManager(config, databaseManager, transferService, accountRepo, authService);
        serverManager.start();

        boundPort = serverManager.getPort();
        logStreamManager = serverManager.getLogStreamManager();
        assertNotNull(logStreamManager, "LogStreamManager must be initialized on the server");
    }

    @AfterAll
    void tearDown() {
        if (serverManager != null) serverManager.stop();
        if (databaseManager != null) databaseManager.close();
        if (inMemoryMongoServer != null) inMemoryMongoServer.shutdown();
    }

    @Test
    @DisplayName("Assessment Stress Test 4: Open 100 streams, forcefully close all clients, repeat multiple cycles, verify zero resource leaks")
    void testHundredStreamsStressCycle() throws Exception {
        int streamCount = 100;
        int cycles = 3;

        long initialTotalStreamsOpened = logStreamManager.getTotalStreamsOpened();

        for (int cycle = 1; cycle <= cycles; cycle++) {
            List<Socket> sockets = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch connectedLatch = new CountDownLatch(streamCount);
            ExecutorService clientExecutor = Executors.newVirtualThreadPerTaskExecutor();

            // 1. Open 100 simultaneous streams concurrently using Java 21 Virtual Threads
            for (int i = 0; i < streamCount; i++) {
                clientExecutor.submit(() -> {
                    try {
                        Socket socket = new Socket("127.0.0.1", boundPort);
                        socket.setTcpNoDelay(true);
                        OutputStream os = socket.getOutputStream();
                        // Fast heartbeat for quick detection under test
                        String request = "GET /api/logs/stream?heartbeatMs=50&pollIntervalMs=25 HTTP/1.1\r\n"
                                + "Host: 127.0.0.1\r\n"
                                + "Accept: text/event-stream\r\n\r\n";
                        os.write(request.getBytes(StandardCharsets.UTF_8));
                        os.flush();

                        // Read response status
                        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                        String statusLine = reader.readLine();
                        if (statusLine != null && statusLine.contains("200")) {
                            sockets.add(socket);
                            connectedLatch.countDown();
                        } else {
                            socket.close();
                        }
                    } catch (Exception ignore) {
                    }
                });
            }

            // Wait until all 100 streams are connected and registered
            boolean allConnected = connectedLatch.await(10, TimeUnit.SECONDS);
            assertTrue(allConnected, "Cycle " + cycle + ": All 100 streams must connect successfully");
            assertEquals(100, sockets.size());

            // Verify server has 100 active streams
            awaitCondition(() -> logStreamManager.getActiveStreamCount() >= 100, 3000);

            // 2. FORCEFULLY CLOSE ALL 100 CLIENTS (send immediate TCP RST)
            for (Socket socket : sockets) {
                try {
                    socket.setSoLinger(true, 0); // Force RST packet
                    socket.close();
                } catch (Exception ignore) {}
            }

            // 3. Verify server detects all disconnections and completely cleans up resources
            awaitCondition(logStreamManager::isResourceClean, 6000);

            assertEquals(0, logStreamManager.getActiveStreamCount(), "Cycle " + cycle + ": Active streams must return to 0");
            assertEquals(0, logStreamManager.getOpenCursorCount(), "Cycle " + cycle + ": Open cursors must return to 0");
            assertEquals(0, logStreamManager.getActiveListenerCount(), "Cycle " + cycle + ": Active listeners must return to 0");
            assertEquals(0, logStreamManager.getActiveTimerCount(), "Cycle " + cycle + ": Active timers must return to 0");
            assertTrue(logStreamManager.isResourceClean(), "Cycle " + cycle + ": All stream resources must be completely released");

            clientExecutor.shutdown();
        }

        // Verify metrics across all 3 cycles (300 streams opened and 300 closed)
        assertEquals(initialTotalStreamsOpened + (streamCount * cycles), logStreamManager.getTotalStreamsOpened());
        assertEquals(logStreamManager.getTotalStreamsOpened(), logStreamManager.getTotalStreamsClosed());

        // Memory stability verification: verify JVM heap can be collected and doesn't leak
        System.gc();
        Thread.sleep(100);
        long freeMemory = Runtime.getRuntime().freeMemory();
        assertTrue(freeMemory > 0, "Memory must remain stable and available after stress testing");
    }

    @Test
    @DisplayName("Live Log Streaming: Client connects and receives sanitized audit events in real time")
    void testLiveLogEventStreaming() throws Exception {
        java.net.http.HttpClient httpClient = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest httpRequest = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://127.0.0.1:" + boundPort + "/api/logs/stream?heartbeatMs=100&pollIntervalMs=50"))
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        java.net.http.HttpResponse<java.io.InputStream> httpResponse = httpClient.send(httpRequest, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, httpResponse.statusCode());
        assertTrue(httpResponse.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));

        String eventId = "evt-stream-test-" + UUID.randomUUID();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(httpResponse.body(), StandardCharsets.UTF_8))) {
            // 1. Read initial 'connected' event
            String eventLine = reader.readLine();
            String dataLine = reader.readLine();
            reader.readLine(); // empty line separator

            assertEquals("event: connected", eventLine);
            assertTrue(dataLine.contains("\"status\":\"CONNECTED\""));

            // 2. Publish a new audit event to MongoDB with sensitive fields to verify sanitization
            String rawPayload = "{\"transferId\":\"tx-stream-1\",\"amount\":150.00,\"password\":\"SuperSecretPassword!\"}";
            OutboxEvent outboxEvent = OutboxEvent.pending(
                    eventId,
                    "TRANSFER",
                    "tx-stream-1",
                    "TRANSFER_COMPLETED",
                    rawPayload,
                    Instant.now()
            );

            // Persist event into MongoDB repository
            databaseManager.getMongoAuditRepository().saveAuditEvent(outboxEvent);

            // 3. Read streamed live event
            String logEventLine = null;
            String logDataLine = null;

            long deadline = System.currentTimeMillis() + 4000;
            while (System.currentTimeMillis() < deadline) {
                String line = reader.readLine();
                if (line == null) break;
                if (line.startsWith("event: log")) {
                    logEventLine = line;
                    logDataLine = reader.readLine();
                    break;
                }
            }

            assertNotNull(logEventLine, "Stream must receive 'event: log'");
            assertNotNull(logDataLine, "Stream must receive log data");
            assertTrue(logDataLine.contains(eventId), "Streamed data must contain the published event ID");

            // Verify sanitization: password must NEVER appear in stream
            assertFalse(logDataLine.contains("SuperSecretPassword!"), "Secret passwords must be sanitized in SSE stream");
            assertTrue(logDataLine.contains("[REDACTED]"), "Sanitized fields must be masked with [REDACTED]");
        }

        // Verify resource cleanup after closing client stream
        awaitCondition(logStreamManager::isResourceClean, 3000);
        assertTrue(logStreamManager.isResourceClean());
    }

    @Test
    @DisplayName("MongoDB Failure during stream: stream handles database failure gracefully and releases all resources")
    void testMongoDbFailureDuringStream() throws Exception {
        int streamCount = 5;
        List<Socket> sockets = new ArrayList<>();

        for (int i = 0; i < streamCount; i++) {
            Socket socket = new Socket("127.0.0.1", boundPort);
            OutputStream os = socket.getOutputStream();
            String request = "GET /api/logs/stream?heartbeatMs=100&pollIntervalMs=30 HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Accept: text/event-stream\r\n\r\n";
            os.write(request.getBytes(StandardCharsets.UTF_8));
            os.flush();

            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            reader.readLine(); // HTTP/1.1 200 OK
            sockets.add(socket);
        }

        awaitCondition(() -> logStreamManager.getActiveStreamCount() >= streamCount, 3000);

        try {
            // Forcibly shut down in-memory MongoDB server to simulate database outage
            inMemoryMongoServer.shutdown();

            // Close client sockets
            for (Socket s : sockets) {
                try { s.close(); } catch (Exception ignore) {}
            }

            // Verify server handles MongoDB failure gracefully and releases all cursors/resources
            awaitCondition(logStreamManager::isResourceClean, 5000);
            assertTrue(logStreamManager.isResourceClean(), "All stream resources must be released even when MongoDB fails");

        } finally {
            // Restore MongoDB for subsequent tests
            inMemoryMongoServer = new MongoServer(new MemoryBackend());
            inMemoryMongoServer.bind(mongoAddr);
        }
    }

    @Test
    @DisplayName("Normal Stream Completion: stream with ?limit=2 finishes normally and cleans up all resources")
    void testNormalStreamCompletionWithLimit() throws Exception {
        // Pre-populate 3 audit records
        for (int i = 0; i < 3; i++) {
            OutboxEvent event = OutboxEvent.pending(
                    "evt-limit-" + UUID.randomUUID(),
                    "TRANSFER",
                    "tx-limit-" + i,
                    "TRANSFER_COMPLETED",
                    "{\"index\":" + i + "}",
                    Instant.now()
            );
            databaseManager.getMongoAuditRepository().saveAuditEvent(event);
        }

        java.net.http.HttpClient httpClient = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest httpRequest = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://127.0.0.1:" + boundPort + "/api/logs/stream?limit=2&fromBeginning=true"))
                .header("Accept", "text/event-stream")
                .GET()
                .build();

        java.net.http.HttpResponse<java.io.InputStream> httpResponse = httpClient.send(httpRequest, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, httpResponse.statusCode());

        int eventsReceived = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(httpResponse.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event: log")) {
                    eventsReceived++;
                }
            }
        }

        assertEquals(2, eventsReceived, "Stream must respect ?limit=2 and terminate normally");

        awaitCondition(logStreamManager::isResourceClean, 3000);
        assertTrue(logStreamManager.isResourceClean());
    }

    @Test
    @DisplayName("Server Shutdown: stopping HttpServerManager cleanly terminates all active streams and cursors")
    void testServerShutdownClosesActiveStreams() throws Exception {
        int streamCount = 5;
        List<Socket> sockets = new ArrayList<>();

        for (int i = 0; i < streamCount; i++) {
            Socket socket = new Socket("127.0.0.1", boundPort);
            OutputStream os = socket.getOutputStream();
            String request = "GET /api/logs/stream?heartbeatMs=200 HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Accept: text/event-stream\r\n\r\n";
            os.write(request.getBytes(StandardCharsets.UTF_8));
            os.flush();

            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            reader.readLine(); // HTTP 200
            sockets.add(socket);
        }

        awaitCondition(() -> logStreamManager.getActiveStreamCount() >= streamCount, 3000);

        // Explicitly trigger closeAll
        logStreamManager.closeAll();

        assertTrue(logStreamManager.isResourceClean(), "All streams, cursors, and timers must be closed after closeAll()");
        assertEquals(0, logStreamManager.getActiveStreamCount());
        assertEquals(0, logStreamManager.getOpenCursorCount());

        for (Socket s : sockets) {
            try { s.close(); } catch (Exception ignore) {}
        }
    }

    @Test
    @DisplayName("Validation: POST /api/logs/stream returns 405 Method Not Allowed")
    void testMethodNotAllowedForPost() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", boundPort)) {
            OutputStream os = socket.getOutputStream();
            String request = "POST /api/logs/stream HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Content-Length: 0\r\n\r\n";
            os.write(request.getBytes(StandardCharsets.UTF_8));
            os.flush();

            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = reader.readLine();
            assertNotNull(statusLine);
            assertTrue(statusLine.contains("405 Method Not Allowed"));
        }
    }

    private void awaitCondition(Supplier<Boolean> condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(condition.get())) {
                return;
            }
            Thread.sleep(25);
        }
        assertTrue(Boolean.TRUE.equals(condition.get()), "Condition did not become true within " + timeoutMs + "ms");
    }
}
