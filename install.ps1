# Builds Overtime's setup .exe and runs it silently, updating the copy installed for the current user
# (shortcuts and "Open with" included). Closes Overtime if it's running. Needs Inno Setup 6.
#
#   powershell -ExecutionPolicy Bypass -File .\install.ps1

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

Write-Host 'Building the Overtime setup...'
& .\gradlew.bat :composeApp:packageSetup --console=plain
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }

$setup = Get-ChildItem '.\installer\output\Overtime-*-setup.exe' | Sort-Object LastWriteTime | Select-Object -Last 1
Write-Host "Installing with $($setup.Name)..."
$run = Start-Process -FilePath $setup.FullName -ArgumentList '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART' -Wait -PassThru
if ($run.ExitCode -ne 0) { throw "Setup failed with exit code $($run.ExitCode)" }

# Make Explorer pick up a changed app icon instead of showing the cached one.
Start-Process -FilePath "$env:SystemRoot\System32\ie4uinit.exe" -ArgumentList '-show' -NoNewWindow -Wait -ErrorAction SilentlyContinue

Write-Host 'Done. Overtime is on the desktop and in the Start menu.'
