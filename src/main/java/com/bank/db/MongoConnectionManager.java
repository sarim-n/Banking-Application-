package com.bank.db;

import com.bank.config.AppConfig;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;

/**
 * Manages the MongoDB Client for the Immutable Audit & Event Store.
 */
public class MongoConnectionManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(MongoConnectionManager.class);

    private final MongoClient mongoClient;
    private final MongoDatabase database;
    private final String databaseName;
    private final String uriString;

    public MongoConnectionManager(AppConfig config) {
        this.databaseName = config.getMongoDatabase();
        this.uriString = config.getMongoUri();

        ConnectionString connectionString = new ConnectionString(config.getMongoUri());

        MongoClientSettings settings = MongoClientSettings.builder()
                .applyConnectionString(connectionString)
                .applyToSocketSettings(builder ->
                        builder.connectTimeout(config.getMongoConnectTimeoutMs(), TimeUnit.MILLISECONDS))
                .applyToClusterSettings(builder ->
                        builder.serverSelectionTimeout(config.getMongoServerSelectionTimeoutMs(), TimeUnit.MILLISECONDS))
                .build();

        this.mongoClient = MongoClients.create(settings);
        this.database = mongoClient.getDatabase(databaseName);
        logger.info("Initialized MongoDB Client for database: {}", databaseName);
    }

    public MongoConnectionManager(MongoClient client, String databaseName, String uriString) {
        this.mongoClient = client;
        this.databaseName = databaseName;
        this.database = client.getDatabase(databaseName);
        this.uriString = uriString;
    }

    public MongoClient getClient() {
        return mongoClient;
    }

    public MongoDatabase getDatabase() {
        return database;
    }

    public String getDatabaseName() {
        return databaseName;
    }

    /**
     * Executes a MongoDB ping command to verify connectivity.
     */
    public HealthCheckResult checkHealth() {
        long start = System.currentTimeMillis();
        try {
            Document pingCommand = new Document("ping", 1);
            Document response = database.runCommand(pingCommand);
            long latency = System.currentTimeMillis() - start;

            Number ok = (Number) response.get("ok");
            if (ok != null && ok.doubleValue() == 1.0) {
                return HealthCheckResult.success("MongoDB-AuditStore", latency, "Connected successfully to database: " + databaseName);
            } else {
                return HealthCheckResult.failure("MongoDB-AuditStore", latency, "Ping returned non-OK status: " + response.toJson(), null);
            }
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            logger.warn("MongoDB health check failed: {}", e.getMessage());
            return HealthCheckResult.failure("MongoDB-AuditStore", latency, "Connection failed: " + e.getMessage(), e.getClass().getName());
        }
    }

    @Override
    public void close() {
        if (mongoClient != null) {
            logger.info("Closing MongoDB Client");
            mongoClient.close();
        }
    }
}

