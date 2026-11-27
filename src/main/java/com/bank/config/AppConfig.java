package com.bank.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Central application configuration.
 * Resolves settings through a 3-tier hierarchy:
 * 1. System environment variables (highest priority)
 * 2. Local .env file (if present in working directory)
 * 3. application.properties (bundled classpath defaults)
 */
public final class AppConfig {

    private static final Logger logger = LoggerFactory.getLogger(AppConfig.class);

    private final int serverPort;
    private final String serverHost;
    private final String appEnv;

    // SQL Settings
    private final String sqlJdbcUrl;
    private final String sqlUser;
    private final String sqlPassword;
    private final int sqlMaxPoolSize;
    private final int sqlMinIdle;
    private final long sqlConnectionTimeoutMs;

    // MongoDB Settings
    private final String mongoUri;
    private final String mongoDatabase;
    private final int mongoConnectTimeoutMs;
    private final int mongoServerSelectionTimeoutMs;

    private AppConfig(Builder builder) {
        this.serverPort = builder.serverPort;
        this.serverHost = builder.serverHost;
        this.appEnv = builder.appEnv;

        this.sqlJdbcUrl = builder.sqlJdbcUrl;
        this.sqlUser = builder.sqlUser;
        this.sqlPassword = builder.sqlPassword;
        this.sqlMaxPoolSize = builder.sqlMaxPoolSize;
        this.sqlMinIdle = builder.sqlMinIdle;
        this.sqlConnectionTimeoutMs = builder.sqlConnectionTimeoutMs;

        this.mongoUri = builder.mongoUri;
        this.mongoDatabase = builder.mongoDatabase;
        this.mongoConnectTimeoutMs = builder.mongoConnectTimeoutMs;
        this.mongoServerSelectionTimeoutMs = builder.mongoServerSelectionTimeoutMs;
    }

    public static AppConfig load() {
        return load(Paths.get(".env"));
    }

    public static AppConfig load(Path envFilePath) {
        Properties properties = loadClasspathProperties();
        Map<String, String> dotEnv = loadDotEnv(envFilePath);

        Builder builder = new Builder();

        builder.serverPort = Integer.parseInt(resolve("SERVER_PORT", "server.port", dotEnv, properties, "8080"));
        builder.serverHost = resolve("SERVER_HOST", "server.host", dotEnv, properties, "0.0.0.0");
        builder.appEnv = resolve("APP_ENV", "app.env", dotEnv, properties, "development");

        builder.sqlJdbcUrl = resolve("SQL_JDBC_URL", "sql.jdbc.url", dotEnv, properties, "jdbc:postgresql://localhost:5432/banking_ledger");
        builder.sqlUser = resolve("SQL_USER", "sql.user", dotEnv, properties, "banking_user");
        builder.sqlPassword = resolve("SQL_PASSWORD", "sql.password", dotEnv, properties, "banking_password");
        builder.sqlMaxPoolSize = Integer.parseInt(resolve("SQL_MAX_POOL_SIZE", "sql.max.pool.size", dotEnv, properties, "10"));
        builder.sqlMinIdle = Integer.parseInt(resolve("SQL_MIN_IDLE", "sql.min.idle", dotEnv, properties, "2"));
        builder.sqlConnectionTimeoutMs = Long.parseLong(resolve("SQL_CONNECTION_TIMEOUT_MS", "sql.connection.timeout.ms", dotEnv, properties, "5000"));

        builder.mongoUri = resolve("MONGO_URI", "mongo.uri", dotEnv, properties, "mongodb://banking_user:banking_password@localhost:27017/banking_audit?authSource=admin");
        builder.mongoDatabase = resolve("MONGO_DATABASE", "mongo.database", dotEnv, properties, "banking_audit");
        builder.mongoConnectTimeoutMs = Integer.parseInt(resolve("MONGO_CONNECT_TIMEOUT_MS", "mongo.connect.timeout.ms", dotEnv, properties, "5000"));
        builder.mongoServerSelectionTimeoutMs = Integer.parseInt(resolve("MONGO_SERVER_SELECTION_TIMEOUT_MS", "mongo.server.selection.timeout.ms", dotEnv, properties, "5000"));

        return new AppConfig(builder);
    }

    private static String resolve(String envVar, String propKey, Map<String, String> dotEnv, Properties properties, String defaultValue) {
        // 1. Environment variable
        String envValue = System.getenv(envVar);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        // 2. .env file
        String dotEnvValue = dotEnv.get(envVar);
        if (dotEnvValue != null && !dotEnvValue.isBlank()) {
            return dotEnvValue.trim();
        }

        // 3. application.properties
        String propValue = properties.getProperty(propKey);
        if (propValue != null && !propValue.isBlank()) {
            return propValue.trim();
        }

        return defaultValue;
    }

    private static Properties loadClasspathProperties() {
        Properties properties = new Properties();
        try (InputStream is = AppConfig.class.getClassLoader().getResourceAsStream("application.properties")) {
            if (is != null) {
                properties.load(is);
            }
        } catch (IOException e) {
            logger.warn("Failed to load application.properties from classpath: {}", e.getMessage());
        }
        return properties;
    }

    private static Map<String, String> loadDotEnv(Path envPath) {
        Map<String, String> values = new HashMap<>();
        if (envPath == null || !Files.exists(envPath)) {
            return values;
        }

        try (BufferedReader reader = Files.newBufferedReader(envPath)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int idx = line.indexOf('=');
                if (idx > 0) {
                    String key = line.substring(0, idx).trim();
                    String val = line.substring(idx + 1).trim();
                    if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                        val = val.substring(1, val.length() - 1);
                    }
                    values.put(key, val);
                }
            }
        } catch (IOException e) {
            logger.warn("Could not read .env file at {}: {}", envPath, e.getMessage());
        }
        return values;
    }

    // Getters
    public int getServerPort() { return serverPort; }
    public String getServerHost() { return serverHost; }
    public String getAppEnv() { return appEnv; }

    public String getSqlJdbcUrl() { return sqlJdbcUrl; }
    public String getSqlUser() { return sqlUser; }
    public String getSqlPassword() { return sqlPassword; }
    public int getSqlMaxPoolSize() { return sqlMaxPoolSize; }
    public int getSqlMinIdle() { return sqlMinIdle; }
    public long getSqlConnectionTimeoutMs() { return sqlConnectionTimeoutMs; }

    public String getMongoUri() { return mongoUri; }
    public String getMongoDatabase() { return mongoDatabase; }
    public int getMongoConnectTimeoutMs() { return mongoConnectTimeoutMs; }
    public int getMongoServerSelectionTimeoutMs() { return mongoServerSelectionTimeoutMs; }

    public String toSafeString() {
        return "AppConfig{" +
                "serverPort=" + serverPort +
                ", serverHost='" + serverHost + '\'' +
                ", appEnv='" + appEnv + '\'' +
                ", sqlJdbcUrl='" + sqlJdbcUrl + '\'' +
                ", sqlUser='" + sqlUser + '\'' +
                ", sqlPassword='[PROTECTED]'" +
                ", sqlMaxPoolSize=" + sqlMaxPoolSize +
                ", mongoUri='" + sanitizeMongoUri(mongoUri) + '\'' +
                ", mongoDatabase='" + mongoDatabase + '\'' +
                '}';
    }

    private static String sanitizeMongoUri(String uri) {
        if (uri == null) return "null";
        return uri.replaceAll(":[^@]+@", ":****@");
    }

    public static class Builder {
        private int serverPort;
        private String serverHost;
        private String appEnv;
        private String sqlJdbcUrl;
        private String sqlUser;
        private String sqlPassword;
        private int sqlMaxPoolSize;
        private int sqlMinIdle;
        private long sqlConnectionTimeoutMs;
        private String mongoUri;
        private String mongoDatabase;
        private int mongoConnectTimeoutMs;
        private int mongoServerSelectionTimeoutMs;

        public Builder serverPort(int port) { this.serverPort = port; return this; }
        public Builder serverHost(String host) { this.serverHost = host; return this; }
        public Builder appEnv(String env) { this.appEnv = env; return this; }
        public Builder sqlJdbcUrl(String url) { this.sqlJdbcUrl = url; return this; }
        public Builder sqlUser(String user) { this.sqlUser = user; return this; }
        public Builder sqlPassword(String password) { this.sqlPassword = password; return this; }
        public Builder sqlMaxPoolSize(int size) { this.sqlMaxPoolSize = size; return this; }
        public Builder sqlMinIdle(int idle) { this.sqlMinIdle = idle; return this; }
        public Builder sqlConnectionTimeoutMs(long timeout) { this.sqlConnectionTimeoutMs = timeout; return this; }
        public Builder mongoUri(String uri) { this.mongoUri = uri; return this; }
        public Builder mongoDatabase(String db) { this.mongoDatabase = db; return this; }
        public Builder mongoConnectTimeoutMs(int timeout) { this.mongoConnectTimeoutMs = timeout; return this; }
        public Builder mongoServerSelectionTimeoutMs(int timeout) { this.mongoServerSelectionTimeoutMs = timeout; return this; }

        public AppConfig build() {
            return new AppConfig(this);
        }
    }
}

