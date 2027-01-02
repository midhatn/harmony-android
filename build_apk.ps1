# SPDX-License-Identifier: Apache-2.0
<#
.SYNOPSIS
    Standalone builder for "Harmony: Offline Private AI" (midhatn/harmony-android).
    Supports:
      -EngineDir <path>    Stage & verify .so binaries from local harmony-hexagon-v81 repo
      -FetchEngine         Download & SHA-256 verify pinned engine release from GitHub Releases
      -CpuUiOnly           Build & unit-test UI cleanly with zero native .so blobs
#>
[CmdletBinding()]
param(
    [string]$EngineDir = "",
    [switch]$FetchEngine,
    [string]$EngineTag = "",
    [switch]$CpuUiOnly,
    [switch]$SkipShaCheck,
    [switch]$SkipTests,
    [switch]$DebugOnly
)

$ErrorActionPreference = "Stop"
$RepoRoot = $PSScriptRoot
$Gradlew = Join-Path $RepoRoot "gradlew.bat"

# 1. Verify JDK 17/21
if ([string]::IsNullOrWhiteSpace($env:JAVA_HOME) -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $javaCmd = Get-Command java -ErrorAction SilentlyContinue
    if ($javaCmd) {
        $env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $javaCmd.Source)
    } else {
        throw "JAVA_HOME is not set and java was not found in PATH. Install JDK 17 (or 21) and set JAVA_HOME."
    }
}
$env:PATH = (Join-Path $env:JAVA_HOME "bin") + ";" + $env:PATH
Write-Host "[build_apk] JAVA_HOME=$env:JAVA_HOME"

# 2. Verify Android SDK (auto-detect standard Windows Android Studio SDK when env vars are unset)
$sdkDir = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { "" }
if ([string]::IsNullOrWhiteSpace($sdkDir) -or -not (Test-Path $sdkDir)) {
    $defaultSdk = if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA "Android\Sdk" } else { "" }
    if (-not [string]::IsNullOrWhiteSpace($defaultSdk) -and (Test-Path $defaultSdk)) {
        $sdkDir = $defaultSdk
        Write-Host "[build_apk] Auto-detected Android SDK at $sdkDir"
    }
}
if ([string]::IsNullOrWhiteSpace($sdkDir) -or -not (Test-Path $sdkDir)) {
    throw "ANDROID_HOME / ANDROID_SDK_ROOT is not set to a valid Android SDK directory."
}
$env:ANDROID_HOME = $sdkDir
$env:ANDROID_SDK_ROOT = $sdkDir
Set-Content -Path (Join-Path $RepoRoot "local.properties") -Value ("sdk.dir=" + ($sdkDir -replace "\\", "\\\\")) -Encoding ASCII

# 3. Stage verified engine binaries unless -CpuUiOnly
if ($FetchEngine -and [string]::IsNullOrWhiteSpace($EngineTag) -and -not [string]::IsNullOrWhiteSpace($EngineDir) -and -not (Test-Path $EngineDir)) {
    # Allow shorthand `build_apk.ps1 -FetchEngine v3.0.0`
    $EngineTag = $EngineDir
    $EngineDir = ""
}
$fetchScript = Join-Path $RepoRoot "scripts\fetch_engine.ps1"
if ($CpuUiOnly) {
    Write-Host "[build_apk] -CpuUiOnly mode: skipping native .so staging (pure JVM/Compose UI build)."
} elseif (-not [string]::IsNullOrWhiteSpace($EngineDir)) {
    & $fetchScript -EngineDir $EngineDir -SkipShaCheck:$SkipShaCheck
} elseif ($FetchEngine) {
    & $fetchScript -Tag $EngineTag -SkipShaCheck:$SkipShaCheck
} else {
    $stagedEng = Join-Path $RepoRoot "app\src\main\jniLibs\arm64-v8a\libharmony_engine.so"
    if (-not (Test-Path $stagedEng)) {
        Write-Host "[build_apk] No local staged engine found; pass -EngineDir <path>, -FetchEngine, or -CpuUiOnly."
        throw "Engine binaries not staged."
    }
}

# 4. Run Gradle tasks
$tasks = New-Object System.Collections.Generic.List[string]
if (-not $SkipTests) {
    $tasks.Add(":app:testPlayDebugUnitTest")
    $tasks.Add(":app:testSideloadDebugUnitTest")
}
if ($CpuUiOnly -or $DebugOnly) {
    $tasks.Add(":app:assemblePlayDebug")
} else {
    $tasks.Add(":app:lintVitalPlayRelease")
    $tasks.Add(":app:assemblePlayDebug")
    $tasks.Add(":app:assemblePlayDebugAndroidTest")
    $tasks.Add(":app:assembleSideloadDebug")
    $tasks.Add(":app:assemblePlayRelease")
    $tasks.Add(":app:bundlePlayRelease")
    $tasks.Add(":app:assembleSideloadRelease")
}

Push-Location $RepoRoot
try {
    Write-Host "[build_apk] Running $Gradlew $($tasks -join ' ')"
    & $Gradlew @tasks
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

# 5. Mandatory Android 15/16 16 KB page alignment check via zipalign -c -P 16 4
$zipalign = Get-ChildItem (Join-Path $sdkDir "build-tools\*\zipalign.exe") -ErrorAction SilentlyContinue |
    Sort-Object -Descending -Property @{
        Expression = {
            $verStr = ($_.Directory.Name -replace '-.*$', '')
            try { [version]$verStr } catch { [version]'0.0.0' }
        }
    }, @{
        Expression = { $_.Directory.Name -notmatch '-' }
    }, FullName |
    Select-Object -First 1 -ExpandProperty FullName
$apks = @(Get-ChildItem (Join-Path $RepoRoot "app\build\outputs\apk") -Recurse -Filter "*.apk" -ErrorAction SilentlyContinue | Sort-Object FullName)
if ($env:SKIP_ALIGN -eq "1") {
    Write-Warning "[build_apk] SKIP_ALIGN=1 set — 16 KB zipalign verification explicitly SKIPPED."
} elseif (-not $zipalign -or -not (Test-Path $zipalign)) {
    throw "zipalign.exe not found under $sdkDir\build-tools — 16 KB gate cannot run. Install Android build-tools or set SKIP_ALIGN=1 to skip deliberately."
} elseif ($apks.Count -eq 0) {
    throw "No built APKs found under $RepoRoot\app\build\outputs\apk for 16 KB verification."
} else {
    Write-Host "[build_apk] Verifying 16 KB page alignment ($zipalign -c -P 16 4):"
    foreach ($apk in $apks) {
        Write-Host "  -> Checking $($apk.FullName)"
        & $zipalign -c -P 16 4 $apk.FullName | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "16 KB zipalign check FAILED for $($apk.FullName)"
        }
    }
    Write-Host "[build_apk] 16 KB zipalign verification PASSED for all $($apks.Count) APK(s)!"
}

$elfGateScript = Join-Path $RepoRoot "scripts\verify_packaged_apk_elf.py"
if (-not $SkipShaCheck -and (Test-Path $elfGateScript)) {
    $pythonCmd = Get-Command python -ErrorAction SilentlyContinue
    if (-not $pythonCmd) { $pythonCmd = Get-Command python3 -ErrorAction SilentlyContinue }
    if (-not $pythonCmd) {
        throw "python/python3 not found on PATH — full-APK 16 KB ELF & SHA-256 gate cannot run."
    }
    $pkgTargets = @(
        Get-ChildItem (Join-Path $RepoRoot "app\build\outputs\apk") -Recurse -Filter "*.apk" -ErrorAction SilentlyContinue | Where-Object { $_.Name -notlike "*-androidTest.apk" }
        Get-ChildItem (Join-Path $RepoRoot "app\build\outputs\bundle") -Recurse -Filter "*.aab" -ErrorAction SilentlyContinue
    ) | Sort-Object FullName | Select-Object -ExpandProperty FullName
    if ($pkgTargets.Count -gt 0) {
        $baseElfArgs = @("-B", $elfGateScript, "--manifest", (Join-Path $RepoRoot "ENGINE_VERSION.json"), "--enforce-v5-purge")
        if ($CpuUiOnly -or $DebugOnly) { $baseElfArgs += "--allow-missing-required" }
        $readelf = Get-ChildItem (Join-Path $sdkDir "ndk\*\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe") -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
        if ($readelf) { $baseElfArgs += @("--readelf", $readelf) }
        $outputsPrefix = (Join-Path $RepoRoot "app\build\outputs\")
        Write-Host "[build_apk] Running full-APK/AAB 16 KB ELF, DT_NEEDED & SHA-256 gate across $($pkgTargets.Count) artifact(s)..."
        foreach ($pkg in $pkgTargets) {
            $relPkg = ($pkg.Substring($outputsPrefix.Length) -replace "\\", "/")
            $variantName = ""
            if ($relPkg -match '^apk/([^/]+)/([^/]+)/') {
                $flavor = $Matches[1]
                $btype = $Matches[2]
                $variantName = $flavor + $btype.Substring(0, 1).ToUpperInvariant() + $btype.Substring(1)
            } elseif ($relPkg -match '^bundle/([^/]+)/') {
                $variantName = $Matches[1]
            }
            $variantStrippedDir = if ($variantName) { Join-Path $RepoRoot ("app\build\intermediates\stripped_native_libs\" + $variantName) } else { "" }
            if (-not $variantStrippedDir -or -not (Test-Path $variantStrippedDir)) {
                throw "Missing per-variant stripped_native_libs directory for $pkg (resolved variant='$variantName')"
            }
            $pkgElfArgs = @($baseElfArgs) + @("--cmake-lib-dir", $variantStrippedDir, $pkg)
            & $pythonCmd.Source @pkgElfArgs
            if ($LASTEXITCODE -ne 0) {
                throw "Full-APK/AAB 16 KB ELF & SHA-256 gate FAILED for $pkg (exit=$LASTEXITCODE)"
            }
        }
    }
}

Write-Host "[build_apk] Built artifacts:"
$outputs = @(
    Get-ChildItem (Join-Path $RepoRoot "app\build\outputs\apk") -Recurse -Filter "*.apk" -ErrorAction SilentlyContinue
    Get-ChildItem (Join-Path $RepoRoot "app\build\outputs\bundle") -Recurse -Filter "*.aab" -ErrorAction SilentlyContinue
) | Sort-Object FullName
foreach ($f in $outputs) {
    $hash = (Get-FileHash -Algorithm SHA256 $f.FullName).Hash.ToLower()
    Write-Host ("{0} ({1} B) SHA256={2}" -f $f.FullName, $f.Length, $hash)
}
