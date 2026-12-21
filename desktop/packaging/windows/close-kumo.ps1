# Run by the MSI before Kumo's files are replaced (see msiResources in build.gradle.kts): if Kumo is
# running for this user, asks it to quit (an empty request file, see Instance.kt) and waits up to
# 30 s for its lock to be released. Then the update goes on; Kumo is reopened at the end.
# A Kumo that can't be asked (versions before 0.1.3, or one that doesn't answer) and its Tor are
# then ended if they still run from the installed folder, so Windows never stops the update with
# "files in use". The database survives this like a power cut (every change is a transaction).
# Only processes started from the folders of the installed Kumo (Uninstall registry entries, or
# KUMO_INSTALL_DIRS in tests) are touched: never a portable Kumo or anything else.
# It goes into the MSI as one line: lines are joined with spaces, so every statement ends with ';'
# or a closing brace, and there are no square brackets or double quotes (MSI formatting, quoting).
$d = Join-Path $env:APPDATA 'Kumo';
$l = Join-Path $d 'instance.lock';
function Held {
  if (-not (Test-Path -LiteralPath $l)) { return $false };
  try { $f = New-Object IO.FileStream($l, 'Open', 'ReadWrite', 'ReadWrite') } catch { return $true };
  try { $f.Lock(0, 1); $f.Unlock(0, 1); return $false } catch { return $true } finally { $f.Close() }
};
if (Held) {
  New-Item -ItemType File -Force -Path (Join-Path $d 'quit-for-update') | Out-Null;
  $i = 0;
  while ((Held) -and $i -lt 120) { Start-Sleep -Milliseconds 250; $i++ }
};
if ($env:KUMO_INSTALL_DIRS) { $dirs = @($env:KUMO_INSTALL_DIRS -split ';' | Where-Object { $_ }) } else {
  $dirs = @(Get-ItemProperty -Path 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*', 'HKLM:\Software\Microsoft\Windows\CurrentVersion\Uninstall\*' -ErrorAction SilentlyContinue | Where-Object { $_.DisplayName -eq 'Kumo' -and $_.InstallLocation } | ForEach-Object { $_.InstallLocation })
};
$dirs = @($dirs | ForEach-Object { $_.TrimEnd('\') + '\' } | Where-Object { $_.Length -gt 4 });
function Mine { Get-Process -ErrorAction SilentlyContinue | Where-Object { $p = $_.Path; $p -and @($dirs | Where-Object { $p.StartsWith($_, 'OrdinalIgnoreCase') }).Count -gt 0 } };
$left = @(Mine);
if ($left.Count -gt 0) {
  $left | Where-Object { $_.ProcessName -eq 'Kumo' } | Stop-Process -Force -ErrorAction SilentlyContinue;
  Start-Sleep -Milliseconds 500;
  @(Mine) | Stop-Process -Force -ErrorAction SilentlyContinue;
  @(Mine) | Wait-Process -Timeout 10 -ErrorAction SilentlyContinue
}
