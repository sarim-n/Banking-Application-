package com.bank.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Request payload for POST /auth/refresh.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RefreshRequest(
        String refreshToken
) {
    @JsonCreator
    public RefreshRequest(
            @JsonProperty("refreshToken") String refreshToken
    ) {
        this.refreshToken = refreshToken;
    }

    public void validate() {
        if (refreshToken == null || refreshToken.trim().isEmpty()) {
            throw new IllegalArgumentException("refreshToken is required and cannot be blank.");
        }
    }
}

