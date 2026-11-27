package com.bank.service;

import com.bank.db.DatabaseSchemaInitializer;
import com.bank.exception.InsufficientFundsException;
import com.bank.model.Account;
import com.bank.model.Transfer;
import com.bank.model.TransferRequest;
import com.bank.model.TransferResponse;
import com.bank.repository.AccountRepository;
import com.bank.repository.TransferRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Validates database-level concurrency protection under heavy simultaneous transfer requests.
 * Covers Assessment Test 1 (50 concurrent requests against a $100 balance)
 * and bidirectional deadlock prevention.
 */
class ConcurrentTransferTest {

    private HikariDataSource dataSource;
    private AccountRepository accountRepository;
    private TransferRepository transferRepository;
    private TransferService transferService;

    @BeforeEach
    void setUp() throws SQLException {
        String dbName = "mem:concurrent_test_" + UUID.randomUUID().toString().replace("-", "");

        HikariConfig config = new HikariConfig();
        // H2 in PostgreSQL compatibility mode with 15-second lock timeout for heavy thread competition
        config.setJdbcUrl("jdbc:h2:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DEFAULT_LOCK_TIMEOUT=15000");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(60); // Sufficient pooled connections for 50 concurrent threads
        config.setMinimumIdle(10);
        config.setConnectionTimeout(15000);

        dataSource = new HikariDataSource(config);
        DatabaseSchemaInitializer.initialize(dataSource);

        accountRepository = new AccountRepository(dataSource);
        transferRepository = new TransferRepository(dataSource);
        transferService = new TransferService(dataSource, accountRepository, transferRepository);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }

    @Test
    @DisplayName("Mandatory Test: 50 concurrent requests of $10 on a $100 account -> exactly 10 succeed, 40 fail, balance $0.00")
    void testFiftyConcurrentTransfers() throws Exception {
        String sourceId = "src-" + UUID.randomUUID();
        String destId = "dst-" + UUID.randomUUID();

        // 1. Initial State: Source has $100.00, Destination has $0.00
        accountRepository.createAccount(sourceId, new BigDecimal("100.00"));
        accountRepository.createAccount(destId, new BigDecimal("0.00"));

        int totalRequests = 50;
        BigDecimal transferAmount = new BigDecimal("10.00");

        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        CountDownLatch readyLatch = new CountDownLatch(totalRequests);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalRequests);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger insufficientFundsCount = new AtomicInteger(0);
        AtomicInteger unexpectedErrorCount = new AtomicInteger(0);
        List<Throwable> unexpectedErrors = Collections.synchronizedList(new ArrayList<>());

        // 2. Submit 50 tasks that block until startLatch fires
        for (int i = 0; i < totalRequests; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    // Block until all 50 threads are spawned and ready
                    startLatch.await();

                    TransferResponse response = transferService.executeTransfer(
                            new TransferRequest(sourceId, destId, transferAmount)
                    );
                    if (response.success()) {
                        successCount.incrementAndGet();
                    }
                } catch (InsufficientFundsException e) {
                    insufficientFundsCount.incrementAndGet();
                } catch (Throwable t) {
                    unexpectedErrorCount.incrementAndGet();
                    unexpectedErrors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // 3. Ensure all 50 threads are queued and ready
        assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "All 50 worker threads must be ready");

        // 4. Release all 50 threads simultaneously
        startLatch.countDown();

        // 5. Await completion of all 50 concurrent executions
        assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "All 50 concurrent requests must complete within 30s");
        executor.shutdown();

        // 6. Verify Results: Exactly 10 succeed, exactly 40 fail for insufficient funds
        assertEquals(0, unexpectedErrorCount.get(), "No unexpected errors should occur: " + unexpectedErrors);
        assertEquals(10, successCount.get(), "Exactly 10 transfers should succeed");
        assertEquals(40, insufficientFundsCount.get(), "Exactly 40 transfers should fail due to insufficient funds");

        // 7. Verify Final Balances
        Account finalSource = accountRepository.findById(sourceId).orElseThrow();
        Account finalDest = accountRepository.findById(destId).orElseThrow();

        assertEquals(new BigDecimal("0.00"), finalSource.balance(), "Source account must be depleted to exactly $0.00");
        assertEquals(new BigDecimal("100.00"), finalDest.balance(), "Destination account must receive exactly $100.00");

        // 8. Verify Transfer Records in SQL
        List<Transfer> transfers = transferRepository.findBySourceAccountId(sourceId);
        assertEquals(10, transfers.size(), "Database must persist exactly 10 transfer records");
        for (Transfer tx : transfers) {
            assertEquals(new BigDecimal("10.00"), tx.amount());
            assertEquals("COMPLETED", tx.status());
            assertEquals(destId, tx.destinationAccountId());
        }
    }

    @Test
    @DisplayName("Deadlock Prevention: 50 concurrent opposite-direction transfers (A->B and B->A) complete without deadlock")
    void testBidirectionalConcurrentTransfersNoDeadlock() throws Exception {
        String accountA = "acc-A-" + UUID.randomUUID();
        String accountB = "acc-B-" + UUID.randomUUID();

        // Account A: $100.00, Account B: $100.00
        accountRepository.createAccount(accountA, new BigDecimal("100.00"));
        accountRepository.createAccount(accountB, new BigDecimal("100.00"));

        int pairs = 25; // 25 A->B transfers and 25 B->A transfers = 50 total
        int totalRequests = pairs * 2;
        BigDecimal transferAmount = new BigDecimal("2.00");

        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        CountDownLatch readyLatch = new CountDownLatch(totalRequests);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalRequests);

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger errorCount = new AtomicInteger(0);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        // Submit A -> B transfers
        for (int i = 0; i < pairs; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    transferService.executeTransfer(new TransferRequest(accountA, accountB, transferAmount));
                    successCount.incrementAndGet();
                } catch (Throwable t) {
                    errorCount.incrementAndGet();
                    errors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        // Submit B -> A transfers simultaneously
        for (int i = 0; i < pairs; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    transferService.executeTransfer(new TransferRequest(accountB, accountA, transferAmount));
                    successCount.incrementAndGet();
                } catch (Throwable t) {
                    errorCount.incrementAndGet();
                    errors.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertTrue(readyLatch.await(10, TimeUnit.SECONDS), "All 50 threads must be ready");
        startLatch.countDown(); // Fire all 50 threads in opposite directions simultaneously

        assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "All 50 bidirectional transfers must complete without deadlock");
        executor.shutdown();

        assertEquals(0, errorCount.get(), "Zero deadlocks or errors expected: " + errors);
        assertEquals(50, successCount.get(), "All 50 transfers should succeed");

        // Net change: A gave 25 * $2 = $50 and received 25 * $2 = $50 -> net 0
        Account finalA = accountRepository.findById(accountA).orElseThrow();
        Account finalB = accountRepository.findById(accountB).orElseThrow();

        assertEquals(new BigDecimal("100.00"), finalA.balance());
        assertEquals(new BigDecimal("100.00"), finalB.balance());
    }
}

