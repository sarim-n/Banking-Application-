package com.bank.repository;

import com.bank.model.Account;
import com.bank.util.DateTimeUtils;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.time.Instant;
import java.util.Optional;

/**
 * SQL Repository for managing accounts in the Primary Ledger.
 * Uses DateTimeUtils to guarantee timezone-safe UTC timestamps with millisecond precision.
 */
public class AccountRepository {

    private final DataSource dataSource;

    public AccountRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Inserts a new account.
     */
    public void createAccount(Account account) throws SQLException {
        String sql = """
                INSERT INTO accounts (id, user_id, balance, currency, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?);
                """;

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, account.id());
            stmt.setString(2, account.userId());
            stmt.setBigDecimal(3, account.balance());
            stmt.setString(4, account.currency());
            DateTimeUtils.setUtcTimestamp(stmt, 5, account.createdAt());
            DateTimeUtils.setUtcTimestamp(stmt, 6, account.updatedAt());
            stmt.executeUpdate();
        }
    }

    /**
     * Convenience method to seed an account with an initial balance.
     */
    public Account createAccount(String id, BigDecimal initialBalance) throws SQLException {
        Instant now = DateTimeUtils.now();
        Account account = new Account(id, null, initialBalance, "USD", now, now);
        createAccount(account);
        return account;
    }

    /**
     * Finds an account by ID using a dedicated connection.
     */
    public Optional<Account> findById(String id) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return findById(conn, id);
        }
    }

    /**
     * Finds an account by ID within an existing transactional connection.
     */
    public Optional<Account> findById(Connection conn, String id) throws SQLException {
        String sql = "SELECT id, user_id, balance, currency, created_at, updated_at FROM accounts WHERE id = ?;";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Finds and locks an account row using SELECT ... FOR UPDATE within an existing transactional connection.
     * Blocks other transactions from reading/modifying this row until the transaction commits or rolls back.
     */
    public Optional<Account> findByIdForUpdate(Connection conn, String id) throws SQLException {
        String sql = "SELECT id, user_id, balance, currency, created_at, updated_at FROM accounts WHERE id = ? FOR UPDATE;";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Updates an account balance within an existing transactional connection.
     */
    public void updateBalance(Connection conn, String id, BigDecimal newBalance, Instant updatedAt) throws SQLException {
        String sql = "UPDATE accounts SET balance = ?, updated_at = ? WHERE id = ?;";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setBigDecimal(1, newBalance);
            DateTimeUtils.setUtcTimestamp(stmt, 2, updatedAt);
            stmt.setString(3, id);
            int rows = stmt.executeUpdate();
            if (rows == 0) {
                throw new SQLException("Failed to update account balance: Account '" + id + "' not found.");
            }
        }
    }

    /**
     * Atomically deducts an amount from the account balance if and only if balance >= amount.
     * Returns the number of rows updated (1 if successful, 0 if insufficient funds or account not found).
     */
    public int deductBalance(Connection conn, String id, BigDecimal amount, Instant updatedAt) throws SQLException {
        String sql = "UPDATE accounts SET balance = balance - ?, updated_at = ? WHERE id = ? AND balance >= ?;";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setBigDecimal(1, amount);
            DateTimeUtils.setUtcTimestamp(stmt, 2, updatedAt);
            stmt.setString(3, id);
            stmt.setBigDecimal(4, amount);
            return stmt.executeUpdate();
        }
    }

    /**
     * Atomically credits an amount to the account balance.
     * Returns the number of rows updated (1 if successful, 0 if account not found).
     */
    public int creditBalance(Connection conn, String id, BigDecimal amount, Instant updatedAt) throws SQLException {
        String sql = "UPDATE accounts SET balance = balance + ?, updated_at = ? WHERE id = ?;";

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setBigDecimal(1, amount);
            DateTimeUtils.setUtcTimestamp(stmt, 2, updatedAt);
            stmt.setString(3, id);
            return stmt.executeUpdate();
        }
    }

    private Account mapRow(ResultSet rs) throws SQLException {
        return new Account(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getBigDecimal("balance"),
                rs.getString("currency"),
                DateTimeUtils.getUtcInstant(rs, "created_at"),
                DateTimeUtils.getUtcInstant(rs, "updated_at")
        );
    }
}
