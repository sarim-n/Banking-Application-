package com.bank.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AppConfigTest {

    @Test
    @DisplayName("Loads default configuration from application.properties")
    void testDefaultConfig() {
        AppConfig config = AppConfig.load(Path.of("non_existent_env_file"));

        assertEquals(8080, config.getServerPort());
        assertEquals("0.0.0.0", config.getServerHost());
        assertEquals("development", config.getAppEnv());
        assertTrue(config.getSqlJdbcUrl().contains("banking_ledger"));
        assertEquals("banking_user", config.getSqlUser());
        assertEquals("banking_password", config.getSqlPassword());
        assertTrue(config.getMongoUri().contains("banking_audit"));
        assertEquals("banking_audit", config.getMongoDatabase());
    }

    @Test
    @DisplayName("Local .env file overrides default properties")
    void testDotEnvOverride(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve(".env");
        String content = """
                SERVER_PORT=9090
                SQL_USER=custom_sql_user
                SQL_PASSWORD=secret_sql_pass
                MONGO_DATABASE=custom_audit_db
                """;
        Files.writeString(envFile, content);

        AppConfig config = AppConfig.load(envFile);

        assertEquals(9090, config.getServerPort());
        assertEquals("custom_sql_user", config.getSqlUser());
        assertEquals("secret_sql_pass", config.getSqlPassword());
        assertEquals("custom_audit_db", config.getMongoDatabase());
    }

    @Test
    @DisplayName("Safe string representation redacts sensitive passwords and credentials")
    void testSafeStringRedaction() {
        AppConfig config = AppConfig.load(Path.of("non_existent_env_file"));
        String safeString = config.toSafeString();

        assertFalse(safeString.contains(config.getSqlPassword()), "Safe string must not reveal raw SQL password");
        assertTrue(safeString.contains("[PROTECTED]"), "Safe string should indicate protected password");
        assertFalse(safeString.contains(":banking_password@"), "Safe string must not reveal MongoDB password in URI");
    }
}
