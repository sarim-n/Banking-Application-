package com.bank.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Automatically initializes SQL database schema for accounts and transfers.
 * Compatible with both PostgreSQL and H2 (PostgreSQL compatibility mode).
 */
public class DatabaseSchemaInitializer {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseSchemaInitializer.class);

    private static final String CREATE_ACCOUNTS_TABLE = """
            CREATE TABLE IF NOT EXISTS accounts (
                id VARCHAR(64) PRIMARY KEY,
                user_id VARCHAR(64),
                balance NUMERIC(15, 2) NOT NULL,
                currency VARCHAR(3) NOT NULL DEFAULT 'USD',
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP NOT NULL,
                CONSTRAINT check_positive_balance CHECK (balance >= 0)
            );
            """;

    private static final String CREATE_TRANSFERS_TABLE = """
            CREATE TABLE IF NOT EXISTS transfers (
                id VARCHAR(64) PRIMARY KEY,
                source_account_id VARCHAR(64) NOT NULL,
                destination_account_id VARCHAR(64) NOT NULL,
                amount NUMERIC(15, 2) NOT NULL,
                currency VARCHAR(3) NOT NULL DEFAULT 'USD',
                status VARCHAR(32) NOT NULL,
                created_at TIMESTAMP NOT NULL,
                CONSTRAINT check_positive_amount CHECK (amount > 0)
            );
            """;

    private static final String CREATE_TRANSFERS_INDEX_SRC = """
            CREATE INDEX IF NOT EXISTS idx_transfers_source ON transfers(source_account_id);
            """;

    private static final String CREATE_TRANSFERS_INDEX_DST = """
            CREATE INDEX IF NOT EXISTS idx_transfers_dest ON transfers(destination_account_id);
            """;

    private static final String CREATE_OUTBOX_TABLE = """
            CREATE TABLE IF NOT EXISTS outbox_events (
                id VARCHAR(64) PRIMARY KEY,
                aggregate_type VARCHAR(32) NOT NULL,
                aggregate_id VARCHAR(64) NOT NULL,
                event_type VARCHAR(64) NOT NULL,
                payload TEXT NOT NULL,
                status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
                retry_count INT NOT NULL DEFAULT 0,
                last_error TEXT,
                created_at TIMESTAMP NOT NULL,
                published_at TIMESTAMP
            );
            """;

    private static final String CREATE_OUTBOX_INDEX_STATUS = """
            CREATE INDEX IF NOT EXISTS idx_outbox_status ON outbox_events(status);
            """;

    private static final String CREATE_OUTBOX_INDEX_CREATED = """
            CREATE INDEX IF NOT EXISTS idx_outbox_created ON outbox_events(created_at);
            """;

    private static final String CREATE_USERS_TABLE = """
            CREATE TABLE IF NOT EXISTS users (
                id VARCHAR(64) PRIMARY KEY,
                username VARCHAR(64) UNIQUE NOT NULL,
                password_hash VARCHAR(128) NOT NULL,
                created_at TIMESTAMP NOT NULL
            );
            """;

    private static final String CREATE_REFRESH_TOKENS_TABLE = """
            CREATE TABLE IF NOT EXISTS refresh_tokens (
                id VARCHAR(64) PRIMARY KEY,
                user_id VARCHAR(64) NOT NULL,
                token_hash VARCHAR(64) UNIQUE NOT NULL,
                family_id VARCHAR(64) NOT NULL,
                status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                replaced_by_hash VARCHAR(64),
                created_at TIMESTAMP NOT NULL,
                expires_at TIMESTAMP NOT NULL,
                rotated_at TIMESTAMP,
                revoked_at TIMESTAMP
            );
            """;

    private static final String CREATE_REFRESH_TOKENS_INDEX_USER = """
            CREATE INDEX IF NOT EXISTS idx_refresh_tokens_user ON refresh_tokens(user_id);
            """;

    private static final String CREATE_REFRESH_TOKENS_INDEX_HASH = """
            CREATE INDEX IF NOT EXISTS idx_refresh_tokens_hash ON refresh_tokens(token_hash);
            """;

    public static void initialize(DataSource dataSource) throws SQLException {
        if (dataSource == null) {
            logger.warn("DataSource is null, skipping schema initialization.");
            return;
        }

        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {

            logger.info("Initializing SQL schema for accounts, transfers, outbox, and authentication...");
            stmt.execute(CREATE_ACCOUNTS_TABLE);
            stmt.execute(CREATE_TRANSFERS_TABLE);
            stmt.execute(CREATE_TRANSFERS_INDEX_SRC);
            stmt.execute(CREATE_TRANSFERS_INDEX_DST);
            stmt.execute(CREATE_OUTBOX_TABLE);
            stmt.execute(CREATE_OUTBOX_INDEX_STATUS);
            stmt.execute(CREATE_OUTBOX_INDEX_CREATED);
            stmt.execute(CREATE_USERS_TABLE);
            stmt.execute(CREATE_REFRESH_TOKENS_TABLE);
            stmt.execute(CREATE_REFRESH_TOKENS_INDEX_USER);
            stmt.execute(CREATE_REFRESH_TOKENS_INDEX_HASH);
            logger.info("SQL schema successfully initialized.");
        }
    }
}

