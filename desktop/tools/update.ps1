# Installs the last release, opens it, and updates it to the installer given the
# way the app does (WindowsInstaller): the new version has to come up by itself.
param([string]$Msi, [int]$Build)
$ErrorActionPreference = 'Stop'
$old = Join-Path $env:RUNNER_TEMP 'last-release.msi'
$latest = Invoke-RestMethod 'https://api.github.com/repos/alayshoo/nuo/releases/latest' -Headers @{ Authorization = "Bearer $env:GITHUB_TOKEN" }
# Built again, or overtaken by a later one: the installer only goes up.
if ([int]($latest.tag_name -replace '^build-') -ge $Build) { Write-Host "$($latest.tag_name) is out already: nothing to update."; exit 0 }
$asset = $latest.assets | Where-Object { $_.name -like '*.msi' }
Invoke-WebRequest $asset.browser_download_url -OutFile $old
$r = Start-Process msiexec.exe -Wait -PassThru -ArgumentList "/i `"$old`" /qn /norestart"
if ($r.ExitCode -ne 0) { throw "The last release didn't install: $($r.ExitCode)" }
$exe = Get-ChildItem $env:LOCALAPPDATA, $env:ProgramFiles -Recurse -Filter Nuo.exe -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
Write-Host "Installed $($asset.name) as $exe, version $((Get-Item $exe).VersionInfo.FileVersion)"
Start-Process $exe
Start-Sleep 10
if (-not (Get-Process | Where-Object { $_.Path -eq $exe })) { throw "The last release didn't start." }

# In a folder with a space in its name, as a user's can be.
$dir = New-Item -ItemType Directory -Force (Join-Path $env:RUNNER_TEMP 'an update')
Copy-Item $Msi "$dir\nuo.msi"
$env:NUO_TEST_MSI = "$dir\nuo.msi"; $env:NUO_TEST_EXE = $exe
# --rerun: Gradle doesn't count the variables above, and would take an earlier run's result from its cache.
./gradlew.bat test --rerun --tests '*UpdateTest.overTheInstalledOne' --console=plain
if ($LASTEXITCODE -ne 0) { throw 'The update was not started.' }
Start-Sleep 3
if ((Get-Item $exe).VersionInfo.FileVersion -like "*.$Build*") { throw "It didn't wait for the app to close." }
Get-Process | Where-Object { $_.Path -eq $exe } | Stop-Process -Force

foreach ($n in 1..90) {
  Start-Sleep 1
  $up = (Test-Path $exe) -and ((Get-Item $exe).VersionInfo.FileVersion -like "*.$Build*") -and (Get-Process | Where-Object { $_.Path -eq $exe })
  if ($up) { break }
}
if (-not $up) { throw "The new version didn't come up; there is $((Get-Item $exe -ErrorAction SilentlyContinue).VersionInfo.FileVersion)" }
Write-Host "Updated to $((Get-Item $exe).VersionInfo.FileVersion) after $n s, and open."
Get-Process | Where-Object { $_.Path -eq $exe } | Stop-Process -Force
