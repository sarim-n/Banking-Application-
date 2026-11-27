package com.bank.server;

import com.bank.model.TimelineEvent;
import com.bank.model.TimelineResponse;
import com.bank.service.TimelineService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * HTTP Handler for GET /api/timeline.
 * Merges events from SQL Ledger, SQL Outbox, MongoDB Audit Store, and Request
 * Logs
 * into a single unified chronological timeline adhering to ISO 8601 UTC with
 * millisecond precision.
 */
public class TimelineHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(TimelineHandler.class);

    private final TimelineService timelineService;
    private final ObjectMapper objectMapper;

    public TimelineHandler(TimelineService timelineService) {
        this.timelineService = timelineService;
        this.objectMapper = new ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();

        if (!"GET".equalsIgnoreCase(method)) {
            byte[] errorBytes = "{\"success\":false,\"error\":\"METHOD_NOT_ALLOWED\",\"message\":\"Only GET method is supported.\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(405, errorBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(errorBytes);
            }
            return;
        }

        try {
            String query = exchange.getRequestURI().getRawQuery();
            String accountId = extractQueryParam(query, "account");

            List<TimelineEvent> timeline = (accountId != null && !accountId.isBlank())
                    ? timelineService.buildAccountTimeline(accountId)
                    : timelineService.buildCombinedTimeline();

            TimelineResponse response = TimelineResponse.of(timeline);
            byte[] bytes = objectMapper.writeValueAsBytes(response);

            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }

        } catch (Exception e) {
            logger.error("Error retrieving unified timeline: {}", e.getMessage(), e);
            byte[] err = "{\"success\":false,\"error\":\"INTERNAL_ERROR\",\"message\":\"Could not generate timeline.\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, err.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(err);
            }
        }
    }

    private String extractQueryParam(String query, String paramName) {
        if (query == null || query.isBlank())
            return null;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=");
            if (parts.length >= 1 && parts[0].equalsIgnoreCase(paramName)) {
                return parts.length > 1 ? parts[1] : "";
            }
        }
        return null;
    }
}
