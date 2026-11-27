package com.bank.model;

import com.bank.util.DateTimeUtils;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Map;

/**
 * Unified timeline model representing an event merged from SQL or MongoDB.
 * Enforces Assessment Requirement 6:
 * - UTC timezone (ending in 'Z')
 * - ISO-8601 representation: uuuu-MM-dd'T'HH:mm:ss.SSS'Z'
 * - Millisecond precision
 * - Natural chronological ordering by Instant
 */
@JsonIgnoreProperties(value = {"instant"}, ignoreUnknown = true)
public record TimelineEvent(
        @JsonProperty("eventId") String eventId,
        @JsonProperty("source") String source,
        @JsonProperty("eventType") String eventType,
        @JsonProperty("timestamp") String timestamp,
        Instant instant,
        @JsonProperty("details") Map<String, Object> details) implements Comparable<TimelineEvent> {

    @JsonCreator
    public TimelineEvent(
            @JsonProperty("eventId") String eventId,
            @JsonProperty("source") String source,
            @JsonProperty("eventType") String eventType,
            @JsonProperty("timestamp") String timestamp,
            @JsonProperty("details") Map<String, Object> details) {
        this(eventId, source, eventType, timestamp, null, details);
    }

    public TimelineEvent(
            String eventId,
            String source,
            String eventType,
            String timestamp,
            Instant instant,
            Map<String, Object> details
    ) {
        this.eventId = eventId;
        this.source = source;
        this.eventType = eventType;
        this.instant = instant != null ? DateTimeUtils.toMillisPrecision(instant)
                : DateTimeUtils.parseIsoMillis(timestamp);
        this.timestamp = this.instant != null ? DateTimeUtils.formatIsoMillis(this.instant) : timestamp;
        this.details = details != null ? details : Map.of();
    }

    public String id() {
        return eventId;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public Instant instant() {
        return instant;
    }

    public static TimelineEvent of(
            String eventId,
            String source,
            String eventType,
            Instant instant,
            Map<String, Object> details) {
        Instant millisInstant = DateTimeUtils.toMillisPrecision(instant);
        String formatted = DateTimeUtils.formatIsoMillis(millisInstant);
        return new TimelineEvent(eventId, source, eventType, formatted, millisInstant, details);
    }

    public static TimelineEvent of(
            String eventId,
            String source,
            String eventType,
            String isoTimestamp,
            Map<String, Object> details) {
        Instant parsed = DateTimeUtils.parseIsoMillis(isoTimestamp);
        return of(eventId, source, eventType, parsed, details);
    }

    @Override
    public int compareTo(TimelineEvent other) {
        if (other == null)
            return 1;
        int cmp = this.instant.compareTo(other.instant);
        if (cmp != 0)
            return cmp;
        return this.eventId.compareTo(other.eventId);
    }
}
