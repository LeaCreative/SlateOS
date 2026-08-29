# Regression locks that must stay green before OTA/Ambient DFU / paint edits.
# Usage (from repo root):
#   powershell -File scripts/run_invariant_tests.ps1
#   powershell -File scripts/run_invariant_tests.ps1 -SkipHost
#   powershell -File scripts/run_invariant_tests.ps1 -SkipKotlin
#   powershell -File scripts/run_invariant_tests.ps1 -SkipPaintDrain
#
# Exit 0 only if all selected suites pass.

param(
    [switch]$SkipKotlin,
    [switch]$SkipHost,
    [switch]$SkipPaintDrain,
    [string]$HostBuildDir = "build/host-tests"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$failed = @()

function Find-CMake {
    $cmake = "C:\Program Files\CMake\bin\cmake.exe"
    if (Test-Path $cmake) { return $cmake }
    $cmd = Get-Command cmake -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "cmake not found"
}

if (-not $SkipPaintDrain) {
    Write-Host "=== Invariant 0: paint-in-drain static check ===" -ForegroundColor Cyan
    $py = Get-Command python -ErrorAction SilentlyContinue
    if (-not $py) { $py = Get-Command python3 -ErrorAction SilentlyContinue }
    if (-not $py) {
        $failed += "paint-in-drain (python not found)"
    } else {
        & $py.Source (Join-Path $Root "scripts\check_paint_in_drain.py")
        if ($LASTEXITCODE -ne 0) { $failed += "paint-in-drain" }
    }
}

if (-not $SkipKotlin) {
    Write-Host "=== Invariant 1: OTA N-19 (OtaXferTest) ===" -ForegroundColor Cyan
    if (-not $env:ANDROID_HOME) {
        $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    }
    if (-not $env:JAVA_HOME) {
        $env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot"
    }
    $gradlew = Join-Path $Root "companion\gradlew.bat"
    if (-not (Test-Path $gradlew)) { throw "missing $gradlew" }
    Push-Location (Join-Path $Root "companion")
    try {
        & .\gradlew.bat :sdp-tests:test --tests "slate.ota.OtaXferTest" --console=plain
        if ($LASTEXITCODE -ne 0) { $failed += "OtaXferTest (N-19)" }
    } finally {
        Pop-Location
    }
}

if (-not $SkipHost) {
    Write-Host "=== Invariant 2: Ambient m44 + paint_drain_guard ===" -ForegroundColor Cyan
    $cmake = Find-CMake
    $ctest = Join-Path (Split-Path $cmake) "ctest.exe"

    # Prefer compiler already in the host-tests cache (llvm-mingw DLLs).
    $compilerHint = $null
    $cache = Join-Path $HostBuildDir "CMakeCache.txt"
    if (Test-Path $cache) {
        $line = Select-String -Path $cache -Pattern "^CMAKE_CXX_COMPILER:STRING=(.+)$" |
            Select-Object -First 1
        if ($line) { $compilerHint = $line.Matches.Groups[1].Value }
    }
    if ($compilerHint) {
        $mingwBin = Split-Path -Parent $compilerHint
        if (Test-Path (Join-Path $mingwBin "libc++.dll")) {
            $env:Path = "$mingwBin;$env:Path"
        }
    }

    # Reconfigure so new host targets (paint_drain_guard) appear without a wipe.
    & $cmake -S tests/host -B $HostBuildDir
    if ($LASTEXITCODE -ne 0) { throw "cmake configure failed" }
    & $cmake --build $HostBuildDir --target test_ambient_power_policy --target test_paint_drain_guard --target test_paint_drain_storm
    if ($LASTEXITCODE -ne 0) {
        $failed += "build ambient/paint_drain host tests"
    } else {
        & $ctest --test-dir $HostBuildDir -R "ambient_power_policy|paint_drain_guard|paint_drain_storm" --output-on-failure
        if ($LASTEXITCODE -ne 0) { $failed += "ambient_power_policy|paint_drain_*" }
    }
}

if ($failed.Count -gt 0) {
    Write-Host "INVARIANT TESTS FAILED: $($failed -join ', ')" -ForegroundColor Red
    exit 1
}

Write-Host "INVARIANT TESTS PASSED" -ForegroundColor Green
exit 0
