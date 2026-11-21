# Threat Detector (Java + JCEF / Chromium)

Offline desktop threat inspection for suspicious URLs, messages and CSV batches.
Same Java backend and HTML front-end as the JavaFX WebKit edition, but the UI is
rendered by **Chromium (CEF 135)** through
[JCEFMaven](https://github.com/jcefmaven/jcefmaven) instead of the JavaFX WebView.
Nothing analyzed is ever fetched or opened; the local HTTP server only serves the
app's own extracted assets.

Sibling editions: `threat-detector-tauri` (Rust) and
`threat-detector-java-webkit` (JavaFX WebView).

## Download

Windows x64 installer (bundled Java runtime and Chromium natives, fully offline):
[ThreatDetector-JavaJCEF-x64-Setup.exe](https://github.com/Jad-m40tg/threat-detector-java-jcef/releases/latest/download/ThreatDetector-JavaJCEF-x64-Setup.exe)

The installer is unsigned, so Windows SmartScreen shows "Unknown publisher".
Click **More info**, then **Run anyway**.

## Requirements (source build)

- JDK 22 and Maven 3.9+
- Inno Setup 6 (`iscc`) for the installer step
- The CEF native bundle: JCEFMaven downloads it into `~/.jcef` on the first
  `mvn exec` run in development; the installer ships it pre-extracted.

## Build and run from source

```bat
mvn -q -DskipTests package
java -jar app\target\threat-detector-java-1.0.0-all.jar
```

The shaded jar defaults to Chromium/JCEF. To run the JavaFX WebView shell used
by the smoke/compat harness, name `Launcher` explicitly:

```bat
java -cp app\target\threat-detector-java-1.0.0-all.jar com.dac.threatdetector.app.Launcher --smoke-test
```

To check a packaged build end to end (one real analysis through the loaded
page), run the launcher with `--verify-url`; it writes `%TEMP%\td-verify.json`
and exits:

```bat
"Threat Detector.exe" --verify-url=http://example.com
```

## Build the portable release

```bat
mvn -q -DskipTests package
mkdir build\input
copy /y app\target\threat-detector-java-1.0.0-all.jar build\input\ThreatDetector.jar
jlink --add-modules ALL-MODULE-PATH --strip-debug --no-header-files --no-man-pages --compress=zip-6 --output build\runtime
jpackage --type app-image --name "Threat Detector" --dest build\image --input build\input --main-jar ThreatDetector.jar --main-class com.dac.threatdetector.app.JcefLauncher --runtime-image build\runtime --icon app\src\main\resources\icons\icon.ico --app-version 1.0.0 --java-options "-Dtd.jcef.dir=$APPDIR\jcef"
xcopy /e /i /y "%USERPROFILE%\.jcef" "build\image\Threat Detector\app\jcef"
```

Copy the contents of `build\image\Threat Detector` next to `source\` for the
portable layout (`Threat Detector.exe`, `app\`, `runtime\`). Inno Setup can wrap
the same image with `tools\installer.iss`; set its name to `Threat Detector`.

## Tests

```bat
mvn -q clean verify
```

Runs the JUnit suite, including the 562-input differential test against the Rust
goldens.

## License

MIT, see `LICENSE`.

## Structure (app module)

| Class | Responsibility |
|---|---|
| `Launcher` | plain main class, logging, engine selection |
| `JcefLauncher` | jpackage entry point; adds `--jcef` |
| `JcefApp` | CEF bootstrap, Swing window, message router, lifecycle |
| `JcefBridgeHost` | JCEF `BridgeHost`: EDT scheduling, JS delivery, file chooser |
| `App` | JavaFX WebView shell and the shared smoke/compat/perf harness |
| `FxBridgeHost` | JavaFX `BridgeHost`: JSObject delivery, FX file chooser |
| `Bridge` | command dispatch, worker queue, batch streaming |
| `WebHost` | extracts the front-end and serves it on localhost |
| `WindowState` / `WindowsTheme` | window persistence and system-theme detection |
| `Harness` / `AppExit` | harness scripts/reports and orderly shutdown |

The `core` module is engine-agnostic: validator, URL/message rules, scorer, CSV
parser, concurrency engine and the bounded verdict cache. It has no JavaFX or
CEF imports and is covered by the JUnit suite and the Rust-golden parity test.
