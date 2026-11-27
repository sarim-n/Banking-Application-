package com.bank.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Standard error response structure for API endpoints.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ErrorResponse(
        @JsonProperty("success") boolean success,
        @JsonProperty("error") String error,
        @JsonProperty("message") String message
) {
    @JsonCreator
    public ErrorResponse(
            @JsonProperty("success") boolean success,
            @JsonProperty("error") String error,
            @JsonProperty("message") String message
    ) {
        this.success = success;
        this.error = error;
        this.message = message;
    }

    public static ErrorResponse of(String error, String message) {
        return new ErrorResponse(false, error, message);
    }
}
