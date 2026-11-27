package com.bank.repository;

import com.bank.model.RefreshTokenRecord;
import com.bank.util.DateTimeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * SQL Repository for users and hashed refresh tokens.
 * Supports row-level locking for concurrency-safe token rotation and atomic replay detection.
 */
public class RefreshTokenRepository {

    private static final Logger logger = LoggerFactory.getLogger(RefreshTokenRepository.class);

    private final DataSource dataSource;

    public RefreshTokenRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Persists a new refresh token record.
     */
    public void save(Connection conn, RefreshTokenRecord token) throws SQLException {
        String sql = """
                INSERT INTO refresh_tokens (
                    id, user_id, token_hash, family_id, status,
                    replaced_by_hash, created_at, expires_at, rotated_at, revoked_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, token.id());
            stmt.setString(2, token.userId());
            stmt.setString(3, token.tokenHash());
            stmt.setString(4, token.familyId());
            stmt.setString(5, token.status());
            stmt.setString(6, token.replacedByHash());
            DateTimeUtils.setUtcTimestamp(stmt, 7, token.createdAt());
            DateTimeUtils.setUtcTimestamp(stmt, 8, token.expiresAt());
            DateTimeUtils.setUtcTimestamp(stmt, 9, token.rotatedAt());
            DateTimeUtils.setUtcTimestamp(stmt, 10, token.revokedAt());

            stmt.executeUpdate();
            logger.debug("Saved refresh token: {} for user: {} [status={}]", token.id(), token.userId(), token.status());
        }
    }

    /**
     * Finds a refresh token by its SHA-256 hash using pessimistic row-locking (SELECT ... FOR UPDATE).
     * Prevents race conditions during simultaneous refresh requests.
     */
    public Optional<RefreshTokenRecord> findByHashForUpdate(Connection conn, String tokenHash) throws SQLException {
        String sql = """
                SELECT id, user_id, token_hash, family_id, status,
                       replaced_by_hash, created_at, expires_at, rotated_at, revoked_at
                FROM refresh_tokens
                WHERE token_hash = ?
                FOR UPDATE
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, tokenHash);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        }
    }

    /**
     * Finds a refresh token by its hash without locking.
     */
    public Optional<RefreshTokenRecord> findByHash(String tokenHash) throws SQLException {
        String sql = """
                SELECT id, user_id, token_hash, family_id, status,
                       replaced_by_hash, created_at, expires_at, rotated_at, revoked_at
                FROM refresh_tokens
                WHERE token_hash = ?
                """;

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, tokenHash);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        }
    }

    /**
     * Marks an existing refresh token as ROTATED and sets the successor token's hash.
     */
    public int markRotated(Connection conn, String id, String replacedByHash, Instant rotatedAt) throws SQLException {
        String sql = """
                UPDATE refresh_tokens
                SET status = 'ROTATED', replaced_by_hash = ?, rotated_at = ?
                WHERE id = ? AND status = 'ACTIVE'
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, replacedByHash);
            DateTimeUtils.setUtcTimestamp(stmt, 2, rotatedAt);
            stmt.setString(3, id);
            return stmt.executeUpdate();
        }
    }

    /**
     * Revokes all active tokens/sessions belonging to a specific user (Replay Detection Defense).
     */
    public int revokeAllForUser(Connection conn, String userId, Instant revokedAt) throws SQLException {
        String sql = """
                UPDATE refresh_tokens
                SET status = 'REVOKED', revoked_at = ?
                WHERE user_id = ? AND status != 'REVOKED'
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            DateTimeUtils.setUtcTimestamp(stmt, 1, revokedAt);
            stmt.setString(2, userId);
            int count = stmt.executeUpdate();
            logger.warn("Revoked {} tokens for user '{}'", count, userId);
            return count;
        }
    }

    /**
     * Revokes all active tokens belonging to a specific user across a new connection.
     */
    public int revokeAllForUser(String userId, Instant revokedAt) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return revokeAllForUser(conn, userId, revokedAt);
        }
    }

    /**
     * Counts active tokens for a specific user.
     */
    public long countActiveTokensForUser(String userId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM refresh_tokens WHERE user_id = ? AND status = 'ACTIVE'";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
                return 0L;
            }
        }
    }

    /**
     * Finds all tokens for a user (active, rotated, or revoked).
     */
    public List<RefreshTokenRecord> findByUserId(String userId) throws SQLException {
        String sql = """
                SELECT id, user_id, token_hash, family_id, status,
                       replaced_by_hash, created_at, expires_at, rotated_at, revoked_at
                FROM refresh_tokens
                WHERE user_id = ?
                ORDER BY created_at ASC
                """;

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                List<RefreshTokenRecord> list = new ArrayList<>();
                while (rs.next()) {
                    list.add(mapRow(rs));
                }
                return list;
            }
        }
    }

    /**
     * Creates or updates a user account in the users table.
     */
    public void saveUser(String id, String username, String passwordHash) throws SQLException {
        String sql = """
                MERGE INTO users (id, username, password_hash, created_at)
                KEY (username)
                VALUES (?, ?, ?, ?)
                """;

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, id);
            stmt.setString(2, username);
            stmt.setString(3, passwordHash);
            DateTimeUtils.setUtcTimestamp(stmt, 4, DateTimeUtils.now());
            stmt.executeUpdate();
        } catch (SQLException e) {
            // Fallback for standard PostgreSQL ON CONFLICT
            String pgSql = """
                    INSERT INTO users (id, username, password_hash, created_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (username) DO NOTHING
                    """;
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement pgStmt = conn.prepareStatement(pgSql)) {
                pgStmt.setString(1, id);
                pgStmt.setString(2, username);
                pgStmt.setString(3, passwordHash);
                DateTimeUtils.setUtcTimestamp(pgStmt, 4, DateTimeUtils.now());
                pgStmt.executeUpdate();
            }
        }
    }

    /**
     * Finds a user ID by username.
     */
    public Optional<String> findUserIdByUsername(String username) throws SQLException {
        String sql = "SELECT id FROM users WHERE username = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, username);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getString("id"));
                }
                return Optional.empty();
            }
        }
    }

    /**
     * Verifies user credentials. Returns user ID if valid.
     */
    public Optional<String> verifyCredentials(String username, String passwordHash) throws SQLException {
        String sql = "SELECT id FROM users WHERE username = ? AND password_hash = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, username);
            stmt.setString(2, passwordHash);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getString("id"));
                }
                return Optional.empty();
            }
        }
    }

    private RefreshTokenRecord mapRow(ResultSet rs) throws SQLException {
        return new RefreshTokenRecord(
                rs.getString("id"),
                rs.getString("user_id"),
                rs.getString("token_hash"),
                rs.getString("family_id"),
                rs.getString("status"),
                rs.getString("replaced_by_hash"),
                DateTimeUtils.getUtcInstant(rs, "created_at"),
                DateTimeUtils.getUtcInstant(rs, "expires_at"),
                DateTimeUtils.getUtcInstant(rs, "rotated_at"),
                DateTimeUtils.getUtcInstant(rs, "revoked_at")
        );
    }
}

