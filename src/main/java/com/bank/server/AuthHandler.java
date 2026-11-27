package com.bank.server;

import com.bank.exception.AuthException;
import com.bank.exception.InvalidCredentialsException;
import com.bank.exception.InvalidTokenException;
import com.bank.exception.TokenReplayException;
import com.bank.logging.LogSanitizer;
import com.bank.model.AuthResponse;
import com.bank.model.ErrorResponse;
import com.bank.model.LoginRequest;
import com.bank.model.RefreshRequest;
import com.bank.repository.MongoAuditRepository;
import com.bank.service.AuthService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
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
 * HTTP Handler for authentication endpoints:
 * POST /auth/login   -> user authentication and initial token issuance
 * POST /auth/refresh -> refresh token rotation and replay attack detection
 */
public class AuthHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(AuthHandler.class);

    private final AuthService authService;
    private final MongoAuditRepository mongoAuditRepository;
    private final ObjectMapper objectMapper;
    private final LogSanitizer sanitizer;

    public AuthHandler(AuthService authService) {
        this(authService, null);
    }

    public AuthHandler(AuthService authService, MongoAuditRepository mongoAuditRepository) {
        this.authService = authService;
        this.mongoAuditRepository = mongoAuditRepository;
        this.sanitizer = LogSanitizer.getDefault();
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();

        if (!"POST".equalsIgnoreCase(method)) {
            sendResponse(exchange, 405, ErrorResponse.of("METHOD_NOT_ALLOWED", "Only POST method is supported."));
            return;
        }

        try (InputStream is = exchange.getRequestBody()) {
            String requestBody = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (requestBody.isEmpty()) {
                sendResponse(exchange, 400, ErrorResponse.of("BAD_REQUEST", "Request body cannot be empty."));
                return;
            }

            // Log sanitized incoming request
            logger.info("Incoming auth request to {}: {}", path, sanitizer.sanitizeJson(requestBody));

            if (path.endsWith("/login")) {
                handleLogin(exchange, requestBody);
            } else if (path.endsWith("/refresh")) {
                handleRefresh(exchange, requestBody);
            } else {
                sendResponse(exchange, 404, ErrorResponse.of("NOT_FOUND", "Endpoint not found: " + path));
            }
        }
    }

    private void handleLogin(HttpExchange exchange, String requestBody) throws IOException {
        LoginRequest request;
        try {
            request = objectMapper.readValue(requestBody, LoginRequest.class);
        } catch (JsonProcessingException e) {
            logger.warn("Malformed login request payload: {}", sanitizer.sanitizeText(e.getMessage()));
            sendResponseWithAudit(exchange, 400, ErrorResponse.of("INVALID_JSON", "Malformed JSON payload: " + sanitizer.sanitizeText(e.getOriginalMessage())), requestBody);
            return;
        }

        try {
            AuthResponse response = authService.login(request);
            sendResponseWithAudit(exchange, 200, response, requestBody);
        } catch (IllegalArgumentException e) {
            logger.warn("Login validation failed: {}", sanitizer.sanitizeText(e.getMessage()));
            sendResponseWithAudit(exchange, 400, ErrorResponse.of("VALIDATION_ERROR", sanitizer.sanitizeText(e.getMessage())), requestBody);
        } catch (InvalidCredentialsException e) {
            logger.warn("Authentication failed for user: {}", sanitizer.sanitizeText(request.username()));
            sendResponseWithAudit(exchange, 401, ErrorResponse.of("UNAUTHORIZED", e.getMessage()), requestBody);
        } catch (Exception e) {
            logger.error("Internal error during login: {}", sanitizer.sanitizeText(e.getMessage()), e);
            sendResponseWithAudit(exchange, 500, ErrorResponse.of("INTERNAL_SERVER_ERROR", "Login processing error."), requestBody);
        }
    }

    private void handleRefresh(HttpExchange exchange, String requestBody) throws IOException {
        RefreshRequest request;
        try {
            request = objectMapper.readValue(requestBody, RefreshRequest.class);
        } catch (JsonProcessingException e) {
            logger.warn("Malformed refresh request payload: {}", sanitizer.sanitizeText(e.getMessage()));
            sendResponseWithAudit(exchange, 400, ErrorResponse.of("INVALID_JSON", "Malformed JSON payload: " + sanitizer.sanitizeText(e.getOriginalMessage())), requestBody);
            return;
        }

        try {
            AuthResponse response = authService.refresh(request);
            sendResponseWithAudit(exchange, 200, response, requestBody);
        } catch (IllegalArgumentException e) {
            logger.warn("Refresh request validation failed: {}", sanitizer.sanitizeText(e.getMessage()));
            sendResponseWithAudit(exchange, 400, ErrorResponse.of("VALIDATION_ERROR", sanitizer.sanitizeText(e.getMessage())), requestBody);
        } catch (TokenReplayException e) {
            logger.warn("REPLAY DETECTED: Refresh token reuse detected! Rejecting request with 401: {}", e.getMessage());
            sendResponseWithAudit(exchange, 401, ErrorResponse.of("UNAUTHORIZED", e.getMessage()), requestBody);
        } catch (InvalidTokenException e) {
            logger.warn("Invalid or expired refresh token: {}", e.getMessage());
            sendResponseWithAudit(exchange, 401, ErrorResponse.of("UNAUTHORIZED", e.getMessage()), requestBody);
        } catch (Exception e) {
            logger.error("Internal error during token refresh: {}", sanitizer.sanitizeText(e.getMessage()), e);
            sendResponseWithAudit(exchange, 500, ErrorResponse.of("INTERNAL_SERVER_ERROR", "Token refresh error."), requestBody);
        }
    }

    private void sendResponseWithAudit(HttpExchange exchange, int statusCode, Object responseBody, String requestBody) throws IOException {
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
                logger.warn("Failed to record auth request audit log: {}", t.getMessage());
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

