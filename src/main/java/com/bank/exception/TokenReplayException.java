package com.bank.exception;

/**
 * Thrown when a refresh token reuse / replay attack is detected.
 * Results in HTTP 401 Unauthorized and immediate revocation of all user sessions.
 */
public class TokenReplayException extends AuthException {

    private final String userId;

    public TokenReplayException(String userId, String message) {
        super(message);
        this.userId = userId;
    }

    public String getUserId() {
        return userId;
    }
}

