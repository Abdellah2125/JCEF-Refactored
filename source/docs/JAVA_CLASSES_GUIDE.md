# Threat Detector — A Beginner's Guide to the Java Code

This document explains **every Java class in the project** in plain language. It is written for someone who knows a little Java (or another programming language) but has never seen this codebase.

The goal is not to explain every line. The goal is to help you answer three questions for each class:

1. **What job does it have?**
2. **How does it do that job?**
3. **Who talks to it?**

---

## Table of contents

1. [What the app actually is](#1-what-the-app-actually-is)
2. [The two modules](#2-the-two-modules)
3. [The big picture](#3-the-big-picture)
4. [Life of one analysis](#4-life-of-one-analysis)
5. [Life of a CSV batch](#5-life-of-a-csv-batch)
6. [How JavaScript and Java talk](#6-how-javascript-and-java-talk)
7. [Core classes](#7-core-classes)
   - [Models](#71-models)
   - [Services (the rules)](#72-services-the-rules)
   - [Engine](#73-engine)
   - [Errors](#74-errors)
8. [App classes](#8-app-classes)
   - [Start-up](#81-start-up)
   - [JavaFX backend](#82-javafx-backend)
   - [Chromium (JCEF) backend](#83-chromium-jcef-backend)
   - [The bridge](#84-the-bridge)
   - [Desktop infrastructure](#85-desktop-infrastructure)
9. [Tests](#9-tests)
10. [Running the app and the checks](#10-running-the-app-and-the-checks)
11. [Java concepts used here](#11-java-concepts-used-here)
12. [Suggested reading order](#12-suggested-reading-order)
13. [One-line cheat sheet](#13-one-line-cheat-sheet)

---

## 1. What the app actually is

Threat Detector is a **desktop app with a web user interface**.

- The visible UI is HTML, CSS and JavaScript — the same kind of files a website uses.
- The scanner that decides whether a URL or message looks suspicious is written in **Java**.
- The Java side is also responsible for opening the window, serving the web files, saving the window size, reading the Windows theme, and picking CSV files.

There are **two desktop backends** that render the same web UI:

| Backend | What renders the page | How Java is reached |
| --- | --- | --- |
| JavaFX | JavaFX `WebView` (WebKit engine) | Java objects are injected directly into JavaScript |
| JCEF | Chromium Embedded Framework (Blink engine) in a Swing window | JavaScript sends JSON messages through CEF's message router |

Everything else — analysis rules, batch processing, bridge protocol, reports — is shared between the two.

The front-end was originally made for a Tauri/Rust desktop app. This Java edition keeps the exact same JavaScript API by providing a small compatibility shim (`js/core/java-shim.js`) that pretends to be Tauri and forwards calls to Java.

---

## 2. The two modules

The Maven project has two modules:

| Module | Folder | Responsibility | Knows about UI? |
| --- | --- | --- | --- |
| `core` | `core/src/main/java` | Validation, URL parsing, rules, scoring, caching, batch engine, data models | **No.** Pure Java, testable without a window |
| `app` | `app/src/main/java` | Window, web rendering, JavaScript bridge, file pickers, themes, harness modes | Yes |

The dependency arrow only points one way:

```
app  ──────►  core
```

`core` never imports anything from `app`. That is why the scanner can be tested quickly and why the same engine works under both JavaFX and Chromium.

---

## 3. The big picture

```
┌──────────────────────────────────────────────────────────────┐
│ Web UI (HTML/CSS/JS)                                         │
│                                                              │
│  calls window.__tdJavaBridge.call(id, command, argsJson)     │
│  receives messages through window.__tdShim.__deliver(array)  │
└───────────────────────────────┬──────────────────────────────┘
                                │
┌───────────────────────────────▼──────────────────────────────┐
│ app module                                                   │
│                                                              │
│  Bridge  ──────────────►  core Engine                        │
│    │  (commands,            (analyzeItem / runBatch)         │
│    │   events, outbox)            │                          │
│    │                              ▼                          │
│    │                      Validator → UrlInspector → Rules   │
│    │                              → Scorer → Verdict         │
│    ▼                                                         │
│  BridgeHost (FxBridgeHost or JcefBridgeHost)                 │
│    delivers JSON back into the page                          │
└──────────────────────────────────────────────────────────────┘
```

A useful mental model:

- **Bridge** = receptionist. It receives JavaScript requests, hands work to the right department, and puts replies in an outgoing mail tray.
- **Engine** = factory floor. It performs the actual analysis, possibly many items at once.
- **Rules** = inspectors. Each one looks for a specific suspicious pattern.
- **Scorer** = judge. It adds up the inspectors' points and decides Low / Medium / High.
- **BridgeHost** = delivery van. It knows how to physically hand a message to the page in its specific rendering engine.

---

## 4. Life of one analysis

Suppose the user types a URL and presses **Analyze**. Here is the full trip:

1. **JavaScript** calls:
   ```js
   __tdJavaBridge.call("42", "analyze_item",
       '{"request":{"id":"x1","inputType":"url","content":"http://example.com"}}')
   ```

2. **`Bridge.call`** parses the command name and JSON arguments with Jackson. It recognises `analyze_item` and calls the matching method.

3. **`Bridge.analyzeItem`** checks that `content` exists and hands the work to a **virtual thread** (a cheap Java thread). It does not block the UI thread.

4. **`Engine.analyzeItem`** starts the analysis:
   - If there is no id, it creates one like `req-1a2b3c`.
   - If there is no input type, **`Validator.detectInputType`** guesses URL vs message.
   - **`Validator.validateInput`** removes byte-order marks and surrounding spaces, rejects empty input, and enforces the length limit (2048 bytes for URLs, 4096 for messages).
   - It checks the **`VerdictCache`**. If the exact same cleaned input was analysed recently, the old verdict is reused.

5. Depending on the type:
   - **URL:** **`UrlInspector.parse`** breaks the text into scheme, host, user info and port. **`UrlRules.evaluate`** produces rule hits.
   - **Message:** **`MessageRules.evaluate`** checks phrases and embedded links and produces rule hits.

6. **`Scorer.scoreHits`** adds the points and returns a `Verdict.Assessed` containing:
   - risk level (`LOW`, `MEDIUM`, `HIGH`),
   - display score (0–99 style score, where 12 means clean),
   - the list of rule hits.

7. **`ItemResult.toIpcShape`** converts that internal result into the exact JSON-friendly record the front-end expects (`IpcAnalysisResult`). This is the **only** place where fields like `riskLevel`, `state`, `status`, `recommendation` are assembled.

8. **`Bridge.resolve`** serialises the payload to JSON and adds a message like:
   ```json
   {"r":"42","v":{ ...analysis result... }}
   ```
   to the **outbox**.

9. **`Bridge.deliverChunk`** collects one or more outbox messages into a JSON array and calls the platform host:
   - JavaFX: `shim.call("__deliver", jsonText)`
   - JCEF: `browser.executeJavaScript("window.__tdShim.__deliver(...)")`

10. **JavaScript** receives the reply, matches it to call id `42`, and updates the UI.

If anything fails at steps 4–5, the result is **not** a Low risk. It becomes **NotVerified** with a specific reason. This is a core safety rule of the project: *an input that could not be checked must never be shown as safe.*

---

## 5. Life of a CSV batch

A batch is a list of inputs analysed together.

1. JavaScript calls `analyze_csv` (file path) or `analyze_csv_content` (text content).
2. **`CsvParser`** turns the file into a list of `CsvRowItem` objects.
   - It understands two layouts: **typed** (`id,input_type,content`) and **plain** (first column is the input).
   - Per-row problems (bad CSV, unknown type) are stored in that row's `parseError` instead of aborting the whole file.
   - File-level problems (empty file, over 1 MiB, more than 5000 rows) abort with a typed `ThreatException`.
3. **`Bridge.startBatch`** creates a batch id, a cancellation token, and registers the token in **`BatchRegistry`**. It immediately replies with:
   ```json
   {"batchId":"batch-...","total":500}
   ```
   so the page knows the batch exists before any item event arrives.
4. **`Engine.runBatch`** starts a small factory:
   - A **fair semaphore** limits how many items run at once.
   - Each item runs on its own virtual thread.
   - The caller thread collects finished items through a **`CompletionService`**, so it can send results in completion order.
   - `item-start` is emitted for each item, then the analyzer runs, then `item-done`.
   - Progress events are sent at most every 40 ms, plus one when doneCount reaches the total. A cancelled batch has fewer results, so it may finish without that final progress event; `batch-done` is always sent.
   - If one item throws, only that item becomes `NotVerified` with `ExecutionPanicked`; the rest of the batch survives.
   - If cancellation is requested, no new items are started, running items finish quickly or become `BatchCancelled`, and a final `batch-done` is still sent.
5. **`Bridge.Sink`** (an inner class of `Bridge`) forwards those engine callbacks as `analysis:*` events.
6. When the engine returns, the batch is removed from `BatchRegistry`.

Important details:

- Results arrive in **completion order**, not necessarily input order.
- `item-start` is only delivered if the page subscribed to it; otherwise it is never serialised.
- `batch-done` is **never** coalesced or dropped, because losing it would leave the UI waiting forever.

---

## 6. How JavaScript and Java talk

### 6.1 Calls from JavaScript to Java

The shim exposes one entry point:

```js
window.__tdJavaBridge.call(callId, command, argsJson)
```

`callId` is a string chosen by JavaScript; Java echoes it back so the page can match the reply to the right promise.

Supported commands:

| Command | Arguments | What Java does |
| --- | --- | --- |
| `analyze_item` | `{request:{id,inputType,content}}` | Analyses one URL or message |
| `analyze_csv` | `{path, options}` | Parses a CSV file and starts a batch |
| `analyze_csv_content` | `{name, content, options}` | Parses CSV text and starts a batch |
| `cancel_batch` | `{batchId}` | Requests cancellation, replies `true`/`false` |
| `pick_csv` | none | Opens the native CSV file picker |
| `get_system_theme` | none | Replies `{dark: true/false/null, source: "registry"/"unavailable"}` |

Unknown commands receive an error reply.

### 6.2 Replies and errors

Success:

```json
{"r":"call-id","v":<payload>}
```

Failure:

```json
{"r":"call-id","e":"human-readable error"}
```

### 6.3 Events from Java to JavaScript

Events look like:

```json
{"n":"analysis:item-done","p":<payload>}
```

| Event | Payload | Meaning |
| --- | --- | --- |
| `analysis:item-start` | `{id,input}` | An item has begun |
| `analysis:item-done` | `{batchId,input,result}` | One result is ready |
| `analysis:progress` | `{batchId,done,total,pct}` | Snapshot of batch progress |
| `analysis:batch-done` | `{batchId,count,results}` | The batch is finished; `results` is the full list |

### 6.4 Batching and back-pressure

Java does not call into JavaScript once per event. Instead:

1. **`Bridge.enqueue`** puts each pre-serialised message into a `LinkedHashMap` outbox.
2. If the outbox exceeds 2000 messages, only **coalescable** entries are discarded: progress snapshots and item-start entries. Replies and results are never dropped.
3. **`Bridge.deliverChunk`** sends up to `chunkEvents` messages in one array. It starts at 64, halves the chunk when a delivery takes more than 8 ms, and doubles it when delivery takes less than 2 ms (bounded 8–400).
4. The page-side shim then drains the array inside `requestAnimationFrame` with a per-frame budget, so a burst of hundreds of results cannot freeze the UI.

### 6.5 Subscriptions

The page tells Java which events it actually listens to.

- JavaFX: right after page load, `App` calls `bridgeHost.subscriptions()` (which calls `__tdShim.__subs()`) and passes the JSON array to `Bridge.setSubscriptions`.
- JCEF: the shim posts `{subs:[...]}` through the CEF message router, and `JcefApp.QueryHandler` calls `Bridge.setSubscriptions`.
- Later changes use `subscribe(name, on)`.

`Bridge.emit` checks the subscription set **before** serialising. This is why an unused event costs almost nothing.

---

## 7. Core classes

Package root: `com.dac.threatdetector.core`
Folder: `core/src/main/java/com/dac/threatdetector/core/`

The core module has four groups:

- `model` — the data shapes that travel between classes
- `service` — validation, parsing, and heuristic rules
- `engine` — orchestration, caching, cancellation
- `error` — typed failures

---

### 7.1 Models

These classes are mostly small **records**. A Java record is a compact, immutable data class: the compiler generates the constructor, field accessors, `equals`, `hashCode` and `toString` for you.

#### `AnalysisRequest`

`model/AnalysisRequest.java`

**Job:** carries one request into the engine.

```java
record AnalysisRequest(String id, InputType inputType, String content)
```

- `id` and `inputType` may be `null`.
- A null `content` becomes `""` in the compact constructor.
- If `inputType` is null, the engine auto-detects it.

**Analogy:** an order slip. Some fields are optional, and the kitchen will fill in the missing details.

---

#### `InputType`

`model/InputType.java`

**Job:** tells the engine whether the text is a URL or a message.

Values:

- `URL` → wire value `"url"`
- `MESSAGE` → wire value `"message"`

Key methods:

- `wireValue()` / `toString()` → lowercase wire name.
- `fromWire(String raw)` → accepts **only exact** `"url"` or `"message"`. Anything else (including `"URL"` or `" url "`) returns `null`, which lets the engine fall back to auto-detection.

**Why so strict?** It mirrors the original Rust implementation. A typo in the input type must not silently change behaviour.

---

#### `RiskLevel`

`model/RiskLevel.java`

**Job:** the three possible levels for a successfully analysed input.

```java
LOW, MEDIUM, HIGH
```

- `label()` returns `"Low"`, `"Medium"`, `"High"` (used by the UI).
- `wireValue()` returns `"low"`, `"medium"`, `"high"` (used in JSON).

There is deliberately **no** `UNKNOWN` or `NOT_VERIFIED` constant. An unverified input uses a completely different type (`Verdict.NotVerified`), so it cannot accidentally be treated as a risk level.

---

#### `RuleHit`

`model/RuleHit.java`

**Job:** one heuristic rule that fired.

Fields:

- `id` — stable rule id such as `http_protocol`
- `description` — sentence shown to the user
- `points` — how much this rule contributes to the score

Null id/description are turned into empty strings. This prevents `null` leaking into JSON.

---

#### `Verdict`

`model/Verdict.java`

**Job:** the result of inspecting one item. It is a **sealed interface** with exactly two shapes:

- `Verdict.Assessed(level, score, hits)` — the input was checked. It has a `RiskLevel`, a display score, and rule hits.
- `Verdict.NotVerified(reason)` — the input could not be checked. It has a `NotVerifiedReason` and **no score and no risk level**.

**Why sealed?** A sealed interface lists all possible implementations. The compiler can prove that every `switch` handles both cases. This is how the "never safe if unverified" rule is enforced by the type system.

Both records validate their inputs:

- `Assessed` requires a non-null level and copies the hit list defensively.
- `NotVerified` requires a non-null reason.

---

#### `NotVerifiedReason`

`model/NotVerifiedReason.java`

**Job:** explains *why* an item could not be verified, in a form the UI can display.

It is another sealed interface. Each variant is a record that carries just enough information:

| Variant | Extra data | Example message |
| --- | --- | --- |
| `EmptyInput` | — | `Input is empty` |
| `WhitespaceOnly` | — | `Input contains only whitespace` |
| `MalformedUrl` | `details` | `Malformed URL format: empty host` |
| `OversizedInput` | `length`, `max` | `Input size (5000 chars) exceeds limit (2048 chars)` |
| `InvalidCsvRow` | `row`, `details` | `CSV row 7 invalid: Unknown input type 'LINK'` |
| `IoError` | `details` | `I/O error: ...` |
| `BatchCancelled` | — | `Batch processing was cancelled` |
| `ExecutionPanicked` | `details` | `Analysis task panicked: ...` |
| `Other` | `details` | the details text itself |

Two methods:

- `message()` — user-facing sentence.
- `debugKind()` — machine-friendly variant name for the JSON `error.kind` field. Simple variants use their class name; variants with data include the data, e.g. `MalformedUrl("empty host")`.

---

#### `ItemResult`

`model/ItemResult.java`

**Job:** the internal result of analysing one item, plus the one and only conversion to the front-end payload.

Fields: `id`, `inputType`, `content`, `verdict`, `durationMs`.

The important method is `toIpcShape(long currentTs)`, which produces an `IpcAnalysisResult`.

For an **assessed** item:

- `riskLevel` = `"Low"` / `"Medium"` / `"High"`
- `risk` = `"low"` / `"medium"` / `"high"`
- `state` = `"SAFE"` for Low, otherwise `"THREAT"`
- `status` = `"verified"`
- `score` = the display score
- `reasons` = rule descriptions, or the sentence `No suspicious heuristic patterns detected.` when there are no hits
- `details` = reasons joined with `"; "`, or a fixed clean-inspection sentence
- `triggeredRules` = rule hits converted to `IpcRuleHit`
- `category` and `recommendation` depend on the level
- `error` = `null`

For a **not verified** item:

- `riskLevel` = `"NotVerified"`
- `risk` = `"unverified"`
- `state` = `"NOT_VERIFIED"`
- `score` = `null`
- `status` = `"not_verified"`
- `category` = `"Not Verified"`
- `reasons` = the single reason message
- `triggeredRules` = empty
- `error` = an `IpcError` containing the reason's debug kind and message
- a fixed recommendation saying it cannot be inspected safely

**Beginner note:** `switch (verdict)` works without a `default` because `Verdict` is sealed. The compiler knows there are only two branches.

---

#### `IpcAnalysisResult`

`model/IpcAnalysisResult.java`

**Job:** the exact JSON shape the front-end consumes.

It is a record with 16 fields, in a fixed order matching the original Rust implementation:

`id`, `inputType`, `input`, `riskLevel`, `risk`, `state`, `score`, `status`, `category`, `details`, `reasons`, `triggeredRules`, `recommendation`, `error`, `durationMs`, `ts`.

Jackson serialises the record using its component names, so the JSON field names match exactly.

Do not build this record anywhere else. `ItemResult.toIpcShape` is the single conversion point, which keeps the wire format consistent.

---

#### `IpcRuleHit`

`model/IpcRuleHit.java`

**Job:** the JSON-friendly version of `RuleHit` (`id`, `description`, `points`).

It exists so the internal model can change without silently changing the public JSON.

---

#### `IpcError`

`model/IpcError.java`

**Job:** the JSON-friendly error object inside a not-verified result.

Fields: `kind` (from `debugKind()`) and `message` (from `message()`).

---

### 7.2 Services (the rules)

These classes contain the actual detection logic. They are deterministic and offline: no network calls.

#### `Validator`

`service/Validator.java`

**Job:** decide what kind of input this is, and reject input that is empty or too large.

`detectInputType(raw)`:

- Starts with `http://`, `https://` or `www.` → **URL**.
- Otherwise, if it contains **no whitespace**, contains a dot, and does **not** end with a dot → **URL**.
- Otherwise → **MESSAGE**.

`validateInput(raw, inputType)`:

1. Remove any leading byte-order marks (BOMs).
2. Trim whitespace from both ends.
3. Empty → `ThreatException.emptyInput()`.
4. Enforce a UTF-8 **byte** limit: 2048 for URLs, 4096 for messages.
5. Return the cleaned string.

The byte limit matters because Rust's `str.len()` counts bytes, not characters. Using `String.length()` would give different results for emoji or non-Latin text.

---

#### `UrlInspector`

`service/UrlInspector.java`

**Job:** a small, offline re-implementation of the parts of Rust's `url` crate that the rules need.

It does **not** fetch anything. It only parses text into:

- `scheme` (e.g. `https`)
- `host` (e.g. `example.com`, `127.0.0.1`, `[::1]`, or `null`)
- `username` / `password` (from text before `@`)
- `port` (`null` when absent or when it is the scheme's default)
- `normalized` (the cleaned URL used for length checks)

What it handles:

- lowercasing the scheme and host,
- `http:example.com` shorthand for special schemes,
- IPv6 hosts in brackets,
- invalid ports and ports above 65535,
- international domain names (converted with `IDN.toASCII`),
- default ports (`http`/`ws` 80, `https`/`wss` 443, `ftp` 21) removed from the normalized URL,
- opaque non-special schemes such as `mailto:...`,
- a path `/` added for special schemes with an empty path.

Every failure throws a `ThreatException.malformedUrl(...)` with an exact message such as `empty host`, `invalid port number`, `invalid IPv6 address`, `invalid domain character`, or `invalid international domain name`.

`ParsedUrl.hasUserInfo()` is true when a username or password was present. `byteLength()` measures the normalized URL in UTF-8 bytes.

**Analogy:** a passport checker. It does not decide whether the traveller is dangerous; it only reads and validates the documents, and reports exactly what is wrong if something is malformed.

---

#### `UrlRules`

`service/UrlRules.java`

**Job:** look at a parsed URL and produce suspicious-pattern hits.

Rules, in the order they are added:

| Rule id | Condition | Points |
| --- | --- | --- |
| `http_protocol` | scheme is `http` | 2 |
| `ip_host` | host is a raw IPv4 address | 4 |
| `authority_userinfo` | URL contains user info (`user:pass@host`) | 4 |
| `nested_subdomains` | non-IP host has 4 or more dot-separated parts | 3 |
| `suspicious_keyword` | host contains portal/login/account/verify/secure/update/bank | 1 per keyword, capped at 3 |
| `punycode_host` | host contains `xn--` | 4 |
| `long_url` | normalized URL is longer than 100 bytes | 1 |
| `shortener_host` | host is or ends with a known shortener (bit.ly, tinyurl.com, …) | 3 |
| `nonstandard_port` | an explicit port that is not the scheme default | 1 |

Order matters for the UI, so the list is built in exactly this sequence.

Note: the inspector already removes default ports, so `nonstandard_port` only appears for explicitly unusual ports.

---

#### `MessageRules`

`service/MessageRules.java`

**Job:** score a message using phrase rules and embedded links.

Phrase rules (any phrase in the lowercased message):

| Rule id | Example phrases | Points |
| --- | --- | --- |
| `urgency_language` | “within 24 hours”, “immediately”, “urgent”, “asap” | 2 |
| `suspension_threat` | “suspend”, “locked”, “terminated”, “unauthorized activity” | 3 |
| `action_request` | “click here”, “confirm”, “action required”, “update your” | 1 |
| `account_reference` | “account”, “security settings”, “credentials” | 1 |

Embedded links:

- The message is split on whitespace.
- Any word starting with `http://` or `https://` is treated as a link.
- Trailing punctuation (`. , ; ! ?`) is removed.
- The link is parsed with `UrlInspector` and scored with `UrlRules`.
- Each resulting hit is renamed `embedded_<original id>` and its description is prefixed with `Embedded URL: `.
- If the link cannot be parsed, the rule `embedded_malformed_link` adds 3 points.

`splitWhitespace` handles Unicode whitespace, matching Rust's `split_whitespace`.

---

#### `Scorer`

`service/Scorer.java`

**Job:** turn a list of hits into a verdict.

```text
rawScore = sum of all hit points

0–1  → LOW
2–4  → MEDIUM
5+   → HIGH

display score = 12 when rawScore is 0
                 otherwise min(rawScore * 15, 99)
```

Examples:

| Raw points | Level | Display score |
| --- | --- | --- |
| 0 | Low | 12 |
| 1 | Low | 15 |
| 4 | Medium | 60 |
| 5 | High | 75 |
| 9 | High | 99 (capped) |

The display score is intentionally relative and capped. It is not a probability.

---

#### `CsvParser`

`service/CsvParser.java`

**Job:** read a CSV file (or CSV text) into a list of row items for batch analysis.

Constants:

- `MAX_CSV_SIZE` = 1 MiB (1,048,576 bytes)
- `MAX_CSV_ROWS` = 5000

Each result is a `CsvRowItem`:

```java
record CsvRowItem(String id, InputType inputType, String content,
                  int rowIndex, NotVerifiedReason parseError)
```

`parseError` is `null` for a good row. A non-null value means “this row is known to be bad, but keep going”.

**Dialects**

1. **Typed:** columns are `id,input_type,content`.
   - Detected when the second header field is `input_type` or `type`.
   - Without a header, detected when the second field is `URL` or `MESSAGE`.
2. **Plain:** the first column is the input.
   - Detected when the first header field is `input`.
   - Otherwise, this is the fallback dialect.

Headers are skipped. A plain header field may be quoted.

**Row handling**

- One leading BOM is removed.
- Lines end at `\n`; a trailing `\r` is removed.
- Blank/whitespace-only lines are skipped, but still count toward the row number.
- Plain rows strip the content; empty content is ignored.
- Typed rows:
  - missing id → `row-N`
  - unknown type → a row with `InvalidCsvRow` and type `MESSAGE`
  - content is stripped
- A malformed CSV line becomes a row with id `row-N`, empty content, and `InvalidCsvRow("Malformed CSV line")`.
- The 5000-row limit is checked before adding a data row; exactly 5000 rows are allowed, the 5001st fails the whole file.

**Errors**

- `parseCsvFile` on a missing file: `File does not exist: <path>`.
- Empty file: `CSV file '...' is empty`.
- Too large: `CSV file '...' size (...) exceeds limit (...)`.
- No readable rows: `CSV file '...' contains no readable rows`.

CSV text is measured as UTF-8 bytes before parsing.

---

### 7.3 Engine

#### `Engine`

`engine/Engine.java`

**Job:** the entry point for analysis, both single items and batches.

**Single item — `analyzeItem`**

1. Start a timer.
2. Fill in a default id (`req-` + hex nanoseconds) or auto-detect the type.
3. Validate and clean the input.
4. Look in `VERDICTS` (a shared `VerdictCache` keyed by `inputType + "\0" + cleanedText`).
5. Run URL or message rules and score them.
6. Cache and return an `ItemResult`.

Subtle details worth knowing:

- The `ItemResult` keeps the **original** content, not the cleaned one, so the UI shows what the user actually entered.
- Validation failures are returned immediately and are **not** cached.
- A malformed URL produces a NotVerified verdict that **is** cached.
- If the analyzer throws unexpectedly, the item becomes `NotVerified` with `ExecutionPanicked`. It never falls back to Low.

**Batch — `runBatch`**

There are two overloads. The public one uses `analyzeItem`; the package-private one accepts an `ItemAnalyzer` so tests can inject a failing or blocking analyzer.

The algorithm:

1. Create a **fair semaphore** with the requested concurrency (at least 1).
2. Create a virtual-thread executor and a `CompletionService`.
3. For each item:
   - Stop submitting if cancellation was requested.
   - Submit a task. The task:
     - acquires the semaphore,
     - checks cancellation before starting (returns `null` = “not reported at all”),
     - emits `onItemStart`,
     - optionally sleeps `minItemDurationMs` (used by demos/tests),
     - checks cancellation again,
     - returns a typed NotVerified result if the row already had a parse error,
     - otherwise calls the analyzer,
     - converts any `Throwable` into `ExecutionPanicked`,
     - always releases the semaphore.
4. The **caller thread** acts as the single aggregator:
   - `completion.take().get()` retrieves whichever item finished next.
   - `onItemDone` is emitted immediately.
   - Progress is emitted when the batch is complete or at most every 40 ms.
   - An `ExecutionException` becomes a NotVerified result with `row-?`.
5. After all results, emit one `batch-done` containing the full list with a shared timestamp.
6. In `finally`, shut down the executor and cancel any futures that were never collected.

Because there is only one aggregator thread, counters need no locks.

---

#### `EventSink`

`engine/EventSink.java`

**Job:** a small interface the engine uses to report progress without knowing anything about UI or JavaScript.

Methods:

- `onItemStart(itemId, content)`
- `onItemDone(IpcAnalysisResult)`
- `onProgress(done, total)`
- `onBatchDone(count, results)`

The app implements it in `Bridge.Sink`. Tests implement it with simple collectors.

---

#### `CancellationToken`

`engine/CancellationToken.java`

**Job:** a cooperative “please stop” flag.

- `cancel()` sets an `AtomicBoolean`.
- `isCancelled()` reads it.

“Cooperative” means the engine checks the flag at safe points; it does not forcibly kill threads.

---

#### `BatchRegistry`

`engine/BatchRegistry.java`

**Job:** remember which batches are currently running so a `cancel_batch` command can find them.

- `insert(batchId, token)`
- `cancel(batchId)` → `true` if known, `false` otherwise
- `remove(batchId)` when the batch finishes

It uses a `ConcurrentHashMap` because commands and batch workers run on different threads.

---

#### `VerdictCache`

`engine/VerdictCache.java`

**Job:** a small, bounded memory of recent verdicts.

- Maximum **1024** entries.
- Each entry lives for **10 minutes**.
- Thread-safe via `synchronized`.
- Uses a `LinkedHashMap` in access-order mode, which makes it an LRU cache: when full, the least recently used entry is removed first.

Methods:

- `get(key)` → verdict or `null` (also removes expired entries)
- `put(key, verdict)` (also sweeps expired entries and enforces the cap)
- `clear()`, `size()`, `hits()`, `misses()`, `evictions()` (used by tests and diagnostics)

Caching is safe because a verdict is a pure function of the validated input.

---

### 7.4 Errors

#### `ThreatException`

`error/ThreatException.java`

**Job:** one typed exception for all expected failures in the core, with a guaranteed safe mapping to `NotVerifiedReason`.

Kinds:

`EMPTY_INPUT`, `WHITESPACE_ONLY`, `OVERSIZED_INPUT`, `MALFORMED_URL`, `CSV_ROW_ERROR`, `CSV_FILE_ERROR`, `IO`, `CANCELLED`, `TASK_PANICKED`, `OTHER`.

Factories produce exact messages, for example:

- `emptyInput()` → `Input text is empty`
- `oversized(length, max)` → `Input exceeds maximum allowed length: length=..., max=...`
- `malformedUrl(details)` → `Malformed URL: ...`
- `csvRow(row, details)` → `CSV parsing error on row N: ...`

`toNotVerifiedReason()` maps every kind to a reason:

- URL problems → `MalformedUrl`
- CSV row problems → `InvalidCsvRow`
- CSV file / I/O → `IoError`
- cancellation → `BatchCancelled`
- panic → `ExecutionPanicked`
- everything else → `Other`

There is no mapping to Low or safe. The method's return type makes that impossible.

---

## 8. App classes

Package root: `com.dac.threatdetector.app`
Folder: `app/src/main/java/com/dac/threatdetector/app/`

The app module is the desktop shell. It can be split into five areas:

1. Start-up
2. JavaFX backend
3. Chromium backend
4. The bridge
5. Desktop infrastructure

---

### 8.1 Start-up

#### `Launcher`

`Launcher.java`

**Job:** the real `main` method of the shaded jar.

What it does:

1. Sets `prism.order=d3d,sw` unless the user already set it. This tells JavaFX to try Direct3D first and fall back to software rendering.
2. Configures logging:
   - console output is mirrored to `%APPDATA%\ThreatDetector\app.log`
   - rotating file handler, 1 MB, 1 file, append mode
3. If `--jcef` is present → `JcefApp.start(args)` (plain Swing window, no JavaFX toolkit).
4. Otherwise → `Application.launch(App.class, args)`.

**Why a separate launcher?** A shaded jar with JavaFX classes inside can fail with “JavaFX runtime components are missing” if the main class itself extends `Application`. A plain main class avoids that.

---

#### `JcefLauncher`

`JcefLauncher.java`

**Job:** the entry point used by the packaged `jpackage` installer for the Chromium edition.

It simply prepends `--jcef` to the arguments and delegates to `Launcher.main`.

---

#### `AppExit`

`AppExit.java`

**Job:** orderly shutdown for harness modes.

`exit(code)`:

1. Calls `Platform.exit()` to start JavaFX shutdown.
2. Starts a daemon thread that waits **600 ms** and then calls `System.exit(code)`.

**Why the delay?** WebKit needs a moment to flush its localStorage journal. Without it, the last settings write (for example a theme change just before closing) can be lost.

---

### 8.2 JavaFX backend

#### `App`

`App.java`

**Job:** the JavaFX application: window, WebView, navigation curtain, bridge wiring, window geometry, and all verification modes.

**Startup**

1. Reads command-line flags.
2. Starts `WebHost` (the local HTTP server).
3. Creates a `WebView` and its `WebEngine`.
4. Enables JavaScript and appends `ThreatDetectorJavaFX <theme marker>` to the user agent. The marker is how the page shim knows it is running inside Java.
5. Sets a persistent WebView data directory under `%APPDATA%\ThreatDetector\webdata`, so localStorage survives restarts.
6. Creates `FxBridgeHost` and `Bridge`.
7. Builds the scene: the WebView plus an `ImageView` used as the **navigation curtain**.
8. Applies window geometry.
9. Loads `host.baseUrl() + pageName`.

**Navigation curtain**

WebKit paints a white canvas while a new document loads. To avoid a flash:

- The shim calls `__tdJavaBridge.navPrepare()` before an internal navigation.
- `App.captureNavSnapshot()` takes a snapshot of the current page.
- The curtain shows that image while the new page loads.
- When the new page is ready, a 200 ms fade hides the curtain.

**Page-ready wiring**

When the load worker reaches `SUCCEEDED`:

1. `executeScript("window")` obtains the JavaScript `window` object.
2. `window.setMember("__tdJavaBridge", bridge)` exposes the Java bridge to JavaScript.
3. `bridgeHost.attach(window)` stores the shim object.
4. `bridge.setSubscriptions(...)` reads the page's current subscriptions.
5. `bridge.attachPage()` and `bridge.setPageReady(true)` enable delivery.
6. Harness mode is started, or a screenshot cache is prepared.

**Window geometry**

- `applyWindowGeometry` builds a list of `WindowState.Area` objects from JavaFX screens.
- Saved geometry is loaded unless `--reset-window` is set.
- `WindowState.validate` accepts it only if it fits a screen.
- Otherwise the default is 90% of the primary screen, capped at 1280×800.
- Minimum size is 900×600, capped by the screen size.
- The window state is saved on close, except in smoke/compat/screenshot modes.

**Keyboard shortcuts**

- F11 toggles full screen.
- ESC leaves full screen.

**Verification modes**

`App` contains three callbacks that JavaScript calls:

- `SmokeCallback` — theme checks plus a real 10-row batch:
  - imports the test CSV,
  - runs the front-end's own batch adapter,
  - verifies 10 results with exactly 2 Low, 2 Medium, 4 High, 2 NotVerified,
  - verifies window properties and theme luminance,
  - writes `smoke-test-report.json`,
  - takes `screenshot-<page>.png`.

- `PerfCallback` — writes `perf-report.json`. It fails if the page navigated during measurement or is not the expected page.

- `CompatCallback` — writes `compat-report.json` with CSS/JS feature checks, localStorage availability and frame timing.

Supported flags:

| Flag | Effect |
| --- | --- |
| `--jcef` | Use the Chromium backend (handled by `Launcher`) |
| `--smoke-test` | Run the smoke harness |
| `--compat-audit` | Run the WebKit compatibility audit |
| `--perf` | Run the performance harness |
| `--perf-reduced` | Pass `true` for the reduced-motion perf run |
| `--screenshot` | Capture a screenshot and exit |
| `--screenshot-out=FILE` | Choose the screenshot path |
| `--page=FILE` | Load a different page |
| `--click=SELECTOR` | Click an element before screenshotting |
| `--scroll=SELECTOR` | Scroll an element into view before screenshotting |
| `--reset-window` | Ignore saved window geometry |
| `--devtools` | JCEF: open a remote debugging port (9222) |

---

#### `FxBridgeHost`

`bridge/FxBridgeHost.java`

**Job:** the JavaFX-specific implementation of `BridgeHost`.

Details:

- `runOnUiThread` → `Platform.runLater`
- `attach(window)` reads `window.__tdShim` and keeps it as a `JSObject`
- `subscriptions()` calls the shim's `__subs()` function and returns its JSON string
- `deliver(json)` calls `shim.call("__deliver", json)`
- `pickCsv` opens a JavaFX `FileChooser` with a `*.csv` filter
- `setNavPrepare(action)` lets `App` register its snapshot hook

If anything goes wrong, it throws or returns `null`; `Bridge` converts that into a dropped delivery or an error reply.

---

### 8.3 Chromium (JCEF) backend

#### `JcefApp`

`JcefApp.java`

**Job:** the Swing + Chromium version of the window.

Main steps:

1. `start(args)` starts a non-daemon bootstrap thread so the JVM does not look frozen while CEF prepares (~100 MB on first run). Errors are shown in a `JOptionPane` on the Swing EDT.
2. `buildCefApp`:
   - install dir: `-Dtd.jcef.dir` if set, otherwise `~/.jcef`
   - profile/cache dir: `%LOCALAPPDATA%\ThreatDetector\jcef\profile`
   - if `td.jcef.dir` is set (packaged install), skip downloading
   - user agent gets the `ThreatDetectorJCEF` marker
   - logging goes to `cef.log`
   - the app pins software rendering (`--disable-gpu`, SwiftShader, etc.) because this machine exposes no usable GPU adapter to CEF
   - `--devtools` enables the remote debugging port 9222
3. `showWindow`:
   - starts `WebHost` and loads `index.html?jcef=1`
   - creates a `JFrame` (900×600 minimum, 1152×700 initial)
   - creates `JcefBridgeHost` and `Bridge`
   - registers a `CefMessageRouter` with `QueryHandler`
   - on main-frame load start: mark the page not ready
   - on load end: attach the browser, mark ready, and execute a small JS snippet that pushes the shim's subscription list
   - on window close: detach, close the browser, dispose client/app, stop `WebHost`

`QueryHandler` translates CEF queries into bridge calls:

- `{r, c, a}` → `bridge.call(...)`
- `{s, on}` → `bridge.subscribe(...)`
- `{subs:[...]}` → `bridge.setSubscriptions(...)`
- always answers the CEF callback immediately; real replies arrive later through the outbox

---

#### `JcefBridgeHost`

`JcefBridgeHost.java`

**Job:** `BridgeHost` implementation for Chromium.

- `runOnUiThread` → `SwingUtilities.invokeLater`
- `deliver(json)` → `browser.executeJavaScript("window.__tdShim.__deliver(<quoted json>)")`
- `pickCsv` → Swing `JFileChooser`
- `attach(browser)` / `detach()` manage the current browser reference

`navPrepare` is not overridden, so the Chromium backend uses the default no-op.

---

### 8.4 The bridge

#### `BridgeHost`

`bridge/BridgeHost.java`

**Job:** a tiny interface that hides “how do I deliver JavaScript?” from the rest of the bridge.

Methods:

- `runOnUiThread(Runnable)`
- `deliver(String messagesJson)`
- `pickCsv(Consumer<String> onPath, Consumer<Throwable> onError)`
- `navPrepare()` — optional, default empty

This is the key abstraction that lets the same `Bridge` run on WebKit and Chromium.

---

#### `Bridge`

`bridge/Bridge.java`

**Job:** the public Java object behind `window.__tdJavaBridge`. It is the busiest class in the app.

**Public surface expected by JavaScript**

- `call(callId, command, jsonArgs)` — command dispatcher
- `subscribe(name, on)` — incremental event subscription
- `setSubscriptions(jsonArray)` — replace the whole subscription set
- `emit(name, payload)` — send an event (used by the engine sink)
- `navPrepare()` — forward the snapshot request to the host
- `setPageReady(boolean)` / `attachPage()` — lifecycle
- diagnostics: `scriptCount()`, `scriptNanos()`, `droppedProgress()`, `deliveredEvents()`

**Command handling**

`call` runs on the UI thread but only parses JSON. The analysis commands run on virtual threads through `submit`, so the UI never blocks. `cancel_batch` replies immediately, and `pick_csv` delegates the native dialog to the host.

`analyze_item`, `analyze_csv`, `analyze_csv_content`, `cancel_batch`, `pick_csv`, `get_system_theme` are described in [section 6](#6-how-javascript-and-java-talk).

**Batch start**

`startBatch`:

1. Creates `batchId = "batch-" + currentTimeMillis`.
2. Creates a `CancellationToken` and registers it.
3. Reads `minItemDurationMs` (default 0) and `concurrency` (default 8, clamped 1–32).
4. Sends the start reply **before** submitting the batch, so the page has the id first.
5. Creates `Bridge.Sink` and runs `Engine.runBatch` on a worker.
6. Removes the registry entry in `finally`.

**Outbox**

- `LinkedHashMap<Object, String>` keyed by message key.
- Replies/results use unique keys (`"m" + sequence`).
- Progress uses the single key `"progress"` (latest wins).
- Item-start uses `"item-start:" + id` (latest per item wins).
- Cap 2000. If exceeded, only progress/item-start entries are removed.
- `deliveryScheduled` ensures only one delivery task is queued at a time.
- `detach()` clears the outbox when the page goes away.

**Chunking**

`deliverChunk`:

- takes up to the current chunk size,
- joins messages with commas inside `[...]`,
- calls `host.deliver`,
- records script count, nanoseconds and delivered event count,
- adapts the chunk size,
- schedules another chunk if the outbox is non-empty,
- on delivery failure, detaches instead of retrying a dead page.

**Sink**

`Bridge.Sink` is an inner `EventSink` bound to one batch id. It creates the four event payload records:

- `ItemStartEvent(id, input)`
- `ItemDoneEvent(input, result)`
- `ProgressEvent(batchId, done, total, pct)`
- `BatchDoneEvent(batchId, count, results)`

`pct` is `done * 100 / total`, or 0 when `total` is 0.

**Error conversion**

`message(Throwable)` returns:

- the exception message for `ThreatException`,
- otherwise the message,
- otherwise the exception class name.

`close()` shuts down the worker executor.

---

### 8.5 Desktop infrastructure

#### `WebHost`

`WebHost.java`

**Job:** serve the extracted front-end over HTTP on loopback.

Why not just `file://`? WebKit treats `file://` origins as opaque, so localStorage would be lost between launches. A stable `http://127.0.0.1:47821/` origin gives the UI a durable storage origin.

What it does:

1. Extracts `/web/**` from the jar (or the source tree during development) to `%APPDATA%\ThreatDetector\web`.
   - The directory is deleted and recopied on every start, so files are always fresh.
2. Starts an `HttpServer` on port **47821**.
   - If the port is busy, it falls back to an ephemeral port.
3. Serves files with:
   - a path-traversal guard (`file.startsWith(root)`),
   - `Cache-Control: no-store`,
   - a small MIME table for html/css/js/json/svg/png/ico/woff/woff2.
4. Uses virtual threads as the HTTP executor.
5. `close()` stops the server.

---

#### `WindowState`

`WindowState.java`

**Job:** pure geometry policy, unit-testable without a real window.

Constants:

- maximum default size: 1280×800
- minimum usable size: 900×600
- tolerance: 2 px (Windows' invisible resize border can make a window look slightly off-screen)

`defaultFor(area)`:

- 90% of the screen, centered, but never smaller than the minimum (unless the screen itself is smaller), and capped at 1280×800.

`validate(saved, screens)`:

- rejects null, non-finite, zero/negative sizes;
- grows a tiny window to the minimum when it still fits;
- accepts the first screen where the whole window fits;
- otherwise rejects.

`load(file)`:

- reads `key=value` lines, ignores blanks/`#` comments and unknown keys;
- returns empty on any error.

`save(file, bounds)`:

- writes a small text file;
- silently does nothing on failure, because a failed save must never block closing.

The file lives at `%APPDATA%\ThreatDetector\window.state`.

---

#### `WindowsTheme`

`WindowsTheme.java`

**Job:** read the Windows “app mode” theme and expose it to the page.

Windows stores this at:

```text
HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize
    AppsUseLightTheme = 0  → dark apps
    AppsUseLightTheme = 1  → light apps
```

Java runs `reg query` and parses a `REG_DWORD 0x...` line.

Caching:

- a successful value is fresh for 5 seconds;
- when there is no previous value, failed attempts are retried at most every 2 seconds;
- if a refresh fails but an old value exists, the old value is served.

`userAgentMarker()` returns:

- `TDSystemDark`
- `TDSystemLight`
- `TDSystemUnknown`

The page reads this marker from the user agent before first paint, so it can choose the correct theme immediately instead of flashing the wrong colours.

---

#### `Harness`

`Harness.java`

**Job:** resources and reports used by the verification modes.

- Loads five JavaScript harness files from the classpath (`/harness/*.js`) once, at class load:
  - `perf.js`
  - `compat.js`
  - `smoke-set-theme.js`
  - `smoke-check-theme.js`
  - `smoke-batch.js`
- `jsLiteral(value)` uses Jackson to produce a safe JavaScript string literal (quotes and escapes handled correctly).
- `extractResource(resource, fileName)` copies a bundled test file to `%APPDATA%\ThreatDetector\testdata` and returns its path.
- `writeReport(fileName, map)` writes pretty JSON to the current working directory.

Reports produced by the app:

- `smoke-test-report.json`
- `compat-report.json`
- `perf-report.json`
- `screenshot-<page>.png`

---

## 9. Tests

The project has 45 automated tests. They are not part of the running app, but they document behaviour and protect it from regressions.

| Test class | What it protects |
| --- | --- |
| `WindowStateTest` | Default size rules, small screens, saved geometry acceptance/rejection, minimum growth, second screen, save/load, corrupt files |
| `DatasetTest` | The bundled 10-row dataset is accepted and parsed |
| `InputTypeWireTest` | Only exact `"url"`/`"message"` values are accepted; unknown types fall back to auto-detection |
| `ParityTest` | 562 golden inputs produce exactly the same output as the original Rust implementation |
| `BatchRegistryTest` | Insert/cancel/remove semantics, unknown batch returns false |
| `EngineConcurrencyTest` | Concurrency limit is respected, work really runs in parallel, a throwing item is isolated, start/done/batch-done ordering |
| `EngineTest` | Every item delivered, final progress, pre-cancelled batch, mid-batch cancellation, cancellation does not affect a later batch |
| `InvariantsTest` | NotVerified never exposes a numeric score or safe state; oversized input sweep |
| `VerdictCacheTest` | Same input reuses a verdict, cached NotVerified stays NotVerified, LRU eviction, TTL expiry, shared instances |
| `CsvParserTest` | Plain/typed dialects, headerless sniffing, row limit, header-only/empty files, malformed rows, BOM and blank lines |
| `UrlRulesTest` | Each URL rule, including false-positive checks for default ports and shortener lookalikes |

The most important one for refactoring is **`ParityTest`**: it is the safety net that proves behaviour did not change.

---

## 10. Running the app and the checks

From the project root:

```bash
# Build and run all tests
mvn clean verify

# Build only
mvn -q -DskipTests package

# Run the JavaFX window
java -jar app/target/threat-detector-java-1.0.0-all.jar

# Run the Chromium window
java -jar app/target/threat-detector-java-1.0.0-all.jar --jcef

# Full verification: tests + smoke + compatibility
run-checks.bat
```

Or on this machine:

- `run-dev.bat` builds and launches.
- `run-checks.bat` runs the full check suite.

**Runtime note (important on this machine):** the JavaFX WebKit native library in JavaFX 22 can crash under JDK 27 (`twkExecuteScript`). The Chromium/JCEF backend is not affected, and compilation/tests work on JDK 27. For the JavaFX window and the smoke/compat harnesses, use the Java 22 runtime shipped with the packaged app:

```text
C:\Users\MehdiAttDz\AppData\Local\Programs\ThreatDetector-JavaJCEF\runtime\bin\java.exe
```

Example:

```bat
"C:\Users\MehdiAttDz\AppData\Local\Programs\ThreatDetector-JavaJCEF\runtime\bin\java.exe" ^
  -jar app\target\threat-detector-java-1.0.0-all.jar --smoke-test
```

---

## 11. Java concepts used here

A quick glossary for the features that appear often:

### Record

A compact immutable data class. This:

```java
record RuleHit(String id, String description, int points) {}
```

gives you a constructor, `id()`, `description()`, `points()`, `equals`, `hashCode` and `toString` automatically.

### Sealed interface

An interface that lists all allowed implementations. Example: `Verdict` has exactly `Assessed` and `NotVerified`. A `switch` over it needs no `default`, and the compiler complains if you forget a case.

### Switch expression

```java
String state = level == RiskLevel.LOW ? "SAFE" : "THREAT";
```

and

```java
return switch (kind) {
    case EMPTY_INPUT -> new NotVerifiedReason.EmptyInput();
    ...
};
```

The result of the switch is assigned or returned directly.

### Virtual thread

A lightweight thread managed by the JVM. Blocking operations such as file reads or sleeps are cheap, so the app can run many items concurrently without a large thread pool. Created with `Executors.newVirtualThreadPerTaskExecutor()`.

### Semaphore

A counter that limits how many threads may proceed at once. `acquire()` takes a permit, `release()` gives it back. The engine uses a **fair** semaphore, so waiters are served roughly in arrival order.

### CompletionService

A queue of finished tasks. Instead of waiting for task #1 to finish before reading task #2, the aggregator asks “whoever is done next” and processes that result.

### LRU cache

Least Recently Used. When the cache is full, the entry that has not been touched for the longest time is removed. `LinkedHashMap` with access-order mode provides this behaviour.

### JSON envelope

A small outer object that tells the receiver what kind of message this is:

- `{"r":id,"v":payload}` — reply
- `{"r":id,"e":message}` — error
- `{"n":name,"p":payload}` — event

### IPC

Inter-process communication. Here it means JavaScript in the page talking to Java through the bridge.

### WebView / WebKit / Blink / JCEF

- **WebView** — JavaFX component that displays web pages.
- **WebKit** — the engine inside JavaFX WebView.
- **Blink** — Chromium's rendering engine.
- **JCEF** — Java Chromium Embedded Framework, which embeds Chromium in a Swing window.

### localStorage origin

Browsers store localStorage per origin (scheme + host + port). A stable `http://127.0.0.1:47821/` origin is why settings survive restarts.

### User-agent marker

A short token added to the browser's user agent (for example `ThreatDetectorJavaFX`). The page shim checks for it to decide whether it is running inside the Java desktop app.

### jpackage

The JDK tool that turns the app and a Java runtime into a native installer. `JcefLauncher` is the entry point for that packaged edition.

---

## 12. Suggested reading order

If you want to learn the code without getting lost, read in this order:

1. **The data:** `InputType`, `RuleHit`, `Verdict`, `NotVerifiedReason`, `ItemResult`.
2. **One item end-to-end:** `Validator` → `UrlInspector` → `UrlRules` → `MessageRules` → `Scorer` → `Engine.analyzeItem`.
3. **The wire format:** `IpcAnalysisResult`, `IpcRuleHit`, `IpcError`, then `ItemResult.toIpcShape`.
4. **The bridge:** `BridgeHost` → `Bridge` → `FxBridgeHost` → `App.onPageReady`.
5. **Batches:** `CsvParser` → `CancellationToken` → `BatchRegistry` → `Engine.runBatch` → `Bridge.startBatch`.
6. **The shell:** `Launcher` → `App` (JavaFX) or `JcefApp` (Chromium).
7. **Infrastructure:** `WebHost`, `WindowState`, `WindowsTheme`, `Harness`.
8. **Tests:** start with `ParityTest`, then `EngineTest`, then `CsvParserTest`.

A good exercise after reading: add a new URL rule (for example, flag hosts containing `paypa1`), then run `mvn test` and see which tests need updating. `ParityTest` will complain, which is exactly its job: it stops accidental behaviour changes.

---

## 13. One-line cheat sheet

| Class | One-line job |
| --- | --- |
| `Launcher` | Real `main`; chooses JavaFX or JCEF |
| `JcefLauncher` | Packaged entry point that always picks JCEF |
| `AppExit` | Graceful shutdown after a short WebKit flush delay |
| `App` | JavaFX window, WebView, curtain, harness modes |
| `JcefApp` | Swing + Chromium window and CEF setup |
| `FxBridgeHost` | JavaFX JavaScript delivery and file picker |
| `JcefBridgeHost` | Chromium JavaScript delivery and file picker |
| `BridgeHost` | Interface that hides the renderer differences |
| `Bridge` | JavaScript command bus, replies, events, outbox |
| `WebHost` | Loopback HTTP server for the web UI |
| `WindowState` | Window size/position policy and persistence |
| `WindowsTheme` | Reads the Windows dark/light app theme |
| `Harness` | Loads harness scripts, test data, writes reports |
| `Engine` | Runs single analysis and concurrent batches |
| `EventSink` | Callback interface for batch progress |
| `CancellationToken` | Cooperative cancellation flag |
| `BatchRegistry` | Tracks running batches for cancellation |
| `VerdictCache` | Bounded LRU cache with TTL |
| `Validator` | Type detection, cleaning, size limits |
| `UrlInspector` | Offline URL parser and normalizer |
| `UrlRules` | Heuristic URL rules |
| `MessageRules` | Phrase rules plus embedded-link rules |
| `Scorer` | Points → risk level and display score |
| `CsvParser` | Plain/typed CSV parsing with per-row errors |
| `ThreatException` | Typed failure with safe NotVerified mapping |
| `AnalysisRequest` | Input order slip for the engine |
| `InputType` | URL or message, strict wire values |
| `RiskLevel` | Low / Medium / High |
| `RuleHit` | One fired rule and its points |
| `Verdict` | Assessed or NotVerified, nothing in between |
| `NotVerifiedReason` | Why the item could not be verified |
| `ItemResult` | Internal result plus the IPC conversion |
| `IpcAnalysisResult` | Final JSON payload for the front-end |
| `IpcRuleHit` | JSON-friendly rule hit |
| `IpcError` | JSON-friendly error object |
