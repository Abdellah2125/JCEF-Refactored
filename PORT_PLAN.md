# Port Plan: WebKit backend refactor -> JCEF edition

## Goal
`JCEF Refactored` uses the same backend code and source layout as
`TD webkit refactored\source`, with Chromium/JCEF as the default renderer.

## Decisions
- Core and Java app layer are copied 1:1 from the WebKit refactor.
- Front-end keeps the JCEF protocol shim (`java-shim.js`) and JCEF-only JS.
- Build entry point defaults to `JcefLauncher` (adds `--jcef`).
- Smoke/compat harness runs through `Launcher` on the classpath because the
  harness lives only in the JavaFX `App.java`; the backend is shared.
- Release root mirrors the WebKit folder: `Threat Detector.exe`, `runtime\`,
  `app\`, `setup\`, `Install.cmd`, `Uninstall.cmd`, `README.txt`, `source\`.
- The CEF bundle ships in `app\jcef\`, selected with `-Dtd.jcef.dir=$APPDIR\jcef`
  so the packaged app starts offline.
- A dev-only `--verify-url=<url>` mode runs one analysis through the loaded
  page, writes JSON to `%TEMP%\td-verify.json`, and exits; normal runs ignore it.

## Steps
1. Freeze the current green state and tag it.
2. Move the Maven project into `source\` with `git mv`.
3. Sync docs, LICENSE, .gitignore and tools with the WebKit source.
4. Set both `app/pom.xml` main classes to `JcefLauncher`.
5. Update `run-checks.bat` to use `Launcher` explicitly for smoke/compat.
6. Build and verify: `mvn clean verify`, then `run-checks.bat`.
7. Build the app image with jpackage and copy it to the root.
8. Add setup shortcuts, Install/Uninstall scripts, README and CEF bundle.
9. Verify the packaged app with real URL analyses through `--verify-url`.
10. Commit, tag `last-green`, write `PORT_REPORT.md`.

## Results
- Steps 1-6: done; checks green with the 2/2/4/2 verdict parity.
- Steps 7-8: done; portable image at the root, 362 MB `app\` (incl. CEF),
  86 MB `runtime\`.
- Step 9: done through the packaged exe: `http://example.com` -> Medium/30,
  `http://paypal-login.verify-account.tk/secure` -> High/75, page ready.
- CDP (`--devtools`) did not bind in this environment; the DOM-level
  verification above replaced it and also proves the page rendered.
