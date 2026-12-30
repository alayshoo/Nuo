# Starts the app with made-up data and takes pictures of the screen: as it
# opens, filling the screen, moved by its bar, and shut. Fails if it doesn't
# come up or doesn't close.
param([string]$Exe, [string]$Out)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
Add-Type @'
using System; using System.Runtime.InteropServices;
public static class W {
  [StructLayout(LayoutKind.Sequential)] public struct R { public int L, T, Rt, B; }
  [DllImport("user32")] public static extern bool ShowWindow(IntPtr h, int n);
  [DllImport("user32")] public static extern bool GetWindowRect(IntPtr h, out R r);
  [DllImport("user32")] public static extern bool GetClientRect(IntPtr h, out R r);
  [DllImport("user32")] public static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32")] public static extern bool SetCursorPos(int x, int y);
  [DllImport("user32")] public static extern void mouse_event(uint f, int x, int y, uint d, UIntPtr e);
  [DllImport("user32")] public static extern bool GetWindowDisplayAffinity(IntPtr h, out uint a);
}
'@
New-Item -ItemType Directory -Force $Out | Out-Null
function Shot($name) {
  Start-Sleep 3
  $b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
  $i = New-Object System.Drawing.Bitmap $b.Width, $b.Height
  [System.Drawing.Graphics]::FromImage($i).CopyFromScreen(0, 0, 0, 0, $i.Size)
  $i.Save("$Out\$name.png")
}
function Place($what) {
  $r = New-Object W+R; $c = New-Object W+R; $a = 0
  [W]::GetWindowRect($h, [ref]$r) | Out-Null; [W]::GetClientRect($h, [ref]$c) | Out-Null; [W]::GetWindowDisplayAffinity($h, [ref]$a) | Out-Null
  Write-Host "${what}: window $($r.L),$($r.T) $($r.Rt - $r.L)x$($r.B - $r.T), page $($c.Rt)x$($c.B), capture affinity $a"
  $r
}
$env:NUO_HOME = Join-Path $env:RUNNER_TEMP 'nuo-look'
New-Item -ItemType Directory -Force $env:NUO_HOME | Out-Null
# Hidden from screenshots, there'd be nothing to see.
[IO.File]::WriteAllText("$env:NUO_HOME\computer.json", '{"hide_from_capture":false}')
Start-Process $Exe -ArgumentList '--demo' -RedirectStandardError "$Out\stderr.txt" -RedirectStandardOutput "$Out\stdout.txt"
$h = [IntPtr]::Zero
foreach ($n in 1..60) {
  Start-Sleep 1
  # The launcher may start the app as a process of its own.
  $p = Get-Process | Where-Object { $_.MainWindowTitle -eq 'Nuo' } | Select-Object -First 1
  if ($p) { $h = $p.MainWindowHandle; break }
}
if ($h -eq [IntPtr]::Zero) { Get-Content "$Out\stderr.txt"; throw 'No window came up.' }
[W]::SetForegroundWindow($h) | Out-Null
Shot 'opened'; $r = Place 'opened'
# By the bar, as a hand would.
$x = $r.L + 500; $y = $r.T + 15
[W]::SetCursorPos($x, $y) | Out-Null; Start-Sleep -Milliseconds 300
[W]::mouse_event(2, 0, 0, 0, [UIntPtr]::Zero); Start-Sleep -Milliseconds 300
foreach ($n in 1..10) { [W]::SetCursorPos($x - 6 * $n, $y + 4 * $n) | Out-Null; Start-Sleep -Milliseconds 30 }
[W]::mouse_event(4, 0, 0, 0, [UIntPtr]::Zero); Start-Sleep 1
$m = Place 'moved'
if ($m.L -eq $r.L -and $m.T -eq $r.T) { throw 'The bar does not move the window.' }
# A click still works afterwards: on Notes.
[W]::SetCursorPos($m.L + 90, $m.T + 129) | Out-Null; Start-Sleep -Milliseconds 300
[W]::mouse_event(2, 0, 0, 0, [UIntPtr]::Zero); [W]::mouse_event(4, 0, 0, 0, [UIntPtr]::Zero)
Shot 'notes'
[W]::ShowWindow($h, 3) | Out-Null
Shot 'maximized'; Place 'maximized' | Out-Null
[W]::ShowWindow($h, 9) | Out-Null; Start-Sleep 1; Place 'restored' | Out-Null
$p.CloseMainWindow() | Out-Null
if (-not $p.WaitForExit(15000)) { $p.Kill(); throw "It didn't close." }
Get-Content "$Out\stderr.txt"
