package com.bank.repository;

import com.bank.model.Transfer;
import com.bank.util.DateTimeUtils;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * SQL Repository for persisting financial transactions in the Primary Ledger.
 * Uses DateTimeUtils to guarantee timezone-safe UTC timestamps with millisecond
 * precision.
 */
public class TransferRepository {

    private final DataSource dataSource;

    public TransferRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Persists a transfer record using a standalone connection.
     */
    public void saveTransfer(Transfer transfer) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            saveTransfer(conn, transfer);
        }
    }

    /**
     * Persists a transfer record within an ongoing SQL transaction.
     */
    public void saveTransfer(Connection conn, Transfer transfer) throws SQLException {
        String sql = """
                INSERT INTO transfers (id, source_account_id, destination_account_id, amount, currency, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?);
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, transfer.id());
            stmt.setString(2, transfer.sourceAccountId());
            stmt.setString(3, transfer.destinationAccountId());
            stmt.setBigDecimal(4, transfer.amount());
            stmt.setString(5, transfer.currency());
            stmt.setString(6, transfer.status());
            DateTimeUtils.setUtcTimestamp(stmt, 7, transfer.createdAt());
            stmt.executeUpdate();
        }
    }

    /**
     * Finds a transfer record by ID.
     */
    public Optional<Transfer> findById(String id) throws SQLException {
        String sql = "SELECT id, source_account_id, destination_account_id, amount, currency, status, created_at FROM transfers WHERE id = ?;";

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {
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
     * Counts the total number of transfer records.
     */
    public int countTransfers() throws SQLException {
        String sql = "SELECT COUNT(*) FROM transfers;";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql);
                ResultSet rs = stmt.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /**
     * Finds all transfers originating from a given source account ID.
     */
    public List<Transfer> findBySourceAccountId(String sourceAccountId) throws SQLException {
        String sql = "SELECT id, source_account_id, destination_account_id, amount, currency, status, created_at FROM transfers WHERE source_account_id = ? ORDER BY created_at ASC;";
        List<Transfer> list = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, sourceAccountId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
            }
        }
        return list;
    }

    /**
     * Finds all transfers across all accounts ordered chronologically.
     */
    public List<Transfer> findAll() throws SQLException {
        String sql = "SELECT id, source_account_id, destination_account_id, amount, currency, status, created_at FROM transfers ORDER BY created_at ASC;";
        List<Transfer> list = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql);
                ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                list.add(mapRow(rs));
            }
        }
        return list;
    }

    private Transfer mapRow(ResultSet rs) throws SQLException {
        return new Transfer(
                rs.getString("id"),
                rs.getString("source_account_id"),
                rs.getString("destination_account_id"),
                rs.getBigDecimal("amount"),
                rs.getString("currency"),
                rs.getString("status"),
                DateTimeUtils.getUtcInstant(rs, "created_at"));
    }
}
