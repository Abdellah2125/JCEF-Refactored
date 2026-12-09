# Front-end changes

Source: `C:\Users\ASUS Vivo\Desktop\DAC_Tauri\src` (read-only reference).
Destination: `app\src\main\resources\web`.

## Copy method

`robocopy src app\src\main\resources\web /E /XD docs` copied 38 product files.
The source `src\docs` folder was intentionally excluded; it is not UI. One new
file was added, for 39 files in the Java copy.

## Exact delta

A recursive SHA-256 comparison of the two trees reports:

- **Only in Java copy:** `js\core\java-shim.js`
- **Only in source:** none (excluding `src\docs`)
- **Modified:** `index.html`, `history.html`, `settings.html`, `hardware.html`

Each modified HTML file differs by exactly one added line:

```html
<script src="js/core/java-shim.js"></script>
```

As of the 2026-11-19 theme fix it sits in `<head>`, immediately before
`js/core/theme-init.js` (see below); `window.__TAURI__` still exists before
backend selection runs at the end of `<body>`. `git diff --no-index
--unified=1` confirms there are no other line changes in those files. All
other 34 copied files are byte-identical to the source.

## New file: `js/core/java-shim.js`

- Inert unless `navigator.userAgent` contains `ThreatDetectorJavaFX`, which
  `App.java` appends. A normal browser keeps the original mock backend.
- Defines `window.__TAURI__.core.invoke(command, args)` and
  `window.__TAURI__.event.listen(name, callback)`.
- Java resolves/rejects invokes and emits events through `window.__tdShim`.
- Adds an `aspect-ratio` fallback (D12): if `CSS.supports("aspect-ratio",
  "1 / 1")` is false, `.shade-picker__square` gets an explicit pixel height
  from `offsetWidth`, refreshed by `ResizeObserver` and a `MutationObserver`.
  This fixes the collapsed 2 px shade square without touching product CSS.

## 2026-11-19: system theme following (fix 2)

Two real defects were found and fixed:

1. `theme: "system"` was stuck on light: JavaFX WebKit reports
   `(prefers-color-scheme: dark)` as light even when Windows is in dark app
   mode. The shim now owns that one query: initial value from the UA marker
   (`TDSystemDark`/`TDSystemLight`/`TDSystemUnknown`, read synchronously
   because `theme-init.js` resolves before any bridge call exists), then live
   updates via the new `get_system_theme` bridge command (Windows registry
   `AppsUseLightTheme`, polled every 3 s, change events fired to listeners).
   All other media queries pass through untouched; still a no-op outside
   JavaFX (same UA gate).
2. The last theme change could be lost when the window closed: `System.exit`
   fired before WebKit flushed its localStorage journal. `App.exit()` now
   waits 600 ms after `Platform.exit()`. Verified by running `--theme-debug`
   twice: the stored theme now survives the restart.

Shim edits in this fix: matchMedia patch + `window.__tdDiag` console/error
capture (feeds the `--theme-debug` dump). HTML edit: the shim `<script>` tag
moved from the end of `<body>` to `<head>`, immediately before
`js/core/theme-init.js`, so the patch is active during pre-paint theme
resolution. No CSS or page logic changed.

## 2026-11-19: performance fix (fix 3)

No front-end product files changed. The applied wins are Java-side: the D3D
pipeline is requested explicitly in `Launcher`, and `Bridge` coalesces queued
Java -> JS callbacks into one `executeScript` per FX pulse (order preserved).
The 40 ms progress throttle in the engine is unchanged, and reduced motion was
tested but not enabled because it showed no gain.

## 2026-11-19: bridge event subscriptions (perf step 1)

Two minimal JS edits, both inert outside the JavaFX shim:

- `js/core/events.js`: `TD.events.on/off` now report the listener count for the
  affected event to `window.__tdShim.demand(name, count)`. No change to how
  events are stored or dispatched; in a browser `__tdShim` is absent and the
  call is skipped. This is what lets Java skip `analysis:item-start` (no page
  listener) instead of serializing and delivering 500 unused events per batch.
- `js/core/java-shim.js`: tracks demand (`analysis:*` events are subscribed only
  when a page listener exists; other events when a direct `event.listen` exists),
  exposes `__deliver` (one JSON array per call) with an ordered,
  `requestAnimationFrame`-sliced queue (soft 6 ms budget, at least two messages
  per frame, unbounded drain at `analysis:batch-done`) and `__subs` for the
  initial subscription set. `event.listen`/unlisten update direct subscriptions.
  The old `resolve`/`reject`/`emit` entry points remain as thin wrappers.

No CSS, HTML, markup or page logic changed.

## 2026-11-19: batch list virtualization and DOM throttling (perf step 2)

Four front-end additions, active only when running inside the JavaFX host:

- `js/components/virtualList.js`: new component implementing a windowed view for
  long lists (`threshold: 60`, `overscan: 4`, row-height and gap measurement).
  Derived padding-top stands in for off-screen rows above the window, and a single
  filler element stands in for off-screen rows below the window, preserving the full
  scroll range and scrollbar geometry.
- `css/java-perf.css`: scoped under `html.is-javafx` (which `java-shim.js` sets at
  boot). Adds CSS layout/paint/style containment for repeated batch rows and
  recent table rows, plus an idle motion governor that pauses CSS animations only
  when the window is unfocused, minimized or hidden. Linked in the HTML pages.
- `js/pages/index.js`:
  1. Throttled the recent results table during batch streaming (debounced to at most
     once per 150 ms via `queueRecent`/`flushRecent` with the latest 5 items, plus a
     final flush on batch completion). Tally counts stay per-item live.
  2. Batch row template cloning (`rowTemplate` per risk shape, `fillBatchRow`)
     instead of repeated element creation.
  3. Integrated `virtualList` on `#batch-list` for batches exceeding 60 rows,
     retaining identical row markup, risk labels, input title, subtext, lazy rings,
     and ARIA attributes (`aria-posinset`, `aria-setsize`).
- `index.html`: added `<script src="js/components/virtualList.js"></script>` and
  `<link rel="stylesheet" href="css/java-perf.css">`. Other HTML pages link `java-perf.css`.

## What was not changed

No service adapter, no backend IPC protocol, no URL analysis or scoring rules,
and no settings/history behavior. Outside JavaFX (or with `?novirt=1`), all
standard behavior and DOM fallback paths remain intact.

## 2026-11-22: AI overview UI parity with DAC_Tauri

The first AI port rebuilt the summary and settings cards with new markup and a
new script block. The card did not match DAC_Tauri, and that script referenced
DOM ids the markup did not have. The AI UI is now the DAC_Tauri version:

- `index.html`, `settings.html`: recopied from DAC_Tauri (removes the UTF-8 BOM
  and mojibake; restores the two-pane Threat Summary card and the
  `ai-form-*` / `ai-state-*` settings card; About line returns to v1.0.3).
  Re-added only the JCEF lines: `java-shim.js`, `java-perf.css`, and (dashboard
  only) `virtualList.js`. The unrecorded framework banner and `idle-hint` were
  dropped; neither exists in DAC_Tauri.
- `css/pages/index.css`: DAC AI block restored, including
  `#summary-card[data-ai-pane="ai"]{cursor:auto}`. Kept the three JCEF batch
  rules: `.dash-batch-inner{overflow:hidden}`, `.batch-list` without
  grid/gap, and `.batch-row` with `margin-bottom` and without
  `content-visibility`.
- `css/pages/settings.css`, `css/core.css`: byte-identical to DAC_Tauri again.
- `js/pages/index.js`: DAC Threat Summary + AI block restored verbatim; the
  JCEF virtual list, recent-table throttle, and batch progress timer are
  unchanged. `aiReset(true)` is restored at single-scan start, batch start and
  clear; `aiRefreshAvailability()` is restored at init.
- `js/pages/settings.js`: DAC AI block restored verbatim; the `aiMode`
  segmented-control sync in `TD.onChange` is restored.
- `history.html`, `hardware.html`: recopied from DAC_Tauri for the same
  BOM/mojibake fix; only `java-shim.js` and `java-perf.css` were re-added.
- `js/pages/index.js` batch progress: the 250 ms coalescing timer could be
  cleared by `finishBatch()` before painting the last sample, leaving the bar
  frozen at its first tick (worse than DAC, which painted every event). The
  first progress event now paints immediately and `finishBatch()` paints the
  closed state before the timer is cleared, so the bar always reaches the
  real final value.
- `js/components/virtualList.js` batch overflow: the windowed list offset
  scrolled rows with `padding-top` on the scroll box. With the global
  `box-sizing:border-box`, that padding counts toward the list's own height
  and defeats `max-height:21em`, so scrolling a long batch grew the list
  (e.g. 336 px â†’ 2061 px) and the absolutely positioned batch state spilled
  past the result card; the page then scrolled instead of the list, which is
  the slow/janky scroll users saw. The offset is now a `margin-top` on the
  first rendered row, which stays inside the scroll content and never changes
  the container's height. Fix verified in Chromium at 70 and 200 rows: list
  stays 336 px, result state stays 475 px, no overflow at top/middle/bottom.

Remaining JCEF-only front-end lines: the shim/perf/virtualList tags and the
`index.js` performance paths above.

## 2026-11-22: batch verdict indicators after row recycling

The windowed batch list reuses row nodes for different indices, but
`fillBatchRow` only rewrote the text and score. The indicator itself (green
check, % wheel, not-verified ring) stayed from whatever risk the node last
showed, so a pooled wheel row displayed a Low result as a green 15% wheel and
a pooled check row turned Medium/High results into a green check. Unverified
and error rows also shared one `na` template, so virtualized "Not verified"
rows lost their warning glyph.

- `js/pages/index.js`: added `indicatorKind` / `buildRowIndicator` (extracted
  from `batchRowDom`, which now calls it), tagged the indicator with
  `data-ind`, and made `fillBatchRow` replace the indicator when the pooled
  node's shape differs from the record's risk. Templates are now keyed by
  `rowShapeKey` with separate `unverified` and `error` entries.
- Verified in headless Chromium with a 75-row mixed CSV (low, medium, high,
  not verified, error) scrolled top-to-bottom and back: every rendered row
  carried the indicator of its own risk (75/75 covered, 0 mismatches), the
  list stayed at its 336 px cap, and a 20-row plain-DOM batch matched too.
- High-risk rings reading 99% is not a display bug: `Scorer` saturates the
  display score at `min(points * 15, 99)` (same rule as the Rust scorer), so
  items with 7+ rule points show 99%.


## 2026-12-04: live per-item batch progress (Sprint 02 gap)

The engine and bridge already emitted `analysis:item-start`, but the dashboard had
no listener, so the demand-driven bridge never serialized it. Batch rows only
appeared after `analysis:batch-done`, which left the required per-item live
progress missing.

- `js/pages/index.js`: subscribe to `analysis:item-start`; create a neutral
  `pending` row (label "Analyzing", spinner indicator, no score, no Low/Safe
  claim); resolve that same row on `analysis:item-done`; coalesce row/tally DOM
  updates in one `requestAnimationFrame`; reveal the live batch view on the
  first started item; preserve scroll; settle any leftover pending row as
  `NotVerified` when the batch closes; fix `rowNum` so `row-12` / `local-3` sort
  by their numeric part. The local/mock batch pre-creates queued rows labeled
  "Waiting for its turn..." so only actually-started Tauri items say "Analyzing".
- `js/components/virtualList.js`: update rows already in the window via
  `updateRow`, and add `setItems(list, { keepScroll: true })` so a live batch
  does not reset scroll on every event.
- `css/pages/index.css`: neutral pending-row/spinner styles, including the
  reduced-motion path.
- `js/core/events.js`, `js/core/java-shim.js`: stale demand comments updated
  (`item-start` now has a consumer).
- `Bridge.java`: `ItemStartEvent` and `ItemDoneEvent` now carry `batchId` so the
  page can reject events from a cleared/older batch; field names `id`, `input`
  and `result` are unchanged. Shutdown-time rejected commands are dropped
  quietly instead of logging a `RejectedExecutionException`.

Verified with `mvn -q clean verify` (56 tests, 13 suites, 0 failures) and
`run-checks.bat` (`CHECKS PASSED`; smoke 10 rows, 2 Low / 2 Medium / 4 High /
2 NotVerified).
## 2026-12-09: per-item and single-input cancellation

- Added per-row Cancel control for pending CSV batch rows; cancelled rows become NotVerified (ItemCancelled) and are not scored as Low/Safe. Late results for a locally-cancelled row are ignored.
- Added Cancel scan for single-input scanning (non-blocking; invalidates the in-flight run and shows NotVerified cancelled result).
- Kept existing batch/group Clear-cancel behavior. Added cancelBatchItem bridge/service wiring.
