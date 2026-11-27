package com.bank.exception;

/**
 * Thrown when an account referenced in a transfer is not found in the primary ledger.
 */
public class AccountNotFoundException extends RuntimeException {

    private final String accountId;

    public AccountNotFoundException(String accountId, String message) {
        super(message);
        this.accountId = accountId;
    }

    public String getAccountId() {
        return accountId;
    }
}

