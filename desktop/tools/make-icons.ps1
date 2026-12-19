# Builds the desktop icons from the phone app's icon (the 512 px store icon), so the computer
# app looks exactly like the Android one:
#   icons/kumo.png  512 px, rounded corners (window, taskbar on Linux, .deb menu entry)
#   icons/kumo.ico  16-256 px, PNG frames (Windows: Kumo.exe, MSI, shortcuts)
# Run from anywhere (Windows PowerShell 5.1 or later): .\desktop\tools\make-icons.ps1
# Re-run it whenever the phone icon changes, then commit the two files.

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$desktop = Split-Path -Parent $PSScriptRoot
$source = Join-Path $desktop '..\fastlane\metadata\android\en-US\images\icon.png'
$outDir = Join-Path $desktop 'icons'
New-Item -ItemType Directory -Force $outDir | Out-Null

function New-Canvas([int]$size) {
    $bmp = New-Object System.Drawing.Bitmap $size, $size, ([System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
    $g.Clear([System.Drawing.Color]::Transparent)
    return $bmp, $g
}

# The store icon is a full opaque square: cut it to a rounded square, like the launcher shows it.
$src = [System.Drawing.Image]::FromFile((Resolve-Path $source))
$master, $g = New-Canvas 512
$r = 512 * 0.18
$path = New-Object System.Drawing.Drawing2D.GraphicsPath
$path.AddArc(0, 0, 2 * $r, 2 * $r, 180, 90)
$path.AddArc(512 - 2 * $r, 0, 2 * $r, 2 * $r, 270, 90)
$path.AddArc(512 - 2 * $r, 512 - 2 * $r, 2 * $r, 2 * $r, 0, 90)
$path.AddArc(0, 512 - 2 * $r, 2 * $r, 2 * $r, 90, 90)
$path.CloseFigure()
$brush = New-Object System.Drawing.TextureBrush $src, ([System.Drawing.Drawing2D.WrapMode]::Clamp), (New-Object System.Drawing.RectangleF 0, 0, $src.Width, $src.Height)
$brush.ScaleTransform(512 / $src.Width, 512 / $src.Height)
$g.FillPath($brush, $path)
$g.Dispose(); $brush.Dispose(); $src.Dispose()
$master.Save((Join-Path $outDir 'kumo.png'), [System.Drawing.Imaging.ImageFormat]::Png)

# ICO with PNG frames (supported since Windows Vista), largest last is not required.
$sizes = 16, 20, 24, 32, 40, 48, 64, 96, 128, 256
$frames = foreach ($s in $sizes) {
    $bmp, $g = New-Canvas $s
    $g.DrawImage($master, 0, 0, $s, $s)
    $g.Dispose()
    $ms = New-Object System.IO.MemoryStream
    $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
    , $ms.ToArray()
}
$master.Dispose()

$ico = New-Object System.IO.MemoryStream
$w = New-Object System.IO.BinaryWriter $ico
$w.Write([UInt16]0); $w.Write([UInt16]1); $w.Write([UInt16]$sizes.Count)
$offset = 6 + 16 * $sizes.Count
for ($i = 0; $i -lt $sizes.Count; $i++) {
    $s = $sizes[$i]; $data = $frames[$i]
    $w.Write([byte]($s % 256)); $w.Write([byte]($s % 256)) # 256 is written as 0
    $w.Write([byte]0); $w.Write([byte]0)
    $w.Write([UInt16]1); $w.Write([UInt16]32)
    $w.Write([UInt32]$data.Length); $w.Write([UInt32]$offset)
    $offset += $data.Length
}
foreach ($data in $frames) { $w.Write($data) }
$w.Flush()
[System.IO.File]::WriteAllBytes((Join-Path $outDir 'kumo.ico'), $ico.ToArray())
$w.Dispose()

Get-ChildItem $outDir | ForEach-Object { '{0}  {1:N0} bytes' -f $_.Name, $_.Length }
