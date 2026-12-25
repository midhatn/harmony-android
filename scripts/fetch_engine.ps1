# SPDX-License-Identifier: Apache-2.0
<#
.SYNOPSIS
    Stages and SHA-256-verifies native Harmony engine + Hexagon DSP `.so` binaries
    defined in ENGINE_VERSION.json from either a local harmony-hexagon-v81 checkout
    or GitHub Releases.
#>
[CmdletBinding()]
param(
    [string]$EngineDir = "",
    [string]$Tag = "",
    [switch]$SkipShaCheck
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
$ManifestPath = Join-Path $RepoRoot "ENGINE_VERSION.json"
if (-not (Test-Path $ManifestPath)) {
    throw "ENGINE_VERSION.json not found at $ManifestPath"
}
$Manifest = Get-Content $ManifestPath -Raw | ConvertFrom-Json
if ([string]::IsNullOrWhiteSpace($Tag)) {
    $Tag = $Manifest.engine_release_tag
}

$DefaultSymbolsFilename = "harmony-native-debug-symbols-arm64-v8a.zip"
$SymbolsStageRel = "app/src/main/nativeDebugSymbols"
$SymbolsArchiveStageRel = "app/build/harmony-engine-symbols/harmony-native-debug-symbols-arm64-v8a.zip"
$SymbolMemberRegex = '^(arm64-v8a|armeabi-v7a|x86_64|x86)/[A-Za-z0-9._-]+\.so\.(dbg|sym)$'
$MaxSymbolMemberBytes = 64MB
$MaxSymbolTotalBytes = 256MB

function Verify-Digest {
    param(
        [string]$SrcFile,
        [string]$ExpectedSha
    )
    $actualSha = (Get-FileHash -Algorithm SHA256 $SrcFile).Hash.ToLower()
    if (-not $SkipShaCheck) {
        if ([string]::IsNullOrWhiteSpace($ExpectedSha) -or -not ($ExpectedSha.Trim() -match '^[0-9a-fA-F]{64}$')) {
            throw "Missing or malformed SHA-256 digest for $(Split-Path -Leaf $SrcFile)! (fail-closed; pass -SkipShaCheck to override locally)"
        }
        if ($actualSha -ne $ExpectedSha.Trim().ToLower()) {
            throw "SHA-256 mismatch for $(Split-Path -Leaf $SrcFile)! Expected $ExpectedSha, got $actualSha"
        }
    }
    return $actualSha
}

function Verify-And-Stage {
    param(
        [string]$SrcFile,
        [string]$DstRel,
        [string]$ExpectedSha,
        [bool]$Required
    )
    if (-not (Test-Path $SrcFile)) {
        if ($Required) { throw "Missing required engine binary: $SrcFile" }
        Write-Host "[fetch_engine] Optional binary not present, skipping: $SrcFile"
        return
    }
    $actualSha = Verify-Digest -SrcFile $SrcFile -ExpectedSha $ExpectedSha
    $dstAbs = Join-Path $RepoRoot ($DstRel -replace "/", "\")
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dstAbs) | Out-Null
    Copy-Item -Force $SrcFile $dstAbs
    $len = (Get-Item $dstAbs).Length
    Write-Host "[fetch_engine] Verified & staged -> $DstRel ($len B, SHA256=$actualSha)"
}

function Clear-Staged-Symbols {
    $stageAbs = Join-Path $RepoRoot ($SymbolsStageRel -replace "/", "\")
    if (Test-Path $stageAbs) {
        Remove-Item -Recurse -Force $stageAbs
    }
    $archiveDst = Join-Path $RepoRoot ($SymbolsArchiveStageRel -replace "/", "\")
    if (Test-Path $archiveDst) {
        Remove-Item -Force $archiveDst
    }
}

function Verify-And-Stage-SymbolsZip {
    param(
        [string]$SrcZip,
        [string]$ExpectedSha,
        [bool]$Required
    )
    if (-not (Test-Path $SrcZip)) {
        Clear-Staged-Symbols
        if ($Required) { throw "Missing required native debug symbols archive: $SrcZip" }
        Write-Host "[fetch_engine] Optional native debug symbols archive not present, skipping: $SrcZip"
        return
    }
    $actualSha = Verify-Digest -SrcFile $SrcZip -ExpectedSha $ExpectedSha
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $stageAbs = Join-Path $RepoRoot ($SymbolsStageRel -replace "/", "\")
    if (Test-Path $stageAbs) {
        Remove-Item -Recurse -Force $stageAbs
    }
    New-Item -ItemType Directory -Force -Path $stageAbs | Out-Null

    $extracted = 0
    [int64]$totalBytes = 0
    $zip = [System.IO.Compression.ZipFile]::OpenRead($SrcZip)
    try {
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName.EndsWith("/") -or $entry.FullName.EndsWith("\")) { continue }
            $norm = $entry.FullName -replace "\\", "/"
            if (-not ($norm -match $SymbolMemberRegex)) {
                throw "Refusing unexpected entry in native debug symbols zip: $($entry.FullName)"
            }
            if ($entry.Length -le 0 -or $entry.Length -gt $MaxSymbolMemberBytes) {
                throw "Invalid member size in native debug symbols zip ($norm : $($entry.Length) B)"
            }
            $totalBytes += $entry.Length
            if ($totalBytes -gt $MaxSymbolTotalBytes) {
                throw "Native debug symbols zip exceeded $MaxSymbolTotalBytes B safety cap"
            }
            $ms = New-Object System.IO.MemoryStream
            try {
                $es = $entry.Open()
                try { $es.CopyTo($ms) } finally { $es.Dispose() }
                $bytes = $ms.ToArray()
            } finally {
                $ms.Dispose()
            }
            if ($bytes.Length -lt 4 -or $bytes[0] -ne 0x7F -or $bytes[1] -ne 0x45 -or $bytes[2] -ne 0x4C -or $bytes[3] -ne 0x46) {
                throw "Non-ELF payload in native debug symbols zip: $norm"
            }
            $outFile = Join-Path $stageAbs ($norm -replace "/", "\")
            New-Item -ItemType Directory -Force -Path (Split-Path -Parent $outFile) | Out-Null
            [System.IO.File]::WriteAllBytes($outFile, $bytes)
            $extracted++
        }
    } finally {
        $zip.Dispose()
    }
    if ($extracted -eq 0) {
        throw "Native debug symbols archive contained zero valid .so.dbg/.so.sym entries: $SrcZip"
    }
    $archiveDst = Join-Path $RepoRoot ($SymbolsArchiveStageRel -replace "/", "\")
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $archiveDst) | Out-Null
    Copy-Item -Force $SrcZip $archiveDst
    $zipLen = (Get-Item $SrcZip).Length
    Write-Host "[fetch_engine] Verified & staged $extracted native debug symbol file(s) -> $SymbolsStageRel ($zipLen B zip, SHA256=$actualSha)"
}

$symbolsArt = $null
if ($Manifest.artifacts.PSObject.Properties["native_debug_symbols"]) {
    $symbolsArt = $Manifest.artifacts.native_debug_symbols
} elseif ($Manifest.PSObject.Properties["native_debug_symbols"]) {
    $symbolsArt = $Manifest.native_debug_symbols
}

$entries = [System.Collections.ArrayList]@($Manifest.artifacts.PSObject.Properties | Where-Object { $_.Name -ne "native_debug_symbols" } | ForEach-Object { $_.Value })
$seenStages = @{}
foreach ($e in $entries) { $seenStages[$e.stage_relpath] = $true }
# Day-One bare-metal Waraqa Arabic OCR engine + packed weights (fallback entries when manifest omits them)
$waraqaFallbacks = @(
    [PSCustomObject]@{
        filename      = "libharmony_ocr_engine.so"
        local_relpath = "src_ocr/build/libharmony_ocr_engine.so"
        stage_relpath = "app/src/main/jniLibs/arm64-v8a/libharmony_ocr_engine.so"
        sha256        = "fc5fca55a9d12c1512145f4c14832ce4642afc03eec555701be8149d18ef3dd1"
        required      = $true
    },
    [PSCustomObject]@{
        filename      = "waraqa_v1_q8.q4ocr"
        local_relpath = "hw_quant/ocr/out/waraqa_v1_q8.q4ocr"
        stage_relpath = "app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr"
        sha256        = "764b34cffdcbf8c542738409bee86b0568e49387a353e13feeae38615b514c7a"
        required      = $true
    }
)
foreach ($w in $waraqaFallbacks) {
    if (-not $seenStages.ContainsKey($w.stage_relpath)) {
        [void]$entries.Add($w)
    }
}

$MaxDownloadBytes = 128MB
if (-not [string]::IsNullOrWhiteSpace($EngineDir)) {
    $resolvedEngine = (Resolve-Path $EngineDir).Path
    Write-Host "[fetch_engine] Staging from local engine repo: $resolvedEngine"
    foreach ($art in $entries) {
        $cand = Join-Path $resolvedEngine ($art.local_relpath -replace "/", "\")
        if (-not (Test-Path $cand) -and $art.PSObject.Properties["fallback_local_relpath"]) {
            $cand = Join-Path $resolvedEngine ($art.fallback_local_relpath -replace "/", "\")
        }
        Verify-And-Stage -SrcFile $cand -DstRel $art.stage_relpath -ExpectedSha $art.sha256 -Required ([bool]$art.required)
    }
    if ($null -ne $symbolsArt) {
        $symRel = if ($symbolsArt.PSObject.Properties["local_relpath"] -and -not [string]::IsNullOrWhiteSpace($symbolsArt.local_relpath)) {
            $symbolsArt.local_relpath
        } else {
            "dist/$($symbolsArt.filename)"
        }
        $symReq = if ($symbolsArt.PSObject.Properties["required"]) { [bool]$symbolsArt.required } else { $false }
        Verify-And-Stage-SymbolsZip -SrcZip (Join-Path $resolvedEngine ($symRel -replace "/", "\")) -ExpectedSha $symbolsArt.sha256 -Required $symReq
    } elseif ($SkipShaCheck) {
        $localSym = Join-Path $resolvedEngine ("dist\" + $DefaultSymbolsFilename)
        if (Test-Path $localSym) {
            Verify-And-Stage-SymbolsZip -SrcZip $localSym -ExpectedSha "" -Required $false
        } else {
            Clear-Staged-Symbols
            Write-Host "[fetch_engine] Optional local debug symbols archive not found at $localSym, skipping."
        }
    } else {
        Clear-Staged-Symbols
    }
} else {
    $engineRepo = ([string]$Manifest.engine_repo).TrimEnd("/")
    if (-not $engineRepo.StartsWith("https://", [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing non-HTTPS engine_repo URL: $engineRepo"
    }
    $baseUrl = "$engineRepo/releases/download/$Tag"
    $tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("harmony-engine-" + [System.Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
    Write-Host "[fetch_engine] Downloading engine release '$Tag' from $baseUrl"
    try {
        foreach ($art in $entries) {
            $url = "$baseUrl/$($art.filename)"
            if (-not $url.StartsWith("https://", [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "Refusing non-HTTPS artifact URL: $url"
            }
            $dlPath = Join-Path $tmpDir $art.filename
            try {
                Invoke-WebRequest -Uri $url -OutFile $dlPath -TimeoutSec 60 -UseBasicParsing
                $dlLen = (Get-Item $dlPath).Length
                if ($dlLen -gt $MaxDownloadBytes) {
                    throw "Downloaded artifact exceeded $MaxDownloadBytes B safety cap ($dlLen B)"
                }
            } catch {
                if ([bool]$art.required) {
                    throw "Failed downloading required artifact $url : $($_.Exception.Message)"
                }
                Write-Host "[fetch_engine] Optional artifact unavailable at $url, skipping."
                continue
            }
            Verify-And-Stage -SrcFile $dlPath -DstRel $art.stage_relpath -ExpectedSha $art.sha256 -Required ([bool]$art.required)
        }
        if ($null -ne $symbolsArt) {
            $symName = if ($symbolsArt.PSObject.Properties["filename"] -and -not [string]::IsNullOrWhiteSpace($symbolsArt.filename)) {
                [string]$symbolsArt.filename
            } else {
                $DefaultSymbolsFilename
            }
            $symUrl = "$baseUrl/$symName"
            if (-not $symUrl.StartsWith("https://", [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "Refusing non-HTTPS artifact URL: $symUrl"
            }
            $symDl = Join-Path $tmpDir $symName
            $symReq = if ($symbolsArt.PSObject.Properties["required"]) { [bool]$symbolsArt.required } else { $false }
            $symDownloaded = $false
            try {
                Invoke-WebRequest -Uri $symUrl -OutFile $symDl -TimeoutSec 60 -UseBasicParsing
                $symLen = (Get-Item $symDl).Length
                if ($symLen -gt $MaxDownloadBytes) {
                    throw "Downloaded artifact exceeded $MaxDownloadBytes B safety cap ($symLen B)"
                }
                $symDownloaded = $true
            } catch {
                Clear-Staged-Symbols
                if ($symReq) {
                    throw "Failed downloading required debug symbols $symUrl : $($_.Exception.Message)"
                }
                Write-Host "[fetch_engine] Optional native debug symbols unavailable at $symUrl, skipping."
            }
            if ($symDownloaded) {
                Verify-And-Stage-SymbolsZip -SrcZip $symDl -ExpectedSha $symbolsArt.sha256 -Required $symReq
            }
        } else {
            Clear-Staged-Symbols
            Write-Host "[fetch_engine] Optional native debug symbols archive not pinned in ENGINE_VERSION.json for '$Tag', skipping."
        }
    } finally {
        Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue
    }
}

$assetsEv = Join-Path $RepoRoot "app\src\main\assets\ENGINE_VERSION.json"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $assetsEv) | Out-Null
Copy-Item -Force $ManifestPath $assetsEv
Write-Host "[fetch_engine] Synced ENGINE_VERSION.json -> app/src/main/assets/ENGINE_VERSION.json"
