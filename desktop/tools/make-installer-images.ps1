# Builds the two pictures of the Windows installer (MSI, WiX UI) in Kumo's style, from icons/kumo.png:
#   packaging/windows/dialog.bmp  493 x 312  welcome and finish pages
#   packaging/windows/banner.bmp  493 x 58   top of the other pages
# WiX writes the page texts in black on fixed places: the left 164 px of dialog.bmp and the right
# part of banner.bmp are Kumo's dark colors, the areas under the text stay light. Only the name
# "Kumo" is drawn (no other words), so the pictures fit any installer language.
# Run from anywhere (Windows PowerShell 5.1 or later): .\desktop\tools\make-installer-images.ps1
# Re-run it when the icon changes, then commit the two files.

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$desktop = Split-Path -Parent $PSScriptRoot
$icon = [System.Drawing.Image]::FromFile((Join-Path $desktop 'icons\kumo.png'))
$outDir = Join-Path $desktop 'packaging\windows'
New-Item -ItemType Directory -Force $outDir | Out-Null

# Colors of the desktop theme (Theme.kt) and the icon's violet.
$surface = [System.Drawing.Color]::FromArgb(0x11, 0x1B, 0x21)
$violet = [System.Drawing.Color]::FromArgb(0x24, 0x16, 0x3A)
$accent = [System.Drawing.Color]::FromArgb(0x00, 0xA8, 0x84)
$text = [System.Drawing.Color]::FromArgb(0xE9, 0xED, 0xEF)
$light = [System.Drawing.Color]::White

function New-Picture([int]$w, [int]$h) {
    # 24-bit: what WiX/Windows Installer expects for these bitmaps.
    $bmp = New-Object System.Drawing.Bitmap $w, $h, ([System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit
    $g.Clear($light)
    return $bmp, $g
}

function Save-Bmp($bmp, [string]$name) {
    $bmp.Save((Join-Path $outDir $name), [System.Drawing.Imaging.ImageFormat]::Bmp)
    $bmp.Dispose()
}

# Welcome / finish page: dark column on the left with the icon and the name, a green edge.
$bmp, $g = New-Picture 493 312
$col = New-Object System.Drawing.Rectangle 0, 0, 164, 312
$grad = New-Object System.Drawing.Drawing2D.LinearGradientBrush $col, $surface, $violet, 90.0
$g.FillRectangle($grad, $col)
$g.FillRectangle((New-Object System.Drawing.SolidBrush $accent), 162, 0, 2, 312)
$g.DrawImage($icon, 22, 70, 120, 120)
$font = New-Object System.Drawing.Font 'Segoe UI Semibold', 20, ([System.Drawing.FontStyle]::Regular), ([System.Drawing.GraphicsUnit]::Pixel)
$fmt = New-Object System.Drawing.StringFormat
$fmt.Alignment = [System.Drawing.StringAlignment]::Center
$g.DrawString('Kumo', $font, (New-Object System.Drawing.SolidBrush $text), (New-Object System.Drawing.RectangleF 0, 202, 162, 30), $fmt)
$g.Dispose(); $grad.Dispose(); $font.Dispose()
Save-Bmp $bmp 'dialog.bmp'

# Other pages: light where WiX writes title and description (left), fading into Kumo's dark
# colors with the icon on the right.
$bmp, $g = New-Picture 493 58
$fade = New-Object System.Drawing.Rectangle 330, 0, 90, 58
$fadeBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush $fade, $light, $surface, 0.0
$g.FillRectangle($fadeBrush, 330, 0, 91, 58)
$dark = New-Object System.Drawing.Drawing2D.LinearGradientBrush (New-Object System.Drawing.Rectangle 420, 0, 73, 58), $surface, $violet, 0.0
$g.FillRectangle($dark, 420, 0, 73, 58)
$g.FillRectangle((New-Object System.Drawing.SolidBrush $accent), 0, 56, 493, 2)
$g.DrawImage($icon, 437, 7, 44, 44)
$g.Dispose(); $fadeBrush.Dispose(); $dark.Dispose()
Save-Bmp $bmp 'banner.bmp'

$icon.Dispose()
Get-ChildItem $outDir -Filter *.bmp | ForEach-Object { '{0}  {1:N0} bytes' -f $_.Name, $_.Length }
