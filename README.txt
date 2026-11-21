Threat Detector - JCEF / Chromium build (2026-11-21)
====================================================

Start the app
  Double-click "Threat Detector.exe" (or the desktop shortcut).
  Keep the exe next to the app\, runtime\ and source\ folders.

Engine
  Chromium (CEF 135) through JCEF. The Java backend and HTML front-end are
  shared with the JavaFX WebKit edition; only the renderer differs.
  The CEF native bundle ships in app\jcef, so the first start is offline.

Folders
  app\      Application payload (ThreatDetector.jar, cfg, icon, jcef\ natives).
  runtime\  Bundled Java 22 runtime. Do not move or rename.
  source\   Full Maven project, docs and build scripts (development only).
  setup\    Shortcut helper used by Install.cmd / Uninstall.cmd.

Installer / uninstaller
  Install.cmd    (Re)creates Desktop and Start Menu shortcuts, then starts the app.
  Uninstall.cmd  Removes the app, shortcuts and (optionally) source + saved settings.

Notes
  - Analysis is offline: no URL is ever fetched, resolved or opened.
  - Run only one copy at a time; a second instance locks the shared CEF profile.
  - Rebuild from source:  cd source  &&  run-checks.bat
  - Rebuild the portable image: see source\README.md, "Build the portable release".

Self-check (optional)
  "Threat Detector.exe" --verify-url=http://example.com
  Runs one analysis through the real page, writes %TEMP%\td-verify.json and
  exits. Useful to confirm the packaged build and the JCEF bridge after a move.
