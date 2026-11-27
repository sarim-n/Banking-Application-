package com.bank.repository;

import com.bank.model.OutboxEvent;
import com.bank.util.DateTimeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Repository for the Transactional Outbox table in SQL.
 * Events are written inside the active financial SQL transaction.
 * Uses DateTimeUtils to guarantee timezone-safe UTC timestamps with millisecond
 * precision.
 */
public class OutboxRepository {

    private static final Logger logger = LoggerFactory.getLogger(OutboxRepository.class);

    private final DataSource dataSource;

    public OutboxRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Persists an outbox event using a standalone connection.
     */
    public void save(OutboxEvent event) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            save(conn, event);
        }
    }

    /**
     * Persists an outbox event within the active transaction connection.
     */
    public void save(Connection conn, OutboxEvent event) throws SQLException {
        String sql = """
                INSERT INTO outbox_events (
                    id, aggregate_type, aggregate_id, event_type, payload,
                    status, retry_count, last_error, created_at, published_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;

        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, event.id());
            stmt.setString(2, event.aggregateType());
            stmt.setString(3, event.aggregateId());
            stmt.setString(4, event.eventType());
            stmt.setString(5, event.payload());
            stmt.setString(6, event.status());
            stmt.setInt(7, event.retryCount());
            stmt.setString(8, event.lastError());
            DateTimeUtils.setUtcTimestamp(stmt, 9, event.createdAt());
            DateTimeUtils.setUtcTimestamp(stmt, 10, event.publishedAt());

            stmt.executeUpdate();
            logger.debug("Outbox event saved: {} [type={}, status={}]", event.id(), event.eventType(), event.status());
        }
    }

    /**
     * Finds pending outbox events ordered by creation timestamp for dispatch.
     */
    public List<OutboxEvent> findPending(int limit) throws SQLException {
        String sql = """
                SELECT id, aggregate_type, aggregate_id, event_type, payload,
                       status, retry_count, last_error, created_at, published_at
                FROM outbox_events
                WHERE status = 'PENDING'
                ORDER BY created_at ASC
                LIMIT ?
                """;

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setInt(1, limit);
            try (ResultSet rs = stmt.executeQuery()) {
                List<OutboxEvent> events = new ArrayList<>();
                while (rs.next()) {
                    events.add(mapRow(rs));
                }
                return events;
            }
        }
    }

    /**
     * Finds all outbox events ordered chronologically.
     */
    public List<OutboxEvent> findAll() throws SQLException {
        String sql = """
                SELECT id, aggregate_type, aggregate_id, event_type, payload,
                       status, retry_count, last_error, created_at, published_at
                FROM outbox_events
                ORDER BY created_at ASC
                """;

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql);
                ResultSet rs = stmt.executeQuery()) {
            List<OutboxEvent> events = new ArrayList<>();
            while (rs.next()) {
                events.add(mapRow(rs));
            }
            return events;
        }
    }

    /**
     * Marks an outbox event as PUBLISHED with a completion timestamp.
     */
    public int markPublished(String id, Instant publishedAt) throws SQLException {
        String sql = """
                UPDATE outbox_events
                SET status = 'PUBLISHED', published_at = ?, last_error = NULL
                WHERE id = ?
                """;

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {

            DateTimeUtils.setUtcTimestamp(stmt, 1, publishedAt);
            stmt.setString(2, id);
            return stmt.executeUpdate();
        }
    }

    /**
     * Records a delivery failure, incrementing the retry count and storing the
     * error message.
     */
    public int recordFailure(String id, String lastError) throws SQLException {
        String sql = """
                UPDATE outbox_events
                SET retry_count = retry_count + 1, last_error = ?
                WHERE id = ?
                """;

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, lastError);
            stmt.setString(2, id);
            return stmt.executeUpdate();
        }
    }

    /**
     * Finds an outbox event by its ID.
     */
    public Optional<OutboxEvent> findById(String id) throws SQLException {
        String sql = """
                SELECT id, aggregate_type, aggregate_id, event_type, payload,
                       status, retry_count, last_error, created_at, published_at
                FROM outbox_events
                WHERE id = ?
                """;

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRow(rs));
                }
                return Optional.empty();
            }
        }
    }

    /**
     * Finds all outbox events for a specific aggregate ID (e.g. transferId).
     */
    public List<OutboxEvent> findByAggregateId(String aggregateId) throws SQLException {
        String sql = """
                SELECT id, aggregate_type, aggregate_id, event_type, payload,
                       status, retry_count, last_error, created_at, published_at
                FROM outbox_events
                WHERE aggregate_id = ?
                ORDER BY created_at ASC
                """;

        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, aggregateId);
            try (ResultSet rs = stmt.executeQuery()) {
                List<OutboxEvent> events = new ArrayList<>();
                while (rs.next()) {
                    events.add(mapRow(rs));
                }
                return events;
            }
        }
    }

    /**
     * Counts outbox events matching a specific status (e.g. PENDING, PUBLISHED).
     */
    public long countByStatus(String status) throws SQLException {
        String sql = "SELECT COUNT(*) FROM outbox_events WHERE status = ?";
        try (Connection conn = dataSource.getConnection();
                PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, status);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
                return 0L;
            }
        }
    }

    private OutboxEvent mapRow(ResultSet rs) throws SQLException {
        return new OutboxEvent(
                rs.getString("id"),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getString("payload"),
                rs.getString("status"),
                rs.getInt("retry_count"),
                rs.getString("last_error"),
                DateTimeUtils.getUtcInstant(rs, "created_at"),
                DateTimeUtils.getUtcInstant(rs, "published_at"));
    }
}
