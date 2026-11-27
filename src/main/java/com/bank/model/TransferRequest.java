package com.bank.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;

/**
 * Request payload for POST /api/transfer.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TransferRequest(
        String sourceAccountId,
        String destinationAccountId,
        BigDecimal amount
) {
    @JsonCreator
    public TransferRequest(
            @JsonProperty("sourceAccountId") String sourceAccountId,
            @JsonProperty("destinationAccountId") String destinationAccountId,
            @JsonProperty("amount") BigDecimal amount
    ) {
        this.sourceAccountId = sourceAccountId;
        this.destinationAccountId = destinationAccountId;
        this.amount = amount;
    }

    /**
     * Validates basic request structural integrity.
     */
    public void validate() {
        if (sourceAccountId == null || sourceAccountId.trim().isEmpty()) {
            throw new IllegalArgumentException("sourceAccountId is required and cannot be blank.");
        }
        if (destinationAccountId == null || destinationAccountId.trim().isEmpty()) {
            throw new IllegalArgumentException("destinationAccountId is required and cannot be blank.");
        }
        if (sourceAccountId.trim().equalsIgnoreCase(destinationAccountId.trim())) {
            throw new IllegalArgumentException("sourceAccountId and destinationAccountId cannot be the same account.");
        }
        if (amount == null) {
            throw new IllegalArgumentException("amount is required.");
        }
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Transfer amount must be strictly greater than zero.");
        }
        if (amount.scale() > 2) {
            throw new IllegalArgumentException("Transfer amount cannot have more than 2 decimal places.");
        }
    }
}

