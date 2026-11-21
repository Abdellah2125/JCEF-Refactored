@echo off
rem Full verification: unit + parity tests, then smoke and WebView compatibility.
setlocal
cd /d "%~dp0"

call mvn -q clean verify
if errorlevel 1 (
  echo CHECKS FAILED: mvn verify
  exit /b 1
)

rem The smoke/compat harness lives in App.java (JavaFX WebView). The jar's
rem default entry is JcefLauncher, so invoke Launcher explicitly to reach the
rem harness; both engines share the same core and front-end contract.
java -cp "app\target\threat-detector-java-1.0.0-all.jar" com.dac.threatdetector.app.Launcher --smoke-test
if errorlevel 1 (
  echo CHECKS FAILED: smoke test
  exit /b 1
)

java -cp "app\target\threat-detector-java-1.0.0-all.jar" com.dac.threatdetector.app.Launcher --compat-audit
if errorlevel 1 (
  echo CHECKS FAILED: compatibility audit
  exit /b 1
)

echo CHECKS PASSED
exit /b 0
