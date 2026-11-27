package com.bank.service;

import com.bank.db.DatabaseSchemaInitializer;
import com.bank.exception.InsufficientFundsException;
import com.bank.model.Account;
import com.bank.model.OutboxEvent;
import com.bank.model.TransferRequest;
import com.bank.model.TransferResponse;
import com.bank.repository.AccountRepository;
import com.bank.repository.MongoAuditRepository;
import com.bank.repository.OutboxRepository;
import com.bank.repository.TransferRepository;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import de.bwaldvogel.mongo.MongoServer;
import de.bwaldvogel.mongo.backend.memory.MemoryBackend;
import org.bson.Document;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated tests for Assessment Requirement 1: Transaction & Audit Log Consistency.
 * Verifies the Transactional Outbox Pattern, retry handling, idempotent delivery,
 * and resilient recovery during simulated MongoDB outages.
 */
class AuditConsistencyTest {

    private JdbcDataSource dataSource;
    private AccountRepository accountRepository;
    private TransferRepository transferRepository;
    private OutboxRepository outboxRepository;
    private TransferService transferService;

    private MongoServer mongoServer;
    private InetSocketAddress mongoAddress;
    private MongoClient mongoClient;
    private MongoDatabase mongoDatabase;
    private MongoAuditRepository mongoAuditRepository;
    private OutboxWorker outboxWorker;

    @BeforeEach
    void setUp() throws SQLException {
        // 1. In-memory SQL setup (PostgreSQL mode)
        String dbName = "mem:audit_test_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        DatabaseSchemaInitializer.initialize(dataSource);

        accountRepository = new AccountRepository(dataSource);
        transferRepository = new TransferRepository(dataSource);
        outboxRepository = new OutboxRepository(dataSource);
        transferService = new TransferService(dataSource, accountRepository, transferRepository, outboxRepository);

        // 2. In-memory MongoDB setup
        mongoServer = new MongoServer(new MemoryBackend());
        mongoAddress = mongoServer.bind();
        String mongoUri = "mongodb://" + mongoAddress.getHostString() + ":" + mongoAddress.getPort();

        mongoClient = MongoClients.create(mongoUri);
        mongoDatabase = mongoClient.getDatabase("test_audit_db");
        mongoAuditRepository = new MongoAuditRepository(mongoDatabase);

        // 3. Outbox worker
        outboxWorker = new OutboxWorker(outboxRepository, mongoAuditRepository, 50, 100);
    }

    @AfterEach
    void tearDown() {
        if (outboxWorker != null) {
            outboxWorker.stop();
        }
        if (mongoClient != null) {
            mongoClient.close();
        }
        if (mongoServer != null) {
            mongoServer.shutdownNow();
        }
    }

    @Test
    @DisplayName("Transfer commits balance changes, transfer record, and outbox event atomically in SQL")
    void testAtomicOutboxCommit() throws SQLException {
        accountRepository.createAccount("acc-alice", new BigDecimal("500.00"));
        accountRepository.createAccount("acc-bob", new BigDecimal("100.00"));

        TransferRequest request = new TransferRequest("acc-alice", "acc-bob", new BigDecimal("150.00"));
        TransferResponse response = transferService.executeTransfer(request);

        assertTrue(response.success());
        assertEquals("COMPLETED", response.status());

        // Verify balances in SQL
        assertEquals(new BigDecimal("350.00"), accountRepository.findById("acc-alice").orElseThrow().balance());
        assertEquals(new BigDecimal("250.00"), accountRepository.findById("acc-bob").orElseThrow().balance());

        // Verify durable outbox event exists in SQL with status PENDING
        List<OutboxEvent> outboxEvents = outboxRepository.findByAggregateId(response.transferId());
        assertEquals(1, outboxEvents.size());
        OutboxEvent event = outboxEvents.get(0);
        assertEquals("TRANSFER", event.aggregateType());
        assertEquals(response.transferId(), event.aggregateId());
        assertEquals("TRANSFER_COMPLETED", event.eventType());
        assertEquals("PENDING", event.status());
        assertNotNull(event.createdAt());
        assertNull(event.publishedAt());
        assertTrue(event.payload().contains("150.00"));
    }

    @Test
    @DisplayName("Rollback on insufficient funds leaves no outbox event and alters no balances")
    void testRollbackDoesNotCreateOutboxEvent() throws SQLException {
        accountRepository.createAccount("acc-alice", new BigDecimal("50.00"));
        accountRepository.createAccount("acc-bob", new BigDecimal("100.00"));

        TransferRequest request = new TransferRequest("acc-alice", "acc-bob", new BigDecimal("200.00"));

        assertThrows(InsufficientFundsException.class, () -> transferService.executeTransfer(request));

        // Balances must remain unchanged
        assertEquals(new BigDecimal("50.00"), accountRepository.findById("acc-alice").orElseThrow().balance());
        assertEquals(new BigDecimal("100.00"), accountRepository.findById("acc-bob").orElseThrow().balance());

        // No transfer records and no outbox events
        assertEquals(0, transferRepository.findBySourceAccountId("acc-alice").size());
        assertEquals(0, outboxRepository.countByStatus("PENDING"));
    }

    @Test
    @DisplayName("OutboxWorker delivers pending event to MongoDB and updates SQL outbox to PUBLISHED")
    void testOutboxWorkerSuccessfulDelivery() throws SQLException {
        accountRepository.createAccount("acc-alice", new BigDecimal("300.00"));
        accountRepository.createAccount("acc-bob", new BigDecimal("50.00"));

        TransferRequest request = new TransferRequest("acc-alice", "acc-bob", new BigDecimal("75.00"));
        TransferResponse response = transferService.executeTransfer(request);

        // Before worker runs: 1 PENDING in SQL, 0 in MongoDB
        assertEquals(1, outboxRepository.countByStatus("PENDING"));
        assertEquals(0, mongoAuditRepository.count());

        // Execute worker run
        int published = outboxWorker.processPendingEvents();
        assertEquals(1, published);

        // After worker runs: 0 PENDING, 1 PUBLISHED in SQL
        assertEquals(0, outboxRepository.countByStatus("PENDING"));
        assertEquals(1, outboxRepository.countByStatus("PUBLISHED"));

        // Verify MongoDB audit document
        assertEquals(1, mongoAuditRepository.count());
        List<Document> auditLogs = mongoAuditRepository.findByTransferId(response.transferId());
        assertEquals(1, auditLogs.size());

        Document doc = auditLogs.get(0);
        assertEquals(response.transferId(), doc.getString("transferId"));
        assertEquals("acc-alice", doc.getString("sourceAccountId"));
        assertEquals("acc-bob", doc.getString("destinationAccountId"));
        assertEquals(75.00, doc.getDouble("amount"));
        assertEquals("USD", doc.getString("currency"));
        assertEquals("COMPLETED", doc.getString("status"));
        assertNotNull(doc.getString("timestamp"));
    }

    @Test
    @DisplayName("Simulate MongoDB outage: transfer succeeds, event is safely kept in SQL, delivered upon MongoDB recovery without duplicates")
    void testMongoOutageRecoveryAndIdempotency() throws Exception {
        accountRepository.createAccount("acc-alice", new BigDecimal("1000.00"));
        accountRepository.createAccount("acc-bob", new BigDecimal("200.00"));

        // Step 1: Simulate MongoDB failure by shutting down the MongoDB server
        mongoServer.shutdownNow();
        mongoClient.close();

        // Step 2: User executes transfer during MongoDB outage
        TransferRequest request = new TransferRequest("acc-alice", "acc-bob", new BigDecimal("100.00"));
        TransferResponse response = transferService.executeTransfer(request);

        // Success guarantee: API reports success because ledger and durable SQL outbox committed
        assertTrue(response.success());
        assertEquals("COMPLETED", response.status());
        assertEquals(new BigDecimal("900.00"), response.sourceBalance());
        assertEquals(new BigDecimal("300.00"), response.destinationBalance());

        // Verify SQL state: balances updated and event safely in outbox with status PENDING
        assertEquals(new BigDecimal("900.00"), accountRepository.findById("acc-alice").orElseThrow().balance());
        assertEquals(new BigDecimal("300.00"), accountRepository.findById("acc-bob").orElseThrow().balance());
        assertEquals(1, outboxRepository.countByStatus("PENDING"));

        // Step 3: Outbox worker runs during outage
        // It must NOT crash, must NOT duplicate financial transfers, and must record failure in SQL
        int publishedDuringOutage = outboxWorker.processPendingEvents();
        assertEquals(0, publishedDuringOutage);

        // Event remains in SQL outbox with status PENDING and incremented retry count
        OutboxEvent eventAfterFailure = outboxRepository.findByAggregateId(response.transferId()).get(0);
        assertEquals("PENDING", eventAfterFailure.status());
        assertTrue(eventAfterFailure.retryCount() >= 1);
        assertNotNull(eventAfterFailure.lastError());

        // Verify financial balances were NEVER touched or corrupted by the worker failure
        assertEquals(new BigDecimal("900.00"), accountRepository.findById("acc-alice").orElseThrow().balance());
        assertEquals(new BigDecimal("300.00"), accountRepository.findById("acc-bob").orElseThrow().balance());

        // Step 4: Restore MongoDB on the same address/port
        mongoServer = new MongoServer(new MemoryBackend());
        mongoServer.bind(mongoAddress);
        String restoredUri = "mongodb://" + mongoAddress.getHostString() + ":" + mongoAddress.getPort();
        mongoClient = MongoClients.create(restoredUri);
        mongoDatabase = mongoClient.getDatabase("test_audit_db");
        mongoAuditRepository = new MongoAuditRepository(mongoDatabase);

        // Recreate worker pointing to restored repository
        outboxWorker = new OutboxWorker(outboxRepository, mongoAuditRepository, 50, 100);

        // Step 5: Process pending events after MongoDB recovery
        int publishedAfterRecovery = outboxWorker.processPendingEvents();
        assertEquals(1, publishedAfterRecovery);

        // Verify event in SQL is now PUBLISHED and no pending events remain
        assertEquals(0, outboxRepository.countByStatus("PENDING"));
        assertEquals(1, outboxRepository.countByStatus("PUBLISHED"));

        OutboxEvent publishedEvent = outboxRepository.findByAggregateId(response.transferId()).get(0);
        assertEquals("PUBLISHED", publishedEvent.status());
        assertNotNull(publishedEvent.publishedAt());
        assertNull(publishedEvent.lastError());

        // Verify MongoDB received the audit document accurately
        assertEquals(1, mongoAuditRepository.count());
        Document auditDoc = mongoAuditRepository.findByTransferId(response.transferId()).get(0);
        assertEquals("acc-alice", auditDoc.getString("sourceAccountId"));
        assertEquals("acc-bob", auditDoc.getString("destinationAccountId"));
        assertEquals(100.00, auditDoc.getDouble("amount"));

        // Step 6: Verify Idempotency - Re-running worker or re-publishing must not duplicate records
        // Force the SQL event back to PENDING to simulate an at-least-once replay edge case
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("UPDATE outbox_events SET status = 'PENDING' WHERE id = ?")) {
            stmt.setString(1, publishedEvent.id());
            stmt.executeUpdate();
        }

        int replayedPublished = outboxWorker.processPendingEvents();
        assertEquals(1, replayedPublished);

        // MongoDB must still have exactly 1 audit document (idempotent unique eventId upsert)
        assertEquals(1, mongoAuditRepository.count());

        // Ledger balances must remain strictly untouched: $900.00 and $300.00
        assertEquals(new BigDecimal("900.00"), accountRepository.findById("acc-alice").orElseThrow().balance());
        assertEquals(new BigDecimal("300.00"), accountRepository.findById("acc-bob").orElseThrow().balance());
    }

    @Test
    @DisplayName("Concurrent transfers all create atomic outbox events, and worker publishes all to MongoDB without loss")
    void testConcurrentTransfersOutboxConsistency() throws Exception {
        int numberOfTransfers = 20;
        BigDecimal transferAmount = new BigDecimal("5.00");

        accountRepository.createAccount("acc-sender", new BigDecimal("500.00"));
        accountRepository.createAccount("acc-receiver", new BigDecimal("0.00"));

        ExecutorService executor = Executors.newFixedThreadPool(10);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(numberOfTransfers);

        List<Future<TransferResponse>> futures = new ArrayList<>();

        for (int i = 0; i < numberOfTransfers; i++) {
            futures.add(executor.submit(() -> {
                try {
                    startLatch.await();
                    return transferService.executeTransfer(
                            new TransferRequest("acc-sender", "acc-receiver", transferAmount)
                    );
                } finally {
                    doneLatch.countDown();
                }
            }));
        }

        // Release all concurrent transfers at once
        startLatch.countDown();
        doneLatch.await();
        executor.shutdown();

        // Verify all 20 transfers succeeded
        for (Future<TransferResponse> future : futures) {
            TransferResponse res = future.get();
            assertTrue(res.success());
        }

        // Verify SQL balances
        assertEquals(new BigDecimal("400.00"), accountRepository.findById("acc-sender").orElseThrow().balance());
        assertEquals(new BigDecimal("100.00"), accountRepository.findById("acc-receiver").orElseThrow().balance());

        // Exactly 20 outbox events must exist in SQL
        assertEquals(20, outboxRepository.countByStatus("PENDING"));

        // Worker processes all pending events
        int published = outboxWorker.processPendingEvents();
        assertEquals(20, published);

        // SQL outbox: 0 PENDING, 20 PUBLISHED
        assertEquals(0, outboxRepository.countByStatus("PENDING"));
        assertEquals(20, outboxRepository.countByStatus("PUBLISHED"));

        // MongoDB has exactly 20 distinct audit events
        assertEquals(20, mongoAuditRepository.count());
    }
}

