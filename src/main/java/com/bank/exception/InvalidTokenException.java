package com.bank.exception;

/**
 * Thrown when a token is invalid, expired, or revoked.
 */
public class InvalidTokenException extends AuthException {
    public InvalidTokenException(String message) {
        super(message);
    }
}

