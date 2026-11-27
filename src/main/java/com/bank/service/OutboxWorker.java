package com.bank.service;

import com.bank.model.OutboxEvent;
import com.bank.repository.MongoAuditRepository;
import com.bank.repository.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Resilient background worker implementing the Transactional Outbox Pattern.
 * Continuously polls SQL for pending outbox events and delivers them to MongoDB.
 *
 * Guarantees:
 * 1. At-least-once delivery with exponential / retry tracking in SQL.
 * 2. Idempotent MongoDB persistence preventing duplicate audit entries.
 * 3. Never affects, alters, or duplicates financial ledger transfers.
 * 4. Resilient to temporary MongoDB outages (retries until restored).
 */
public class OutboxWorker implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(OutboxWorker.class);

    public static final int DEFAULT_BATCH_SIZE = 50;
    public static final long DEFAULT_POLL_INTERVAL_MS = 500L;

    private final OutboxRepository outboxRepository;
    private final MongoAuditRepository mongoAuditRepository;
    private final int batchSize;
    private final long pollIntervalMs;

    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public OutboxWorker(OutboxRepository outboxRepository, MongoAuditRepository mongoAuditRepository) {
        this(outboxRepository, mongoAuditRepository, DEFAULT_BATCH_SIZE, DEFAULT_POLL_INTERVAL_MS);
    }

    public OutboxWorker(
            OutboxRepository outboxRepository,
            MongoAuditRepository mongoAuditRepository,
            int batchSize,
            long pollIntervalMs
    ) {
        this.outboxRepository = outboxRepository;
        this.mongoAuditRepository = mongoAuditRepository;
        this.batchSize = batchSize;
        this.pollIntervalMs = pollIntervalMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "outbox-worker");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Starts the periodic background poll loop.
     */
    public synchronized void start() {
        if (running.compareAndSet(false, true)) {
            logger.info("Starting OutboxWorker (poll interval: {} ms, batch size: {})...", pollIntervalMs, batchSize);
            scheduler.scheduleWithFixedDelay(
                    this::safePollAndDeliver,
                    100,
                    pollIntervalMs,
                    TimeUnit.MILLISECONDS
            );
        }
    }

    /**
     * Triggers an immediate asynchronous processing run.
     */
    public void trigger() {
        if (running.get()) {
            scheduler.execute(this::safePollAndDeliver);
        }
    }

    private void safePollAndDeliver() {
        try {
            processPendingEvents();
        } catch (Throwable t) {
            logger.warn("Unexpected error in OutboxWorker poll loop: {}", t.getMessage());
        }
    }

    /**
     * Synchronously processes a batch of pending outbox events.
     * Can be invoked directly by tests or the background scheduler.
     *
     * @return the number of events successfully published in this execution
     */
    public int processPendingEvents() {
        List<OutboxEvent> pendingEvents;
        try {
            pendingEvents = outboxRepository.findPending(batchSize);
        } catch (SQLException e) {
            logger.warn("OutboxWorker: Failed to query pending outbox events from SQL: {}", e.getMessage());
            return 0;
        }

        if (pendingEvents.isEmpty()) {
            return 0;
        }

        logger.debug("OutboxWorker: Found {} pending events to process.", pendingEvents.size());
        int successCount = 0;

        for (OutboxEvent event : pendingEvents) {
            try {
                // 1. Deliver to MongoDB with idempotent upsert
                mongoAuditRepository.saveAuditEvent(event);

                // 2. Mark event PUBLISHED in SQL outbox
                outboxRepository.markPublished(event.id(), com.bank.util.DateTimeUtils.now());
                successCount++;
                logger.info("OutboxWorker: Published event {} [{}] to MongoDB successfully.", event.id(), event.eventType());

            } catch (Exception ex) {
                // MongoDB connection issue, timeout, or write error
                logger.warn("OutboxWorker: Failed to deliver event {} to MongoDB: {}. Will retry.", event.id(), ex.getMessage());

                try {
                    outboxRepository.recordFailure(event.id(), ex.getMessage());
                } catch (SQLException sqlEx) {
                    logger.error("OutboxWorker: Failed to record failure for event {}: {}", event.id(), sqlEx.getMessage());
                }

                // If MongoDB is down or throwing, break batch loop to avoid hammering a failing connection
                break;
            }
        }

        return successCount;
    }

    /**
     * Gracefully stops the outbox worker.
     */
    public synchronized void stop() {
        if (running.compareAndSet(true, false)) {
            logger.info("Stopping OutboxWorker...");
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(3, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
            logger.info("OutboxWorker stopped.");
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    @Override
    public void close() {
        stop();
    }
}

