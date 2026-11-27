package com.bank.exception;

import java.math.BigDecimal;

/**
 * Thrown when the source account does not possess sufficient balance for the requested transfer.
 */
public class InsufficientFundsException extends RuntimeException {

    private final String accountId;
    private final BigDecimal currentBalance;
    private final BigDecimal requestedAmount;

    public InsufficientFundsException(String accountId, BigDecimal currentBalance, BigDecimal requestedAmount) {
        super(String.format("Account '%s' has insufficient funds. Current balance: %s, requested: %s",
                accountId, currentBalance, requestedAmount));
        this.accountId = accountId;
        this.currentBalance = currentBalance;
        this.requestedAmount = requestedAmount;
    }

    public String getAccountId() {
        return accountId;
    }

    public BigDecimal getCurrentBalance() {
        return currentBalance;
    }

    public BigDecimal getRequestedAmount() {
        return requestedAmount;
    }
}

