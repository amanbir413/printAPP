# TonerPrint Android printing diagnostic capture
$ErrorActionPreference = 'Stop'
$ProjectRoot = $PSScriptRoot
$DiagnosticsRoot = Join-Path $ProjectRoot 'diagnostics'

function Find-Adb {
    $candidates = [System.Collections.Generic.List[string]]::new()
    $localProperties = Join-Path $ProjectRoot 'local.properties'
    if (Test-Path -LiteralPath $localProperties) {
        $sdkLine = Get-Content -LiteralPath $localProperties | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($sdkLine) {
            $sdkPath = ($sdkLine -replace '^\s*sdk\.dir\s*=\s*', '').Trim()
            $sdkPath = $sdkPath -replace '\\\\', '\' -replace '\\:', ':'
            $candidates.Add((Join-Path $sdkPath 'platform-tools\adb.exe'))
        }
    }
    foreach ($name in @('ANDROID_SDK_ROOT', 'ANDROID_HOME')) {
        $sdkPath = [Environment]::GetEnvironmentVariable($name)
        if ($sdkPath) { $candidates.Add((Join-Path $sdkPath 'platform-tools\adb.exe')) }
    }
    $pathAdb = Get-Command 'adb.exe' -ErrorAction SilentlyContinue
    if ($pathAdb) { $candidates.Add($pathAdb.Source) }
    foreach ($candidate in ($candidates | Select-Object -Unique)) {
        if (Test-Path -LiteralPath $candidate) { return (Resolve-Path -LiteralPath $candidate).Path }
    }
    throw "Could not find adb.exe. Install Android SDK Platform-Tools or add its platform-tools folder to PATH. Checked local.properties, ANDROID_SDK_ROOT, ANDROID_HOME and PATH."
}

try { $adb = Find-Adb } catch { Write-Host $_ -ForegroundColor Red; exit 1 }
Write-Host "Using adb: $adb"
Write-Host 'Checking connected Android devices...'
$deviceOutput = & $adb devices -l 2>&1
$deviceOutput | ForEach-Object { Write-Host $_ }
$deviceLines = @($deviceOutput | Where-Object { $_ -match '^\S+\s+(device|unauthorized|offline)\b' })
$authorized = @($deviceLines | Where-Object { $_ -match '^\S+\s+device\b' })
if ($authorized.Count -eq 0) {
    if ($deviceLines | Where-Object { $_ -match '\bunauthorized\b' }) {
        Write-Host "The phone is connected but unauthorized. Unlock it, accept the 'Allow USB debugging?' prompt, optionally check 'Always allow', then run this script again." -ForegroundColor Yellow
    } else {
        Write-Host 'No authorized phone is connected. Connect it with a data-capable USB cable, unlock it, enable USB debugging in Developer options, then run this script again.' -ForegroundColor Yellow
    }
    exit 2
}
if ($authorized.Count -gt 1) {
    Write-Host 'More than one authorized device is connected:' -ForegroundColor Yellow
    $authorized | ForEach-Object { Write-Host $_ }
    $serial = Read-Host 'Enter the serial number for your physical phone'
    if (-not ($authorized | Where-Object { $_ -match ('^' + [regex]::Escape($serial) + '\s') })) { Write-Host 'That serial is not in the authorized device list.' -ForegroundColor Red; exit 2 }
} else { $serial = ($authorized[0] -split '\s+')[0] }

$stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$outDir = Join-Path $DiagnosticsRoot $stamp
New-Item -ItemType Directory -Path $outDir -Force | Out-Null
Write-Host "Diagnostics will be saved in: $outDir"

& $adb -s $serial shell dumpsys print 2>&1 | Out-File -FilePath (Join-Path $outDir 'print-before.txt') -Encoding utf8
& $adb -s $serial shell pm list packages -f 2>&1 | Out-File -FilePath (Join-Path $outDir 'packages-all.txt') -Encoding utf8
Get-Content (Join-Path $outDir 'packages-all.txt') | Select-String -Pattern 'print|canon|mopria|ipp' -CaseSensitive:$false | ForEach-Object { $_.Line } | Out-File -FilePath (Join-Path $outDir 'packages-print-related.txt') -Encoding utf8
$serviceInfo = @(
    '=== secure enabled_print_services ==='
    (& $adb -s $serial shell settings get secure enabled_print_services 2>&1)
    '=== secure print_service ==='
    (& $adb -s $serial shell settings get secure print_service 2>&1)
    '=== secure print_service_search_uri ==='
    (& $adb -s $serial shell settings get secure print_service_search_uri 2>&1)
)
$serviceInfo | Out-File -FilePath (Join-Path $outDir 'enabled-print-services.txt') -Encoding utf8

& $adb -s $serial logcat -b all -c
$logFile = Join-Path $outDir 'logcat-all.txt'
$errorFile = Join-Path $outDir 'logcat-stderr.txt'
$argumentLine = "-s $serial logcat -b all -v threadtime"
$logProcess = Start-Process -FilePath $adb -ArgumentList $argumentLine -PassThru -WindowStyle Hidden -RedirectStandardOutput $logFile -RedirectStandardError $errorFile
Start-Sleep -Seconds 2
if ($logProcess.HasExited) {
    Write-Host "adb logcat exited early. See $errorFile" -ForegroundColor Red
    exit 3
}
Write-Host ''
Write-Host 'Log capture is running.' -ForegroundColor Green
Write-Host 'On your phone, open TonerPrint, tap Print, select the Canon printer if needed, and reproduce “Sync failed”.'
Read-Host 'After the error is visible on the phone, return here and press ENTER to stop capture' | Out-Null

if (-not $logProcess.HasExited) { Stop-Process -Id $logProcess.Id -Force -ErrorAction SilentlyContinue }
try { $logProcess.WaitForExit() } catch { }
& $adb -s $serial shell dumpsys print 2>&1 | Out-File -FilePath (Join-Path $outDir 'print-after.txt') -Encoding utf8
$filter = 'TonerPrint|PrintManager|PrintSpooler|PrintDocumentAdapter|Canon|Mopria|IPP|\bPDF\b|Exception|\bError\b|\bFailed\b|failure|sync failed'
if (Test-Path -LiteralPath $logFile) {
    Select-String -Path $logFile -Pattern $filter -CaseSensitive:$false | ForEach-Object { $_.Line } | Out-File -FilePath (Join-Path $outDir 'logcat-filtered.txt') -Encoding utf8
}
Write-Host ''
Write-Host 'Capture complete.' -ForegroundColor Green
Write-Host "Unfiltered log: $logFile"
Write-Host "Filtered log:   $(Join-Path $outDir 'logcat-filtered.txt')"
Write-Host "Print state before: $(Join-Path $outDir 'print-before.txt')"
Write-Host "Print state after:  $(Join-Path $outDir 'print-after.txt')"
Write-Host "Packages/services are also recorded in $outDir"
