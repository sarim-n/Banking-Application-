package com.bank.repository;

import com.bank.logging.LogSanitizer;
import com.bank.model.OutboxEvent;
import com.bank.util.DateTimeUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static com.mongodb.client.model.Filters.eq;

/**
 * Repository for persisting immutable transaction audit logs and request logs
 * in MongoDB.
 * Integrates enterprise sanitization to guarantee sensitive credentials
 * (passwords, tokens,
 * credit cards, authorization headers) are never persisted.
 */
public class MongoAuditRepository {

    private static final Logger logger = LoggerFactory.getLogger(MongoAuditRepository.class);
    public static final String DEFAULT_AUDIT_COLLECTION = "audit_logs";
    public static final String DEFAULT_REQUEST_LOG_COLLECTION = "request_logs";

    private final MongoDatabase database;
    private final MongoCollection<Document> auditCollection;
    private final MongoCollection<Document> requestLogCollection;
    private final ObjectMapper objectMapper;
    private final LogSanitizer sanitizer;
    private final CopyOnWriteArrayList<Consumer<Document>> auditListeners = new CopyOnWriteArrayList<>();

    public MongoAuditRepository(MongoDatabase database) {
        this(database, DEFAULT_AUDIT_COLLECTION, DEFAULT_REQUEST_LOG_COLLECTION, LogSanitizer.getDefault());
    }

    public MongoAuditRepository(MongoDatabase database, String auditCollectionName) {
        this(database, auditCollectionName, DEFAULT_REQUEST_LOG_COLLECTION, LogSanitizer.getDefault());
    }

    public MongoAuditRepository(
            MongoDatabase database,
            String auditCollectionName,
            String requestLogCollectionName,
            LogSanitizer sanitizer) {
        this.database = database;
        this.auditCollection = database.getCollection(auditCollectionName);
        this.requestLogCollection = database.getCollection(requestLogCollectionName);
        this.objectMapper = new ObjectMapper();
        this.sanitizer = sanitizer != null ? sanitizer : LogSanitizer.getDefault();
        ensureIndexes();
    }

    /**
     * Initializes necessary indexes for performance and idempotency.
     */
    private void ensureIndexes() {
        try {
            auditCollection.createIndex(Indexes.ascending("eventId"), new IndexOptions().unique(true));
            auditCollection.createIndex(Indexes.ascending("transferId"));
            auditCollection.createIndex(Indexes.descending("timestamp"));

            requestLogCollection.createIndex(Indexes.descending("timestamp"));
            requestLogCollection.createIndex(Indexes.ascending("path"));
            logger.debug("Initialized indexes on MongoDB audit and request collections.");
        } catch (Exception e) {
            logger.warn("Could not ensure indexes on MongoDB collections: {}", e.getMessage());
        }
    }

    /**
     * Idempotently saves an audit event to MongoDB with automated log sanitization.
     */
    public boolean saveAuditEvent(OutboxEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("OutboxEvent cannot be null.");
        }

        Document doc = new Document();
        doc.put("eventId", event.id());
        doc.put("aggregateType", event.aggregateType());
        doc.put("aggregateId", event.aggregateId());
        doc.put("eventType", event.eventType());

        // Standardize timestamp formatting to ISO 8601 UTC with millisecond precision
        String timestampStr = DateTimeUtils.formatIsoMillis(event.createdAt());
        doc.put("timestamp", timestampStr);
        doc.put("persistedAt", DateTimeUtils.formatIsoMillis(DateTimeUtils.now()));

        // Parse and sanitize payload before persistence
        String sanitizedPayload = sanitizer.sanitizeJson(event.payload());
        try {
            if (sanitizedPayload != null && !sanitizedPayload.isBlank()) {
                JsonNode jsonNode = objectMapper.readTree(sanitizedPayload);
                if (jsonNode.has("transferId"))
                    doc.put("transferId", jsonNode.get("transferId").asText());
                if (jsonNode.has("sourceAccountId"))
                    doc.put("sourceAccountId", jsonNode.get("sourceAccountId").asText());
                if (jsonNode.has("destinationAccountId"))
                    doc.put("destinationAccountId", jsonNode.get("destinationAccountId").asText());
                if (jsonNode.has("amount"))
                    doc.put("amount", jsonNode.get("amount").asDouble());
                if (jsonNode.has("currency"))
                    doc.put("currency", jsonNode.get("currency").asText());
                if (jsonNode.has("status"))
                    doc.put("status", jsonNode.get("status").asText());
            }
        } catch (Exception e) {
            logger.debug("Could not parse payload as structured JSON: {}", e.getMessage());
        }

        doc.put("payload", sanitizedPayload);

        // Sanitize entire document tree as defense-in-depth
        Document cleanDoc = sanitizer.sanitizeDocument(doc);

        ReplaceOptions options = new ReplaceOptions().upsert(true);
        auditCollection.replaceOne(eq("eventId", event.id()), cleanDoc, options);
        logger.debug("Idempotently recorded sanitized audit log in MongoDB for event: {}", event.id());
        notifyAuditListeners(cleanDoc);
        return true;
    }

    /**
     * Directly inserts an audit document (e.g. for testing or external events).
     */
    public void saveAuditDocument(Document doc) {
        if (doc != null) {
            auditCollection.insertOne(doc);
            notifyAuditListeners(doc);
        }
    }

    /**
     * Directly inserts a request log document (e.g. for testing or external events).
     */
    public void saveRequestDocument(Document doc) {
        if (doc != null) {
            requestLogCollection.insertOne(doc);
            notifyAuditListeners(doc);
        }
    }

    /**
     * Logs and persists incoming HTTP request details to MongoDB safely.
     * Guarantees Authorization headers are never logged or persisted,
     * and request payloads have sensitive fields masked.
     */
    public Document saveRequestAudit(
            String method,
            String path,
            Map<String, List<String>> headers,
            String body,
            int statusCode) {
        try {
            Document logDoc = new Document();
            logDoc.put("id", UUID.randomUUID().toString());
            logDoc.put("method", method != null ? method.toUpperCase() : "UNKNOWN");
            logDoc.put("path", path);
            logDoc.put("statusCode", statusCode);
            logDoc.put("timestamp", DateTimeUtils.formatIsoMillis(DateTimeUtils.now()));

            // Strictly sanitize headers: drops Authorization and Proxy-Authorization
            Map<String, List<String>> safeHeaders = sanitizer.sanitizeHeaders(headers);
            Document headersDoc = new Document();
            for (Map.Entry<String, List<String>> h : safeHeaders.entrySet()) {
                headersDoc.put(h.getKey(), h.getValue());
            }
            logDoc.put("headers", headersDoc);

            // Sanitize request body if present
            if (body != null && !body.isBlank()) {
                String cleanBody = sanitizer.sanitizeJson(body);
                logDoc.put("body", cleanBody);
                try {
                    JsonNode bodyNode = objectMapper.readTree(cleanBody);
                    logDoc.put("structuredBody", Document.parse(cleanBody));
                } catch (Exception ignored) {
                    // Not valid JSON; leave sanitized text in body field
                }
            }

            // Defense in depth
            Document sanitizedLogDoc = sanitizer.sanitizeDocument(logDoc);
            requestLogCollection.insertOne(sanitizedLogDoc);
            notifyAuditListeners(sanitizedLogDoc);
            return sanitizedLogDoc;
        } catch (Throwable t) {
            // Never crash the request being processed
            logger.warn("Could not persist request audit log to MongoDB: {}", t.getMessage());
            return null;
        }
    }

    public Optional<Document> findByEventId(String eventId) {
        Document found = auditCollection.find(eq("eventId", eventId)).first();
        return Optional.ofNullable(found);
    }

    public List<Document> findByTransferId(String transferId) {
        List<Document> list = new ArrayList<>();
        auditCollection.find(eq("transferId", transferId)).into(list);
        return list;
    }

    public List<Document> findRequestLogs() {
        List<Document> list = new ArrayList<>();
        requestLogCollection.find().into(list);
        return list;
    }

    public long count() {
        return auditCollection.countDocuments();
    }

    public long countRequestLogs() {
        return requestLogCollection.countDocuments();
    }

    public List<Document> findAll() {
        List<Document> list = new ArrayList<>();
        auditCollection.find().into(list);
        return list;
    }

    public MongoCollection<Document> getCollection() {
        return auditCollection;
    }

    public MongoCollection<Document> getRequestLogCollection() {
        return requestLogCollection;
    }

    public MongoDatabase getDatabase() {
        return database;
    }

    public LogSanitizer getSanitizer() {
        return sanitizer;
    }

    public void addAuditListener(Consumer<Document> listener) {
        if (listener != null) {
            auditListeners.add(listener);
        }
    }

    public void removeAuditListener(Consumer<Document> listener) {
        if (listener != null) {
            auditListeners.remove(listener);
        }
    }

    public int getActiveListenerCount() {
        return auditListeners.size();
    }

    private void notifyAuditListeners(Document doc) {
        if (doc == null || auditListeners.isEmpty())
            return;
        for (Consumer<Document> listener : auditListeners) {
            try {
                listener.accept(doc);
            } catch (Throwable t) {
                logger.debug("Listener notification error: {}", t.getMessage());
            }
        }
    }

    public MongoCursor<Document> openAuditCursor(Bson filter, Bson sort, int batchSize) {
        FindIterable<Document> iterable = auditCollection.find();
        if (filter != null)
            iterable.filter(filter);
        if (sort != null)
            iterable.sort(sort);
        if (batchSize > 0)
            iterable.batchSize(batchSize);
        return iterable.cursor();
    }

    public MongoCursor<Document> openRequestLogCursor(Bson filter, Bson sort, int batchSize) {
        FindIterable<Document> iterable = requestLogCollection.find();
        if (filter != null)
            iterable.filter(filter);
        if (sort != null)
            iterable.sort(sort);
        if (batchSize > 0)
            iterable.batchSize(batchSize);
        return iterable.cursor();
    }
}
