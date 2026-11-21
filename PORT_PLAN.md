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
- The CEF bundle ships as `jcef-bundle\` and is selected with `-Dtd.jcef.dir`.

## Steps
1. Freeze the current green state and tag it.
2. Move the Maven project into `source\` with `git mv`.
3. Sync docs, LICENSE, .gitignore and tools with the WebKit source.
4. Set both `app/pom.xml` main classes to `JcefLauncher`.
5. Update `run-checks.bat` to use `Launcher` explicitly for smoke/compat.
6. Build and verify: `mvn clean verify`, then `run-checks.bat`.
7. Build the app image with jpackage and copy it to the root.
8. Add setup shortcuts, Install/Uninstall scripts, README and CEF bundle.
9. Verify the packaged app with a real URL analysis over CDP.
10. Commit, tag `last-green`, write `PORT_REPORT.md`.
