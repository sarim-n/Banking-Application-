package com.bank.model;

import java.time.Instant;

/**
 * Immutable domain record representing an event in the Transactional Outbox.
 * Guarantees reliable asynchronous delivery of audit events to MongoDB.
 */
public record OutboxEvent(
        String id,
        String aggregateType,
        String aggregateId,
        String eventType,
        String payload,
        String status,
        int retryCount,
        String lastError,
        Instant createdAt,
        Instant publishedAt
) {
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_PUBLISHED = "PUBLISHED";
    public static final String STATUS_FAILED = "FAILED";

    public static OutboxEvent pending(
            String id,
            String aggregateType,
            String aggregateId,
            String eventType,
            String payload,
            Instant createdAt
    ) {
        return new OutboxEvent(
                id,
                aggregateType,
                aggregateId,
                eventType,
                payload,
                STATUS_PENDING,
                0,
                null,
                createdAt,
                null
        );
    }

    public boolean isPending() {
        return STATUS_PENDING.equalsIgnoreCase(status);
    }

    public boolean isPublished() {
        return STATUS_PUBLISHED.equalsIgnoreCase(status);
    }
}

