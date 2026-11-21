@echo off
setlocal EnableExtensions
title Threat Detector - Install shortcuts
set "TD_HOME=%~dp0"

if not exist "%TD_HOME%Threat Detector.exe" (
  echo "Threat Detector.exe" was not found next to this script.
  pause
  exit /b 1
)

powershell -NoProfile -ExecutionPolicy Bypass -File "%TD_HOME%setup\shortcuts.ps1" -Mode install -HomeDir "%TD_HOME:~0,-1%"
if errorlevel 1 (
  echo Shortcut creation failed.
  pause
  exit /b 1
)

echo Starting Threat Detector...
start "" "%TD_HOME%Threat Detector.exe"
endlocal
