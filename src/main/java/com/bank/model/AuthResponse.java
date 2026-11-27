package com.bank.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Standard successful response for authentication endpoints (/auth/login, /auth/refresh).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record AuthResponse(
        @JsonProperty("success") boolean success,
        @JsonProperty("accessToken") String accessToken,
        @JsonProperty("refreshToken") String refreshToken,
        @JsonProperty("tokenType") String tokenType,
        @JsonProperty("expiresInSeconds") long expiresInSeconds,
        @JsonProperty("userId") String userId,
        @JsonProperty("message") String message
) {
    @JsonCreator
    public AuthResponse(
            @JsonProperty("success") boolean success,
            @JsonProperty("accessToken") String accessToken,
            @JsonProperty("refreshToken") String refreshToken,
            @JsonProperty("tokenType") String tokenType,
            @JsonProperty("expiresInSeconds") long expiresInSeconds,
            @JsonProperty("userId") String userId,
            @JsonProperty("message") String message
    ) {
        this.success = success;
        this.accessToken = accessToken;
        this.refreshToken = refreshToken;
        this.tokenType = tokenType != null ? tokenType : "Bearer";
        this.expiresInSeconds = expiresInSeconds > 0 ? expiresInSeconds : 900L;
        this.userId = userId;
        this.message = message;
    }

    public static AuthResponse of(String accessToken, String refreshToken, String userId) {
        return new AuthResponse(
                true,
                accessToken,
                refreshToken,
                "Bearer",
                900L, // 15 minutes access token lifetime
                userId,
                "Authentication successful."
        );
    }
}