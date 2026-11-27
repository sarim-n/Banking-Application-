package com.bank.stream;

import com.bank.repository.MongoAuditRepository;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Central coordinator and resource lifecycle manager for Server-Sent Events (SSE) log streaming.
 * Tracks and guarantees cleanup of:
 * - Active streaming sessions (network connections & HTTP responses)
 * - Open MongoDB cursors (TrackedCursor)
 * - Event listeners (StreamEventListener)
 * - Timers and scheduled background tasks (heartbeats)
 */
public class LogStreamManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(LogStreamManager.class);

    private final MongoAuditRepository mongoAuditRepository;
    private final ConcurrentHashMap<String, LogStreamSession> activeSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TrackedCursor> openCursors = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<StreamEventListener> activeListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService scheduler;
    private final Consumer<Document> repoAuditListener;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    // Precise metrics to verify zero resource accumulation under heavy stress
    private final AtomicInteger activeStreamCount = new AtomicInteger(0);
    private final AtomicLong totalStreamsOpened = new AtomicLong(0);
    private final AtomicLong totalStreamsClosed = new AtomicLong(0);

    private final AtomicInteger openCursorCount = new AtomicInteger(0);
    private final AtomicLong totalCursorsOpened = new AtomicLong(0);
    private final AtomicLong totalCursorsClosed = new AtomicLong(0);

    private final AtomicInteger activeTimerCount = new AtomicInteger(0);

    public LogStreamManager(MongoAuditRepository mongoAuditRepository) {
        this.mongoAuditRepository = mongoAuditRepository;
        this.scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().name("sse-heartbeat-", 0).factory());

        if (mongoAuditRepository != null) {
            this.repoAuditListener = this::broadcastLogEvent;
            mongoAuditRepository.addAuditListener(this.repoAuditListener);
        } else {
            this.repoAuditListener = null;
        }
    }

    /**
     * Registers a newly connected stream session.
     */
    public void registerSession(LogStreamSession session) {
        if (session == null || closed.get()) return;
        activeSessions.put(session.getSessionId(), session);
        activeStreamCount.incrementAndGet();
        totalStreamsOpened.incrementAndGet();
        logger.debug("Registered stream session [{}]. Active streams: {}", session.getSessionId(), activeStreamCount.get());
    }

    /**
     * Unregisters a disconnected or closed stream session.
     */
    public void unregisterSession(LogStreamSession session) {
        if (session == null) return;
        if (activeSessions.remove(session.getSessionId()) != null) {
            activeStreamCount.decrementAndGet();
            totalStreamsClosed.incrementAndGet();
            logger.debug("Unregistered stream session [{}]. Active streams: {}", session.getSessionId(), activeStreamCount.get());
        }
    }

    /**
     * Registers a newly opened MongoDB cursor.
     */
    public void registerCursor(TrackedCursor cursor) {
        if (cursor == null || closed.get()) return;
        openCursors.put(cursor.getCursorId(), cursor);
        openCursorCount.incrementAndGet();
        totalCursorsOpened.incrementAndGet();
        logger.debug("Registered MongoDB cursor [{}]. Open cursors: {}", cursor.getCursorId(), openCursorCount.get());
    }

    /**
     * Unregisters a closed MongoDB cursor.
     */
    public void unregisterCursor(TrackedCursor cursor) {
        if (cursor == null) return;
        if (openCursors.remove(cursor.getCursorId()) != null) {
            openCursorCount.decrementAndGet();
            totalCursorsClosed.incrementAndGet();
            logger.debug("Unregistered MongoDB cursor [{}]. Open cursors: {}", cursor.getCursorId(), openCursorCount.get());
        }
    }

    /**
     * Opens a tracked MongoDB cursor attached to a stream session.
     */
    public TrackedCursor openCursor(
            MongoCollection<Document> collection,
            Bson filter,
            Bson sort,
            int batchSize,
            LogStreamSession session
    ) {
        if (collection == null) {
            throw new IllegalArgumentException("MongoCollection cannot be null.");
        }
        FindIterable<Document> iterable = collection.find();
        if (filter != null) iterable.filter(filter);
        if (sort != null) iterable.sort(sort);
        if (batchSize > 0) iterable.batchSize(batchSize);

        MongoCursor<Document> rawCursor = iterable.cursor();
        String cursorId = "cur-" + UUID.randomUUID();
        String ownerId = session != null ? session.getSessionId() : "anonymous";

        TrackedCursor trackedCursor = new TrackedCursor(cursorId, ownerId, rawCursor, this);
        if (session != null) {
            session.registerResource(trackedCursor);
        }
        return trackedCursor;
    }

    /**
     * Schedules a periodic keep-alive heartbeat timer for an active session.
     */
    public ScheduledFuture<?> scheduleHeartbeat(LogStreamSession session, long intervalMs) {
        if (session == null || closed.get() || scheduler.isShutdown()) {
            return null;
        }

        activeTimerCount.incrementAndGet();
        ScheduledFuture<?> future = scheduler.scheduleWithFixedDelay(() -> {
            if (session.isClosed()) {
                return;
            }
            try {
                session.sendComment("ping");
            } catch (IOException e) {
                logger.debug("Heartbeat failed for stream [{}], closing: {}", session.getSessionId(), e.getMessage());
                session.close();
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);

        session.registerResource(() -> {
            future.cancel(true);
            activeTimerCount.decrementAndGet();
        });

        return future;
    }

    /**
     * Registers an event listener on this manager.
     */
    public void addListener(StreamEventListener listener) {
        if (listener != null && !closed.get()) {
            activeListeners.add(listener);
        }
    }

    /**
     * Removes an event listener from this manager.
     */
    public void removeListener(StreamEventListener listener) {
        if (listener != null) {
            activeListeners.remove(listener);
        }
    }

    /**
     * Broadcasts a new log event to all registered stream listeners.
     */
    public void broadcastLogEvent(Document doc) {
        if (doc == null || activeListeners.isEmpty() || closed.get()) return;
        for (StreamEventListener listener : activeListeners) {
            try {
                listener.onLogEvent(doc);
            } catch (Throwable t) {
                logger.debug("Error in stream event listener: {}", t.getMessage());
            }
        }
    }

    /**
     * Forcibly closes all active stream sessions and cursors (e.g. on server shutdown).
     */
    public void closeAll() {
        if (closed.compareAndSet(false, true)) {
            logger.info("Closing all active log streams and releasing all MongoDB cursors...");

            // Unhook repository listener
            if (mongoAuditRepository != null && repoAuditListener != null) {
                mongoAuditRepository.removeAuditListener(repoAuditListener);
            }

            // Close all active sessions
            for (LogStreamSession session : activeSessions.values()) {
                try {
                    session.close();
                } catch (Exception e) {
                    logger.debug("Error closing stream session: {}", e.getMessage());
                }
            }
            activeSessions.clear();
            activeStreamCount.set(0);

            // Close any dangling cursors
            for (TrackedCursor cursor : openCursors.values()) {
                try {
                    cursor.close();
                } catch (Exception e) {
                    logger.debug("Error closing cursor: {}", e.getMessage());
                }
            }
            openCursors.clear();
            openCursorCount.set(0);

            // Clear listeners and shutdown scheduler
            activeListeners.clear();
            scheduler.shutdownNow();
            activeTimerCount.set(0);

            logger.info("All log streams and cursors successfully cleaned up.");
        }
    }

    /**
     * Returns true if all cursors, streams, timers, and listeners are released.
     */
    public boolean isResourceClean() {
        return activeStreamCount.get() == 0
                && openCursorCount.get() == 0
                && activeListeners.isEmpty()
                && activeTimerCount.get() == 0;
    }

    // --- Metric Getters ---

    public int getActiveStreamCount() {
        return activeStreamCount.get();
    }

    public long getTotalStreamsOpened() {
        return totalStreamsOpened.get();
    }

    public long getTotalStreamsClosed() {
        return totalStreamsClosed.get();
    }

    public int getOpenCursorCount() {
        return openCursorCount.get();
    }

    public long getTotalCursorsOpened() {
        return totalCursorsOpened.get();
    }

    public long getTotalCursorsClosed() {
        return totalCursorsClosed.get();
    }

    public int getActiveListenerCount() {
        return activeListeners.size();
    }

    public int getActiveTimerCount() {
        return activeTimerCount.get();
    }

    public MongoAuditRepository getMongoAuditRepository() {
        return mongoAuditRepository;
    }

    public Collection<LogStreamSession> getActiveSessions() {
        return activeSessions.values();
    }

    @Override
    public void close() {
        closeAll();
    }
}
