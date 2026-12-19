package com.springload.service;

import com.springload.dto.ScenarioConfig;
import com.springload.dto.StressConfig;
import com.springload.dto.TestReport;
import com.springload.util.DynamicVariableResolver;
import com.springload.util.correlation.ScenarioResponseValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

@Service
@Qualifier("reactiveEngine")
public class ReactiveLoadExecutionService implements LoadExecutionService {

    private static final Logger log = LoggerFactory.getLogger(ReactiveLoadExecutionService.class);

    // Headers restricted by Java HttpClient / Netty stack
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "connection", "content-length", "host", "user-agent",
            "upgrade", "expect", "trailers", "transfer-encoding"
    );

    private final WebClient webClient;
    private final ReportService reportService;

    public ReactiveLoadExecutionService(ReportService reportService) {
        this.reportService = reportService;
        this.webClient = WebClient.builder().build();
    }

    @Override
    public SseEmitter executeTest(StressConfig config) {
        log.info("[Reactive Engine] Starting non-blocking load test: '{}' targeting Base URL: '{}'",
                config.name(), config.targetBaseUrl());

        SseEmitter emitter = new SseEmitter(0L);
        Throwable reachabilityFailure = getTargetReachabilityFailure(config.targetBaseUrl());
        if (reachabilityFailure != null) {
            log.warn("[Reactive Engine] Target base URL '{}' is not reachable; aborting load test before dispatching requests.",
                    config.targetBaseUrl(), reachabilityFailure);
            try {
                emitter.send(SseEmitter.event()
                        .name("error")
                        .data(Map.of(
                                "status", "TARGET_UNREACHABLE",
                                "message", "Target base URL is not reachable: " + config.targetBaseUrl(),
                                "cause", reachabilityFailure.toString(),
                                "stackTrace", stackTraceToString(reachabilityFailure),
                                "hint", "Start the target service or fix the imported HAR base URL before running the load test."
                        )));
            } catch (Exception ignored) {
                // Best effort only; the emitter is closed below.
            }
            emitter.complete();
            return emitter;
        }

        AtomicLong requestCounter = new AtomicLong();
        AtomicLong errorCounter = new AtomicLong();
        List<Long> latencies = new CopyOnWriteArrayList<>();

        LocalDateTime startTime = LocalDateTime.now(ZoneId.systemDefault());
        long durationSec = config.execution().durationSeconds();

        startReactiveExecutionPipeline(config, requestCounter, errorCounter, latencies, emitter, startTime, durationSec);
        scheduleRealTimeMetrics(emitter, requestCounter, errorCounter, latencies, durationSec);

        return emitter;
    }

    private Throwable getTargetReachabilityFailure(String targetBaseUrl) {
        if (targetBaseUrl == null || targetBaseUrl.isBlank()) {
            return new IllegalArgumentException("Target base URL is blank.");
        }
        try {
            WebClient client = WebClient.builder().build();
            var response = client.get()
                    .uri(targetBaseUrl)
                    .exchangeToMono(resp -> Mono.just(resp.statusCode()))
                    .block(Duration.ofSeconds(3));
            if (response != null && (
                    response.is2xxSuccessful()
                            || response.is3xxRedirection()
                            || response.is4xxClientError()
            )) {
                return null;
            }
            return new IllegalStateException("Target responded with unexpected HTTP status: " + (response == null ? "<null>" : response.value()));
        } catch (Exception e) {
            return e;
        }
    }

    private String stackTraceToString(Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement element : throwable.getStackTrace()) {
            sb.append(element).append(System.lineSeparator());
            if (sb.length() > 1200) {
                break;
            }
        }
        return sb.toString();
    }

    private void startReactiveExecutionPipeline(StressConfig config,
                                                AtomicLong requestCounter,
                                                AtomicLong errorCounter,
                                                List<Long> latencies,
                                                SseEmitter emitter,
                                                LocalDateTime startTime,
                                                long durationSec) {
        List<ScenarioConfig> scenarios = config.scenarios().stream()
                .filter(s -> s.enabled() && s.isActive())
                .toList();
        Flux.range(0, config.execution().concurrency())
                .flatMap(i -> createFlowFlux(scenarios, config.targetBaseUrl(), requestCounter,
                        errorCounter, latencies, durationSec, emitter))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(
                        null,
                        error -> log.error("[Reactive Engine] Execution error stream", error),
                        () -> handleExecutionCompletion(config, emitter, startTime, latencies, requestCounter, errorCounter)
                );
    }

    private Flux<Void> createFlowFlux(List<ScenarioConfig> scenarios,
                                          String targetBaseUrl,
                                          AtomicLong requestCounter,
                                          AtomicLong errorCounter,
                                          List<Long> latencies,
                                          long durationSec,
                                          SseEmitter emitter) {
        return Flux.defer(() -> {
            Map<String, String> flowVariables = new HashMap<>();
            return Flux.fromIterable(scenarios)
                    .concatMap(scenario -> executeSingleRequest(
                            scenario, targetBaseUrl, flowVariables, requestCounter,
                            errorCounter, latencies, emitter))
                    .repeat()
                    .take(Duration.ofSeconds(durationSec));
        });
    }

    private Mono<Void> executeSingleRequest(ScenarioConfig scenario,
                                            String targetBaseUrl,
                                            Map<String, String> flowVariables,
                                            AtomicLong requestCounter,
                                            AtomicLong errorCounter,
                                            List<Long> latencies,
                                            SseEmitter emitter) {
        return Mono.defer(() -> {
            long reqStart = System.currentTimeMillis();
            String resolvedPath = DynamicVariableResolver.resolve(scenario.path(), flowVariables);
            String resolvedUri = DynamicVariableResolver.appendQueryParams(
                    targetBaseUrl + resolvedPath, scenario.queryParams(), flowVariables);
            var resolvedHeaders = DynamicVariableResolver.resolveHeaders(scenario.headers(), flowVariables);
            String resolvedBody = DynamicVariableResolver.resolve(scenario.body(), flowVariables);

            if (DynamicVariableResolver.hasUnresolvedRequestVariables(
                    resolvedPath, scenario.queryParams(), resolvedHeaders, resolvedBody, flowVariables)) {
                log.warn("Skipping '{}' because its request still contains unresolved flow variables. Ensure the extracting scenario is enabled and runs before this request.",
                        scenario.method(), scenario.path());
                return Mono.empty();
            }
            WebClient.RequestBodySpec bodySpec = webClient
                    .method(HttpMethod.valueOf(scenario.method().toUpperCase()))
                    .uri(resolvedUri);

            applyAllowedHeaders(resolvedHeaders, bodySpec);

            WebClient.RequestHeadersSpec<?> requestSpec = (resolvedBody != null && !resolvedBody.isBlank())
                    ? bodySpec.bodyValue(resolvedBody)
                    : bodySpec;

            return requestSpec
                    .exchangeToMono(response -> response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .doOnNext(body -> {
                                if (scenario.extractedVariables() != null) {
                                    scenario.extractedVariables().keySet().forEach(flowVariables::remove);
                                }
                                ScenarioResponseValidator.Result validation = ScenarioResponseValidator.validate(
                                        scenario, body, response.headers().asHttpHeaders());
                                flowVariables.putAll(validation.extractedVariables());
                                if (!validation.passed()) {
                                    emitValidationFailure(emitter, scenario, validation.failures());
                                }
                                recordLatencyAndStatus(
                                        response.statusCode().is2xxSuccessful() && validation.passed(), reqStart,
                                        latencies, requestCounter, errorCounter);
                            })
                            .then())
                    .onErrorResume(e -> {
                        errorCounter.incrementAndGet();
                        emitFailureEvent(emitter, scenario.method(), resolvedUri, e);
                        return Mono.empty();
                    });
        });
    }

    private void emitFailureEvent(SseEmitter emitter, String method, String fullUrl, Throwable throwable) {
        try {
            emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of(
                            "status", "REQUEST_FAILED",
                            "method", method,
                            "url", fullUrl,
                            "message", throwable.getMessage(),
                            "error", throwable.toString(),
                            "stackTrace", java.util.Arrays.stream(throwable.getStackTrace())
                                    .map(StackTraceElement::toString)
                                    .limit(8)
                                    .collect(java.util.stream.Collectors.joining("\n")),
                            "type", throwable.getClass().getSimpleName(),
                            "hint", "Check the target URL, HAR base URL, headers, and server availability."
                    )));
        } catch (Exception ignored) {
            // Best effort only; client may have disconnected.
        }
    }

    private void emitValidationFailure(SseEmitter emitter, ScenarioConfig scenario, List<String> failures) {
        String status = failures.stream().anyMatch(failure -> failure.startsWith("Contract regression:"))
                ? "CONTRACT_REGRESSION_FAILURE"
                : "RESPONSE_ASSERTION_FAILURE";
        try {
            emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of(
                            "status", status,
                            "scenario", scenario.name(),
                            "message", String.join(" ", failures),
                            "hint", "Check the upstream response schema and the configured extraction/assertion selectors."
                    )));
        } catch (Exception ignored) {
            // Client may have disconnected.
        }
    }

    private void applyAllowedHeaders(Map<String, String> headers, WebClient.RequestHeadersSpec<?> requestSpec) {
        if (headers != null) {
            headers.forEach((name, value) -> {
                if (name != null && !RESTRICTED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    requestSpec.header(name, value);
                }
            });
        }
    }

    private void recordLatencyAndStatus(boolean isSuccess,
                                        long reqStart,
                                        List<Long> latencies,
                                        AtomicLong requestCounter,
                                        AtomicLong errorCounter) {
        long latency = System.currentTimeMillis() - reqStart;
        latencies.add(latency);
        if (isSuccess) {
            requestCounter.incrementAndGet();
        } else {
            errorCounter.incrementAndGet();
        }
    }

    private void handleExecutionCompletion(StressConfig config,
                                           SseEmitter emitter,
                                           LocalDateTime startTime,
                                           List<Long> latencies,
                                           AtomicLong requestCounter,
                                           AtomicLong errorCounter) {
        try {
            String reportId = UUID.randomUUID().toString();
            TestReport report = reportService.generateReport(
                    reportId, config, startTime, latencies, requestCounter.get(), errorCounter.get()
            );

            emitter.send(SseEmitter.event()
                    .name("complete")
                    .data(Map.of(
                            "status", "COMPLETED",
                            "reportId", report.reportId(),
                            "reportUrl", "/api/v1/reports/" + report.reportId() + "/html"
                    )));
            emitter.complete();
        } catch (Exception ex) {
            log.error("Failed to complete SSE test stream", ex);
            emitter.completeWithError(ex);
        }
    }

    private void scheduleRealTimeMetrics(SseEmitter emitter,
                                         AtomicLong requestCounter,
                                         AtomicLong errorCounter,
                                         List<Long> latencies,
                                         long durationSec) {
        Flux.interval(Duration.ofSeconds(1))
                .take(Duration.ofSeconds(durationSec))
                .subscribe(tick -> {
                    try {
                        long success = requestCounter.get();
                        long failed = errorCounter.get();
                        long total = success + failed;

                        Map<String, Object> metricData = new HashMap<>();
                        metricData.put("timestamp", System.currentTimeMillis());
                        metricData.put("successfulRequests", success);
                        metricData.put("failedRequests", failed);
                        metricData.put("totalRequests", total);
                        metricData.put("p50", latencies.isEmpty() ? 0 : latencies.get(latencies.size() / 2));
                        metricData.put("p90", latencies.isEmpty() ? 0 : latencies.get((int) (latencies.size() * 0.9)));
                        metricData.put("p99", latencies.isEmpty() ? 0 : latencies.get((int) (latencies.size() * 0.99)));

                        emitter.send(SseEmitter.event().name("metric").data(metricData));
                    } catch (Exception e) {
                        // Client might have disconnected
                    }
                });
    }
}