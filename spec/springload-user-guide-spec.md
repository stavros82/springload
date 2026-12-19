# Specification: Automated User Guide & Visual Documentation Engine for SpringLoad

## 1. Executive Summary & Purpose
The goal of this specification is to define an automated workflow for **Devin** to build, capture, and generate a comprehensive visual **User Guide (`USER_GUIDE.md`)** with high-resolution screenshots ("printscreens") for the **SpringLoad** (`stavros82/springload`) load testing engine [cite: 21, 27].

To ensure documentation never becomes stale as the UI evolves, Devin will build a Playwright-based headless capture script that launches the SpringLoad application locally (`./mvnw spring-boot:run`), programmatically interacts with every key web control panel at `http://localhost:8080/index.html`, captures crisp screenshots at key operational milestones, and compiles a complete, step-by-step visual tutorial [cite: 21, 27].

---

## 2. Technical Target Files & Directory Layout
```
springload/
├── docs/
│   ├── USER_GUIDE.md                           <-- Output Markdown User Guide
│   └── screenshots/                            <-- Auto-captured PNG screenshots
│       ├── 01_app_boot_and_landing.png
│       ├── 02_file_ingestion_studio.png
│       ├── 03_response_capture_inspector.png
│       ├── 04_scenario_configuration.png
│       ├── 05_realtime_metrics_dashboard.png
│       └── 06_blueprint_export_yaml.png
├── src/test/java/com/springload/docs/
│   └── DocumentationGeneratorTest.java         <-- Playwright UI Automation Runner
```

---

## 3. Detailed Step-by-Step Workflow & Screenshot Requirements

### Step 1: Installation & Application Launch
* **Technical Action:** Execute `./mvnw spring-boot:run` to launch the Spring Boot 3.x backend powered by Java 21 Virtual Threads [cite: 21, 27]. Open browser at `http://localhost:8080/index.html` [cite: 27].
* **Screenshot 1 (`01_app_boot_and_landing.png`):**
  * **View:** Main SpringLoad Control Center landing dashboard [cite: 27].
  * **Highlights:** Header navigation, active server status, engine toggle (`VIRTUAL_THREADS` / `REACTIVE`) [cite: 21].

### Step 2: File Ingestion & Drag-and-Drop Studio
* **Technical Action:** Drag and drop an API artifact (browser HAR trace, OpenAPI JSON, Postman collection, or JMeter `.jmx` file) into the ingestion dropzone [cite: 21, 24].
* **Screenshot 2 (`02_file_ingestion_studio.png`):**
  * **View:** Visual Studio panel displaying parsed routes, methods (GET/POST), and path structures [cite: 26, 147].
  * **Highlights:** Ingestion status badge, route tree hierarchy.

### Step 3: Response Capture & Parameterization Inspector
* **Technical Action:** Click on a dynamic route to inspect auto-correlated variables (`${authToken}`, `${userId}`) and JSONPath selectors (`$.data.token`) [cite: 6, 26, 154].
* **Screenshot 3 (`03_response_capture_inspector.png`):**
  * **View:** Response Captures panel with pre-filled extraction rules [cite: 125, 153].
  * **Highlights:** Extraction rules table, JSONPath input fields, header capture toggles [cite: 6, 153].

### Step 4: Scenario Blueprint & Concurrency Configuration
* **Technical Action:** Adjust virtual user count (VUs), traffic weighting, duration, and ramp-up curves [cite: 21, 26].
* **Screenshot 4 (`04_scenario_configuration.png`):**
  * **View:** Scenario Inspector configuration panel [cite: 26].
  * **Highlights:** Concurrency sliders, thread engine selection toggle, traffic distribution weights [cite: 21, 26].

### Step 5: Benchmark Execution & Real-Time Streaming Dashboard
* **Technical Action:** Click "Start Benchmark". The UI connects to the `/api/v1/stream` Server-Sent Events (SSE) endpoint [cite: 21].
* **Screenshot 5 (`05_realtime_metrics_dashboard.png`):**
  * **View:** Real-time metrics streaming dashboard [cite: 21].
  * **Highlights:** Live RPS graph, latency percentile charts (p50, p95, p99), HTTP status distribution pie chart [cite: 21].

### Step 6: Blueprint Export (`stress.yaml`)
* **Technical Action:** Click "Export Blueprint" to download the finalized declarative load test specification [cite: 21, 26].
* **Screenshot 6 (`06_blueprint_export_yaml.png`):**
  * **View:** Export modal displaying the generated YAML blueprint [cite: 26].
  * **Highlights:** Clean YAML syntax highlighting, copy-to-clipboard button [cite: 26].

---

## 4. Playwright Automation Runner Specification (`DocumentationGeneratorTest.java`)

To enable Devin to run this completely headlessly, implement a Playwright test runner in Java:

```java
package com.springload.docs;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.*;
import java.nio.file.Paths;

@Tag("docs-generator")
public class DocumentationGeneratorTest {

    private static Playwright playwright;
    private static Browser browser;
    private BrowserContext context;
    private Page page;

    @BeforeAll
    static void launchBrowser() {
        playwright = Playwright.create();
        browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
    }

    @BeforeEachvoid setupContext() {
        context = browser.newContext(new Browser.NewContextOptions().setViewportSize(1440, 900));
        page = context.newPage();
    }

    @Test
    void captureUserGuideScreenshots() {
        // 1. Landing Page
        page.navigate("http://localhost:8080/index.html");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get("docs/screenshots/01_app_boot_and_landing.png")));

        // 2. Ingestion Studio
        page.locator("#dropzone").setInputFiles(Paths.get("src/test/resources/sample-har.json"));
        page.waitForSelector("#route-tree");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get("docs/screenshots/02_file_ingestion_studio.png")));

        // 3. Response Captures Inspector
        page.click(".route-item:first-child");
        page.waitForSelector("#extract-rules-panel");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get("docs/screenshots/03_response_capture_inspector.png")));

        // 4. Scenario Config
        page.click("#tab-scenario-config");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get("docs/screenshots/04_scenario_configuration.png")));

        // 5. Realtime Metrics
        page.click("#btn-start-benchmark");
        page.waitForTimeout(2000); // Allow SSE streams to render
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get("docs/screenshots/05_realtime_metrics_dashboard.png")));

        // 6. Blueprint Export
        page.click("#btn-export-yaml");
        page.waitForSelector("#yaml-preview-modal");
        page.screenshot(new Page.ScreenshotOptions().setPath(Paths.get("docs/screenshots/06_blueprint_export_yaml.png")));
    }

    @AfterAll
    static void closeBrowser() {
        playwright.close();
    }
}
```

---

## 5. Definition of Done (DoD)
- [ ] Playwright test suite `DocumentationGeneratorTest` runs and passes cleanly [cite: 149].
- [ ] High-resolution 1440x900 PNG screenshots are generated under `docs/screenshots/`.
- [ ] `docs/USER_GUIDE.md` is compiled with formatted headers, code snippets, and embedded screenshot relative image tags (`![Landing Page](screenshots/01_app_boot_and_landing.png)`).
- [ ] `./mvnw clean test -Dgroups=docs-generator` successfully updates documentation automatically [cite: 27].
