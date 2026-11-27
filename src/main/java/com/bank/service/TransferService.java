package com.bank.service;

import com.bank.exception.AccountNotFoundException;
import com.bank.exception.InsufficientFundsException;
import com.bank.model.Account;
import com.bank.model.OutboxEvent;
import com.bank.model.Transfer;
import com.bank.model.TransferRequest;
import com.bank.model.TransferResponse;
import com.bank.repository.AccountRepository;
import com.bank.repository.OutboxRepository;
import com.bank.repository.TransferRepository;
import com.bank.util.DateTimeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.UUID;

/**
 * Service orchestrating money transfers in a single atomic SQL transaction
 * with database-level row locking, deadlock prevention, and Transactional
 * Outbox.
 */
public class TransferService {

    private static final Logger logger = LoggerFactory.getLogger(TransferService.class);

    private final DataSource dataSource;
    private final AccountRepository accountRepository;
    private final TransferRepository transferRepository;
    private final OutboxRepository outboxRepository;

    public TransferService(DataSource dataSource, AccountRepository accountRepository,
            TransferRepository transferRepository) {
        this(dataSource, accountRepository, transferRepository, new OutboxRepository(dataSource));
    }

    public TransferService(
            DataSource dataSource,
            AccountRepository accountRepository,
            TransferRepository transferRepository,
            OutboxRepository outboxRepository) {
        this.dataSource = dataSource;
        this.accountRepository = accountRepository;
        this.transferRepository = transferRepository;
        this.outboxRepository = outboxRepository;
    }

    public OutboxRepository getOutboxRepository() {
        return outboxRepository;
    }

    /**
     * Executes a financial transfer between two accounts within a single SQL
     * transaction.
     * Uses pessimistic row-level locking (SELECT ... FOR UPDATE) acquired in
     * canonical order
     * to eliminate race conditions and avoid deadlocks from concurrent opposite
     * transfers.
     *
     * @param request the validated transfer request
     * @return the transfer response detailing the transaction result
     */
    public TransferResponse executeTransfer(TransferRequest request) throws SQLException {
        if (request == null) {
            throw new IllegalArgumentException("Transfer request cannot be null.");
        }
        request.validate();

        String sourceId = request.sourceAccountId().trim();
        String destId = request.destinationAccountId().trim();
        BigDecimal amount = request.amount();

        logger.debug("Initiating transfer: {} from account '{}' to account '{}'", amount, sourceId, destId);

        // Canonical lock ordering: consistently acquire row locks in lexicographical
        // order of account IDs
        // to prevent deadlocks when concurrent transfers between the same accounts
        // arrive in opposite directions.
        boolean sourceIsFirst = sourceId.compareTo(destId) < 0;
        String firstLockId = sourceIsFirst ? sourceId : destId;
        String secondLockId = sourceIsFirst ? destId : sourceId;

        try (Connection conn = dataSource.getConnection()) {
            // Begin single atomic SQL transaction
            conn.setAutoCommit(false);

            try {
                // 1. Acquire row-level locks in global canonical order
                Optional<Account> firstOpt = accountRepository.findByIdForUpdate(conn, firstLockId);
                Optional<Account> secondOpt = accountRepository.findByIdForUpdate(conn, secondLockId);

                Account sourceAccount = sourceIsFirst ? firstOpt.orElse(null) : secondOpt.orElse(null);
                Account destAccount = sourceIsFirst ? secondOpt.orElse(null) : firstOpt.orElse(null);

                // 2. Verify source account exists
                if (sourceAccount == null) {
                    throw new AccountNotFoundException(sourceId, "Source account '" + sourceId + "' does not exist.");
                }

                // 3. Verify destination account exists
                if (destAccount == null) {
                    throw new AccountNotFoundException(destId, "Destination account '" + destId + "' does not exist.");
                }

                // 4. Check sufficient funds on locked fresh balance
                if (sourceAccount.balance().compareTo(amount) < 0) {
                    throw new InsufficientFundsException(sourceId, sourceAccount.balance(), amount);
                }

                // 5. Calculate new balances
                BigDecimal newSourceBalance = sourceAccount.balance().subtract(amount);
                BigDecimal newDestBalance = destAccount.balance().add(amount);
                Instant now = DateTimeUtils.now();

                // 6. Update balances with atomic conditional verification
                int deducted = accountRepository.deductBalance(conn, sourceId, amount, now);
                if (deducted == 0) {
                    throw new InsufficientFundsException(sourceId, sourceAccount.balance(), amount);
                }
                accountRepository.creditBalance(conn, destId, amount, now);

                // 7. Persist transfer audit record in SQL
                String transferId = "tx-" + UUID.randomUUID();
                Transfer transfer = new Transfer(
                        transferId,
                        sourceId,
                        destId,
                        amount,
                        sourceAccount.currency(),
                        "COMPLETED",
                        now);
                transferRepository.saveTransfer(conn, transfer);

                // 8. Persist durable Outbox Event within the SAME SQL transaction
                String eventId = "evt-" + UUID.randomUUID();
                String timestampStr = DateTimeUtils.formatIsoMillis(now);
                String payload = String.format(
                        "{\"eventId\":\"%s\",\"transferId\":\"%s\",\"sourceAccountId\":\"%s\",\"destinationAccountId\":\"%s\",\"amount\":%s,\"currency\":\"%s\",\"status\":\"COMPLETED\",\"timestamp\":\"%s\"}",
                        eventId, transferId, sourceId, destId, amount.toPlainString(), sourceAccount.currency(),
                        timestampStr);
                OutboxEvent outboxEvent = OutboxEvent.pending(
                        eventId,
                        "TRANSFER",
                        transferId,
                        "TRANSFER_COMPLETED",
                        payload,
                        now);
                outboxRepository.save(conn, outboxEvent);

                // 9. Commit the entire transaction atomically (Ledger + Transfers + Outbox)
                conn.commit();
                logger.info("Transfer {} and outbox event {} committed successfully: '{}' -> '{}' ($ {})",
                        transferId, eventId, sourceId, destId, amount);

                return TransferResponse.completed(
                        transferId,
                        sourceId,
                        destId,
                        amount,
                        sourceAccount.currency(),
                        timestampStr,
                        newSourceBalance,
                        newDestBalance);

            } catch (Exception e) {
                // Rollback on any validation failure, insufficient funds, or SQL exception
                try {
                    conn.rollback();
                    logger.warn("Transaction rolled back for transfer from '{}' to '{}': {}", sourceId, destId,
                            e.getMessage());
                } catch (SQLException rollbackEx) {
                    logger.error("Failed to rollback transaction: {}", rollbackEx.getMessage(), rollbackEx);
                }
                throw e;
            } finally {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignore) {
                }
            }
        }
    }
}
