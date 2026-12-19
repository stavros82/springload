package com.springload.service;

import com.springload.dto.ScenarioConfig;
import com.springload.dto.StressConfig;
import com.springload.util.DynamicVariableResolver;
import com.springload.util.correlation.ScenarioResponseValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

@Service
@Qualifier("virtualThreadEngine")
public class VirtualThreadsLoadExecutionService implements LoadExecutionService {

    private static final Logger log = LoggerFactory.getLogger(VirtualThreadsLoadExecutionService.class);
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ReportService reportService;

    public VirtualThreadsLoadExecutionService(ReportService reportService) {
        this.reportService = reportService;
    }

    private record MetricsContext(
            SseEmitter emitter,
            StressConfig config,
            LocalDateTime startTime,
            long endTimeMillis,
            AtomicLong requestCounter,
            AtomicLong errorCounter,
            List<Long> latencies
    ) {}

    @Override
    public SseEmitter executeTest(StressConfig config) {
        log.info("Starting load test: '{}' targeting Base URL: '{}' with concurrency: {} for duration: {}s",
                config.name(), config.targetBaseUrl(), config.execution().concurrency(), config.execution().durationSeconds());

        SseEmitter emitter = new SseEmitter(0L);
        Throwable reachabilityFailure = getTargetReachabilityFailure(config.targetBaseUrl());
        if (reachabilityFailure != null) {
            log.warn("Target base URL '{}' is not reachable; aborting load test before dispatching requests.", config.targetBaseUrl(), reachabilityFailure);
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
            } catch (IOException ignored) {
                // Best effort only; still close the emitter below.
            }
            emitter.complete();
            return emitter;
        }

        AtomicLong requestCounter = new AtomicLong();
        AtomicLong errorCounter = new AtomicLong();
        List<Long> latencies = new CopyOnWriteArrayList<>();

        LocalDateTime startTime = LocalDateTime.now(ZoneId.systemDefault());
        long startMillis = System.currentTimeMillis();
        long endTime = startMillis + (config.execution().durationSeconds() * 1000L);

        startVirtualThreadExecutor(config, emitter, endTime, requestCounter, errorCounter, latencies);
        scheduleMetricsEmitter(emitter, config, startTime, endTime, requestCounter, errorCounter, latencies);

        return emitter;
    }

    private Throwable getTargetReachabilityFailure(String targetBaseUrl) {
        if (targetBaseUrl == null || targetBaseUrl.isBlank()) {
            return new IllegalArgumentException("Target base URL is blank.");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(targetBaseUrl))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 500) {
                return null;
            }
            return new IllegalStateException("Target responded with unexpected HTTP status: " + status);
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

    private void startVirtualThreadExecutor(StressConfig config, SseEmitter emitter, long endTime,
                                            AtomicLong requestCounter, AtomicLong errorCounter,
                                            List<Long> latencies) {
        Thread.ofPlatform().name("load-generator-", 0).start(() -> {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<ScenarioConfig> scenarios = config.scenarios().stream()
                        .filter(s -> s.enabled() && s.isActive())
                        .toList();
                for (int i = 0; i < config.execution().concurrency(); i++) {
                    executor.submit(() -> executeFlowLoop(
                            scenarios, config.targetBaseUrl(), endTime, requestCounter,
                            errorCounter, latencies, emitter));
                }
            }
        });
    }

    private void executeFlowLoop(List<ScenarioConfig> scenarios, String baseUrl, long endTime,
                                 AtomicLong requestCounter, AtomicLong errorCounter,
                                 List<Long> latencies, SseEmitter emitter) {
        Map<String, String> flowVariables = new HashMap<>();
        while (System.currentTimeMillis() < endTime) {
            for (ScenarioConfig scenario : scenarios) {
                if (System.currentTimeMillis() >= endTime) {
                    return;
                }
                executeScenario(scenario, baseUrl, endTime, flowVariables,
                        requestCounter, errorCounter, latencies, emitter);
            }
        }
    }

    private void executeScenario(ScenarioConfig scenario, String baseUrl, long endTime,
                                 Map<String, String> flowVariables,
                                     AtomicLong requestCounter, AtomicLong errorCounter,
                                     List<Long> latencies, SseEmitter emitter) {
        String resolvedPath = DynamicVariableResolver.resolve(scenario.path(), flowVariables);
        String fullUrl = DynamicVariableResolver.appendQueryParams(
                baseUrl + resolvedPath, scenario.queryParams(), flowVariables);
            String method = scenario.method().toUpperCase();
            var resolvedHeaders = DynamicVariableResolver.resolveHeaders(scenario.headers(), flowVariables);
            String resolvedBody = DynamicVariableResolver.resolve(scenario.body(), flowVariables);

            try {
                if (DynamicVariableResolver.hasUnresolvedRequestVariables(
                        resolvedPath, scenario.queryParams(), resolvedHeaders, resolvedBody, flowVariables)) {
                    log.warn("Skipping '{}' because its request still contains unresolved flow variables. Ensure the extracting scenario is enabled and runs before this request.",
                            method, scenario.path());
                    return;
                }
                HttpRequest request = buildHttpRequest(resolvedHeaders, resolvedBody, fullUrl, method);
                long reqStart = System.currentTimeMillis();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                long reqDuration = System.currentTimeMillis() - reqStart;
                if (scenario.extractedVariables() != null) {
                    scenario.extractedVariables().keySet().forEach(flowVariables::remove);
                }
                ScenarioResponseValidator.Result validation = ScenarioResponseValidator.validate(
                        scenario, response.body(), response.headers().map());
                flowVariables.putAll(validation.extractedVariables());
                if (!validation.passed()) {
                    emitValidationFailure(emitter, scenario, validation.failures());
                }

                latencies.add(reqDuration);
                handleResponse(response, method, fullUrl, reqDuration, requestCounter, errorCounter, validation.passed());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                long currentErrors = errorCounter.incrementAndGet();
                log.error("EXECUTION ERROR dispatching to {} {}: {} (Total Errors: {})",
                        method, fullUrl, e.getMessage(), currentErrors, e);
                emitFailureEvent(emitter, method, fullUrl, e);
            }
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
        } catch (IOException ignored) {
            // Client disconnected; best-effort only.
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
        } catch (IOException ignored) {
            // Client disconnected; best-effort only.
        }
    }

    private HttpRequest buildHttpRequest(Map<String, String> headers, String body, String fullUrl, String method) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(fullUrl))
                .timeout(Duration.ofSeconds(5));

        if (headers != null) {
            headers.forEach(builder::header);
        }

        HttpRequest.BodyPublisher bodyPublisher = (body != null && !body.isBlank())
                ? HttpRequest.BodyPublishers.ofString(body)
                : HttpRequest.BodyPublishers.noBody();

        return switch (method) {
            case "POST" -> builder.POST(bodyPublisher).build();
            case "PUT" -> builder.PUT(bodyPublisher).build();
            case "DELETE" -> builder.DELETE().build();
            default -> builder.GET().build();
        };
    }

    private void handleResponse(HttpResponse<String> response, String method, String fullUrl,
                                long reqDuration, AtomicLong requestCounter, AtomicLong errorCounter,
                                boolean validationPassed) {
        int status = response.statusCode();
        if (status >= 200 && status < 400 && validationPassed) {
            long currentCount = requestCounter.incrementAndGet();
            log.debug("SUCCESS [{}] -> {} {} (Duration: {} ms, Total OK: {})",
                    status, method, fullUrl, reqDuration, currentCount);
        } else {
            long currentErrors = errorCounter.incrementAndGet();
            if (status >= 200 && status < 400) {
                log.warn("Response contract validation failed [{}] -> {} {} (Total Errors: {})",
                        status, method, fullUrl, currentErrors);
            } else {
                String preview = extractResponseBodyPreview(response);
                log.warn("HTTP ERROR [{}] -> {} {} | Response Body: {} (Total Errors: {})",
                        status, method, fullUrl, preview, currentErrors);
            }
        }
    }

    private String extractResponseBodyPreview(HttpResponse<String> response) {
        try {
            String body = response.body();
            if (body != null && body.length() > 200) {
                return body.substring(0, 200) + "... [truncated]";
            }
            return body;
        } catch (Exception ex) {
            return "Unable to read body: " + ex.getMessage();
        }
    }
    private void scheduleMetricsEmitter(SseEmitter emitter, StressConfig config,
                                        LocalDateTime startTime, long endTime,
                                        AtomicLong requestCounter, AtomicLong errorCounter,
                                        List<Long> latencies) {
        MetricsContext context = new MetricsContext(
                emitter, config, startTime, endTime, requestCounter, errorCounter, latencies);

        Thread.ofPlatform().name("metrics-emitter").start(() -> {
            CountDownLatch finished = new CountDownLatch(1);
            Runnable finishMetrics = finished::countDown;
            emitter.onCompletion(finishMetrics);
            emitter.onTimeout(finishMetrics);
            emitter.onError(e -> finishMetrics.run());

            try (ScheduledExecutorService metricScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "metrics-emitter-worker");
                thread.setDaemon(true);
                return thread;
            })) {
                metricScheduler.scheduleAtFixedRate(() -> {
                    try {
                        long now = System.currentTimeMillis();
                        if (now >= endTime) {
                            handleTestCompletion(context);
                            finishMetrics.run();
                            return;
                        }
                        sendProgressMetric(context, now);
                    } catch (Exception e) {
                        log.error("Error in metrics emitter task: {}", e.getMessage());
                        finishMetrics.run();
                    }
                }, 1, 1, TimeUnit.SECONDS);

                long waitMillis = Math.max(endTime - System.currentTimeMillis(), 0) + 5000;
                if (!finished.await(waitMillis, TimeUnit.MILLISECONDS)) {
                    log.warn("Metrics emitter timed out waiting for completion for test '{}'", config.name());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.debug("Metrics emitter interrupted for test '{}'", config.name());
            }
        });
    }

    private void handleTestCompletion(MetricsContext context) {
        try {
            String reportId = UUID.randomUUID().toString();
            reportService.generateReport(
                    reportId, context.config(), context.startTime(),
                    context.latencies(), context.requestCounter().get(), context.errorCounter().get());

            log.info("Load test '{}' completed. Final Successes: {}, Final Errors: {}, Report ID: {}",
                    context.config().name(), context.requestCounter().get(),
                    context.errorCounter().get(), reportId);

            context.emitter().send(SseEmitter.event()
                    .name("complete")
                    .data(Map.of(
                            "message", "Test execution complete",
                            "reportId", reportId,
                            "reportUrl", "/report.html?id=" + reportId
                    )));
            context.emitter().complete();
        } catch (Exception e) {
            log.error("Failed to send SSE complete event: {}", e.getMessage());
            context.emitter().completeWithError(e);
        }
    }

    private void sendProgressMetric(MetricsContext context, long now) {
        try {
            long totalSuccess = context.requestCounter().get();
            long totalErrors = context.errorCounter().get();

            log.info("[PROGRESS] Time remaining: {}s | Successes: {} | Errors: {}",
                    (context.endTimeMillis() - now) / 1000, totalSuccess, totalErrors);

            context.emitter().send(SseEmitter.event()
                    .name("metric")
                    .data(Map.of(
                            "timestamp", now,
                            "successfulRequests", totalSuccess,
                            "failedRequests", totalErrors
                    )));
        } catch (IOException e) {
            log.error("SSE Connection disconnected by client: {}", e.getMessage());
            context.emitter().completeWithError(e);
        }
    }

}