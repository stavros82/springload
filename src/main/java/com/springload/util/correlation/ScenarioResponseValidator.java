package com.springload.util.correlation;

import com.springload.dto.ScenarioConfig;
import com.springload.util.DynamicVariableResolver;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class ScenarioResponseValidator {
    public record Result(Map<String, String> extractedVariables, List<String> failures) {
        public boolean passed() {
            return failures.isEmpty();
        }
    }

    private ScenarioResponseValidator() {
    }

    public static Result validate(ScenarioConfig scenario, String responseBody, Map<String, List<String>> responseHeaders) {
        Map<String, String> extractions = scenario.extractedVariables() == null
                ? Map.of()
                : scenario.extractedVariables();
        Map<String, String> extracted = DynamicVariableResolver.extract(extractions, responseBody, responseHeaders);
        List<String> failures = new ArrayList<>();

        for (String variable : extractions.keySet()) {
            if (!extracted.containsKey(variable) || extracted.get(variable) == null || extracted.get(variable).isBlank()) {
                failures.add("Contract regression: extraction '" + variable + "' did not resolve.");
            }
        }

        Map<String, String> assertions = scenario.responseAssertions() == null
                ? Map.of()
                : scenario.responseAssertions();
        assertions.forEach((selector, expected) -> {
            Map<String, String> actual = DynamicVariableResolver.extract(
                    Map.of("assertion", selector), responseBody, responseHeaders);
            if (!expected.equals(actual.get("assertion"))) {
                failures.add("Response assertion failed for '" + selector + "'.");
            }
        });
        return new Result(Map.copyOf(extracted), List.copyOf(failures));
    }
}
