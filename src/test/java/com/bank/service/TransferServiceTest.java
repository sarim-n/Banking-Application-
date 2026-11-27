package com.bank.service;

import com.bank.db.DatabaseSchemaInitializer;
import com.bank.exception.AccountNotFoundException;
import com.bank.exception.InsufficientFundsException;
import com.bank.model.Account;
import com.bank.model.Transfer;
import com.bank.model.TransferRequest;
import com.bank.model.TransferResponse;
import com.bank.repository.AccountRepository;
import com.bank.repository.TransferRepository;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TransferServiceTest {

    private JdbcDataSource dataSource;
    private AccountRepository accountRepository;
    private TransferRepository transferRepository;
    private TransferService transferService;

    @BeforeEach
    void setUp() throws SQLException {
        // Unique in-memory database for each test
        String dbName = "mem:transfer_svc_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:" + dbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");

        DatabaseSchemaInitializer.initialize(dataSource);

        accountRepository = new AccountRepository(dataSource);
        transferRepository = new TransferRepository(dataSource);
        transferService = new TransferService(dataSource, accountRepository, transferRepository);
    }

    @Test
    @DisplayName("Successful transfer updates both balances and persists transfer record atomically")
    void testSuccessfulTransfer() throws SQLException {
        accountRepository.createAccount("acc-1", new BigDecimal("100.00"));
        accountRepository.createAccount("acc-2", new BigDecimal("50.00"));

        TransferRequest request = new TransferRequest("acc-1", "acc-2", new BigDecimal("40.00"));
        TransferResponse response = transferService.executeTransfer(request);

        assertTrue(response.success());
        assertEquals("acc-1", response.sourceAccountId());
        assertEquals("acc-2", response.destinationAccountId());
        assertEquals(new BigDecimal("40.00"), response.amount());
        assertEquals(new BigDecimal("60.00"), response.sourceBalance());
        assertEquals(new BigDecimal("90.00"), response.destinationBalance());
        assertEquals("COMPLETED", response.status());
        assertNotNull(response.transferId());
        assertNotNull(response.timestamp());

        // Verify balances in database
        Account updatedSrc = accountRepository.findById("acc-1").orElseThrow();
        Account updatedDst = accountRepository.findById("acc-2").orElseThrow();
        assertEquals(new BigDecimal("60.00"), updatedSrc.balance());
        assertEquals(new BigDecimal("90.00"), updatedDst.balance());

        // Verify transfer audit record in database
        Optional<Transfer> transferOpt = transferRepository.findById(response.transferId());
        assertTrue(transferOpt.isPresent());
        Transfer savedTx = transferOpt.get();
        assertEquals("acc-1", savedTx.sourceAccountId());
        assertEquals("acc-2", savedTx.destinationAccountId());
        assertEquals(new BigDecimal("40.00"), savedTx.amount());
        assertEquals("COMPLETED", savedTx.status());

        // Verify durable outbox event persisted atomically
        var outboxEvents = transferService.getOutboxRepository().findByAggregateId(response.transferId());
        assertEquals(1, outboxEvents.size());
        assertEquals("PENDING", outboxEvents.get(0).status());
        assertEquals("TRANSFER_COMPLETED", outboxEvents.get(0).eventType());
    }

    @Test
    @DisplayName("Transfer fails when source account has insufficient funds, rolling back balances")
    void testInsufficientFunds() throws SQLException {
        accountRepository.createAccount("acc-1", new BigDecimal("30.00"));
        accountRepository.createAccount("acc-2", new BigDecimal("50.00"));

        TransferRequest request = new TransferRequest("acc-1", "acc-2", new BigDecimal("40.00"));

        InsufficientFundsException ex = assertThrows(
                InsufficientFundsException.class,
                () -> transferService.executeTransfer(request)
        );

        assertEquals("acc-1", ex.getAccountId());
        assertEquals(new BigDecimal("30.00"), ex.getCurrentBalance());
        assertEquals(new BigDecimal("40.00"), ex.getRequestedAmount());

        // Verify balances were rolled back and unchanged
        Account src = accountRepository.findById("acc-1").orElseThrow();
        Account dst = accountRepository.findById("acc-2").orElseThrow();
        assertEquals(new BigDecimal("30.00"), src.balance());
        assertEquals(new BigDecimal("50.00"), dst.balance());
    }

    @Test
    @DisplayName("Transfer fails when source account does not exist")
    void testMissingSourceAccount() throws SQLException {
        accountRepository.createAccount("acc-2", new BigDecimal("50.00"));

        TransferRequest request = new TransferRequest("acc-nonexistent", "acc-2", new BigDecimal("10.00"));

        AccountNotFoundException ex = assertThrows(
                AccountNotFoundException.class,
                () -> transferService.executeTransfer(request)
        );

        assertEquals("acc-nonexistent", ex.getAccountId());
        // Verify destination balance unchanged
        assertEquals(new BigDecimal("50.00"), accountRepository.findById("acc-2").orElseThrow().balance());
    }

    @Test
    @DisplayName("Transfer fails when destination account does not exist")
    void testMissingDestinationAccount() throws SQLException {
        accountRepository.createAccount("acc-1", new BigDecimal("100.00"));

        TransferRequest request = new TransferRequest("acc-1", "acc-nonexistent", new BigDecimal("10.00"));

        AccountNotFoundException ex = assertThrows(
                AccountNotFoundException.class,
                () -> transferService.executeTransfer(request)
        );

        assertEquals("acc-nonexistent", ex.getAccountId());
        // Verify source balance unchanged
        assertEquals(new BigDecimal("100.00"), accountRepository.findById("acc-1").orElseThrow().balance());
    }

    @Test
    @DisplayName("Transfer fails when source and destination are the same account")
    void testSameSourceAndDestination() {
        TransferRequest request = new TransferRequest("acc-1", "acc-1", new BigDecimal("10.00"));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> transferService.executeTransfer(request)
        );

        assertTrue(ex.getMessage().contains("cannot be the same"));
    }

    @Test
    @DisplayName("Transfer fails when amount is zero or negative")
    void testNegativeOrZeroAmount() {
        TransferRequest zeroReq = new TransferRequest("acc-1", "acc-2", BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class, () -> transferService.executeTransfer(zeroReq));

        TransferRequest negReq = new TransferRequest("acc-1", "acc-2", new BigDecimal("-15.00"));
        assertThrows(IllegalArgumentException.class, () -> transferService.executeTransfer(negReq));
    }

    @Test
    @DisplayName("Transfer fails when amount has more than 2 decimal places")
    void testExcessiveDecimals() {
        TransferRequest req = new TransferRequest("acc-1", "acc-2", new BigDecimal("10.555"));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> transferService.executeTransfer(req));
        assertTrue(ex.getMessage().contains("decimal places"));
    }
}

