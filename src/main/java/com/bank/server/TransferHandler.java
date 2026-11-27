package com.bank.server;

import com.bank.exception.AccountNotFoundException;
import com.bank.exception.InsufficientFundsException;
import com.bank.logging.LogSanitizer;
import com.bank.model.ErrorResponse;
import com.bank.model.TransferRequest;
import com.bank.model.TransferResponse;
import com.bank.repository.MongoAuditRepository;
import com.bank.service.TransferService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * HTTP Handler for POST /api/transfer.
 * Features automated request logging and log sanitization to protect sensitive credentials.
 */
public class TransferHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(TransferHandler.class);

    private final TransferService transferService;
    private final MongoAuditRepository mongoAuditRepository;
    private final ObjectMapper objectMapper;
    private final LogSanitizer sanitizer;

    public TransferHandler(TransferService transferService) {
        this(transferService, null);
    }

    public TransferHandler(TransferService transferService, MongoAuditRepository mongoAuditRepository) {
        this.transferService = transferService;
        this.mongoAuditRepository = mongoAuditRepository;
        this.sanitizer = LogSanitizer.getDefault();
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, ErrorResponse.of("METHOD_NOT_ALLOWED", "Only POST method is supported."));
            return;
        }

        try (InputStream is = exchange.getRequestBody()) {
            String requestBody = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (requestBody.isEmpty()) {
                sendResponse(exchange, 400, ErrorResponse.of("BAD_REQUEST", "Request body cannot be empty."));
                return;
            }

            // Secure sanitized logging of incoming request
            logger.info("Incoming transfer request: {}", sanitizer.sanitizeJson(requestBody));

            TransferRequest request;
            try {
                request = objectMapper.readValue(requestBody, TransferRequest.class);
            } catch (JsonProcessingException e) {
                String safeMessage = sanitizer.sanitizeText(e.getMessage());
                logger.warn("Malformed JSON request received: {}", safeMessage);
                sendResponseWithAudit(exchange, 400, ErrorResponse.of("INVALID_JSON", "Malformed JSON request payload: " + sanitizer.sanitizeText(e.getOriginalMessage())), requestBody);
                return;
            }

            try {
                TransferResponse response = transferService.executeTransfer(request);
                sendResponseWithAudit(exchange, 200, response, requestBody);
            } catch (IllegalArgumentException e) {
                logger.warn("Invalid transfer request: {}", sanitizer.sanitizeText(e.getMessage()));
                sendResponseWithAudit(exchange, 400, ErrorResponse.of("VALIDATION_ERROR", sanitizer.sanitizeText(e.getMessage())), requestBody);
            } catch (AccountNotFoundException e) {
                logger.warn("Account not found: {}", sanitizer.sanitizeText(e.getMessage()));
                sendResponseWithAudit(exchange, 404, ErrorResponse.of("ACCOUNT_NOT_FOUND", sanitizer.sanitizeText(e.getMessage())), requestBody);
            } catch (InsufficientFundsException e) {
                logger.warn("Insufficient funds: {}", sanitizer.sanitizeText(e.getMessage()));
                sendResponseWithAudit(exchange, 400, ErrorResponse.of("INSUFFICIENT_FUNDS", sanitizer.sanitizeText(e.getMessage())), requestBody);
            } catch (Exception e) {
                logger.error("Internal error processing transfer: {}", sanitizer.sanitizeText(e.getMessage()), e);
                sendResponseWithAudit(exchange, 500, ErrorResponse.of("INTERNAL_SERVER_ERROR", "A database error occurred while processing transfer."), requestBody);
            }
        }
    }

    private void sendResponseWithAudit(HttpExchange exchange, int statusCode, Object responseBody, String requestBody) throws IOException {
        // Persist incoming request audit log to MongoDB if repository is configured
        if (mongoAuditRepository != null) {
            try {
                mongoAuditRepository.saveRequestAudit(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders(),
                        requestBody,
                        statusCode
                );
            } catch (Throwable t) {
                // Must never crash the request being processed
                logger.warn("Failed to record request audit log: {}", t.getMessage());
            }
        }

        sendResponse(exchange, statusCode, responseBody);
    }

    private void sendResponse(HttpExchange exchange, int statusCode, Object responseBody) throws IOException {
        byte[] bytes = objectMapper.writeValueAsBytes(responseBody);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}

