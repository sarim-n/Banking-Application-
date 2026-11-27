package com.bank.model;

import com.bank.util.DateTimeUtils;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * API response structure for merged chronological timeline queries.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TimelineResponse(
        @JsonProperty("success") boolean success,
        @JsonProperty("count") int count,
        @JsonProperty("timestamp") String timestamp,
        @JsonProperty("events") List<TimelineEvent> events,
        @JsonProperty("message") String message) {
    @JsonCreator
    public TimelineResponse(
            @JsonProperty("success") boolean success,
            @JsonProperty("count") int count,
            @JsonProperty("timestamp") String timestamp,
            @JsonProperty("events") List<TimelineEvent> events,
            @JsonProperty("message") String message) {
        this.success = success;
        this.count = count;
        this.timestamp = timestamp != null ? timestamp : DateTimeUtils.formatIsoMillis(DateTimeUtils.now());
        this.events = events != null ? events : List.of();
        this.message = message;
    }

    public static TimelineResponse of(List<TimelineEvent> events) {
        return new TimelineResponse(true, events != null ? events.size() : 0, DateTimeUtils.formatIsoMillis(DateTimeUtils.now()), events, "Timeline retrieved successfully.");
    }
}
