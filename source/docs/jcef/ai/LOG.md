# Log

Newest first. One line per finished unit of work.

- 2026-12-04 feat(sprint2): live per-item batch progress; dashboard subscribes
  to `analysis:item-start`, creates neutral "Analyzing" rows, resolves them on
  `item-done`, coalesces row/tally paints per frame, preserves virtual-list
  scroll, and settles leftover rows as NotVerified; `ItemStartEvent` and
  `ItemDoneEvent` carry `batchId`; quiet bridge rejection during shutdown. Evidence: 56 tests / 13
  suites / 0 failures, `run-checks.bat` CHECKS PASSED (exit 0). Details:
  `SPRINT01_02_IMPLEMENTATION.md`.

- 2026-11-22 fix(ai): re-synced the dashboard summary card and settings AI UI
  from DAC_Tauri; restored the DAC `index.js` / `settings.js` AI blocks while
  keeping the JCEF virtual list and throttles; removed the BOM/mojibake; added
  a `.vscode` Java 22 runtime config.
- 2026-11-19 fix(perf): measured with `--perf`, then applied two safe quick
  wins - explicit `prism.order=d3d,sw` and coalesced Java -> JS event delivery
  (1068 -> ~36 `executeScript` calls per run, streaming 190 -> 76 ms/frame).
  Reduced motion A/B showed no gain and was not enabled; 40 ms progress
  throttle unchanged. Regression harness and results in `PERF_REPORT.md`.
- 2026-11-19 fix(theme): system theme follows Windows (registry -> UA marker +
  `get_system_theme` + shim matchMedia patch); shim tag moved to head; exit()
  flush grace so the last theme choice survives restart; `--theme-debug` dump;
  smoke asserts dark/light apply + persist across reload. Two root causes:
  WebView always reported light; localStorage journal lost the last write on exit.
- 2026-11-19 fix(window): screen-aware startup size (90% cap 1280x800), saved-state
  validation with `--reset-window`, `--window-debug`, F11/Escape full screen,
  window geometry + inside-visual-bounds assertion in the smoke report. Root
  cause: fixed 1280x800 on a 1280x689 logical desktop (150% scaling).
- 2026-11-19 docs: created RESUME/MIGRATION_STATUS/NEXT_STEPS/LOG; AGENTS.md unchanged.
## 2026-12-09 - per-item and single-input cancellation
- Implemented item-level cancellation (engine/bridge/UI) and single-scan cancel control.
- Cancelled items/results remain NotVerified (never Low/Safe); batch/group cancel preserved.
- Verification: node --check on changed JS, mvn -pl core test (incl. new EngineConcurrencyTest), cmd /c run-checks.bat PASS (smoke count=10 Low=2 Medium=2 High=4 NotVerified=2, COMPAT PASS).
