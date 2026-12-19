package com.springload.strategy;

import com.springload.dto.ScenarioConfig;
import com.springload.util.DynamicVariableResolver;
import com.springload.util.correlation.ExtractorPathBuilder;
import com.springload.util.correlation.HarCorrelationScanner;
import com.springload.util.correlation.ScenarioResponseValidator;
import com.springload.util.correlation.UniquenessScorer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HarAutoCorrelationTest {

    @Test
    void scoresUuidAndJwtAsHighUniqueness() {
        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        String jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature";

        assertEquals(UniquenessScorer.UniquenessLevel.HIGH, UniquenessScorer.score(uuid));
        assertTrue(UniquenessScorer.isHighUniqueness(uuid));
        assertEquals(UniquenessScorer.UniquenessLevel.HIGH, UniquenessScorer.score(jwt));
        assertTrue(UniquenessScorer.isHighUniqueness(jwt));
    }

    @Test
    void localizesSimpleIdsToLowUniqueness() {
        assertEquals(UniquenessScorer.UniquenessLevel.LOW, UniquenessScorer.score("42"));
        assertEquals(UniquenessScorer.UniquenessLevel.LOW, UniquenessScorer.score("1"));
        assertFalse(UniquenessScorer.isHighUniqueness("42"));
    }

    @Test
    void filtersStaticAssetsAndFindsDownstreamCorrelation() {
        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        String jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature";

        List<HarCorrelationScanner.HarEntry> entries = List.of(
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/auth/login",
                        Map.of(),
                        Map.of(),
                        "{\"userId\":42,\"sessionId\":\"" + uuid + "\"}",
                        "{\"sessionId\":\"" + uuid + "\",\"token\":\"" + jwt + "\"}",
                        Map.of("X-Trace-Id", List.of(uuid))),
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/api/orders?session=" + uuid,
                        Map.of("session", uuid),
                        Map.of("Authorization", jwt),
                        "{\"orderId\":42}",
                        "{\"success\":true}",
                        Map.of()),
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/assets/app.js",
                        Map.of(),
                        Map.of(),
                        null,
                        "console.log('static');",
                        Map.of())
        );

        List<HarCorrelationScanner.CorrelationMatch> results = HarCorrelationScanner.scan(entries);
        assertFalse(results.isEmpty());
        assertTrue(results.stream().anyMatch(match -> match.value().equals(uuid) || match.value().equals(jwt)));
        assertTrue(HarCorrelationScanner.isStaticAssetPath("https://app.example.com/assets/app.js"));
        assertFalse(HarCorrelationScanner.filterStaticAssetEntries(entries).stream()
                .anyMatch(entry -> entry.requestUrl().contains("/assets/app.js")));
    }

    @Test
    void doesNotMaterializeThousandsOfLowUniquenessTokensFromLargeJsonResponses() {
        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        StringBuilder payload = new StringBuilder(64 * 1024);
        payload.append("{\"sessionId\":\"").append(uuid).append("\",\"items\":[");
        for (int i = 0; i < 4000; i++) {
            if (i > 0) {
                payload.append(',');
            }
            payload.append("{\"label\":\"item").append(i).append("abcdef\"}");
        }
        payload.append("]}");

        List<HarCorrelationScanner.HarEntry> entries = List.of(
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/catalog",
                        Map.of(),
                        Map.of(),
                        null,
                        payload.toString(),
                        Map.of()),
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/api/orders?session=" + uuid,
                        Map.of("session", uuid),
                        Map.of(),
                        "{\"orderId\":42}",
                        "{\"success\":true}",
                        Map.of())
        );

        List<HarCorrelationScanner.CorrelationMatch> results = HarCorrelationScanner.scan(entries);
        assertTrue(results.size() <= 256);
        assertTrue(results.stream().anyMatch(match -> match.value().equals(uuid)));
        assertTrue(results.stream().noneMatch(match -> match.value() != null && match.value().startsWith("item")));
    }

    @Test
    void correlatesSingleDigitIdsOnlyAtExactJsonScalarBoundaries() {
        List<HarCorrelationScanner.HarEntry> entries = List.of(
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/login",
                        Map.of(),
                        Map.of(),
                        null,
                        "{\"id\":1,\"count\":12}",
                        Map.of()),
                new HarCorrelationScanner.HarEntry(
                        "https://app.example.com/items?id=1&count=12",
                        Map.of("id", "1", "count", "12"),
                        Map.of(),
                        null,
                        "{}",
                        Map.of()));

        List<HarCorrelationScanner.CorrelationMatch> matches = HarCorrelationScanner.scan(entries);

        assertTrue(matches.stream().anyMatch(match ->
                match.value().equals("1") && match.parameterName().equals("query:id")));
        assertFalse(matches.stream().anyMatch(match ->
                match.value().equals("1") && match.parameterName().equals("query:count")));
    }


    @Test
    void buildsJsonPathAndHeaderSelectorsAndProofsExtraction() {
        String responseBody = "{\"data\":{\"session\":{\"token\":\"abc123.jwt.token\"}},\"headers\":{\"X-Auth-Token\":\"abc123.jwt.token\"}}";
        String token = "abc123.jwt.token";

        String jsonPath = ExtractorPathBuilder.buildJsonPath(responseBody, token);
        assertEquals("$.data.session.token", jsonPath);
        assertTrue(ExtractorPathBuilder.validateExtraction(responseBody, jsonPath, token));

        String headerPath = ExtractorPathBuilder.buildHeaderPath("X-Auth-Token");
        assertEquals("header:X-Auth-Token", headerPath);
        String headerResponse = "X-Auth-Token: abc123.jwt.token\n";
        assertTrue(ExtractorPathBuilder.validateExtraction(headerResponse, headerPath, token));

        String regex = ExtractorPathBuilder.buildRegexFallback(token);
        assertNotNull(regex);
        assertTrue(ExtractorPathBuilder.validateExtraction(responseBody, regex, token));
    }

    @Test
    void buildsProofableSecretFreeSelectorsForSpecialJsonKeysAndTextTokens() {
        String token = "abc123.jwt.token";
        String body = "{\"weird.key\":[{\"auth token\":\"" + token + "\"}]}";
        String path = ExtractorPathBuilder.buildJsonPath(body, token);

        assertEquals("$['weird.key'][0]['auth token']", path);
        assertTrue(ExtractorPathBuilder.validateExtraction(body, path, token));
        assertEquals(token, DynamicVariableResolver.extract(Map.of("token", path), body, Map.of()).get("token"));

        String regex = ExtractorPathBuilder.buildRegexFallback(token);
        assertFalse(regex.contains(token));
        assertTrue(ExtractorPathBuilder.validateExtraction("token=" + token, regex, token));
        assertFalse(ExtractorPathBuilder.validateExtraction("token=other", regex, token));
    }

    @Test
    void reportsMissingCorrelationsAndFailedSoftAssertions() {
        ScenarioConfig scenario = new ScenarioConfig(
                "GET /login", "GET", "/login", 1, Map.of(), Map.of(), null, true, true,
                Map.of("sessionToken", "$.token"), null, null, null, Map.of("$.success", "true"));

        ScenarioResponseValidator.Result result = ScenarioResponseValidator.validate(
                scenario, "{\"success\":false}", Map.of());

        assertFalse(result.passed());
        assertTrue(result.failures().stream().anyMatch(message -> message.startsWith("Contract regression:")));
        assertTrue(result.failures().stream().anyMatch(message -> message.startsWith("Response assertion failed")));
    }
}