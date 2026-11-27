package com.bank.exception;

/**
 * Base exception for authentication and token validation failures.
 */
public class AuthException extends RuntimeException {
    public AuthException(String message) {
        super(message);
    }
}
