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
$SafeBasenameRegex = '^[A-Za-z0-9._-]+$'
$SafeTagRegex = '^[A-Za-z0-9._+-]+$'
$MaxSymbolMemberBytes = 64MB
$MaxSymbolTotalBytes = 256MB
$RepoRootFull = [System.IO.Path]::GetFullPath($RepoRoot)

function Assert-SafeBasename {
    param([string]$Name, [string]$Label)
    if ([string]::IsNullOrWhiteSpace($Name) -or -not ($Name -match $SafeBasenameRegex) -or $Name -eq "." -or $Name -eq "..") {
        throw "Refusing unsafe ${Label}: $Name"
    }
    return $Name
}

function Resolve-ConfinedChildPath {
    param([string]$BaseDir, [string]$RelPath, [string]$Label)
    if ([string]::IsNullOrWhiteSpace($RelPath) -or [System.IO.Path]::IsPathRooted($RelPath) -or $RelPath.Contains("\")) {
        throw "Refusing unsafe relative path for ${Label}: $RelPath"
    }
    foreach ($seg in ($RelPath -split '/')) {
        if ([string]::IsNullOrEmpty($seg) -or $seg -eq "." -or $seg -eq "..") {
            throw "Refusing path traversal in ${Label}: $RelPath"
        }
    }
    $baseFull = [System.IO.Path]::GetFullPath($BaseDir).TrimEnd('\', '/') + [System.IO.Path]::DirectorySeparatorChar
    $candFull = [System.IO.Path]::GetFullPath((Join-Path $BaseDir ($RelPath -replace "/", "\")))
    if (-not $candFull.StartsWith($baseFull, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing path escaping root for ${Label}: $RelPath"
    }
    return $candFull
}

function Download-FileStrictHttps {
    param([string]$Url, [string]$OutFile, [int64]$MaxBytes)
    try {
        [System.Net.ServicePointManager]::SecurityProtocol = `
            [System.Net.ServicePointManager]::SecurityProtocol -bor [System.Net.SecurityProtocolType]::Tls12
    } catch {}
    $currentUrl = $Url
    $maxRedirects = 5
    for ($hop = 0; $hop -le $maxRedirects; $hop++) {
        if (-not $currentUrl.StartsWith("https://", [System.StringComparison]::OrdinalIgnoreCase)) {
            throw "Refusing non-HTTPS artifact URL or redirect target: $currentUrl"
        }
        $req = [System.Net.HttpWebRequest]::Create($currentUrl)
        $req.Method = "GET"
        $req.UserAgent = "Harmony-Android-Build/1.0"
        $req.Timeout = 60000
        $req.ReadWriteTimeout = 60000
        $req.AllowAutoRedirect = $false
        $resp = $null
        try {
            $resp = [System.Net.HttpWebResponse]$req.GetResponse()
            $code = [int]$resp.StatusCode
            if ($code -in @(301, 302, 303, 307, 308)) {
                $loc = $resp.Headers["Location"]
                if ([string]::IsNullOrWhiteSpace($loc)) {
                    throw "Redirect HTTP $code missing Location header for $currentUrl"
                }
                $nextUri = New-Object System.Uri([System.Uri]$currentUrl, $loc)
                $currentUrl = $nextUri.AbsoluteUri
                continue
            }
            if ($code -lt 200 -or $code -ge 300) {
                throw "Unexpected HTTP $code for $currentUrl"
            }
            $inStream = $resp.GetResponseStream()
            $outStream = [System.IO.File]::Open($OutFile, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
            try {
                $buf = New-Object byte[] 65536
                [int64]$total = 0
                while (($n = $inStream.Read($buf, 0, $buf.Length)) -gt 0) {
                    $total += $n
                    if ($total -gt $MaxBytes) {
                        throw "Downloaded artifact exceeded $MaxBytes B safety cap ($total B)"
                    }
                    $outStream.Write($buf, 0, $n)
                }
            } finally {
                $outStream.Dispose()
                if ($null -ne $inStream) { $inStream.Dispose() }
            }
            return
        } finally {
            if ($null -ne $resp) { $resp.Dispose() }
        }
    }
    throw "Too many HTTPS redirects (>$maxRedirects) for $Url"
}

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
    if (-not (Test-Path -Path $SrcFile -PathType Leaf)) {
        if ($Required) { throw "Missing required engine binary: $SrcFile" }
        Write-Host "[fetch_engine] Optional binary not present, skipping: $SrcFile"
        return
    }
    $actualSha = Verify-Digest -SrcFile $SrcFile -ExpectedSha $ExpectedSha
    $dstAbs = Resolve-ConfinedChildPath -BaseDir $RepoRootFull -RelPath $DstRel -Label "stage_relpath"
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dstAbs) | Out-Null
    Copy-Item -Force $SrcFile $dstAbs
    $len = (Get-Item $dstAbs).Length
    Write-Host "[fetch_engine] Verified & staged -> $DstRel ($len B, SHA256=$actualSha)"
}

function Clear-Staged-Symbols {
    $stageAbs = Join-Path $RepoRootFull ($SymbolsStageRel -replace "/", "\")
    if (Test-Path $stageAbs) {
        Remove-Item -Recurse -Force $stageAbs
    }
    $archiveDst = Join-Path $RepoRootFull ($SymbolsArchiveStageRel -replace "/", "\")
    if (Test-Path -Path $archiveDst -PathType Leaf) {
        Remove-Item -Force $archiveDst
    }
}

function Verify-And-Stage-SymbolsZip {
    param(
        [string]$SrcZip,
        [string]$ExpectedSha,
        [bool]$Required
    )
    if (-not (Test-Path -Path $SrcZip -PathType Leaf)) {
        Clear-Staged-Symbols
        if ($Required) { throw "Missing required native debug symbols archive: $SrcZip" }
        Write-Host "[fetch_engine] Optional native debug symbols archive not present, skipping: $SrcZip"
        return
    }
    $actualSha = Verify-Digest -SrcFile $SrcZip -ExpectedSha $ExpectedSha
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $stageAbs = Join-Path $RepoRootFull ($SymbolsStageRel -replace "/", "\")
    $stageParent = Split-Path -Parent $stageAbs
    New-Item -ItemType Directory -Force -Path $stageParent | Out-Null
    $tmpStage = Join-Path $stageParent (".nativeDebugSymbols-stage-" + [System.Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Force -Path $tmpStage | Out-Null

    $extracted = 0
    [int64]$totalBytes = 0
    $committed = $false
    try {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($SrcZip)
        try {
            $buf = New-Object byte[] 65536
            foreach ($entry in $zip.Entries) {
                if ($entry.FullName.EndsWith("/") -or $entry.FullName.EndsWith("\")) { continue }
                $norm = $entry.FullName -replace "\\", "/"
                if (-not ($norm -match $SymbolMemberRegex)) {
                    throw "Refusing unexpected entry in native debug symbols zip: $($entry.FullName)"
                }
                if ($entry.PSObject.Properties["ExternalAttributes"]) {
                    $extUnsigned = [System.BitConverter]::ToUInt32([System.BitConverter]::GetBytes([int]$entry.ExternalAttributes), 0)
                    $unixMode = ($extUnsigned -shr 16) -band 0xF000
                    if ($unixMode -eq 0xA000) {
                        throw "Refusing symlink entry in native debug symbols zip: $($entry.FullName)"
                    }
                }
                if ($entry.Length -le 0 -or $entry.Length -gt $MaxSymbolMemberBytes) {
                    throw "Invalid member size in native debug symbols zip ($norm : $($entry.Length) B)"
                }
                $outFile = Resolve-ConfinedChildPath -BaseDir $tmpStage -RelPath $norm -Label "symbol_member"
                New-Item -ItemType Directory -Force -Path (Split-Path -Parent $outFile) | Out-Null
                [int64]$entryBytes = 0
                $magic = New-Object byte[] 4
                $magicLen = 0
                $es = $entry.Open()
                $fs = [System.IO.File]::Open($outFile, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
                try {
                    while (($n = $es.Read($buf, 0, $buf.Length)) -gt 0) {
                        if ($magicLen -lt 4) {
                            $take = [Math]::Min(4 - $magicLen, $n)
                            [Array]::Copy($buf, 0, $magic, $magicLen, $take)
                            $magicLen += $take
                        }
                        $entryBytes += $n
                        if ($entryBytes -gt $MaxSymbolMemberBytes) {
                            throw "Native debug symbol member $norm exceeded $MaxSymbolMemberBytes B actual-byte cap"
                        }
                        $totalBytes += $n
                        if ($totalBytes -gt $MaxSymbolTotalBytes) {
                            throw "Native debug symbols zip exceeded $MaxSymbolTotalBytes B safety cap"
                        }
                        $fs.Write($buf, 0, $n)
                    }
                } finally {
                    $fs.Dispose()
                    $es.Dispose()
                }
                if ($entryBytes -le 0 -or $magicLen -lt 4 -or $magic[0] -ne 0x7F -or $magic[1] -ne 0x45 -or $magic[2] -ne 0x4C -or $magic[3] -ne 0x46) {
                    throw "Non-ELF payload in native debug symbols zip: $norm"
                }
                $extracted++
            }
        } finally {
            $zip.Dispose()
        }
        if ($extracted -eq 0) {
            throw "Native debug symbols archive contained zero valid .so.dbg/.so.sym entries: $SrcZip"
        }
        if (Test-Path $stageAbs) {
            Remove-Item -Recurse -Force $stageAbs
        }
        Move-Item -Force $tmpStage $stageAbs
        $committed = $true
    } finally {
        if (-not $committed -and (Test-Path $tmpStage)) {
            Remove-Item -Recurse -Force $tmpStage -ErrorAction SilentlyContinue
        }
    }
    $archiveDst = Join-Path $RepoRootFull ($SymbolsArchiveStageRel -replace "/", "\")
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

if ([string]::IsNullOrWhiteSpace($Tag) -or -not ($Tag -match $SafeTagRegex)) {
    throw "Refusing invalid release tag: $Tag"
}
$enforceV5Purge = ($env:HARMONY_ENFORCE_V5_PURGE -eq "1") -or (-not $Tag.StartsWith("v4."))
$purgedV5DefaultPaths = [ordered]@{
    "reflex_jni_arm64" = "app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so"
    "waraqa_ocr_model" = "app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr"
}
$purgedV5Keys = @($purgedV5DefaultPaths.Keys)
if ($enforceV5Purge) {
    foreach ($pk in $purgedV5Keys) {
        $pProp = $Manifest.artifacts.PSObject.Properties[$pk]
        $staleRel = if ($null -ne $pProp -and $null -ne $pProp.Value -and $pProp.Value.PSObject.Properties["stage_relpath"] -and -not [string]::IsNullOrWhiteSpace($pProp.Value.stage_relpath)) {
            [string]$pProp.Value.stage_relpath
        } else {
            [string]$purgedV5DefaultPaths[$pk]
        }
        $stalePath = Resolve-ConfinedChildPath -BaseDir $RepoRootFull -RelPath $staleRel -Label $pk
        if (Test-Path -Path $stalePath -PathType Leaf) {
            Remove-Item -Force $stalePath
            Write-Host "[fetch_engine] Purged stale legacy v4 artifact: $staleRel"
        }
    }
}
$entries = [System.Collections.ArrayList]@(
    $Manifest.artifacts.PSObject.Properties |
        Where-Object { $_.Name -ne "native_debug_symbols" -and -not ($enforceV5Purge -and ($purgedV5Keys -contains $_.Name)) } |
        ForEach-Object { $_.Value }
)
# Day-One bare-metal Waraqa Arabic OCR JNI engine must come strictly from ENGINE_VERSION.json
# (waraqa_v1_q8.q4ocr weights are unbundled in v5.0 Core Pack; never hardcode stale SHA-256 digests).
$requiredWaraqaEntries = @(
    @{ Key = "ocr_jni_arm64"; Filename = "libharmony_ocr_engine.so" }
)
foreach ($req in $requiredWaraqaEntries) {
    $prop = $Manifest.artifacts.PSObject.Properties[$req.Key]
    $art = if ($null -ne $prop) { $prop.Value } else { $null }
    if ($null -eq $art -or $art.filename -ne $req.Filename) {
        throw "Missing required Day-One Waraqa OCR artifact in ENGINE_VERSION.json: artifacts.$($req.Key) ($($req.Filename))"
    }
    if (-not [bool]$art.required) {
        throw "ENGINE_VERSION.json must mark artifacts.$($req.Key) ($($req.Filename)) as required=true"
    }
}

$MaxDownloadBytes = 128MB
if (-not [string]::IsNullOrWhiteSpace($EngineDir)) {
    $resolvedEngine = (Resolve-Path $EngineDir).Path
    Write-Host "[fetch_engine] Staging from local engine repo: $resolvedEngine"
    foreach ($art in $entries) {
        $cand = Resolve-ConfinedChildPath -BaseDir $resolvedEngine -RelPath ([string]$art.local_relpath) -Label "local_relpath"
        if (-not (Test-Path -Path $cand -PathType Leaf) -and $art.PSObject.Properties["fallback_local_relpath"] -and -not [string]::IsNullOrWhiteSpace($art.fallback_local_relpath)) {
            $cand = Resolve-ConfinedChildPath -BaseDir $resolvedEngine -RelPath ([string]$art.fallback_local_relpath) -Label "fallback_local_relpath"
        }
        Verify-And-Stage -SrcFile $cand -DstRel $art.stage_relpath -ExpectedSha $art.sha256 -Required ([bool]$art.required)
    }
    if ($null -ne $symbolsArt) {
        $symFilename = if ($symbolsArt.PSObject.Properties["filename"] -and -not [string]::IsNullOrWhiteSpace($symbolsArt.filename)) {
            Assert-SafeBasename -Name ([string]$symbolsArt.filename) -Label "symbols filename"
        } else {
            $DefaultSymbolsFilename
        }
        $symRel = if ($symbolsArt.PSObject.Properties["local_relpath"] -and -not [string]::IsNullOrWhiteSpace($symbolsArt.local_relpath)) {
            [string]$symbolsArt.local_relpath
        } else {
            "dist/$symFilename"
        }
        $symReq = if ($symbolsArt.PSObject.Properties["required"]) { [bool]$symbolsArt.required } else { $false }
        $symLocalPath = Resolve-ConfinedChildPath -BaseDir $resolvedEngine -RelPath $symRel -Label "symbols local_relpath"
        Verify-And-Stage-SymbolsZip -SrcZip $symLocalPath -ExpectedSha $symbolsArt.sha256 -Required $symReq
    } elseif ($SkipShaCheck) {
        $localSym = Join-Path $resolvedEngine ("dist\" + $DefaultSymbolsFilename)
        if (Test-Path -Path $localSym -PathType Leaf) {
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
            $artName = Assert-SafeBasename -Name ([string]$art.filename) -Label "artifact filename"
            $url = "$baseUrl/$artName"
            $dlPath = Join-Path $tmpDir $artName
            try {
                Download-FileStrictHttps -Url $url -OutFile $dlPath -MaxBytes $MaxDownloadBytes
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
                Assert-SafeBasename -Name ([string]$symbolsArt.filename) -Label "symbols filename"
            } else {
                $DefaultSymbolsFilename
            }
            $symUrl = "$baseUrl/$symName"
            $symDl = Join-Path $tmpDir $symName
            $symReq = if ($symbolsArt.PSObject.Properties["required"]) { [bool]$symbolsArt.required } else { $false }
            $symDownloaded = $false
            try {
                Download-FileStrictHttps -Url $symUrl -OutFile $symDl -MaxBytes $MaxDownloadBytes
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
