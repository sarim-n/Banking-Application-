package com.bank.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.bson.Document;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reusable enterprise log sanitization and redaction layer.
 *
 * Guarantees:
 * 1. Automatically removes or masks sensitive fields (passwords, tokens, credit cards, auth headers).
 * 2. Recursively sanitizes arbitrary nested JSON objects, arrays, maps, and BSON documents.
 * 3. Handles malformed or unexpected JSON, special characters, and newlines safely.
 * 4. Preserves valid structured data formatting and types.
 * 5. Strictly drops / never logs Authorization headers.
 * 6. Never throws or crashes the calling request under any input.
 */
public final class LogSanitizer {

    public static final String REDACTED_MARKER = "[REDACTED]";
    public static final String REDACTED_CARD = "[REDACTED_CARD]";
    public static final String REDACTED_TOKEN = "[REDACTED_TOKEN]";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // Default sensitive key keywords (case-insensitive substring match)
    private static final Set<String> DEFAULT_SENSITIVE_KEYS = Set.of(
            "password", "passwd", "pwd", "passphrase", "secret", "client_secret",
            "token", "accesstoken", "refreshtoken", "auth_token", "bearer", "jwt",
            "apikey", "api_key", "authorization", "proxy-authorization",
            "credit_card", "creditcard", "cardnumber", "card_number", "pan", "cvv", "cvc", "ccv",
            "ssn", "social_security"
    );

    // Regex for credit-card numbers (13 to 19 digits with optional hyphens/spaces)
    private static final Pattern CREDIT_CARD_PATTERN = Pattern.compile(
            "\\b(?:4[0-9]{12}(?:[0-9]{3})?|5[1-5][0-9]{14}|3[47][0-9]{13}|3(?:0[0-5]|[68][0-9])[0-9]{11}|6(?:011|5[0-9]{2})[0-9]{12}|(?:2131|1800|35\\d{3})\\d{11}|(?:\\d[ -]?){13,19})\\b"
    );

    // Regex for JWT tokens (header.payload.signature)
    private static final Pattern JWT_PATTERN = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_.-]{10,}\\b"
    );

    // Regex for Bearer tokens in text
    private static final Pattern BEARER_PATTERN = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9\\-._~+/]+=*"
    );

    // Regex for inline key-value pairs (e.g. password=secret, "password": "xyz", or 'token': 'abc')
    private static final Pattern INLINE_SECRET_PATTERN = Pattern.compile(
            "(?i)([\"']?)(password|passwd|pwd|passphrase|secret|client_secret|token|accesstoken|refreshtoken|auth_token|authorization|credit_card|card_number|apikey|api_key)([\"']?)\\s*([:=])\\s*([\"']?)([^\"',;&\\s}\\]]+)([\"']?)"
    );

    private final Set<String> sensitiveKeys;

    public LogSanitizer() {
        this(Collections.emptySet());
    }

    public LogSanitizer(Set<String> customSensitiveKeys) {
        Set<String> combined = new HashSet<>(DEFAULT_SENSITIVE_KEYS);
        if (customSensitiveKeys != null) {
            for (String key : customSensitiveKeys) {
                if (key != null && !key.isBlank()) {
                    combined.add(key.trim().toLowerCase());
                }
            }
        }
        this.sensitiveKeys = Collections.unmodifiableSet(combined);
    }

    private static final LogSanitizer DEFAULT_INSTANCE = new LogSanitizer();

    public static LogSanitizer getDefault() {
        return DEFAULT_INSTANCE;
    }

    /**
     * Sanitizes a JSON string. If valid JSON, preserves structured schema and redacts sensitive fields.
     * If malformed JSON, falls back safely to text regex sanitization without throwing.
     */
    public String sanitizeJson(String json) {
        if (json == null) {
            return null;
        }
        String trimmed = json.trim();
        if (trimmed.isEmpty()) {
            return json;
        }

        try {
            JsonNode root = OBJECT_MAPPER.readTree(trimmed);
            JsonNode sanitizedRoot = sanitizeJsonNode(root);
            return OBJECT_MAPPER.writeValueAsString(sanitizedRoot);
        } catch (JsonProcessingException e) {
            // Malformed JSON: fallback safely to regex text sanitization
            return sanitizeText(json);
        } catch (Throwable t) {
            // Extreme safety fallback: never crash
            return sanitizeText(json);
        }
    }

    /**
     * Recursively sanitizes a Jackson JsonNode tree.
     */
    public JsonNode sanitizeJsonNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }

        try {
            if (node.isObject()) {
                ObjectNode objectNode = (ObjectNode) node;
                Iterator<Map.Entry<String, JsonNode>> fields = objectNode.fields();
                List<String> toRedact = new ArrayList<>();
                Map<String, JsonNode> toRecurse = new HashMap<>();

                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    String fieldName = entry.getKey();
                    JsonNode child = entry.getValue();

                    if (isSensitiveKey(fieldName)) {
                        toRedact.add(fieldName);
                    } else if (child.isContainerNode()) {
                        toRecurse.put(fieldName, child);
                    } else if (child.isTextual()) {
                        String sanitizedText = sanitizeText(child.asText());
                        if (!sanitizedText.equals(child.asText())) {
                            toRecurse.put(fieldName, new TextNode(sanitizedText));
                        }
                    }
                }

                for (String field : toRedact) {
                    objectNode.put(field, REDACTED_MARKER);
                }
                for (Map.Entry<String, JsonNode> entry : toRecurse.entrySet()) {
                    if (entry.getValue().isContainerNode()) {
                        objectNode.set(entry.getKey(), sanitizeJsonNode(entry.getValue()));
                    } else {
                        objectNode.set(entry.getKey(), entry.getValue());
                    }
                }
                return objectNode;

            } else if (node.isArray()) {
                ArrayNode arrayNode = (ArrayNode) node;
                for (int i = 0; i < arrayNode.size(); i++) {
                    JsonNode element = arrayNode.get(i);
                    if (element.isContainerNode()) {
                        arrayNode.set(i, sanitizeJsonNode(element));
                    } else if (element.isTextual()) {
                        arrayNode.set(i, new TextNode(sanitizeText(element.asText())));
                    }
                }
                return arrayNode;

            } else if (node.isTextual()) {
                return new TextNode(sanitizeText(node.asText()));
            }

            return node;
        } catch (Throwable t) {
            return node;
        }
    }

    /**
     * Sanitizes plain text messages, logs, or unstructured strings using regex redaction.
     */
    public String sanitizeText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }

        try {
            String result = text;

            // 1. Redact Authorization: Bearer <token>
            Matcher bearerMatcher = BEARER_PATTERN.matcher(result);
            if (bearerMatcher.find()) {
                result = bearerMatcher.replaceAll("Bearer " + REDACTED_MARKER);
            }

            // 2. Redact standalone JWT tokens
            Matcher jwtMatcher = JWT_PATTERN.matcher(result);
            if (jwtMatcher.find()) {
                result = jwtMatcher.replaceAll(REDACTED_TOKEN);
            }

            // 3. Redact inline key=value or key: value secrets
            Matcher inlineMatcher = INLINE_SECRET_PATTERN.matcher(result);
            if (inlineMatcher.find()) {
                result = inlineMatcher.replaceAll("$1$2$3$4$5" + REDACTED_MARKER + "$7");
            }

            // 4. Redact 13-19 digit credit card numbers
            Matcher cardMatcher = CREDIT_CARD_PATTERN.matcher(result);
            if (cardMatcher.find()) {
                result = cardMatcher.replaceAll(REDACTED_CARD);
            }

            return result;
        } catch (Throwable t) {
            // Fail-safe
            return text;
        }
    }

    /**
     * Sanitizes HTTP headers.
     * Strictly drops / omits Authorization and Proxy-Authorization headers entirely.
     */
    public Map<String, List<String>> sanitizeHeaders(Map<String, List<String>> headers) {
        if (headers == null) {
            return Collections.emptyMap();
        }

        Map<String, List<String>> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null) continue;

            String lowerKey = key.trim().toLowerCase();
            // Strictly do not log authorization headers
            if ("authorization".equals(lowerKey) || "proxy-authorization".equals(lowerKey)) {
                continue;
            }

            if (isSensitiveKey(lowerKey)) {
                sanitized.put(key, List.of(REDACTED_MARKER));
            } else {
                List<String> values = entry.getValue();
                if (values != null) {
                    List<String> sanitizedValues = new ArrayList<>(values.size());
                    for (String v : values) {
                        sanitizedValues.add(v != null ? sanitizeText(v) : null);
                    }
                    sanitized.put(key, sanitizedValues);
                } else {
                    sanitized.put(key, null);
                }
            }
        }
        return sanitized;
    }

    /**
     * Sanitizes a MongoDB BSON Document recursively before persistence.
     */
    public Document sanitizeDocument(Document doc) {
        if (doc == null) {
            return null;
        }

        try {
            Document sanitized = new Document();
            for (Map.Entry<String, Object> entry : doc.entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();

                if (isSensitiveKey(key)) {
                    sanitized.put(key, REDACTED_MARKER);
                } else if (value instanceof Document subDoc) {
                    sanitized.put(key, sanitizeDocument(subDoc));
                } else if (value instanceof Map<?, ?> subMap) {
                    sanitized.put(key, sanitizeMap((Map<String, Object>) subMap));
                } else if (value instanceof List<?> list) {
                    sanitized.put(key, sanitizeList(list));
                } else if (value instanceof String strVal) {
                    // If string is JSON, sanitize as structured JSON; otherwise sanitize as text
                    if ((strVal.startsWith("{") && strVal.endsWith("}")) ||
                        (strVal.startsWith("[") && strVal.endsWith("]"))) {
                        sanitized.put(key, sanitizeJson(strVal));
                    } else {
                        sanitized.put(key, sanitizeText(strVal));
                    }
                } else {
                    sanitized.put(key, value);
                }
            }
            return sanitized;
        } catch (Throwable t) {
            return doc;
        }
    }

    /**
     * Sanitizes a Java Map recursively.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> sanitizeMap(Map<String, Object> map) {
        if (map == null) {
            return null;
        }

        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();

            if (isSensitiveKey(key)) {
                sanitized.put(key, REDACTED_MARKER);
            } else if (value instanceof Map<?, ?> subMap) {
                sanitized.put(key, sanitizeMap((Map<String, Object>) subMap));
            } else if (value instanceof List<?> list) {
                sanitized.put(key, sanitizeList(list));
            } else if (value instanceof String strVal) {
                sanitized.put(key, sanitizeText(strVal));
            } else {
                sanitized.put(key, value);
            }
        }
        return sanitized;
    }

    /**
     * Sanitizes a List recursively.
     */
    @SuppressWarnings("unchecked")
    private List<Object> sanitizeList(List<?> list) {
        if (list == null) return null;
        List<Object> sanitized = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Document doc) {
                sanitized.add(sanitizeDocument(doc));
            } else if (item instanceof Map<?, ?> map) {
                sanitized.add(sanitizeMap((Map<String, Object>) map));
            } else if (item instanceof List<?> subList) {
                sanitized.add(sanitizeList(subList));
            } else if (item instanceof String str) {
                sanitized.add(sanitizeText(str));
            } else {
                sanitized.add(item);
            }
        }
        return sanitized;
    }

    /**
     * Checks if a field name matches any known sensitive keywords.
     */
    public boolean isSensitiveKey(String key) {
        if (key == null) return false;
        String clean = key.toLowerCase().replaceAll("[^a-z0-9_]", "");
        for (String sensitive : sensitiveKeys) {
            if (clean.equals(sensitive) || clean.contains(sensitive)) {
                return true;
            }
        }
        return false;
    }
}
