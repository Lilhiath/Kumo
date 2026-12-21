# One MSI in six languages: embeds each language transform (made by torch from the same MSI linked
# with another culture) as a sub-storage named by its language id, and lists the languages in the
# package's Template. Windows Installer then applies by itself the transform of the user's
# language when the MSI is opened; any other language gets the base (English).
# Called by the localizeMsi task (build.gradle.kts): -Msi base.msi -Platform x64 -Transforms '1040=it.mst;...'
param(
    [Parameter(Mandatory = $true)] [string] $Msi,
    [Parameter(Mandatory = $true)] [string] $Platform,
    [Parameter(Mandatory = $true)] [int] $BaseLanguage,
    [Parameter(Mandatory = $true)] [string] $Transforms
)
$ErrorActionPreference = 'Stop'

function Invoke($obj, [string] $name, [object[]] $params = @()) {
    $obj.GetType().InvokeMember($name, [Reflection.BindingFlags]::InvokeMethod, $null, $obj, $params)
}
function SetProp($obj, [string] $name, [object[]] $params) {
    [void] $obj.GetType().InvokeMember($name, [Reflection.BindingFlags]::SetProperty, $null, $obj, $params)
}

$installer = New-Object -ComObject WindowsInstaller.Installer
$db = Invoke $installer 'OpenDatabase' @($Msi, 1)  # msiOpenDatabaseModeTransact
$languages = @($BaseLanguage)
foreach ($t in $Transforms.Split(';')) {
    $lcid, $path = $t.Split('=', 2)
    if (-not (Test-Path -LiteralPath $path)) { throw "Missing transform $path" }
    $view = Invoke $db 'OpenView' @('SELECT `Name`, `Data` FROM `_Storages`')
    [void] (Invoke $view 'Execute')
    $rec = Invoke $installer 'CreateRecord' @(2)
    SetProp $rec 'StringData' @(1, $lcid)
    [void] (Invoke $rec 'SetStream' @(2, (Resolve-Path -LiteralPath $path).Path))
    [void] (Invoke $view 'Modify' @(3, $rec))  # msiViewModifyAssign
    [void] (Invoke $view 'Close')
    $languages += [int] $lcid
}
$summary = $db.GetType().InvokeMember('SummaryInformation', [Reflection.BindingFlags]::GetProperty, $null, $db, @(4))
$template = "$Platform;" + ($languages -join ',')
SetProp $summary 'Property' @(7, $template)  # PID_TEMPLATE
[void] (Invoke $summary 'Persist')
[void] (Invoke $db 'Commit')
[void] [Runtime.InteropServices.Marshal]::FinalReleaseComObject($db)
Write-Output "Template: $template"
