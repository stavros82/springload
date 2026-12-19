package com.springload.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ScenarioConfig(
    String name,
    String method,
    String path,
    int weight,
    Map<String, String> headers,
    Map<String, String> queryParams,
    String body,
    boolean enabled,
    Boolean active,
    Map<String, String> extractedVariables,
    String pathTemplate,
    String bodyTemplate,
    Map<String, String> variableOverrides,
    Map<String, String> responseAssertions
) {
    public ScenarioConfig(
            String name,
            String method,
            String path,
            int weight,
            Map<String, String> headers,
            Map<String, String> queryParams,
            String body,
            boolean enabled,
            Boolean active,
            Map<String, String> extractedVariables,
            String pathTemplate,
            String bodyTemplate,
            Map<String, String> variableOverrides) {
        this(name, method, path, weight, headers, queryParams, body, enabled, active,
                extractedVariables, pathTemplate, bodyTemplate, variableOverrides, Map.of());
    }

    public boolean isActive() {
        return active != null ? active : enabled;
    }
}
