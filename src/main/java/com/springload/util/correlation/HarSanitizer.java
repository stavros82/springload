package com.springload.util.correlation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class HarSanitizer {
    public static final String REDACTED = "[REDACTED]";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "x-api-key", "api-key", "x-auth-token");
    private static final String SENSITIVE_FIELD_PATTERN =
            "(?i).*(?:pass(?:word|wd)?|secret|token|jwt|bearer|api[_-]?key|auth(?:entication|orization)?|credential|signature|cookie|private[_-]?key).*";

    private HarSanitizer() {
    }

    public static Map<String, String> sanitizeHeaders(Map<String, String> headers) {
        Map<String, String> safe = new LinkedHashMap<>();
        if (headers == null) {
            return safe;
        }
        headers.forEach((name, value) -> {
            if (name != null && !isSensitiveHeaderName(name)) {
                safe.put(name, value);
            }
        });
        return safe;
    }

    public static Map<String, String> sanitizeParameters(Map<String, String> parameters) {
        Map<String, String> safe = new LinkedHashMap<>();
        if (parameters == null) {
            return safe;
        }
        parameters.forEach((name, value) ->
                safe.put(name, isSensitiveName(name) ? REDACTED : value));
        return safe;
    }

    public static String sanitizeBody(String body) {
        if (body == null || body.isBlank()) {
            return body;
        }
        try {
            JsonNode root = JSON.readTree(body);
            redactJson(root);
            return redactInlineCredentials(JSON.writeValueAsString(root));
        } catch (Exception ignored) {
            return redactInlineCredentials(body).replaceAll(
                    "(?i)((?:password|passwd|secret|token|api[_-]?key|authorization|credential|signature)=)[^&\\s]+",
                    "$1" + REDACTED);
        }
    }

    public static boolean isSensitiveName(String name) {
        return name != null && name.matches(SENSITIVE_FIELD_PATTERN);
    }

    public static boolean isSensitiveHeaderName(String name) {
        return name != null && (SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                || isSensitiveName(name));
    }

    private static void redactJson(JsonNode node) {
        if (node instanceof ObjectNode object) {
            var fields = object.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (isSensitiveName(field.getKey())) {
                    object.put(field.getKey(), REDACTED);
                } else {
                    redactJson(field.getValue());
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (JsonNode child : array) {
                redactJson(child);
            }
        }
    }

    private static String redactInlineCredentials(String value) {
        return value.replaceAll("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*", "$1" + REDACTED);
    }
}
