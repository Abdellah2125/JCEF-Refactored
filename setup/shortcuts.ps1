param(
  [ValidateSet('install', 'remove')] [string]$Mode = 'install',
  [string]$HomeDir = ''
)

$ErrorActionPreference = 'Stop'
if (-not $HomeDir) { $HomeDir = Split-Path -Parent $PSScriptRoot }
$HomeDir = $HomeDir.Trim().Trim('"').Replace('/', '\').TrimEnd('\')

$ws = New-Object -ComObject WScript.Shell
$exe = Join-Path $HomeDir 'Threat Detector.exe'
$icon = Join-Path $HomeDir 'app\icon.ico'
$workDir = $HomeDir + '\'
$desk = Join-Path $env:USERPROFILE 'Desktop'
$menu = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'
$links = @(
  (Join-Path $desk 'Threat Detector.lnk'),
  (Join-Path $menu 'Threat Detector.lnk')
)
$legacy = @( (Join-Path $desk 'Recent Detector.lnk') )

function Remove-OwnedLink($p) {
  if (Test-Path $p) {
    $t = $ws.CreateShortcut($p).TargetPath
    if ($t -and $t.StartsWith($workDir)) { Remove-Item $p -Force }
  }
}

if ($Mode -eq 'install') {
  foreach ($p in $links) {
    $s = $ws.CreateShortcut($p)
    $s.TargetPath = $exe
    $s.WorkingDirectory = $workDir
    $s.IconLocation = "$icon,0"
    $s.Description = 'Threat Detector'
    $s.Save()
  }
  foreach ($p in $legacy) { Remove-OwnedLink $p }
  Write-Host 'Shortcuts created.'
} else {
  Get-Process -Name 'Threat Detector' -ErrorAction SilentlyContinue |
    Where-Object { $_.Path -and $_.Path.StartsWith($workDir) } |
    Stop-Process -Force -ErrorAction SilentlyContinue
  Start-Sleep -Milliseconds 800
  foreach ($p in ($links + $legacy)) { Remove-OwnedLink $p }
  Write-Host 'Shortcuts removed.'
}
