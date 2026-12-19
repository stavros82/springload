package com.springload.util.correlation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.springload.util.DynamicVariableResolver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ExtractorPathBuilder {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ExtractorPathBuilder() {
    }

    public static String buildJsonPath(String responseBody, String candidateValue) {
        if (responseBody == null || responseBody.isBlank() || candidateValue == null || candidateValue.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(responseBody);
            List<String> matches = new ArrayList<>();
            collectJsonPaths(root, "$", candidateValue, matches);
            return matches.isEmpty() ? null : matches.getFirst();
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String buildJsonSelector(String responseBody, String candidateValue) {
        return buildJsonPath(responseBody, candidateValue);
    }

    public static String buildHeaderPath(String headerName) {
        if (headerName == null || headerName.isBlank()) {
            return null;
        }
        return "header:" + headerName.trim();
    }

    public static String buildHeaderSelector(String headerName) {
        return buildHeaderPath(headerName);
    }

    public static String buildRegexFallback(String candidateValue) {
        if (candidateValue == null || candidateValue.isBlank()) {
            return null;
        }
        StringBuilder candidatePattern = new StringBuilder();
        int runStart = 0;
        while (runStart < candidateValue.length()) {
            char current = candidateValue.charAt(runStart);
            String characterClass = characterClass(current);
            int runEnd = runStart + 1;
            while (runEnd < candidateValue.length()
                    && characterClass.equals(characterClass(candidateValue.charAt(runEnd)))) {
                runEnd++;
            }
            if (characterClass.isEmpty()) {
                candidatePattern.append(Pattern.quote(candidateValue.substring(runStart, runEnd)));
            } else {
                candidatePattern.append(characterClass).append('{').append(runEnd - runStart).append('}');
            }
            runStart = runEnd;
        }
        return "(?<![A-Za-z0-9])(" + candidatePattern + ")(?![A-Za-z0-9])";
    }

    public static String buildRegexPattern(String candidateValue) {
        return buildRegexFallback(candidateValue);
    }

    public static boolean validateExtraction(String responseBody, String path, String expectedValue) {
        if (responseBody == null || responseBody.isBlank() || path == null || path.isBlank()) {
            return false;
        }
        String normalizedValue = expectedValue == null ? null : expectedValue.trim();

        if (path.startsWith("header:")) {
            String headerName = path.substring("header:".length()).trim();
            if (headerName.isEmpty()) {
                return false;
            }
            String headerPattern = "(?im)^" + Pattern.quote(headerName) + "\\s*:\\s*(.*)$";
            Matcher matcher = Pattern.compile(headerPattern).matcher(responseBody);
            if (!matcher.find()) {
                return false;
            }
            String captured = matcher.group(1).trim();
            return normalizedValue == null || captured.equals(normalizedValue);
        }

        if (path.startsWith("$")) {
            String actual = DynamicVariableResolver.extract(
                    Map.of("candidate", path), responseBody, Map.of()).get("candidate");
            return actual != null && (normalizedValue == null || actual.equals(normalizedValue));
        }

        try {
            Matcher matcher = Pattern.compile(path, Pattern.DOTALL).matcher(responseBody);
            while (matcher.find()) {
                String matched = matcher.groupCount() > 0 ? matcher.group(1) : matcher.group();
                if (normalizedValue == null || matched.equals(normalizedValue)) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void collectJsonPaths(JsonNode node, String currentPath, String candidateValue, List<String> results) {
        if (node == null || results.size() > 20) {
            return;
        }

        if (node.isValueNode() && !node.isNull()) {
            String text = node.asText();
            if (candidateValue.equals(text)) {
                results.add(currentPath);
            }
            return;
        }

        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                String nextPath = key.matches("[A-Za-z_$][A-Za-z0-9_$]*")
                        ? currentPath + "." + key
                        : currentPath + "['" + key.replace("\\", "\\\\").replace("'", "\\'") + "']";
                collectJsonPaths(entry.getValue(), nextPath, candidateValue, results);
            });
            return;
        }

        if (node.isArray()) {
            int index = 0;
            for (JsonNode child : node) {
                String nextPath = currentPath + "[" + index + "]";
                collectJsonPaths(child, nextPath, candidateValue, results);
                index++;
            }
        }
    }

    private static String characterClass(char value) {
        if (value >= 'a' && value <= 'z') {
            return "[a-z]";
        }
        if (value >= 'A' && value <= 'Z') {
            return "[A-Z]";
        }
        if (value >= '0' && value <= '9') {
            return "[0-9]";
        }
        if (value == '_') {
            return "_";
        }
        if (value == '-') {
            return "-";
        }
        if (value == '.') {
            return "\\.";
        }
        if (value == '/') {
            return "/";
        }
        if (value == ':') {
            return ":";
        }
        return "";
    }
}
