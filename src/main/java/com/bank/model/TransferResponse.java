package com.bank.model;

import java.math.BigDecimal;

/**
 * Standard successful response for POST /api/transfer.
 */
public record TransferResponse(
        boolean success,
        String transferId,
        String sourceAccountId,
        String destinationAccountId,
        BigDecimal amount,
        String currency,
        String status,
        String timestamp,
        BigDecimal sourceBalance,
        BigDecimal destinationBalance,
        String message
) {
    public static TransferResponse completed(
            String transferId,
            String sourceAccountId,
            String destinationAccountId,
            BigDecimal amount,
            String currency,
            String timestamp,
            BigDecimal sourceBalance,
            BigDecimal destinationBalance
    ) {
        return new TransferResponse(
                true,
                transferId,
                sourceAccountId,
                destinationAccountId,
                amount,
                currency,
                "COMPLETED",
                timestamp,
                sourceBalance,
                destinationBalance,
                "Transfer completed successfully."
        );
    }
}

