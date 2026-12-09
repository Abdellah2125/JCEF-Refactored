# Test matrix and gate evidence

Latest complete CI gate: 2026-12-04, commit `646aaf1471451ebc72f71538522884b199c8f177`, Temurin Java 22.0.2. Core tests: **56 passed**; app tests: **10 passed**; frontend adapter tests: **3 passed**; JCEF Windows batch E2E and performance: **PASS**; full multi-module Maven verification: **BUILD SUCCESS**; final report PDF: **PASS (14 main pages)**. Status: **G1-G8 PASS**.

## G1 - Dataset levels, scores and rules

`DatasetTest.tenRowDatasetAcceptance` parses
`core/src/test/resources/project_test_dataset.csv` through the Java CSV parser
and engine, and asserts the exact table below. Scores are display scores
(`min(points * 15, 99)`, clean = 12). Rule order is the emitted order.

| Row | Level | Score | State | Triggered rule IDs |
|---|---|---|---|---|
| 1 | Low | 12 | SAFE | - |
| 2 | High | 90 | THREAT | `http_protocol`, `ip_host` |
| 3 | High | 99 | THREAT | `http_protocol`, `nested_subdomains`, `suspicious_keyword` |
| 4 | High | 99 | THREAT | `http_protocol`, `authority_userinfo`, `suspicious_keyword` |
| 5 | Medium | 30 | THREAT | `http_protocol` |
| 6 | Low | 15 | SAFE | `action_request` |
| 7 | High | 99 | THREAT | `urgency_language`, `suspension_threat`, `account_reference`, `embedded_http_protocol`, `embedded_ip_host` |
| 8 | Medium | 30 | THREAT | `action_request`, `account_reference` |
| 9 | NotVerified | null | NOT_VERIFIED | - |
| 10 | NotVerified | null | NOT_VERIFIED | - |

Totals: 2 Low, 2 Medium, 4 High, 2 NotVerified. Rows 9 and 10 also assert
`riskLevel=NotVerified`, `risk=unverified`, `state=NOT_VERIFIED`, `score=null`,
and no Low/Safe claim in `InvariantsTest`.

## G2 - Every Rust test has a JUnit twin

`cargo test -- --list` in the oracle copy lists 23 Rust tests. All 23 have a
same-intent JUnit test. The captured list is
`docs/ai/evidence/rust-test-list.txt`.

| Rust suite | Rust | Java twin | Java |
|---|---|---|---|
| `url_rules::tests` | 8 | `UrlRulesTest` | 8 |
| `csv_parser::tests` | 8 | `CsvParserTest` | 8 twins + 1 fixture test |
| `dataset_test::test_ten_row_dataset_acceptance` | 1 | `DatasetTest` | 1 |
| `engine_test` | 4 | `EngineTest` | 4 matching tests (6 total after added regressions) |
| `invariants_test` | 2 | `InvariantsTest` | 2 |

Name map:

- URL: `http_flagged_https_not`, `ip_host_flagged_and_not_nested`,
  `nested_subdomains_on_domains_only`, `userinfo_at_flagged`, `punycode_flagged`,
  `long_url_flagged`, `shortener_flagged_exact_and_subdomain_not_lookalike`,
  `nonstandard_port_flagged_default_ports_not`.
- CSV: `plain_dialect_reads_the_app_sample_format`,
  `plain_dialect_auto_detects_messages`,
  `typed_dialect_reads_the_dataset_format`,
  `headerless_typed_file_keeps_its_first_row`,
  `headerless_plain_file_is_sniffed`,
  `row_limit_is_a_typed_error_not_truncation`,
  `header_only_and_empty_files_are_typed_errors`,
  `blank_lines_and_bom_are_tolerated`.
- Engine: `batch_delivers_every_item_and_final_progress`,
  `pre_cancelled_batch_starts_nothing`,
  `cancel_mid_batch_stops_early_and_closes_cleanly`,
  `rapid_cancel_then_fresh_batch_is_independent`.
- Invariants: `test_not_verified_invariants_sweep`,
  `test_oversized_input_invariant`.

Java adds beyond the Rust suite: `BatchRegistryTest` (2),
`EngineConcurrencyTest` (3), `ParityTest` (1), `InputTypeWireTest` (2),
`MessageRulesTest` (4), the `bad_rows.csv` fixture test (1), two additional
`EngineTest` regression cases, and the quoted-multiline CSV cases. The latest
Core CI run reports **56 tests, 0 failures, 0 errors, 0 skipped** across 13
JUnit suites. The app module reports **10 tests, 0 failures, 0 errors, 0 skipped**
across `WindowStateTest` (9) and `BridgeBatchIdTest` (1). The separate full
multi-module job completed `mvn clean verify` with **BUILD SUCCESS** on the same
commit (Temurin Java 22.0.2, 2026-12-04).

```bat
mvn -q clean verify
```

## G3 - 200+ input differential test against Rust

Goldens were generated from the unmodified Rust `threat-core` in a temporary
copy (`%TEMP%\dac_rust_oracle`, with `serde_json` added there only):

```text
cargo run --release --example dump -- <dataset.csv> <stress_500.csv> unused rust_golden.jsonl
```

- 10 dataset rows + 500 stress rows + 52 hand-written edge cases = **562 inputs**.
- `ParityTest` runs each input through the Java engine and compares 15 IPC fields:
  `id, inputType, input, riskLevel, risk, state, score, status, category,
  details, reasons, triggeredRules, recommendation, error, ts`.
- Only `durationMs` is excluded (wall-clock measurement).
- Result: **562/562 exact matches**; the test fails with a field-level diff list
  and requires at least 500 inputs.
- Coverage includes unicode/IDN, punycode, IPv4/IPv6, userinfo, default and
  non-standard ports, shorteners, long URLs, `file/ws/wss/ftp`, empty and
  oversized inputs, malformed schemes, and message/embedded-URL rules.

Goldens: `core/src/test/resources/golden/rust_golden.jsonl`.

## G4 - Concurrency, cancellation and failure isolation

`EngineConcurrencyTest`:

- `concurrencyNeverExceedsTheLimitButDoesRunInParallel`: 40 items, limit 4;
  asserts peak active work `<= 4` and `> 1`.
- `oneThrowingItemBecomesNotVerifiedAndTheBatchStillCompletes`: 12 items, one
  analyzer throws; asserts all 12 delivered, 11 assessed, the bad one is
  `NotVerified(ExecutionPanicked)`, and `batch-done` count is 12.
- `everyStartPrecedesItsDoneAndBatchDoneIsLast`: 60 items; asserts one start and
  one done per item, start before done, final progress reports 60, and
  `batch-done` is the last event.

`EngineTest` additionally covers: every item delivered with monotonic final progress,
pre-cancelled batch starts nothing, mid-batch cancel stops early and closes with
`count == delivered`, a fresh batch after cancel is independent, interrupted aggregator
termination still emits one terminal event and interrupts owned analyzer workers, and
varying batch sizes `{1, 100, 1000, 5000}` under concurrency limits `{1, 8, 32}`
preserve every unique result and terminal event. The varying-size test is a correctness
regression test, not a throughput benchmark.

Frontend adapter race tests (`source/app/src/test/js/analysis-service.test.js`)
run under Node 22 and cover: cancellation requested before the backend returns
`batchId`; a cancelled old start resolving after a newer batch starts; and a
fast `batch-done` arriving before its start reply without resurrecting the old ID.
Result: **3/3 passed**. `BridgeBatchIdTest` also requests 10,000 IDs concurrently
and asserts uniqueness.

The page now buffers batch events received while its start reply is still
pending, then replays only events matching the returned `batchId`. Clear also
invalidates outstanding native-picker and `FileReader` callbacks, preventing a
stale file selection from starting a new analysis after the UI was reset.

Per-item UI progress is now driven by the same `onItemStart` stream:
`analysis:item-start` creates a neutral "Analyzing" row, `analysis:item-done`
resolves the same row, and a leftover pending row is settled as `NotVerified`
when the batch closes. The page coalesces bursts in one `requestAnimationFrame`.
See `SPRINT01_02_IMPLEMENTATION.md`.

```bat
mvn -q -pl core test -Dtest='EngineTest,EngineConcurrencyTest'
```

## G5 - Smoke test

```bat
java -jar app\target\threat-detector-java-1.0.0-all.jar --smoke-test
```

The smoke script calls the real front-end adapter path
`TD.services.analysis.analyzeCsvFile`, not a direct `invoke`, and listens on
`TD.events`:

- `backend=tauri` (proves the Tauri shim/adapter path was selected).
- `count=10`.
- `levels={Low=2, Medium=2, High=4, NotVerified=2}`.
- `ok=true`, exit code 0.
- Screenshot captured to `screenshot-index.png` and recorded in
  `smoke-test-report.json`.
- Report also records dataset path, duration, batch ID, user agent and every
  result.

Latest run: `SMOKE PASS count=10 levels={Low=2, Medium=2, High=4,
NotVerified=2} backend=tauri windowOk=true themeOk=true`, ~7 s (includes the
two theme reloads). The report also asserts that the shown window sits inside
the primary visual bounds, and that dark mode yields `data-theme=dark` with a
low-luminance body while light yields `data-theme=light` with a bright body.

## G6 - Real JCEF / Chromium batch and Clear end-to-end test

CI job: **JCEF Chromium batch end-to-end smoke** (windows-latest), command
executed against the packaged JCEF launcher:

~~~powershell
java "-Dtd.verify.out=$env:GITHUB_WORKSPACE\jcef-batch-report.json" -jar source/app/target/threat-detector-java-1.0.0-all.jar --verify-batch
~~~

This test starts the actual JCEF runtime and local web host. It simulates a user
selecting the bundled CSV through the real HTML file input (DataTransfer / File),
so the page change handler, FileReader, JavaScript adapter, Java bridge, CSV
parser, concurrent engine, event stream, and result-list rendering are exercised
together. It does not call the analysis service directly.

Assertions:

- backend=tauri; returned batchId matches the terminal event.
- Exactly 10 item-start and 10 item-done events; each start precedes its own
  result; all result IDs are unique.
- Final progress is 10/10; exact distribution is 2 Low, 2 Medium, 4 High,
  and 2 NotVerified.
- The real UI contains 10 rendered batch rows, with 0 pending rows.
- A second synthetic file selection followed immediately by Clear invalidates
  the in-flight FileReader: analyzeCsvContent is never called and the list is
  reset.

Latest result: **PASS**, VERIFY_RESULT.ok=true, uiRows=10, domRows=10,
pendingRows=0, clearDuringFileRead=true, completed in about 1.3 seconds.
CI run: 47440806715 on commit 9c8484109681fba26d2dbd2a2f8aa1aee0e49fec.
The JSON report is uploaded as the jcef-batch-smoke-report workflow artifact.

## G7 - Real JCEF / Chromium 500-row performance baseline

CI jobs on `windows-latest` run the actual packaged JCEF application. Each
run first passes the 10-row file-input / FileReader / Java bridge / Clear E2E
smoke, then launches the same Chromium page in `--perf-jcef` mode.

Four verified performance samples:

| CI run | Batch + UI completion | Throughput | Streaming frames >32 ms |
|---|---:|---:|---:|
| [47442237212](https://github.com/Abdellah2125/JCEF-Refactored/actions/runs/47442237212) | 4,015 ms | 124.53 rows/s | 0 |
| [47443723751](https://github.com/Abdellah2125/JCEF-Refactored/actions/runs/47443723751) | 4,020 ms | 124.38 rows/s | 1 |
| [47443897361](https://github.com/Abdellah2125/JCEF-Refactored/actions/runs/47443897361) | 4,016 ms | 124.50 rows/s | 1 |
| [47444417532](https://github.com/Abdellah2125/JCEF-Refactored/actions/runs/47444417532) | 3,981 ms | 125.60 rows/s | 0 |

Mean: **4,008 ms** and **124.75 end-to-end rows/second**. Streaming frame
averages ranged from 15.62 to 15.94 ms; two runs had one frame over 32 ms,
and two had none. Scrolling averaged 15.60--15.61 ms with no frames over
32 ms.

All four runs recorded 500 item-done events and 500 logical rows, with 5
active DOM rows at completion and 14 during scroll. Virtual-list look checks
passed for rows 0, 1, 250 and 499; no navigation or JavaScript diagnostic
errors were recorded. Page-ready measurements (1,212--1,602 ms) use a warm
CEF runtime and exclude first-time download/extraction.

Representative baseline artifact: `jcef-verification-and-performance-reports`
(ID `15899328230`). The latest complete CI run `47447115065` reran JCEF E2E and
performance and archived the final reports (artifact ID `15901195519`). See
`docs/ai/PERF_REPORT.md` for the detailed method and limitations. Throughput is end-to-end UI performance, not raw engine speed;
JavaFX measurements from a different machine/date are not an A/B comparison.

Reproduce locally after packaging:

```bat
java -jar app\target\threat-detector-java-1.0.0-all.jar --perf-jcef
```


## G8 - Final course project report PDF

Source: `docs/jcef/report/report.tex` (nine required sections; Sprint 01 and
Sprint 02 only). The Windows/Linux report job compiles the LaTeX source,
resolves references, and enforces the main-content page limit.

Verified in final complete CI run
[47447115065](https://github.com/Abdellah2125/JCEF-Refactored/actions/runs/47447115065):
**14 main-content pages**, **20 total PDF pages** including cover, contents,
lists and references. The required 12--15 main-page range passed.

PDF artifact: `course-project-report-pdf` (artifact ID `15900801276`).
The cover still contains two intentional placeholders for the full names of
all group members and the official submission date; replace them before
submitting the report.

## Performance harness

```bat
java -jar app\target\threat-detector-java-1.0.0-all.jar --perf
```

Drives the page's real file-drop path with the 500-row `stress_500.csv`
fixture, samples `requestAnimationFrame` deltas, and writes
`perf-report.json`. Phases: idle, theme switch, 500-row streaming, verdict
render, 500-row list scroll, plus startup timings and bridge script counts.
`--perf --perf-reduced` runs the same A/B with reduced motion forced.
Median results and interpretation: `docs/ai/PERF_REPORT.md`.

## WebView compatibility audit

```bat
java -jar app\target\threat-detector-java-1.0.0-all.jar --compat-audit
```

WebKit 617.1 (JavaFX 22), localStorage available. Unsupported checks and impact:

| Feature | Supported | Impact / mitigation |
|---|---|---|
| `:has()` | no | Not used by the copied UI. |
| `content-visibility` | no | Performance hint only; batch rows still render. |
| `aspect-ratio` | no | Shade square fixed in the shim (D12); shield has explicit size. |
| `backdrop-filter` | no | Cosmetic blur only. |

`color-mix`, container queries, subgrid, `dvh/svh`, modern JS (optional
chaining, nullish, class fields, structuredClone, Resize/IntersectionObserver,
crypto.randomUUID) all pass.

The audit exits non-zero if `localStorage` is unavailable, because history and
settings depend on it. Unsupported CSS features are reported but do not fail the
gate; their impact is either absent or mitigated in the shim.

## One-command gate

```bat
run-checks.bat
```

Runs `mvn clean verify`, the JavaFX WebView smoke test, and the compatibility
audit. The separate Windows CI job runs the real JCEF batch E2E and 500-row
performance benchmark.
Expected local gate last line: `CHECKS PASSED`.
## 2026-12-09 per-item cancellation (local addendum)
- Core: EngineConcurrencyTest.cancelledItemBecomesNotVerifiedWithoutStoppingBatch - PASS (cancelled item -> NotVerified(ItemCancelled), others complete).
- Gate: run-checks.bat (Java 22.0.2 bundled runtime) - CHECKS PASSED; smoke PASS count=10 levels={Low=2, Medium=2, High=4, NotVerified=2} backend=tauri; compat PASS.
- JS syntax: node --check for pages/index.js, services/analysisService.js - PASS.
- Manual JCEF (recommended): cancel a pending CSV row during Slow batch; cancel single scan; confirm no Low/Safe on cancelled items.
