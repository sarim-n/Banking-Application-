package com.bank.model;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Represents a financial account in the Primary Ledger.
 */
public record Account(
        String id,
        String userId,
        BigDecimal balance,
        String currency,
        Instant createdAt,
        Instant updatedAt
) {
    public Account {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Account ID cannot be null or blank");
        }
        if (balance == null || balance.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Account balance cannot be negative");
        }
        if (currency == null || currency.isBlank()) {
            currency = "USD";
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
        if (updatedAt == null) {
            updatedAt = createdAt;
        }
    }

    public Account withBalance(BigDecimal newBalance, Instant now) {
        return new Account(id, userId, newBalance, currency, createdAt, now);
    }
}

