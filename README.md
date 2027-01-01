# SpringLoad

**Turn API definitions and real traffic captures into repeatable load tests—without hand-writing every request.**

SpringLoad is an open-source, self-hosted API load-testing tool for backend teams. Import a HAR capture, OpenAPI/Swagger document, Postman collection, JMeter plan, or an existing `stress.yaml`; inspect and tune the generated scenarios in a web UI; then run the test and watch live throughput, latency, and errors.

**Try it locally:** Java 22 is required. Start the app and open [http://localhost:8082](http://localhost:8082):

```bash
git clone https://github.com/stavros82/springload.git
cd springload
./mvnw spring-boot:run
```

On Windows, run `.\mvnw.cmd spring-boot:run`.

## Why SpringLoad?

Most teams already have API examples—in browser traffic, an API spec, or an existing test plan. SpringLoad turns those into an editable, reusable load-test blueprint, helping you get from API knowledge to a meaningful performance signal faster.

- **Start from what you have:** Import `.har`, OpenAPI/Swagger JSON or YAML, Postman v2 collections, JMeter `.jmx`, or `stress.yaml`.
- **Keep realistic request flows:** Review scenarios and extracted variables, configure endpoint weights, and tune concurrency, duration, and ramp-up.
- **Choose an execution model:** Run with Java Virtual Threads or Spring WebFlux's reactive engine.
- **See results as they happen:** Follow live requests-per-second, latency percentiles, and errors; review the generated report when the run completes.
- **Reuse and automate:** Export the tuned setup as `stress.yaml` and configure latency and error-rate thresholds.

## Quick start

1. Start SpringLoad with the command above.
2. Open [http://localhost:8082](http://localhost:8082).
3. Choose the format of an API artifact and upload it.
4. Review the parsed scenarios, set the target base URL and load settings, then choose an execution engine.
5. Launch the test to watch live metrics, or export the setup as `stress.yaml` to run again later.

SpringLoad generates requests to the configured target. **Only run tests against systems you own or have explicit permission to test.** Begin with low concurrency and increase it gradually.

## Example blueprint

`stress.yaml` is a portable, editable description of a test:

```yaml
name: health-check
targetBaseUrl: http://localhost:8080
execution:
  concurrency: 10
  durationSeconds: 30
  rampUpSeconds: 5
scenarios:
  - name: check-health
    method: GET
    path: /health
    weight: 100
    enabled: true
thresholds:
  p95LatencyMs: 200
  p99LatencyMs: 500
  maxErrorPercentage: 1.0
```

## Contributing

Contributions are welcome—bug reports, clearer documentation, and focused improvements all help. Please open an issue to discuss larger changes, then submit a pull request with a concise description of the behavior changed.

To run the test suite locally:

```bash
./mvnw test
```

On Windows, use `.\mvnw.cmd test`.

## Support the project

If SpringLoad is useful to you, **[star the repository](https://github.com/stavros82/springload)** to help others discover it. You can also [sponsor ongoing development](https://github.com/sponsors/stavros82).

Explore the project in the [public Gemini Notebook](https://notebook.google.com/notebook/b6806e2b-7226-4b8a-abf7-9687dd9aba4f).

## Repository traffic

<!-- CLONE_STATS_START -->
**All-Time Clones:** 1,753 | **All-Time Unique Cloners:** 1,056 *(Last Updated: 2027-01-01 04:54 UTC)*
<!-- CLONE_STATS_END -->

---

Maintained by [Stavros Nicolaou](https://github.com/stavros82) · Larnaca, Cyprus
