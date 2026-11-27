package com.bank.server;

import com.bank.model.Account;
import com.bank.model.ErrorResponse;
import com.bank.repository.AccountRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * HTTP Handler for managing accounts (/api/accounts).
 * POST /api/accounts -> create account
 * GET /api/accounts/{id} -> retrieve account balance
 */
public class AccountHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(AccountHandler.class);

    private final AccountRepository accountRepository;
    private final ObjectMapper objectMapper;

    public AccountHandler(AccountRepository accountRepository) {
        this.accountRepository = accountRepository;
        this.objectMapper = new ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        String path = exchange.getRequestURI().getPath();

        try {
            if ("POST".equals(method)) {
                handleCreateAccount(exchange);
            } else if ("GET".equals(method)) {
                handleGetAccount(exchange, path);
            } else {
                sendResponse(exchange, 405, ErrorResponse.of("METHOD_NOT_ALLOWED", "Supported methods: GET, POST"));
            }
        } catch (Exception e) {
            logger.error("Error processing account request: {}", e.getMessage(), e);
            sendResponse(exchange, 500, ErrorResponse.of("INTERNAL_SERVER_ERROR", e.getMessage()));
        }
    }

    private void handleCreateAccount(HttpExchange exchange) throws IOException {
        try (InputStream is = exchange.getRequestBody()) {
            JsonNode json = objectMapper.readTree(is);
            if (json == null || !json.has("id")) {
                sendResponse(exchange, 400, ErrorResponse.of("BAD_REQUEST", "Field 'id' is required."));
                return;
            }

            String id = json.get("id").asText().trim();
            BigDecimal initialBalance = json.has("initialBalance")
                    ? new BigDecimal(json.get("initialBalance").asText())
                    : BigDecimal.ZERO;

            if (initialBalance.compareTo(BigDecimal.ZERO) < 0) {
                sendResponse(exchange, 400, ErrorResponse.of("BAD_REQUEST", "Initial balance cannot be negative."));
                return;
            }

            Account account = accountRepository.createAccount(id, initialBalance);
            sendResponse(exchange, 201, account);
        } catch (Exception e) {
            sendResponse(exchange, 400, ErrorResponse.of("ERROR", "Could not create account: " + e.getMessage()));
        }
    }

    private void handleGetAccount(HttpExchange exchange, String path) throws IOException {
        // Expected path: /api/accounts/{id}
        String prefix = "/api/accounts/";
        if (!path.startsWith(prefix) || path.length() <= prefix.length()) {
            sendResponse(exchange, 400, ErrorResponse.of("BAD_REQUEST", "Account ID required in URL path (/api/accounts/{id})."));
            return;
        }

        String accountId = path.substring(prefix.length()).trim();
        try {
            Optional<Account> accountOpt = accountRepository.findById(accountId);
            if (accountOpt.isPresent()) {
                sendResponse(exchange, 200, accountOpt.get());
            } else {
                sendResponse(exchange, 404, ErrorResponse.of("ACCOUNT_NOT_FOUND", "Account '" + accountId + "' not found."));
            }
        } catch (Exception e) {
            sendResponse(exchange, 500, ErrorResponse.of("DB_ERROR", e.getMessage()));
        }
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
