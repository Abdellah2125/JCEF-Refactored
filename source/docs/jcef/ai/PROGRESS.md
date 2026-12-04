# Progress

Living project memory for the Java desktop application (JavaFX WebView + JCEF/Chromium). Newest entries first.

## Status: Sprint 01/02 implementation, JCEF verification and final report complete

- Source of truth: `C:\Users\ASUS Vivo\Desktop\DAC_Tauri` (read-only).
- Product UI copied from `DAC_Tauri\src` into `app\src\main\resources\web`.
- Desktop shortcut `Threat Detector (Java).lnk` launches
  `dist\ThreatDetector.jar` and logs `READY page loaded`.
- Core suite: **56 tests in 13 suites, 0 failures**; app suite: **10 tests, 0 failures** (Java 22.0.2).
- Frontend adapter cancellation regressions: **3/3 passed** under Node 22; full Maven reactor: **BUILD SUCCESS**.
- Differential parity: **562/562 inputs** match Rust IPC output on 15 fields.
- Smoke: `ok=true`, `backend=tauri`, 10 rows, 2 Low / 2 Medium / 4 High /
  2 NotVerified.
- Compatibility: WebKit 617.1; localStorage works; shade-picker `aspect-ratio`
  gap fixed inside the shim. The compat audit now fails the gate if
  localStorage is unavailable.
- Sprint 02 live per-item progress: `analysis:item-start` drives neutral
  "Analyzing" rows that resolve in place; leftover rows settle as NotVerified.
- Real Windows JCEF E2E: **PASS**; actual file input → FileReader → Java bridge →
  batch engine → 10 rendered rows; Clear-during-read regression also passes.
- Real JCEF 500-row benchmark: **4/4 baseline samples PASS**; mean 4,008 ms
  and 124.75 end-to-end rows/s; the final report-build CI also reran the gate.
- Final report: **PDF compiled successfully**, 14 main-content pages and 20 total
  pages; artifact `course-project-report-pdf` ID `15900061430`.

## Phase log

### Phase 8 - Final course project report (2026-12-04)

- Created the English LaTeX course report with the agreed nine-section
  structure. It covers Sprint 01 and Sprint 02 only.
- The report includes architecture and concurrency diagrams, implementation
  details, shared-UI screenshots, automated verification, four-run JCEF
  performance baseline, limitations and references.
- Final complete CI run `47445129268`, commit
  `664f9b8d3d387c4340e850e39173a88af110dc27`: core 56/56, app 10/10, frontend
  adapter 3/3, full Maven BUILD SUCCESS, JCEF batch E2E PASS, JCEF benchmark
  PASS, LaTeX report build PASS.
- PDF length: **14 main-content pages** (within the required 12--15 range),
  **20 total pages** including cover, lists and references.
- Artifact: `course-project-report-pdf`, ID `15900061430`.
- The cover has two intentional placeholders: group members' full names and
  the official submission date. Fill these before submission.

### Phase 7 - JCEF / Chromium performance benchmark (2026-12-04)

- Added `--perf-jcef`, reusing the 500-row workload and performance phases from
  the JavaFX harness but executing them inside the actual JCEF Chromium runtime.
- The JCEF report is returned through `CefMessageRouter`, tagged with runtime,
  user agent, viewport and process-to-page-ready time, and written to
  `jcef-perf-report.json`.
- Assertions require no navigation, all 500 item-done events, 500 logical rows,
  and correct virtual-list look/ARIA checks for rows 0, 1, 250 and 499.
- Baseline runs `47442237212`, `47443723751`, `47443897361` and
  `47444417532` all passed the 500-row JCEF benchmark. Final full verification
  run `47445129268` (commit `664f9b8d3d387c4340e850e39173a88af110dc27`) reran
  core 56/56, app 10/10, frontend adapter 3/3, full Maven verification, JCEF
  10-row E2E and the JCEF performance gate; all passed.
- Across four samples, mean batch/UI completion was 4,008 ms (124.75
  end-to-end rows/s). Streaming frame averages ranged 15.62--15.94 ms, with
  zero or one frame over 32 ms; scroll average was 15.60--15.61 ms with zero
  long frames. Every run rendered 500 logical rows and passed all look checks.
- Representative baseline report artifact: `jcef-verification-and-performance-reports`,
  ID `15898473616`. The final full verification run also archived a fresh report
  as artifact `15899328230`. Full details and the non-comparable JavaFX baseline
  caveat are recorded in `PERF_REPORT.md`.

### Phase 6 - CSV startup/cancellation races and real JCEF verification (2026-12-04)

- The JavaScript adapter now remembers a pending batch-start request. If Clear is
  pressed before the backend returns batchId, it sends cancel_batch as soon as
  the ID arrives; late old starts and terminal events cannot overwrite a newer
  batch or resurrect a completed one.
- The page invalidates pending native-picker and FileReader callbacks on Clear.
  It buffers early batch events until the active batchId is known, then replays
  only matching events and discards stale events from earlier runs.
- Bridge batch IDs now combine the timestamp with an AtomicLong sequence. A new
  concurrent test generated 10,000 IDs and confirmed uniqueness.
- Added three Node adapter regressions for pending cancellation, old/new batch
  overlap, and terminal-before-start-reply ordering.
- Added JCEF --verify-batch and a Windows CI job. The smoke drives the real HTML
  file input through DataTransfer/File and FileReader, verifies 10 start/done
  events, 10/10 final progress, expected risk distribution, 10 rendered rows,
  and no pending rows. It also selects a second file and immediately clicks
  Clear, confirming analyzeCsvContent is never called for that stale read.
- CI run 47440806715 on commit 9c8484109681fba26d2dbd2a2f8aa1aee0e49fec:
  Core 56/56, app 10/10, Node 3/3, full Maven BUILD SUCCESS, JCEF E2E PASS
  (uiRows=10, pendingRows=0, clearDuringFileRead=true).

### Phase 4 - regression hardening and CI verification (2026-12-04)

- Added direct credential-request message detection and dedicated tests for
  password, OTP, and PIN requests.
- Changed CSV parsing to process the complete document so quoted multiline
  fields remain valid; added typed/plain multiline regression cases.
- Hardened exceptional batch termination: the engine emits one terminal event,
  cancels owned worker tasks, and tests verify analyzer interruption.
- Added `BatchRegistry.cancelAll()` coverage and shutdown cancellation in
  `Bridge.close()`; stale batch events and cancelled UI completion wording
  were also corrected.
- Added a varying-size correctness regression for 1, 100, 1,000, and 5,000
  inputs under concurrency limits 1, 8, and 32. This is not a performance
  throughput benchmark.
- The later JCEF/cancellation hardening and its latest CI evidence are recorded
  in Phase 6 and TEST_MATRIX.md.

### Phase 3 - Sprint 01/02 completion (2026-12-04)

- Closed the only missing Sprint 02 item: real-time per-item batch progress.
  The page subscribes to `analysis:item-start`, creates neutral pending rows,
  resolves them on `item-done`, coalesces paints, preserves virtual-list scroll,
  and settles leftovers as `NotVerified`.
- `Bridge.ItemStartEvent` now carries `batchId`; shutdown-time bridge submits
  reject quietly instead of logging `RejectedExecutionException`.
- Full gate: 56 tests / 13 suites / 0 failures; `run-checks.bat` exit 0,
  `CHECKS PASSED`, smoke 10 rows, compat PASS. The final two-sprint report is now
  complete; see Phase 8 and `SPRINT01_02_IMPLEMENTATION.md` for the release status.

### Phase 0 - scaffold and front-end copy

- Parent POM with `core` and `app`; JDK 22, OpenJFX 22.0.2, Jackson databind,
  Commons CSV, JUnit 5.
- Copied 38 UI files; added `js/core/java-shim.js` and one `<script>` line to
  the four HTML pages. Recursive SHA-256 audit: no other differences.
- Original docs archived under `docs/original`.

### Phase 1 - core translation

- Models: `RiskLevel` (LOW/MEDIUM/HIGH only), sealed `Verdict` with `Assessed`
  and `NotVerified(NotVerifiedReason)`, `IpcAnalysisResult` with Rust field
  order.
- `Validator`, offline `UrlInspector`, `UrlRules` (8 rules), `MessageRules`,
  `Scorer`, `ThreatException` -> typed reason mapping.
- `CsvParser`: typed and plain dialects, BOM/blank/CRLF tolerance, 1 MB file and
  5,000-row limits, typed row errors.
- `Engine`: fair semaphore + virtual threads, completion service, single
  aggregator, 40 ms progress throttle, cancellation token.

### Phase 2 - JavaFX shell

- `WebHost`: extracts assets to `%APPDATA%\ThreatDetector\web`, serves them on
  `127.0.0.1:47821` (ephemeral fallback) for a stable localStorage origin.
- `Bridge`: all five commands, Jackson JSON, virtual-thread work, FX-thread
  replies/events. `BridgeSink` maps engine callbacks to the four event names.
- `Launcher`: plain main class for the shaded jar; file logging to
  `%APPDATA%\ThreatDetector\app.log`.
- `App`: smoke, compatibility and screenshot modes.

### Phase 3 - verification

- Rust oracle generated from an unmodified copy of `threat-core` in
  `%TEMP%\dac_rust_oracle` with `serde_json` added there only. 562 inputs:
  10 dataset + 500 stress + 52 edge cases.
- `ParityTest` compares `id, inputType, input, riskLevel, risk, state, score,
  status, category, details, reasons, triggeredRules, recommendation, error, ts`;
  `durationMs` is excluded.
- `DatasetTest` pins the G1 table (levels, scores, ordered rule IDs).
- `EngineConcurrencyTest` proves the concurrency bound, failure isolation and
  start/done/batch-done ordering.
- Visual QA screenshots for index, history, settings, hardware, shade picker.
  The shade square initially collapsed to 2 px; fixed via the shim
  (`ResizeObserver` + `MutationObserver`), product CSS untouched.

### Phase 4 - release and shortcut

- `build-release.bat` -> `dist\ThreatDetector.jar` (~46 MB shaded) and
  `dist\icon.ico`.
- `tools\create-shortcut.ps1` targets `javaw.exe -jar`. An earlier
  `wscript.exe` + VBS shortcut was removed by security software; the direct
  javaw shortcut persists and was verified to log `READY page loaded`.
- Scripts: `run-dev.bat`, `run-checks.bat`, `build-release.bat`,
  `tools\launch.vbs` (optional).

### Phase 5 - window, theme and performance fixes

- Window: stage size now comes from the primary screen visual bounds (90%,
  capped 1280x800, min 900x600 never larger than the screen). Saved state is
  validated against all screens; `--reset-window`, `--window-debug`, F11/Escape
  full screen. Root cause: fixed 1280x800 scene on a 1280x689-logical desktop
  (150% scaling).
- Theme: `theme: "system"` now follows the Windows app theme. Java reads
  `AppsUseLightTheme`, exposes a UA marker plus `get_system_theme`, and the
  shim owns `matchMedia('(prefers-color-scheme: dark)')`. The last theme write
  survives exit (600 ms flush grace). Smoke asserts dark and light apply.
- Perf: added a `--perf` harness driving the real file-drop and batch UI.
  Coalesced bridge events, added demand-driven event subscriptions and direct
  `JSObject.call` delivery (Step 1). Implemented `#batch-list` DOM virtualization,
  recent table 150 ms throttling, row template caching, and CSS containment/motion
  governor (Step 2). Post-batch render dropped from ~2.5 s to 3 ms; streaming duration
  restored to 4.3 s; look preservation (rows 0, 1, 250, 499) 100% verified. Full
  details in `PERF_REPORT.md`.

## Verification commands

```bat
run-checks.bat        :: mvn clean verify + smoke + compat; ends CHECKS PASSED
build-release.bat     :: dist\ThreatDetector.jar
run-dev.bat           :: build and launch with console output
java -jar app\target\threat-detector-java-1.0.0-all.jar --perf          :: JavaFX WebView benchmark
java -jar app\target\threat-detector-java-1.0.0-all.jar --perf-jcef     :: JCEF/Chromium benchmark
java -jar app\target\threat-detector-java-1.0.0-all.jar --theme-debug
```

## Evidence

- `docs/ai/TEST_MATRIX.md` - G1-G7 detail, Rust-to-JUnit mapping, frontend race
  tests, JCEF E2E, and repeated Chromium performance evidence.
- `docs/ai/evidence/checks.log` - last full gate output.
- `docs/ai/evidence/smoke-test-report.json` - last smoke report.
- `docs/ai/evidence/compat-report.json` - last WebView audit.
- `docs/ai/evidence/screenshot-*.png` - rendered pages.
- Goldens: `core/src/test/resources/golden/rust_golden.jsonl`.

## Notes / known limitations

- JavaFX 22 WebKit 617.1 lacks `:has`, `content-visibility`, `aspect-ratio`
  and `backdrop-filter`; only the shade picker needed a shim fix.
- Startup prints `Unsupported JavaFX configuration: classes were loaded from
  'unnamed module'`. Expected for a shaded jar.
- `checks.log` in the project root is ignored; curated evidence lives under
  `docs/ai/evidence/`.
- The temporary Rust oracle (`%TEMP%\dac_rust_oracle`) can be deleted; the
  goldens are committed.
