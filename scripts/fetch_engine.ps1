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
    $actualSha = (Get-FileHash -Algorithm SHA256 $SrcFile).Hash.ToLower()
    if (-not $SkipShaCheck) {
        if ([string]::IsNullOrWhiteSpace($ExpectedSha) -or -not ($ExpectedSha.Trim() -match '^[0-9a-fA-F]{64}$')) {
            throw "Missing or malformed SHA-256 digest for $(Split-Path -Leaf $SrcFile)! (fail-closed; pass -SkipShaCheck to override locally)"
        }
        if ($actualSha -ne $ExpectedSha.Trim().ToLower()) {
            throw "SHA-256 mismatch for $(Split-Path -Leaf $SrcFile)! Expected $ExpectedSha, got $actualSha"
        }
    }
    $dstAbs = Join-Path $RepoRoot ($DstRel -replace "/", "\")
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dstAbs) | Out-Null
    Copy-Item -Force $SrcFile $dstAbs
    $len = (Get-Item $dstAbs).Length
    Write-Host "[fetch_engine] Verified & staged -> $DstRel ($len B, SHA256=$actualSha)"
}

$entries = [System.Collections.ArrayList]@($Manifest.artifacts.PSObject.Properties | ForEach-Object { $_.Value })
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
    } finally {
        Remove-Item -Recurse -Force $tmpDir -ErrorAction SilentlyContinue
    }
}

$assetsEv = Join-Path $RepoRoot "app\src\main\assets\ENGINE_VERSION.json"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $assetsEv) | Out-Null
Copy-Item -Force $ManifestPath $assetsEv
Write-Host "[fetch_engine] Synced ENGINE_VERSION.json -> app/src/main/assets/ENGINE_VERSION.json"
