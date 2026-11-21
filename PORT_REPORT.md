# Port Report: WebKit backend refactor -> JCEF edition

## Paths
- WEBKIT_DIR: `C:\Users\ASUS Vivo\Desktop\TD webkit refactored`
- BEFORE_DIR: `C:\Users\ASUS Vivo\Desktop\DAC_Java`
- JCEF_DIR: `C:\Users\ASUS Vivo\Desktop\JCEF Refactored`

## Baseline vs final checks
| Check | Baseline | Final |
|---|---|---|
| `mvn clean verify` | pass | pass |
| `run-checks.bat` | CHECKS PASSED | CHECKS PASSED |
| Smoke count | 10 | 10 |
| Verdict levels | Low=2 Medium=2 High=4 NotVerified=2 | same |
| JCEF launch | jar with `--jcef` | packaged exe, default |

## Final layout (JCEF_DIR)
```
Threat Detector.exe     jpackage launcher (main class JcefLauncher)
app\                    ThreatDetector.jar, .cfg, icon.ico, jcef\ (CEF 135)
runtime\                bundled Java 22 runtime
setup\shortcuts.ps1     shortcut helper used by Install.cmd
Install.cmd             creates Desktop/Start Menu shortcuts, starts the app
Uninstall.cmd           removes app, shortcuts, saved settings
README.txt              release notes
source\                 full Maven project (same layout as WEBKIT source)
```

## Source parity with WEBKIT
- `source/core/src`: byte-identical.
- `source/pom.xml`, `source/core/pom.xml`: identical.
- `source/app/pom.xml`: identical except both `mainClass` entries point at
  `JcefLauncher`.
- `source/app/src`: identical except `JcefApp.java` (JCEF diagnostics +
  `--verify-url`/devtools additions) and the four JCEF front-end files
  `web/js/core/java-shim.js`, `web/js/components/virtualList.js`,
  `web/js/pages/index.js`, `web/js/theme.js` (JCEF bridge/protocol versions).
- `source/docs`, `LICENSE`, `tools/installer.iss`: synced from WEBKIT; the old
  JCEF notes are kept under `source/docs/jcef/`.
- Build-only differences: app poms point at `JcefLauncher`; `run-checks.bat`
  invokes `Launcher` explicitly for smoke/compat.

## Release packaging
- `jlink` image (`ALL-MODULE-PATH`, zip-6) + `jpackage` app-image:
  name `Threat Detector`, input jar `ThreatDetector.jar`, main class
  `com.dac.threatdetector.app.JcefLauncher`, icon from resources.
- `app\Threat Detector.cfg` sets `app.mainclass=...JcefLauncher` and
  `-Dtd.jcef.dir=$APPDIR\jcef`.
- The 310 MB CEF bundle from `~\.jcef` ships in `app\jcef`; no download on
  first start. `app` 362 MB, `runtime` 86 MB.
- Inno Setup was not run (`iscc` not installed); `source\tools\installer.iss`
  is present for a single-file installer later.

## Packaged-app verification
`Threat Detector.exe --verify-url=<url>` loads the real page, waits for
`TD.services.analysis`, runs one analysis, writes `%TEMP%\td-verify.json`
and exits:
- `http://example.com` -> `riskLevel=Medium`, `score=30`, status `verified`,
  reason "Uses unencrypted HTTP protocol".
- `http://paypal-login.verify-account.tk/secure` -> `riskLevel=High`,
  `score=75`, status `verified`, reasons "unencrypted HTTP" + "hostname
  contains 3 suspicious keyword(s)".
- Evidence in the payload: `readyState=complete`, page title
  "Threat Detector - Dashboard", and 300 chars of rendered body text
  (navigation, "Rendering engine: Chromium (JCEF)", form labels), proving the
  JCEF page rendered and the bridge/core path works in the packaged app.

## Notes / limits
- A leftover `DAC_Java` JCEF instance was holding the shared CEF profile
  (`%LOCALAPPDATA%\ThreatDetector\jcef\profile`), which produced a blank page
  and blocked CDP. After stopping it, the packaged app loaded normally. Run
  only one JCEF edition at a time.
- `--devtools` (CDP on 9222) did not bind in this environment even with the
  Chromium switch; verification used the DOM harness instead. The flag is
  harmless and remains for future debugging.
- Front-end behavior, command names and JSON shapes are unchanged.

## Commit
- Green commit and `last-green` tag: see `git log --oneline --decorate -1`.
- Static checks: `cargo` checks do not apply (Java project); the Java gate is
  `mvn verify` + `run-checks.bat`, both green.
