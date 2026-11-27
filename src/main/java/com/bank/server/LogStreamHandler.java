package com.bank.server;

import com.bank.logging.LogSanitizer;
import com.bank.stream.LogStreamManager;
import com.bank.stream.LogStreamSession;
import com.bank.stream.StreamEventListener;
import com.bank.stream.TrackedCursor;
import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP Handler for GET /api/logs/stream using Server-Sent Events (SSE).
 * Streams real-time and historical sanitized log records from MongoDB.
 *
 * Guarantees comprehensive cleanup of:
 * - Cursors (via TrackedCursor)
 * - Timers and heartbeats
 * - Event listeners
 * - Streams and network sockets
 * - Background virtual threads
 * under client disconnects, socket aborts, MongoDB failures, or stream completion.
 */
public class LogStreamHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(LogStreamHandler.class);

    private final LogStreamManager logStreamManager;
    private final LogSanitizer sanitizer;

    public LogStreamHandler(LogStreamManager logStreamManager) {
        this.logStreamManager = logStreamManager;
        this.sanitizer = LogSanitizer.getDefault();
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();

        if (!"GET".equalsIgnoreCase(method)) {
            byte[] errorBytes = "{\"success\":false,\"error\":\"METHOD_NOT_ALLOWED\",\"message\":\"Only GET method is supported for log streaming.\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(405, errorBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(errorBytes);
            }
            return;
        }

        if (logStreamManager == null || logStreamManager.getMongoAuditRepository() == null) {
            byte[] errorBytes = "{\"success\":false,\"error\":\"SERVICE_UNAVAILABLE\",\"message\":\"MongoDB audit repository is not configured.\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, errorBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(errorBytes);
            }
            return;
        }

        // Parse query parameters
        Map<String, String> queryParams = parseQueryParams(exchange.getRequestURI().getRawQuery());
        int limit = parseInt(queryParams.get("limit"), -1);
        boolean fromBeginning = !"false".equalsIgnoreCase(queryParams.get("fromBeginning"));
        long heartbeatMs = parseLong(queryParams.get("heartbeatMs"), 250L);
        long pollIntervalMs = parseLong(queryParams.get("pollIntervalMs"), 100L);

        // Standard SSE Headers
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");

        // 0 indicates Chunked Transfer Encoding in com.sun.net.httpserver
        exchange.sendResponseHeaders(200, 0);

        String sessionId = "stream-" + UUID.randomUUID();
        LogStreamSession session = new LogStreamSession(sessionId, exchange, exchange.getResponseBody(), logStreamManager);
        logStreamManager.registerSession(session);

        AtomicInteger eventsSent = new AtomicInteger(0);

        // Real-time Push Notification Listener
        StreamEventListener pushListener = (Document doc) -> {
            if (session.isClosed()) return;
            try {
                Document cleanDoc = sanitizer.sanitizeDocument(doc);
                session.sendEvent("log", cleanDoc.toJson());
                int count = eventsSent.incrementAndGet();
                if (limit > 0 && count >= limit) {
                    session.close();
                }
            } catch (IOException e) {
                logger.debug("Socket broken on push event for [{}], closing: {}", sessionId, e.getMessage());
                session.close();
            }
        };

        session.setListener(pushListener);
        logStreamManager.addListener(pushListener);

        // Schedule keep-alive heartbeat timer
        ScheduledFuture<?> heartbeatTask = logStreamManager.scheduleHeartbeat(session, heartbeatMs);
        session.setHeartbeatTask(heartbeatTask);

        try {
            // Send initial connection confirmation event
            String nowIso = com.bank.util.DateTimeUtils.formatIsoMillis(com.bank.util.DateTimeUtils.now());
            session.sendEvent("connected", "{\"status\":\"CONNECTED\",\"streamId\":\"" + sessionId + "\",\"timestamp\":\"" + nowIso + "\"}");

            MongoCollection<Document> collection = logStreamManager.getMongoAuditRepository().getCollection();
            ObjectId lastSeenId = null;

            // 1. Initial replay of existing records
            if (fromBeginning) {
                try (TrackedCursor cursor = logStreamManager.openCursor(collection, null, Sorts.ascending("_id"), 50, session)) {
                    while (cursor.hasNext() && !session.isClosed()) {
                        Document doc = cursor.next();
                        lastSeenId = doc.getObjectId("_id");
                        Document cleanDoc = sanitizer.sanitizeDocument(doc);
                        session.sendEvent("log", cleanDoc.toJson());
                        int count = eventsSent.incrementAndGet();
                        if (limit > 0 && count >= limit) {
                            return; // finished normally
                        }
                    }
                }
            }

            // 2. Continuous polling loop to capture new documents written directly
            while (!session.isClosed() && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException e) {
                    break;
                }

                if (session.isClosed()) break;

                Bson filter = (lastSeenId != null) ? Filters.gt("_id", lastSeenId) : null;
                try (TrackedCursor cursor = logStreamManager.openCursor(collection, filter, Sorts.ascending("_id"), 50, session)) {
                    while (cursor.hasNext() && !session.isClosed()) {
                        Document doc = cursor.next();
                        lastSeenId = doc.getObjectId("_id");
                        Document cleanDoc = sanitizer.sanitizeDocument(doc);
                        session.sendEvent("log", cleanDoc.toJson());
                        int count = eventsSent.incrementAndGet();
                        if (limit > 0 && count >= limit) {
                            return; // finished normally
                        }
                    }
                }
            }

        } catch (IOException e) {
            // Expected client disconnection / socket reset
            logger.debug("Client stream connection closed for [{}]: {}", sessionId, e.getMessage());
        } catch (MongoException e) {
            logger.warn("MongoDB failure during stream [{}]: {}", sessionId, e.getMessage());
            try {
                session.sendEvent("error", "{\"error\":\"MONGODB_FAILURE\",\"message\":\"" + sanitizer.sanitizeText(e.getMessage()) + "\"}");
            } catch (Exception ignore) {}
        } catch (Exception e) {
            logger.warn("Unexpected stream error for [{}]: {}", sessionId, e.getMessage());
        } finally {
            // Guaranteed cleanup of cursors, sockets, timers, and listeners
            session.close();
        }
    }

    private Map<String, String> parseQueryParams(String rawQuery) {
        Map<String, String> map = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return map;
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                map.put(pair.substring(0, idx), pair.substring(idx + 1));
            } else if (!pair.isBlank()) {
                map.put(pair, "");
            }
        }
        return map;
    }

    private int parseInt(String val, int defaultVal) {
        if (val == null) return defaultVal;
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private long parseLong(String val, long defaultVal) {
        if (val == null) return defaultVal;
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }
}
