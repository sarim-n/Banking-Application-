package com.bank.exception;

/**
 * Thrown when username or password authentication fails.
 */
public class InvalidCredentialsException extends AuthException {
    public InvalidCredentialsException(String message) {
        super(message);
    }
}
