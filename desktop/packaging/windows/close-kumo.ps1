# Run by the MSI before Kumo's files are replaced (see msiResources in build.gradle.kts): if Kumo is
# running for this user, asks it to quit (an empty request file, see Instance.kt) and waits up to
# 30 s for its lock to be released. Then the update goes on; Kumo is reopened at the end.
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
}
