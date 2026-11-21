@echo off
setlocal EnableExtensions
title Threat Detector - Uninstall
set "TD_HOME=%~dp0"
cd /d "%TD_HOME%"

echo.
echo  This will remove Threat Detector from:
echo    %TD_HOME%
echo.
set "TD_ANS="
set /p "TD_ANS=Continue? [y/N] "
if /i not "%TD_ANS%"=="y" goto :done

echo Closing the app and removing shortcuts...
powershell -NoProfile -ExecutionPolicy Bypass -File "%TD_HOME%setup\shortcuts.ps1" -Mode remove -HomeDir "%TD_HOME:~0,-1%"

echo Removing application files...
rd /s /q "app" 2>nul
rd /s /q "runtime" 2>nul
rd /s /q "setup" 2>nul
del /q "Threat Detector.exe" "README.txt" "Install.cmd" 2>nul

set "TD_ANS="
set /p "TD_ANS=Also delete the source folder (project code + docs)? [y/N] "
if /i "%TD_ANS%"=="y" (
  rd /s /q "source" 2>nul
  echo Source removed.
)

set "TD_ANS="
set /p "TD_ANS=Also delete saved settings and window state? [y/N] "
if /i "%TD_ANS%"=="y" (
  rd /s /q "%APPDATA%\ThreatDetector" 2>nul
  rd /s /q "%LOCALAPPDATA%\ThreatDetector" 2>nul
  echo Saved settings removed.
)

if exist "source" (
  echo.
  echo Source kept. Delete this folder manually when you no longer need it.
  goto :done
)

rem Delete this folder after the script exits (retries while the folder is locked).
> "%TEMP%\td-uninstall.cmd" echo @echo off
>> "%TEMP%\td-uninstall.cmd" echo cd /d "%TEMP%"
>> "%TEMP%\td-uninstall.cmd" echo set n=0
>> "%TEMP%\td-uninstall.cmd" echo :retry
>> "%TEMP%\td-uninstall.cmd" echo set /a n+=1
>> "%TEMP%\td-uninstall.cmd" echo if %%n%% gtr 30 exit /b
>> "%TEMP%\td-uninstall.cmd" echo %SystemRoot%\System32\timeout.exe /t 1 /nobreak ^>nul
>> "%TEMP%\td-uninstall.cmd" echo rd /s /q "%TD_HOME%." 2>nul
>> "%TEMP%\td-uninstall.cmd" echo if exist "%TD_HOME%." goto retry
>> "%TEMP%\td-uninstall.cmd" echo del /f /q "%%~f0"
powershell -NoProfile -Command "$p=Join-Path $env:TEMP 'td-uninstall.cmd'; Start-Process -WindowStyle Hidden -FilePath cmd.exe -ArgumentList '/c', $p"

echo.
echo Uninstalled. You can close this window.
:done
endlocal
