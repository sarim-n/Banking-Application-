package com.bank.model;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Represents an immutable ledger transaction record.
 */
public record Transfer(
        String id,
        String sourceAccountId,
        String destinationAccountId,
        BigDecimal amount,
        String currency,
        String status,
        Instant createdAt
) {
    public Transfer {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Transfer ID cannot be null or blank");
        }
        if (sourceAccountId == null || sourceAccountId.isBlank()) {
            throw new IllegalArgumentException("Source account ID cannot be null or blank");
        }
        if (destinationAccountId == null || destinationAccountId.isBlank()) {
            throw new IllegalArgumentException("Destination account ID cannot be null or blank");
        }
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Transfer amount must be strictly greater than zero");
        }
        if (currency == null || currency.isBlank()) {
            currency = "USD";
        }
        if (status == null || status.isBlank()) {
            status = "COMPLETED";
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}

