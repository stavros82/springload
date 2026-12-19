package com.springload.strategy;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.springload.dto.ExecutionSettings;
import com.springload.dto.ScenarioConfig;
import com.springload.dto.StressConfig;
import com.springload.dto.Thresholds;
import com.springload.util.correlation.ExtractorPathBuilder;
import com.springload.util.correlation.HarCorrelationScanner;
import com.springload.util.correlation.HarSanitizer;
import com.springload.util.correlation.UniquenessScorer;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public class HarParserStrategy implements StressConfigParserStrategy {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "host",
            "content-length",
            "connection",
            "accept-encoding",
            "cache-control",
            "cookie",
            "set-cookie",
            "transfer-encoding",
            "upgrade-insecure-requests",
            "referer",
            "origin"
    );

    @Override
    public ParserType getType() {
        return ParserType.HAR;
    }

    @Override
    public StressConfig parse(InputStream inputStream) {
        try {
            List<HarCorrelationScanner.HarEntry> harEntries = new ArrayList<>();
            List<ScenarioConfig> scenarios = new ArrayList<>();
            String baseUrl = null;
            String harName = "Imported HAR";
            boolean sawEntriesArray = false;

            try (JsonParser parser = OBJECT_MAPPER.getFactory().createParser(inputStream)) {
                JsonToken token;
                while ((token = parser.nextToken()) != null) {
                    if (token != JsonToken.FIELD_NAME || !"entries".equals(parser.currentName())) {
                        continue;
                    }
                    if (parser.nextToken() != JsonToken.START_ARRAY) {
                        throw new IllegalArgumentException("Invalid HAR file: missing 'log.entries' array.");
                    }
                    sawEntriesArray = true;
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        JsonNode entry = OBJECT_MAPPER.readTree(parser);
                        ParsedHarRow row = readRow(entry);
                        if (row == null) {
                            continue;
                        }
                        if (baseUrl == null) {
                            baseUrl = extractBaseUrl(row.requestUrl());
                        }
                        harEntries.add(row.harEntry());
                        scenarios.add(row.scenario());
                    }
                    break;
                }
            }

            if (!sawEntriesArray) {
                throw new IllegalArgumentException("Invalid HAR file: missing 'log.entries' array.");
            }

            if (scenarios.isEmpty()) {
                throw new IllegalArgumentException("No valid HTTP requests were found in the HAR file.");
            }

            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = "http://localhost:8080";
            }

            scenarios = applyCorrelationRules(scenarios, harEntries);

            return new StressConfig(
                    harName,
                    baseUrl,
                    new ExecutionSettings(50, 30, 5),
                    scenarios,
                    new Thresholds(200, 500, 1.0)
            );
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse HAR file: " + e.getMessage(), e);
        }
    }

    private ParsedHarRow readRow(JsonNode entry) {
        if (entry == null || entry.isNull()) {
            return null;
        }
        JsonNode requestNode = entry.path("request");
        if (requestNode.isMissingNode()) {
            return null;
        }

        String requestUrl = requestNode.path("url").asText(null);
        if (requestUrl == null || requestUrl.isBlank()) {
            return null;
        }
        if (HarCorrelationScanner.isStaticAssetPath(requestUrl)) {
            return null;
        }

        String method = requestNode.path("method").asText("GET").toUpperCase(Locale.ROOT);
        String path = normalizePath(requestUrl);
        Map<String, String> headers = extractHeaders(requestNode.path("headers"));
        Map<String, String> queryParams = extractQueryParams(requestNode.path("queryString"));
        String body = extractBody(requestNode.path("postData"));
        String name = method + " " + path;

        HarCorrelationScanner.HarEntry harEntry = new HarCorrelationScanner.HarEntry(
                requestUrl,
                queryParams,
                headers,
                body,
                extractResponseBody(entry.path("response")),
                extractResponseHeaders(entry.path("response"))
        );
        Map<String, String> responseAssertions = buildResponseAssertions(
                extractResponseBody(entry.path("response")));
        ScenarioConfig scenario = new ScenarioConfig(
                name,
                method,
                path,
                1,
                HarSanitizer.sanitizeHeaders(headers),
                HarSanitizer.sanitizeParameters(queryParams),
                HarSanitizer.sanitizeBody(body),
                true,
                true,
                Map.of(),
                null,
                null,
                null,
                responseAssertions
        );
        return new ParsedHarRow(requestUrl, harEntry, scenario);
    }

    private record ParsedHarRow(
            String requestUrl,
            HarCorrelationScanner.HarEntry harEntry,
            ScenarioConfig scenario) {
    }

    private List<ScenarioConfig> applyCorrelationRules(List<ScenarioConfig> scenarios, List<HarCorrelationScanner.HarEntry> harEntries) {
        if (scenarios == null || scenarios.isEmpty() || harEntries == null || harEntries.isEmpty()) {
            return scenarios;
        }

        List<HarCorrelationScanner.CorrelationMatch> matches = HarCorrelationScanner.scan(harEntries);
        List<ScenarioConfig> resolved = new ArrayList<>(scenarios);

        for (HarCorrelationScanner.CorrelationMatch match : matches) {
            Integer upstreamIndex = resolveMatchIndex(match.sourceIndex(), harEntries.size());
            Integer downstreamIndex = resolveMatchIndex(match.downstreamIndex(), harEntries.size());
            if (upstreamIndex == null || downstreamIndex == null) {
                continue;
            }

            ScenarioConfig upstream = resolved.get(upstreamIndex);
            ScenarioConfig downstream = resolved.get(downstreamIndex);
            String selector = buildExtractionSelector(harEntries.get(upstreamIndex), match.value());
            if (selector == null || selector.isBlank()) {
                continue;
            }
            Map<String, String> upstreamExtracts = new LinkedHashMap<>(upstream.extractedVariables() == null ? Map.of() : upstream.extractedVariables());
            String variableName = uniqueVariableName(
                    upstreamExtracts,
                    inferVariableName(match.parameterName(), match.parameterValue(), match.value()),
                    selector);
            upstreamExtracts.put(variableName, selector);
            resolved.set(upstreamIndex, withExtractedVariables(upstream, upstreamExtracts));

            downstream = replaceDownstreamValue(downstream, variableName, match.parameterName(), match.parameterValue());
            resolved.set(downstreamIndex, downstream);
        }
        return resolved;
    }

    private String uniqueVariableName(Map<String, String> extractions, String preferred, String selector) {
        String currentSelector = extractions.get(preferred);
        if (currentSelector == null || currentSelector.equals(selector)) {
            return preferred;
        }
        int suffix = 2;
        String candidate;
        do {
            candidate = preferred + "_" + suffix++;
            currentSelector = extractions.get(candidate);
        } while (currentSelector != null && !currentSelector.equals(selector));
        return candidate;
    }

    private Integer resolveMatchIndex(int index, int size) {
        if (index < 0 || index >= size) {
            return null;
        }
        return index;
    }

    private String buildExtractionSelector(HarCorrelationScanner.HarEntry entry, String value) {
        if (entry == null) {
            return null;
        }
        String jsonPath = ExtractorPathBuilder.buildJsonPath(entry.responseBody(), value);
        if (jsonPath != null && ExtractorPathBuilder.validateExtraction(entry.responseBody(), jsonPath, value)) {
            return jsonPath;
        }
        if (entry.responseHeaders() != null) {
            for (Map.Entry<String, List<String>> responseHeader : entry.responseHeaders().entrySet()) {
                for (String headerValue : responseHeader.getValue()) {
                    if (value.equals(headerValue)) {
                        String selector = ExtractorPathBuilder.buildHeaderPath(responseHeader.getKey());
                        if (ExtractorPathBuilder.validateExtraction(
                                responseHeader.getKey() + ": " + headerValue, selector, value)) {
                            return selector;
                        }
                    }
                }
            }
        }
        String regex = ExtractorPathBuilder.buildRegexFallback(value);
        return ExtractorPathBuilder.validateExtraction(entry.responseBody(), regex, value) ? regex : null;
    }

    private String inferVariableName(String parameterName, String parameterValue, String value) {
        if (parameterName != null && parameterName.startsWith("path:")) {
            return "path_" + parameterName.substring("path:".length());
        }
        String candidate = parameterName;
        if (candidate != null) {
            for (String prefix : List.of("query:", "header:", "body:")) {
                if (candidate.startsWith(prefix)) {
                    candidate = candidate.substring(prefix.length());
                    break;
                }
            }
        }
        if (candidate == null || candidate.isBlank()) {
            candidate = parameterValue;
        }
        if (candidate == null || candidate.isBlank()) {
            candidate = value;
        }
        String trimmed = candidate.replaceAll("[^A-Za-z0-9_]", "_");
        if (trimmed.isBlank()) {
            return "correlatedValue";
        }
        if (!Character.isLetter(trimmed.charAt(0))) {
            trimmed = "v_" + trimmed;
        }
        return trimmed;
    }

    private ScenarioConfig withExtractedVariables(ScenarioConfig scenario, Map<String, String> extractedVariables) {
        return new ScenarioConfig(
                scenario.name(),
                scenario.method(),
                scenario.path(),
                scenario.weight(),
                scenario.headers(),
                scenario.queryParams(),
                scenario.body(),
                scenario.enabled(),
                scenario.active(),
                extractedVariables,
                scenario.pathTemplate(),
                scenario.bodyTemplate(),
                scenario.variableOverrides(),
                scenario.responseAssertions()
        );
    }

    private ScenarioConfig replaceDownstreamValue(ScenarioConfig scenario, String variableName, String parameterName, String matchedValue) {
        Map<String, String> headers = new LinkedHashMap<>(scenario.headers() == null ? Map.of() : scenario.headers());
        Map<String, String> queryParams = new LinkedHashMap<>(scenario.queryParams() == null ? Map.of() : scenario.queryParams());
        String body = scenario.body();
        String path = scenario.path();
        boolean highUniqueness = UniquenessScorer.isHighUniqueness(matchedValue);

        if (parameterName != null && parameterName.startsWith("query:")
                && queryParams.containsKey(parameterName.substring("query:".length()))) {
            queryParams.put(parameterName.substring("query:".length()), "${" + variableName + "}");
        } else if (highUniqueness) {
            for (Map.Entry<String, String> entry : queryParams.entrySet()) {
                if (matchedValue.equals(entry.getValue())) {
                    queryParams.put(entry.getKey(), "${" + variableName + "}");
                }
            }
        }

        String headerName = parameterName != null && parameterName.startsWith("header:")
                ? parameterName.substring("header:".length())
                : null;
        if (headerName != null && HarSanitizer.isSensitiveHeaderName(headerName)) {
            headers.put(headerName, "${" + variableName + "}");
        } else if (highUniqueness) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (matchedValue.equals(entry.getValue())) {
                    headers.put(entry.getKey(), "${" + variableName + "}");
                }
            }
        }

        if (headerName != null && headers.containsKey(headerName)
                && matchedValue.equals(headers.get(headerName))) {
            headers.put(headerName, "${" + variableName + "}");
        }

        String bodyPath = parameterName != null && parameterName.startsWith("body:")
                ? parameterName.substring("body:".length())
                : null;
        if (body != null && bodyPath != null) {
            String updatedBody = replaceJsonField(body, bodyPath, matchedValue, "${" + variableName + "}");
            if (updatedBody != null) {
                body = updatedBody;
            } else if (highUniqueness && body.contains(matchedValue)) {
                body = body.replace(matchedValue, "${" + variableName + "}");
            }
        } else if (body != null && highUniqueness && body.contains(matchedValue)) {
            body = body.replace(matchedValue, "${" + variableName + "}");
        }

        if (parameterName != null && parameterName.startsWith("path:")) {
            path = replacePathSegment(path, parameterName.substring("path:".length()), variableName);
        }

        return new ScenarioConfig(
                scenario.name(),
                scenario.method(),
                path,
                scenario.weight(),
                headers,
                queryParams,
                body,
                scenario.enabled(),
                scenario.active(),
                scenario.extractedVariables(),
                scenario.pathTemplate(),
                scenario.bodyTemplate(),
                scenario.variableOverrides(),
                scenario.responseAssertions()
        );
    }

    private String replacePathSegment(String path, String rawIndex, String variableName) {
        if (path == null || path.isBlank() || !rawIndex.matches("\\d+")) {
            return path;
        }
        int targetIndex = Integer.parseInt(rawIndex);
        String[] segments = path.split("/", -1);
        int index = 0;
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isBlank()) {
                continue;
            }
            if (index++ == targetIndex && segments[i].matches("\\{[^{}]+}")) {
                segments[i] = "${" + variableName + "}";
                return String.join("/", segments);
            }
        }
        return path;
    }

    private String replaceJsonField(String body, String fieldPath, String expectedValue, String replacement) {
        try {
            JsonNode root = OBJECT_MAPPER.readTree(body);
            List<String> segments = parseJsonFieldPath(fieldPath);
            if (segments.isEmpty()) {
                return null;
            }
            JsonNode current = root;
            for (int i = 0; i < segments.size() - 1; i++) {
                String segment = segments.get(i);
                current = current.isArray() && segment.matches("\\d+")
                        ? current.path(Integer.parseInt(segment))
                        : current.path(segment);
            }
            String leaf = segments.get(segments.size() - 1);
            JsonNode existing = current.isArray() && leaf.matches("\\d+")
                    ? current.path(Integer.parseInt(leaf))
                    : current.path(leaf);
            if (!existing.isValueNode()
                    || !(existing.asText().equals(expectedValue)
                    || HarSanitizer.REDACTED.equals(existing.asText()))) {
                return null;
            }
            if (current.isObject()) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) current).put(leaf, replacement);
            } else if (current.isArray() && leaf.matches("\\d+")) {
                ((com.fasterxml.jackson.databind.node.ArrayNode) current)
                        .set(Integer.parseInt(leaf), OBJECT_MAPPER.getNodeFactory().textNode(replacement));
            } else {
                return null;
            }
            return OBJECT_MAPPER.writeValueAsString(root);
        } catch (Exception ignored) {
            return null;
        }
    }

    private List<String> parseJsonFieldPath(String path) {
        List<String> segments = new ArrayList<>();
        int cursor = 0;
        while (cursor < path.length()) {
            char current = path.charAt(cursor);
            if (current == '.') {
                cursor++;
                continue;
            }
            if (current == '[') {
                int closing = path.indexOf(']', cursor + 1);
                if (closing < 0) {
                    return List.of();
                }
                String segment = path.substring(cursor + 1, closing);
                if (segment.length() >= 2 && (segment.charAt(0) == '\'' || segment.charAt(0) == '"')) {
                    char quote = segment.charAt(0);
                    if (segment.charAt(segment.length() - 1) != quote) {
                        return List.of();
                    }
                    segment = segment.substring(1, segment.length() - 1)
                            .replace("\\" + quote, String.valueOf(quote))
                            .replace("\\\\", "\\");
                }
                segments.add(segment);
                cursor = closing + 1;
                continue;
            }
            int start = cursor;
            while (cursor < path.length() && path.charAt(cursor) != '.' && path.charAt(cursor) != '[') {
                cursor++;
            }
            segments.add(path.substring(start, cursor));
        }
        return segments;
    }

    private String extractResponseBody(JsonNode responseNode) {
        if (responseNode == null || responseNode.isMissingNode() || responseNode.isNull()) {
            return null;
        }
        JsonNode content = responseNode.path("content");
        String text = content.path("text").asText(null);
        return HarCorrelationScanner.capBody(text);
    }

    private Map<String, String> buildResponseAssertions(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(responseBody);
            JsonNode success = root.path("success");
            if (success.isBoolean() && !success.booleanValue()) {
                return Map.of("$.success", "true");
            }
        } catch (Exception ignored) {
            return Map.of();
        }
        return Map.of();
    }

    private Map<String, List<String>> extractResponseHeaders(JsonNode responseNode) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (responseNode == null || responseNode.isMissingNode() || responseNode.isNull()) {
            return result;
        }
        JsonNode headers = responseNode.path("headers");
        if (!headers.isArray()) {
            return result;
        }
        for (JsonNode header : headers) {
            String name = header.path("name").asText(null);
            String value = header.path("value").asText(null);
            if (name == null || name.isBlank() || value == null || value.isBlank()) {
                continue;
            }
            result.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }
        return result;
    }

    private Map<String, String> extractHeaders(JsonNode headerNode) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (!headerNode.isArray()) {
            return headers;
        }

        for (JsonNode header : headerNode) {
            String name = header.path("name").asText(null);
            String value = header.path("value").asText("");
            if (name == null || name.isBlank() || RESTRICTED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            headers.put(name, value);
        }
        return headers;
    }

    private Map<String, String> extractQueryParams(JsonNode queryNode) {
        Map<String, String> params = new LinkedHashMap<>();
        if (!queryNode.isArray()) {
            return params;
        }
        for (JsonNode param : queryNode) {
            String name = param.path("name").asText(null);
            if (name == null || name.isBlank()) {
                continue;
            }
            params.put(name, param.path("value").asText(""));
        }
        return params;
    }

    private String extractBody(JsonNode postData) {
        if (postData == null || postData.isMissingNode() || postData.isNull()) {
            return null;
        }

        String text = postData.path("text").asText(null);
        if (text != null && !text.isBlank()) {
            return text;
        }

        JsonNode params = postData.path("params");
        if (!params.isArray()) {
            return null;
        }

        List<String> encoded = new ArrayList<>();
        for (JsonNode param : params) {
            String name = param.path("name").asText(null);
            if (name == null || name.isBlank()) {
                continue;
            }
            encoded.add(name + "=" + param.path("value").asText(""));
        }
        return String.join("&", encoded);
    }

    private String normalizePath(String url) {
        try {
            URI uri = URI.create(url);
            String path = uri.getPath();
            if (path == null || path.isBlank()) {
                return "/";
            }
            String[] segments = path.split("/");
            List<String> normalized = new ArrayList<>();
            for (String segment : segments) {
                if (segment == null || segment.isBlank()) {
                    continue;
                }
                if (segment.matches("\\d+")) {
                    normalized.add("{id}");
                } else if (segment.matches("[0-9a-fA-F]{8,}")) {
                    normalized.add("{id}");
                } else {
                    normalized.add(segment);
                }
            }
            return "/" + String.join("/", normalized);
        } catch (Exception e) {
            String path = url;
            int queryIndex = path.indexOf('?');
            if (queryIndex >= 0) {
                path = path.substring(0, queryIndex);
            }
            return path.isBlank() ? "/" : path;
        }
    }

    private String extractBaseUrl(String requestUrl) {
        try {
            URI uri = URI.create(requestUrl);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return "http://localhost:8080";
            }
            int port = uri.getPort();
            return port > -1 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
        } catch (Exception e) {
            return "http://localhost:8080";
        }
    }
}
