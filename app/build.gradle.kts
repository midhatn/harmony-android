// SPDX-License-Identifier: Apache-2.0

import com.android.build.gradle.internal.tasks.ExtractNativeDebugMetadataTask
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

private val HARMONY_HEX64_REGEX = Regex("^[0-9a-f]{64}$")
private val HARMONY_CORE_NDK_ALLOWED_NEEDED = setOf(
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
)
private val HARMONY_PER_LIB_EXTRA_NDK_NEEDED = mapOf(
    "libLiteRt.so" to setOf("libGLESv3.so", "libEGL.so"),
)
private val HARMONY_FORBIDDEN_NEEDED_SUBSTRINGS = listOf(
    "libc++_shared",
    "libcdsprpc",
    "libadsprpc",
    "libqnn",
    "libopencl",
    "libonnx" + "runtime",
    "libsherpa",
    "libllama",
    "libggml",
    "libwhisper",
    "libsd",
    "libpaddle",
)
private val HARMONY_HEXAGON_ARCH_EFLAGS = mapOf(
    "v79" to 0x79,
    "v81" to 0x81,
    "v85" to 0x85,
)
private val HARMONY_BANNED_LICENSE_ASSETS = listOf(
    "BIGSCIENCE_OPEN_RAIL_M.txt",
    "AUDARAI_OPEN_LICENSE_1_0.txt",
)

private data class HarmonyElfInfo(
    val elfClass: Int,
    val eType: Int,
    val eMachine: Int,
    val eFlags: Int,
    val ptLoadAligns: List<Long>,
    val needed: List<String>,
    val rpath: List<String>,
    val runpath: List<String>,
)

private data class HarmonyNativePin(
    val key: String,
    val filename: String,
    val sha256: String,
    val sizeBytes: Long,
    val required: Boolean,
)

private fun harmonySha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { b -> String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF) }

private fun harmonySha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(65_536)
    file.inputStream().use { inp ->
        while (true) {
            val read = inp.read(buf)
            if (read <= 0) break
            md.update(buf, 0, read)
        }
    }
    return md.digest().joinToString("") { b -> String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF) }
}

private fun parseHarmonyElf(data: ByteArray): HarmonyElfInfo {
    if (data.size < 52 ||
        data[0] != 0x7F.toByte() ||
        data[1] != 'E'.code.toByte() ||
        data[2] != 'L'.code.toByte() ||
        data[3] != 'F'.code.toByte()
    ) {
        throw IllegalArgumentException("Not a valid ELF binary (bad magic or truncated header)")
    }
    val elfClass = data[4].toInt() and 0xFF
    val elfData = data[5].toInt() and 0xFF
    if (elfData != 1) {
        throw IllegalArgumentException("Unsupported ELF endianness EI_DATA=$elfData (expected little-endian 1)")
    }
    val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    fun u16(off: Int): Int = bb.getShort(off).toInt() and 0xFFFF
    fun u32(off: Int): Long = bb.getInt(off).toLong() and 0xFFFF_FFFFL
    fun readCString(tableOff: Int, tableEnd: Int, strIdx: Int): String {
        val start = tableOff + strIdx
        if (strIdx < 0 || start < tableOff || start >= tableEnd) return ""
        var end = start
        while (end < tableEnd && data[end] != 0.toByte()) end++
        return String(data, start, end - start, Charsets.UTF_8)
    }

    if (elfClass == 2) {
        if (data.size < 64) throw IllegalArgumentException("Truncated ELF64 header")
        val eType = u16(16)
        val eMachine = u16(18)
        val ePhoff = bb.getLong(32)
        val eFlags = bb.getInt(48)
        val ePhentsize = u16(54)
        val ePhnum = u16(56)
        data class Seg64(val offset: Long, val vaddr: Long, val filesz: Long, val align: Long)
        val loads = mutableListOf<Seg64>()
        var dynOff = -1L
        var dynSz = 0L
        for (i in 0 until ePhnum) {
            val off = (ePhoff + i.toLong() * ePhentsize).toInt()
            if (off < 0 || off + 56 > data.size) throw IllegalArgumentException("Truncated ELF64 program header #$i")
            val pType = u32(off).toInt()
            val pOffset = bb.getLong(off + 8)
            val pVaddr = bb.getLong(off + 16)
            val pFilesz = bb.getLong(off + 32)
            val pAlign = bb.getLong(off + 48)
            if (pType == 1) {
                loads += Seg64(pOffset, pVaddr, pFilesz, pAlign)
            } else if (pType == 2) {
                dynOff = pOffset
                dynSz = pFilesz
            }
        }
        val needed = mutableListOf<String>()
        val rpath = mutableListOf<String>()
        val runpath = mutableListOf<String>()
        if (dynOff >= 0L && dynSz > 0L) {
            val entries = mutableListOf<Pair<Long, Long>>()
            var strtabVa: Long? = null
            var strsz = 0L
            var pos = dynOff.toInt()
            val limit = minOf((dynOff + dynSz).toInt(), data.size - 15)
            while (pos < limit) {
                val tag = bb.getLong(pos)
                val value = bb.getLong(pos + 8)
                pos += 16
                if (tag == 0L) break
                entries += tag to value
                if (tag == 5L) strtabVa = value
                if (tag == 10L) strsz = value
            }
            if (strtabVa != null) {
                val seg = loads.firstOrNull { strtabVa in it.vaddr until (it.vaddr + it.filesz) }
                    ?: throw IllegalArgumentException("Unable to map ELF64 DT_STRTAB vaddr to file offset")
                val soff = (seg.offset + (strtabVa - seg.vaddr)).toInt()
                val send = if (strsz > 0L) minOf((soff.toLong() + strsz).toInt(), data.size) else data.size
                for ((tag, value) in entries) {
                    when (tag) {
                        1L -> needed += readCString(soff, send, value.toInt())
                        15L -> rpath += readCString(soff, send, value.toInt())
                        29L -> runpath += readCString(soff, send, value.toInt())
                    }
                }
            }
        }
        return HarmonyElfInfo(
            elfClass = elfClass,
            eType = eType,
            eMachine = eMachine,
            eFlags = eFlags,
            ptLoadAligns = loads.map { it.align },
            needed = needed,
            rpath = rpath,
            runpath = runpath,
        )
    }

    if (elfClass == 1) {
        val eType = u16(16)
        val eMachine = u16(18)
        val ePhoff = u32(28)
        val eFlags = bb.getInt(36)
        val ePhentsize = u16(42)
        val ePhnum = u16(44)
        data class Seg32(val offset: Long, val vaddr: Long, val filesz: Long, val align: Long)
        val loads = mutableListOf<Seg32>()
        var dynOff = -1L
        var dynSz = 0L
        for (i in 0 until ePhnum) {
            val off = (ePhoff + i.toLong() * ePhentsize).toInt()
            if (off < 0 || off + 32 > data.size) throw IllegalArgumentException("Truncated ELF32 program header #$i")
            val pType = u32(off).toInt()
            val pOffset = u32(off + 4)
            val pVaddr = u32(off + 8)
            val pFilesz = u32(off + 16)
            val pAlign = u32(off + 28)
            if (pType == 1) {
                loads += Seg32(pOffset, pVaddr, pFilesz, pAlign)
            } else if (pType == 2) {
                dynOff = pOffset
                dynSz = pFilesz
            }
        }
        val needed = mutableListOf<String>()
        val rpath = mutableListOf<String>()
        val runpath = mutableListOf<String>()
        if (dynOff >= 0L && dynSz > 0L) {
            val entries = mutableListOf<Pair<Int, Long>>()
            var strtabVa: Long? = null
            var strsz = 0L
            var pos = dynOff.toInt()
            val limit = minOf((dynOff + dynSz).toInt(), data.size - 7)
            while (pos < limit) {
                val tag = bb.getInt(pos)
                val value = u32(pos + 4)
                pos += 8
                if (tag == 0) break
                entries += tag to value
                if (tag == 5) strtabVa = value
                if (tag == 10) strsz = value
            }
            if (strtabVa != null) {
                val seg = loads.firstOrNull { strtabVa in it.vaddr until (it.vaddr + it.filesz) }
                    ?: throw IllegalArgumentException("Unable to map ELF32 DT_STRTAB vaddr to file offset")
                val soff = (seg.offset + (strtabVa - seg.vaddr)).toInt()
                val send = if (strsz > 0L) minOf((soff.toLong() + strsz).toInt(), data.size) else data.size
                for ((tag, value) in entries) {
                    when (tag) {
                        1 -> needed += readCString(soff, send, value.toInt())
                        15 -> rpath += readCString(soff, send, value.toInt())
                        29 -> runpath += readCString(soff, send, value.toInt())
                    }
                }
            }
        }
        return HarmonyElfInfo(
            elfClass = elfClass,
            eType = eType,
            eMachine = eMachine,
            eFlags = eFlags,
            ptLoadAligns = loads.map { it.align },
            needed = needed,
            rpath = rpath,
            runpath = runpath,
        )
    }

    throw IllegalArgumentException("Unsupported ELF class EI_CLASS=$elfClass")
}

private fun auditHarmonyArm64Elf(
    label: String,
    filename: String,
    data: ByteArray,
    failures: MutableList<String>,
): HarmonyElfInfo? {
    val elf = try {
        parseHarmonyElf(data)
    } catch (e: Exception) {
        failures += "$label: ELF parse failed: ${e.message}"
        return null
    }
    if (elf.elfClass != 2 || elf.eMachine != 183 || elf.eType != 3) {
        failures += "$label: invalid ARM64 shared object (class=${elf.elfClass}, machine=${elf.eMachine}, type=${elf.eType})"
    }
    if (elf.ptLoadAligns.isEmpty()) {
        failures += "$label: zero PT_LOAD segments"
    } else {
        val badAligns = elf.ptLoadAligns.filter { it != 0x4000L }.map { "0x${it.toString(16)}" }
        if (badAligns.isNotEmpty()) {
            failures += "$label: non-16KB PT_LOAD alignment(s) $badAligns (required exact 0x4000)"
        }
    }
    if (elf.rpath.isNotEmpty() || elf.runpath.isNotEmpty()) {
        failures += "$label: forbidden DT_RPATH/DT_RUNPATH entries (rpath=${elf.rpath}, runpath=${elf.runpath})"
    }
    val allowedNeeded = HARMONY_CORE_NDK_ALLOWED_NEEDED + (HARMONY_PER_LIB_EXTRA_NDK_NEEDED[filename] ?: emptySet())
    for (dep in elf.needed) {
        val lower = dep.lowercase(Locale.ROOT)
        if (HARMONY_FORBIDDEN_NEEDED_SUBSTRINGS.any { lower.contains(it) } || dep !in allowedNeeded) {
            failures += "$label: forbidden DT_NEEDED '$dep' (allowed for $filename: ${allowedNeeded.sorted()})"
        }
    }
    return elf
}

private fun auditHarmonyHexagonElf(
    label: String,
    archDir: String,
    data: ByteArray,
    failures: MutableList<String>,
): HarmonyElfInfo? {
    val elf = try {
        parseHarmonyElf(data)
    } catch (e: Exception) {
        failures += "$label: Hexagon ELF32 parse failed: ${e.message}"
        return null
    }
    if (elf.elfClass != 1 || elf.eMachine != 164 || elf.eType != 3) {
        failures += "$label: invalid Hexagon DSP ELF32 (class=${elf.elfClass}, machine=${elf.eMachine}, type=${elf.eType})"
    }
    val expectedFlags = HARMONY_HEXAGON_ARCH_EFLAGS[archDir]
    if (expectedFlags == null) {
        failures += "$label: unexpected Hexagon arch directory '$archDir'"
    } else if ((elf.eFlags and 0xFF) != expectedFlags) {
        failures += "$label: Hexagon e_flags mismatch: expected 0x${expectedFlags.toString(16)} for $archDir, got 0x${elf.eFlags.toString(16)}"
    }
    if (elf.needed.isNotEmpty()) {
        failures += "$label: Hexagon DSP skeleton has non-empty DT_NEEDED: ${elf.needed}"
    }
    return elf
}

private fun verifyHarmonyPackagedArchive(
    archiveFile: File,
    manifestFile: File,
    requireAllRequiredEngine: Boolean,
    explicitEnforceV5Purge: Boolean,
    cmakeStrippedDir: File?,
): String {
    if (!archiveFile.isFile) {
        throw GradleException("Packaged archive not found: ${archiveFile.path}")
    }
    if (!manifestFile.isFile) {
        throw GradleException("Missing ENGINE_VERSION.json at ${manifestFile.path}")
    }
    val parsed = JsonSlurper().parse(manifestFile) as? Map<*, *>
        ?: throw GradleException("Malformed ENGINE_VERSION.json: expected root JSON object")
    val releaseTag = parsed["engine_release_tag"]?.toString()?.trim().orEmpty()
    val enforceV5Purge = explicitEnforceV5Purge || !releaseTag.startsWith("v4.")
    val artifacts = parsed["artifacts"] as? Map<*, *>
        ?: throw GradleException("Malformed ENGINE_VERSION.json: missing 'artifacts' object")

    val engineJniPins = LinkedHashMap<String, HarmonyNativePin>()
    val dspSkelPins = LinkedHashMap<String, HarmonyNativePin>()
    val failures = mutableListOf<String>()

    for ((rawKey, rawVal) in artifacts) {
        val key = rawKey?.toString()?.trim().orEmpty()
        val art = rawVal as? Map<*, *> ?: continue
        val stageRel = art["stage_relpath"]?.toString()?.trim()?.replace('\\', '/').orEmpty()
        if (!stageRel.endsWith(".so", ignoreCase = true)) continue
        val sha = art["sha256"]?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (!HARMONY_HEX64_REGEX.matches(sha)) {
            failures += "Malformed sha256 in ENGINE_VERSION.json for artifact '$key' ($stageRel)"
            continue
        }
        val sizeBytes = (art["size_bytes"] as? Number)?.toLong() ?: -1L
        val required = art["required"] as? Boolean ?: false
        val fname = stageRel.substringAfterLast('/')
        val pin = HarmonyNativePin(key, fname, sha, sizeBytes, required)
        when {
            stageRel.startsWith("app/src/main/jniLibs/arm64-v8a/") -> engineJniPins[fname] = pin
            stageRel.startsWith("app/src/main/assets/hexagon/") -> dspSkelPins[stageRel.removePrefix("app/src/main/")] = pin
        }
    }

    val aarPins = LinkedHashMap<String, HarmonyNativePin>()
    val rawAarLibs = parsed["aar_native_libs"] as? Map<*, *>
    if (rawAarLibs != null) {
        for ((rawKey, rawVal) in rawAarLibs) {
            val key = rawKey?.toString()?.trim().orEmpty()
            val art = rawVal as? Map<*, *> ?: continue
            val fname = art["filename"]?.toString()?.trim().orEmpty()
            val sha = art["sha256"]?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val sizeBytes = (art["size_bytes"] as? Number)?.toLong() ?: -1L
            val required = art["required"] as? Boolean ?: false
            if (!fname.endsWith(".so") || !HARMONY_HEX64_REGEX.matches(sha) || sizeBytes <= 0L) {
                failures += "Malformed aar_native_libs entry '$key' in ENGINE_VERSION.json"
                continue
            }
            aarPins[fname] = HarmonyNativePin(key, fname, sha, sizeBytes, required)
        }
    }

    val cmakePins = LinkedHashMap<String, Pair<String, Boolean>>()
    cmakePins["libtilawa.so"] = "tilawa_jni" to false
    val rawCmakeLibs = parsed["cmake_native_libs"] as? Map<*, *>
    if (rawCmakeLibs != null) {
        for ((rawKey, rawVal) in rawCmakeLibs) {
            val key = rawKey?.toString()?.trim().orEmpty()
            val art = rawVal as? Map<*, *> ?: continue
            val fname = art["filename"]?.toString()?.trim().orEmpty()
            if (fname.endsWith(".so")) {
                cmakePins[fname] = key to (art["required"] as? Boolean ?: false)
            }
        }
    }

    val cmakeBuiltByName = LinkedHashMap<String, File>()
    val cmakeShaByName = HashMap<String, String>()
    val cmakeAmbiguousNames = HashSet<String>()
    val cmakeDirSupplied = cmakeStrippedDir != null
    if (cmakeStrippedDir != null) {
        if (!cmakeStrippedDir.isDirectory) {
            failures += "CMake stripped native libs directory not found: ${cmakeStrippedDir.path}"
        } else {
            cmakeStrippedDir.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".so") && it.parentFile?.name == "arm64-v8a" }
                .sortedBy { it.path.replace('\\', '/') }
                .forEach { soFile ->
                    val soSha = harmonySha256Hex(soFile)
                    val prev = cmakeBuiltByName[soFile.name]
                    if (prev != null && cmakeShaByName[soFile.name] != soSha) {
                        cmakeAmbiguousNames += soFile.name
                        failures += "Ambiguous CMake build outputs for ${soFile.name} under ${cmakeStrippedDir.path} (${prev.path} vs ${soFile.path}); pass exact per-variant stripped_native_libs/<variant> dir"
                    } else {
                        cmakeBuiltByName[soFile.name] = soFile
                        cmakeShaByName[soFile.name] = soSha
                    }
                }
        }
    }

    val isAab = archiveFile.name.endsWith(".aab", ignoreCase = true)
    val seenEngineJni = HashSet<String>()
    val seenDspSkels = HashSet<String>()
    val seenAarLibs = HashSet<String>()
    val seenCmakeLibs = HashSet<String>()
    var auditedCount = 0

    ZipFile(archiveFile).use { zf ->
        val entries = zf.entries().toList().sortedBy { it.name }
        for (entry in entries) {
            if (entry.isDirectory) continue
            val rawName = entry.name.replace('\\', '/')
            val normRel = if (isAab && rawName.startsWith("base/")) rawName.removePrefix("base/") else rawName
            val normRelLower = normRel.lowercase(Locale.ROOT)

            for (banned in HARMONY_BANNED_LICENSE_ASSETS) {
                if (normRelLower.endsWith(banned.lowercase(Locale.ROOT))) {
                    failures += "LICENSE FIREWALL VIOLATION: banned asset packaged in ${archiveFile.name}: $rawName"
                }
            }
            if (enforceV5Purge && normRelLower.endsWith("/libharmony_reflex_engine.so")) {
                failures += "V5 PURGE VIOLATION: orphaned libharmony_reflex_engine.so packaged in ${archiveFile.name}: $rawName"
            }
            if (enforceV5Purge && normRelLower == "assets/waraqa/waraqa_v1_q8.q4ocr") {
                failures += "V5 PURGE VIOLATION: unbundled waraqa_v1_q8.q4ocr still packaged in ${archiveFile.name}: $rawName"
            }

            if (!normRel.endsWith(".so", ignoreCase = true)) continue
            val data = zf.getInputStream(entry).use { it.readBytes() }
            val digest = harmonySha256Hex(data)
            val fname = normRel.substringAfterLast('/')
            auditedCount += 1

            when {
                normRel.startsWith("lib/") -> {
                    val parts = normRel.split('/')
                    if (parts.size != 3 || parts[1] != "arm64-v8a") {
                        failures += "$rawName: unexpected native ABI path (expected lib/arm64-v8a/<name>.so)"
                        continue
                    }
                    if (!isAab && entry.method != ZipEntry.STORED) {
                        failures += "$rawName: packaged compressed (method=${entry.method}); Android 15/16 16 KB alignment requires uncompressed ZIP_STORED"
                    }
                    auditHarmonyArm64Elf(rawName, fname, data, failures)
                    when {
                        fname in engineJniPins -> {
                            seenEngineJni += fname
                            val pin = engineJniPins.getValue(fname)
                            if (pin.sizeBytes > 0L && data.size.toLong() != pin.sizeBytes) {
                                failures += "$rawName: size mismatch vs ENGINE_VERSION.json (${pin.key}): expected ${pin.sizeBytes} B, got ${data.size} B"
                            }
                            if (digest != pin.sha256) {
                                failures += "$rawName: SHA-256 mismatch vs ENGINE_VERSION.json (${pin.key}): expected ${pin.sha256}, got $digest"
                            }
                        }
                        fname in aarPins -> {
                            seenAarLibs += fname
                            val pin = aarPins.getValue(fname)
                            if (pin.sizeBytes > 0L && data.size.toLong() != pin.sizeBytes) {
                                failures += "$rawName: size mismatch vs aar_native_libs (${pin.key}): expected ${pin.sizeBytes} B, got ${data.size} B"
                            }
                            if (digest != pin.sha256) {
                                failures += "$rawName: SHA-256 mismatch vs aar_native_libs (${pin.key}): expected ${pin.sha256}, got $digest"
                            }
                        }
                        fname in cmakePins -> {
                            seenCmakeLibs += fname
                            if (fname !in cmakeAmbiguousNames) {
                                val refFile = cmakeBuiltByName[fname]
                                if (refFile != null) {
                                    val refSha = cmakeShaByName[fname] ?: harmonySha256Hex(refFile)
                                    if (digest != refSha) {
                                        failures += "$rawName: CMake output SHA-256 mismatch vs ${refFile.path}: expected $refSha, got $digest"
                                    }
                                } else if (cmakeDirSupplied) {
                                    failures += "$rawName: missing CMake reference build for $fname under ${cmakeStrippedDir?.path}"
                                }
                            }
                        }
                        else -> {
                            failures += "$rawName: UNPINNED native .so not declared in ENGINE_VERSION.json (artifacts / aar_native_libs / cmake_native_libs) — sha256=$digest, size=${data.size} B"
                        }
                    }
                }
                normRel.startsWith("assets/hexagon/") -> {
                    val parts = normRel.split('/')
                    val archDir = if (parts.size >= 4) parts[2] else ""
                    if (!isAab && entry.method != ZipEntry.STORED) {
                        failures += "$rawName: Hexagon DSP skeleton stored compressed (method=${entry.method}); expected ZIP_STORED"
                    }
                    auditHarmonyHexagonElf(rawName, archDir, data, failures)
                    val pin = dspSkelPins[normRel]
                    if (pin == null) {
                        failures += "$rawName: UNPINNED Hexagon DSP skeleton not in ENGINE_VERSION.json (sha256=$digest, size=${data.size} B)"
                    } else {
                        seenDspSkels += normRel
                        if (pin.sizeBytes > 0L && data.size.toLong() != pin.sizeBytes) {
                            failures += "$rawName: size mismatch vs ENGINE_VERSION.json (${pin.key}): expected ${pin.sizeBytes} B, got ${data.size} B"
                        }
                        if (digest != pin.sha256) {
                            failures += "$rawName: SHA-256 mismatch vs ENGINE_VERSION.json (${pin.key}): expected ${pin.sha256}, got $digest"
                        }
                    }
                }
                else -> {
                    failures += "$rawName: unexpected .so outside lib/arm64-v8a/ and assets/hexagon/ (sha256=$digest)"
                }
            }
        }
    }

    if (requireAllRequiredEngine) {
        for ((fname, pin) in engineJniPins) {
            if (pin.required && fname !in seenEngineJni) {
                failures += "Missing required engine JNI binary in ${archiveFile.name}: lib/arm64-v8a/$fname (${pin.key})"
            }
        }
        for ((relAsset, pin) in dspSkelPins) {
            if (pin.required && relAsset !in seenDspSkels) {
                failures += "Missing required Hexagon DSP skeleton in ${archiveFile.name}: $relAsset (${pin.key})"
            }
        }
    }
    for ((fname, pin) in aarPins) {
        if (pin.required && fname !in seenAarLibs) {
            failures += "Missing required AAR native library in ${archiveFile.name}: lib/arm64-v8a/$fname (${pin.key})"
        }
    }
    for ((fname, pair) in cmakePins) {
        if (pair.second && fname !in seenCmakeLibs) {
            failures += "Missing required CMake native library in ${archiveFile.name}: lib/arm64-v8a/$fname (${pair.first})"
        }
    }

    if (failures.isNotEmpty()) {
        throw GradleException(
            "Packaged native library 16 KB ELF / DT_NEEDED / SHA-256 / License verification FAILED (${failures.size} error(s)) for ${archiveFile.name}:\n - " +
                failures.joinToString("\n - "),
        )
    }
    return "$auditedCount native .so verified (engine=${seenEngineJni.size + seenDspSkels.size}, aar=${seenAarLibs.size}, cmake=${seenCmakeLibs.size}, tag=$releaseTag)"
}

private fun parseVersionParts(version: String): List<Int>? {
    val match = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(version.trim()) ?: return null
    return listOf(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
}

private fun readInstalledNdkRevision(dir: File): String? {
    if (!dir.isDirectory || !File(dir, "toolchains/llvm/prebuilt").isDirectory) return null
    val propsFile = File(dir, "source.properties")
    if (propsFile.isFile) {
        val props = Properties()
        propsFile.inputStream().use { props.load(it) }
        val rev = props.getProperty("Pkg.Revision")?.trim()
        if (!rev.isNullOrBlank() && parseVersionParts(rev) != null) return rev
    }
    return dir.name.takeIf { parseVersionParts(it) != null }
}

private fun resolveInstalledNdkVersion(rootDir: File, explicitProp: String?): String? {
    val explicit = explicitProp?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("HARMONY_NDK_VERSION")?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit

    for (envName in listOf("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK_LATEST_HOME")) {
        val envPath = System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        readInstalledNdkRevision(File(envPath))?.let { return it }
    }

    val sdkCandidates = mutableListOf<File>()
    val localProps = File(rootDir, "local.properties")
    if (localProps.isFile) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { sdkCandidates += File(it) }
    }
    for (envName in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }?.let { sdkCandidates += File(it) }
    }

    val installed = sdkCandidates
        .asSequence()
        .map { File(it, "ndk") }
        .filter { it.isDirectory }
        .flatMap { it.listFiles()?.asSequence() ?: emptySequence() }
        .mapNotNull { dir -> readInstalledNdkRevision(dir)?.let { rev -> rev to parseVersionParts(rev)!! } }
        .sortedWith(
            compareByDescending<Pair<String, List<Int>>> { it.second[0] }
                .thenByDescending { it.second[1] }
                .thenByDescending { it.second[2] },
        )
        .firstOrNull()
    return installed?.first
}

val resolvedNdkVersion: String? = resolveInstalledNdkVersion(
    rootDir = rootProject.rootDir,
    explicitProp = project.findProperty("harmony.ndkVersion") as? String,
)

android {
    namespace = "com.harmony.qwen4"
    compileSdk = 36
    if (resolvedNdkVersion != null) {
        ndkVersion = resolvedNdkVersion
    }

    defaultConfig {
        applicationId = "com.harmony.qwen4"
        minSdk = 31
        targetSdk = 36
        versionCode = 24
        versionName = "5.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += "-DTILAWA_NATIVE_SEARCH=ON"
            }
        }

        buildConfigField(
            "String",
            "GITHUB_REPO_URL",
            "\"https://github.com/midhatn/harmony-hexagon-v81\"",
        )
        buildConfigField(
            "String",
            "HF_BASE_URL",
            "\"https://huggingface.co/MidhatN/Harmony-v5/resolve/main/\"",
        )
    }

    flavorDimensions += listOf("distribution")
    productFlavors {
        create("play") {
            dimension = "distribution"
            applicationId = "com.harmony.qwen4"
            buildConfigField("boolean", "ALLOW_SIDELOAD_EXTERNAL_STORAGE", "false")
            buildConfigField("String", "FLAVOR_LABEL", "\"play\"")
        }
        create("sideload") {
            dimension = "distribution"
            applicationId = "com.harmony.qwen4.direct"
            versionNameSuffix = "-direct"
            buildConfigField("boolean", "ALLOW_SIDELOAD_EXTERNAL_STORAGE", "true")
            buildConfigField("String", "FLAVOR_LABEL", "\"sideload\"")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo {
                include = false
            }
            ndk {
                debugSymbolLevel = "FULL"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Release signing configured strictly via env vars or Gradle -P properties (NEVER hardcoded or committed)
            fun signingOpt(name: String): String? =
                System.getenv(name)?.takeIf { it.isNotBlank() }
                    ?: (project.findProperty(name) as? String)?.takeIf { it.isNotBlank() }

            val ksPath = signingOpt("HARMONY_KEYSTORE_FILE") ?: signingOpt("HARMONY_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank() && file(ksPath).exists()) {
                signingConfig = signingConfigs.create("releaseSigned") {
                    storeFile = file(ksPath)
                    storePassword = signingOpt("HARMONY_KEYSTORE_PASSWORD") ?: ""
                    keyAlias = signingOpt("HARMONY_KEY_ALIAS") ?: "harmony"
                    keyPassword = signingOpt("HARMONY_KEY_PASSWORD") ?: ""
                    enableV1Signing = false
                    enableV2Signing = true
                    enableV3Signing = true
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/tilawa/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    bundle {
        language {
            // Keep values-ar in every Play AAB install so in-app English/Arabic switching works on all devices
            enableSplit = false
        }
        density {
            enableSplit = true
        }
        abi {
            enableSplit = true
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            // Mandatory for Android 15/16 16 KB page-aligned uncompressed .so mapping
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "DebugProbesKt.bin",
                "META-INF/*.version",
            )
        }
    }

    androidResources {
        // Keep Hexagon DSP skeletons uncompressed for fast extraction (waraqa_v1_q8.q4ocr unbundled in v5.0)
        noCompress += listOf("so")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Rewrite ART Baseline Profile rules through R8 minification & pack startup classes into primary classes.dex
    experimentalProperties["android.experimental.art-profile-r8-rewriting"] = true
    experimentalProperties["android.experimental.r8.dex-startup-optimization"] = true
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

composeCompiler {
    if (project.findProperty("harmony.composeMetrics")?.toString().equals("true", ignoreCase = true)) {
        val metricsDir = layout.buildDirectory.dir("compose_compiler")
        reportsDestination.set(metricsDir)
        metricsDestination.set(metricsDir)
    }
}

val prebuiltNativeDebugSymbolsDir: File = layout.projectDirectory.dir("src/main/nativeDebugSymbols").asFile

val explicitRequireAllStaged: Boolean? = (
    project.findProperty("harmony.requireAllStagedEngineArtifacts")
        ?: project.findProperty("harmony.requireStagedEngine")
    )?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
    when {
        raw.equals("true", ignoreCase = true) -> true
        raw.equals("false", ignoreCase = true) -> false
        else -> throw GradleException(
            "Invalid boolean value for harmony.requireAllStagedEngineArtifacts / harmony.requireStagedEngine: '$raw' (expected 'true' or 'false')",
        )
    }
}

val nonDebugPackagingTaskNames = LinkedHashSet<String>()
androidComponents.onVariants { variant ->
    val cap = variant.name.replaceFirstChar { it.uppercase(Locale.ROOT) }
    val isReleaseVariant = !variant.buildType.equals("debug", ignoreCase = true)
    if (isReleaseVariant) {
        nonDebugPackagingTaskNames += "merge${cap}JniLibFolders"
        nonDebugPackagingTaskNames += "merge${cap}Assets"
        nonDebugPackagingTaskNames += "package${cap}"
        nonDebugPackagingTaskNames += "package${cap}Bundle"
        nonDebugPackagingTaskNames += "bundle${cap}"
        nonDebugPackagingTaskNames += "assemble${cap}"
    }

    val flavorName = variant.flavorName ?: ""
    val buildTypeName = variant.buildType ?: ""
    val apkOutputDir = layout.buildDirectory.dir("outputs/apk/$flavorName/$buildTypeName")
    val bundleOutputDir = layout.buildDirectory.dir("outputs/bundle/${variant.name}")
    val strippedNativeLibsDir = layout.buildDirectory.dir("intermediates/stripped_native_libs/${variant.name}")
    val enforceV5PurgeProp = project.findProperty("harmony.enforceV5Purge")?.toString()?.equals("false", ignoreCase = true) != true
    val rootManifestForVariant = File(rootProject.rootDir, "ENGINE_VERSION.json")

    val verifyApkNativeLibs = tasks.register("verify${cap}PackagedApkNativeLibs") {
        group = "verification"
        description = "Verifies 16 KB ELF alignment, DT_NEEDED, ZIP_STORED, License Firewall & SHA-256 of ALL .so files in ${variant.name} APK(s)."
        inputs.file(rootManifestForVariant).withPathSensitivity(PathSensitivity.RELATIVE)
        doLast {
            val outDir = apkOutputDir.get().asFile
            val apks = outDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) && !it.name.contains("androidTest", ignoreCase = true) }
                ?.sortedBy { it.name }
                .orEmpty()
            if (apks.isEmpty()) {
                throw GradleException("[verify${cap}PackagedApkNativeLibs] No packaged APK found under ${outDir.path}")
            }
            val requireEngine = explicitRequireAllStaged ?: isReleaseVariant
            for (apk in apks) {
                val summary = verifyHarmonyPackagedArchive(
                    archiveFile = apk,
                    manifestFile = rootManifestForVariant,
                    requireAllRequiredEngine = requireEngine,
                    explicitEnforceV5Purge = enforceV5PurgeProp,
                    cmakeStrippedDir = strippedNativeLibsDir.get().asFile,
                )
                logger.lifecycle("[verify${cap}PackagedApkNativeLibs] PASS: ${apk.name} - $summary")
            }
        }
    }

    val verifyBundleNativeLibs = tasks.register("verify${cap}PackagedBundleNativeLibs") {
        group = "verification"
        description = "Verifies 16 KB ELF alignment, DT_NEEDED, License Firewall & SHA-256 of ALL .so files in ${variant.name} AAB(s)."
        inputs.file(rootManifestForVariant).withPathSensitivity(PathSensitivity.RELATIVE)
        doLast {
            val outDir = bundleOutputDir.get().asFile
            val aabs = outDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".aab", ignoreCase = true) }
                ?.sortedBy { it.name }
                .orEmpty()
            if (aabs.isEmpty()) {
                throw GradleException("[verify${cap}PackagedBundleNativeLibs] No packaged AAB found under ${outDir.path}")
            }
            val requireEngine = explicitRequireAllStaged ?: isReleaseVariant
            for (aab in aabs) {
                val summary = verifyHarmonyPackagedArchive(
                    archiveFile = aab,
                    manifestFile = rootManifestForVariant,
                    requireAllRequiredEngine = requireEngine,
                    explicitEnforceV5Purge = enforceV5PurgeProp,
                    cmakeStrippedDir = strippedNativeLibsDir.get().asFile,
                )
                logger.lifecycle("[verify${cap}PackagedBundleNativeLibs] PASS: ${aab.name} - $summary")
            }
        }
    }

    tasks.matching { it.name == "package${cap}" }.configureEach {
        finalizedBy(verifyApkNativeLibs)
    }
    verifyApkNativeLibs.configure {
        mustRunAfter(tasks.matching { it.name == "package${cap}" })
    }
    tasks.matching { it.name == "assemble${cap}" }.configureEach {
        dependsOn(verifyApkNativeLibs)
    }
    tasks.matching { it.name == "bundle${cap}" }.configureEach {
        finalizedBy(verifyBundleNativeLibs)
    }
    verifyBundleNativeLibs.configure {
        mustRunAfter(
            tasks.matching {
                it.name == "bundle${cap}" || it.name == "sign${cap}Bundle" || it.name == "package${cap}Bundle"
            },
        )
    }
}

val verifyPackagedNativeLibs = tasks.register("verifyPackagedNativeLibs") {
    group = "verification"
    description = "Audits 16 KB ELF alignment, DT_NEEDED, ZIP_STORED, License Firewall & SHA-256 across all built APKs and AABs under app/build/outputs/."
    mustRunAfter(
        tasks.matching {
            it.name.startsWith("package") ||
                it.name.startsWith("bundle") ||
                it.name.startsWith("assemble")
        },
    )
    val rootManifestFile = File(rootProject.rootDir, "ENGINE_VERSION.json")
    val outputsRootDir = layout.buildDirectory.dir("outputs")
    val strippedRootDir = layout.buildDirectory.dir("intermediates/stripped_native_libs")
    val enforceV5PurgeProp = project.findProperty("harmony.enforceV5Purge")?.toString()?.equals("false", ignoreCase = true) != true
    inputs.file(rootManifestFile).withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        val outRoot = outputsRootDir.get().asFile
        val archives = buildList {
            for (sub in listOf("apk", "bundle")) {
                val dir = File(outRoot, sub)
                if (!dir.isDirectory) continue
                dir.walkTopDown()
                    .filter { f ->
                        f.isFile &&
                            (f.name.endsWith(".apk", ignoreCase = true) || f.name.endsWith(".aab", ignoreCase = true)) &&
                            !f.name.contains("androidTest", ignoreCase = true)
                    }
                    .forEach { add(it) }
            }
        }.sortedBy { it.path }
        if (archives.isEmpty()) {
            throw GradleException("[verifyPackagedNativeLibs] No built APK or AAB archives found under ${outRoot.path}")
        }
        val strippedRoot = strippedRootDir.get().asFile
        for (archive in archives) {
            val isReleaseArchive = archive.path.contains("release", ignoreCase = true)
            val requireEngine = explicitRequireAllStaged ?: isReleaseArchive
            val relOut = archive.relativeTo(outRoot).path.replace('\\', '/')
            val relParts = relOut.split('/')
            val variantDirName = when {
                relParts.size >= 4 && relParts[0] == "apk" -> {
                    val flavor = relParts[1]
                    val buildType = relParts[2]
                    flavor + buildType.replaceFirstChar { it.uppercaseChar() }
                }
                relParts.size >= 3 && relParts[0] == "bundle" -> relParts[1]
                else -> ""
            }
            val perVariantStrippedDir = if (variantDirName.isNotEmpty()) File(strippedRoot, variantDirName) else strippedRoot
            val summary = verifyHarmonyPackagedArchive(
                archiveFile = archive,
                manifestFile = rootManifestFile,
                requireAllRequiredEngine = requireEngine,
                explicitEnforceV5Purge = enforceV5PurgeProp,
                cmakeStrippedDir = perVariantStrippedDir,
            )
            logger.lifecycle("[verifyPackagedNativeLibs] PASS: ${archive.name} - $summary")
        }
    }
}

val requireAllStagedProp = objects.property(Boolean::class.java).convention(false)
val releaseGraphTasksProp = objects.listProperty(String::class.java).convention(emptyList())

gradle.taskGraph.whenReady {
    val matchedReleaseTasks = allTasks
        .asSequence()
        .filter { it.project.path == project.path && it.name in nonDebugPackagingTaskNames }
        .map { it.name }
        .distinct()
        .sorted()
        .toList()
    releaseGraphTasksProp.set(matchedReleaseTasks)
    requireAllStagedProp.set(explicitRequireAllStaged ?: matchedReleaseTasks.isNotEmpty())
}

val verifyStagedEngineSha256 = tasks.register("verifyStagedEngineSha256") {
    group = "verification"
    description = "Verifies every staged native .so and .q4ocr binary against ENGINE_VERSION.json before packaging."

    val repoRootDir = rootProject.rootDir
    val rootManifestFile = File(repoRootDir, "ENGINE_VERSION.json")
    val srcRootDir = layout.projectDirectory.dir("src").asFile
    val variantSourceDirs = listOf(
        "main",
        "play",
        "sideload",
        "debug",
        "release",
        "playDebug",
        "playRelease",
        "sideloadDebug",
        "sideloadRelease",
    )
    val jniLibsDirs = variantSourceDirs.map { File(srcRootDir, "$it/jniLibs") }
    val assetsDirs = variantSourceDirs.map { File(srcRootDir, "$it/assets") }

    inputs.property("requireAllStaged", requireAllStagedProp)
    inputs.file(rootManifestFile).withPathSensitivity(PathSensitivity.RELATIVE)
    for (dir in jniLibsDirs) {
        inputs.files(fileTree(dir) { include("**/*.so", "**/*.q4ocr") })
            .optional()
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    for (dir in assetsDirs) {
        inputs.files(fileTree(dir) { include("**/*.so", "**/*.q4ocr", "ENGINE_VERSION.json") })
            .optional()
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }

    doLast {
        val requireAllStaged = requireAllStagedProp.get()
        val matchedReleaseTasks = releaseGraphTasksProp.get()
        if (!requireAllStaged && matchedReleaseTasks.isNotEmpty()) {
            logger.warn(
                "[verifyStagedEngineSha256] WARNING: Missing-required staged binary check explicitly bypassed while non-debug packaging tasks are in graph: ${matchedReleaseTasks.joinToString(", ")}",
            )
        }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65_536)
            file.inputStream().use { inp ->
                while (true) {
                    val read = inp.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { b -> String.format(Locale.ROOT, "%02x", b.toInt() and 0xFF) }
        }

        val stagedFiles = buildList {
            for (dir in jniLibsDirs + assetsDirs) {
                if (!dir.isDirectory) continue
                dir.walkTopDown()
                    .filter { f ->
                        f.isFile && (
                            f.name.endsWith(".so", ignoreCase = true) ||
                                f.name.endsWith(".q4ocr", ignoreCase = true)
                            )
                    }
                    .forEach { add(it) }
            }
        }.sortedBy { it.relativeTo(repoRootDir).invariantSeparatorsPath }

        val assetsManifestFiles = assetsDirs
            .map { File(it, "ENGINE_VERSION.json") }
            .filter { it.isFile }

        if (stagedFiles.isEmpty() && assetsManifestFiles.isEmpty() && !requireAllStaged) {
            logger.lifecycle(
                "[verifyStagedEngineSha256] No staged native .so / .q4ocr binaries present; skipping SHA-256 gate (source-only / CI build).",
            )
            return@doLast
        }

        if (!rootManifestFile.isFile) {
            throw GradleException("Missing ENGINE_VERSION.json at ${rootManifestFile.path}")
        }
        val parsed = JsonSlurper().parse(rootManifestFile) as? Map<*, *>
            ?: throw GradleException("Malformed ENGINE_VERSION.json: expected root JSON object")
        val releaseTag = parsed["engine_release_tag"]?.toString()?.trim().orEmpty()
        val artifacts = parsed["artifacts"] as? Map<*, *>
            ?: throw GradleException("Malformed ENGINE_VERSION.json: missing 'artifacts' object")

        val hex64Regex = Regex("^[0-9a-f]{64}$")
        data class ExpectedStagedBinary(
            val key: String,
            val sha256: String,
            val sizeBytes: Long,
            val required: Boolean,
        )

        val expectedByRelPath = LinkedHashMap<String, ExpectedStagedBinary>()
        val failures = mutableListOf<String>()

        for ((rawKey, rawVal) in artifacts) {
            val key = rawKey?.toString()?.trim().orEmpty()
            val art = rawVal as? Map<*, *> ?: continue
            val stageRel = art["stage_relpath"]?.toString()?.trim()?.replace('\\', '/').orEmpty()
            if (!stageRel.endsWith(".so", ignoreCase = true) && !stageRel.endsWith(".q4ocr", ignoreCase = true)) {
                continue
            }
            val sha = art["sha256"]?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (!hex64Regex.matches(sha)) {
                failures += "Malformed sha256 in ENGINE_VERSION.json for artifact '$key' ($stageRel)"
                continue
            }
            val sizeBytes = (art["size_bytes"] as? Number)?.toLong() ?: -1L
            val required = art["required"] as? Boolean ?: false
            expectedByRelPath[stageRel] = ExpectedStagedBinary(
                key = key,
                sha256 = sha,
                sizeBytes = sizeBytes,
                required = required,
            )
        }

        // Validate pinned AAR & CMake native lib metadata in ENGINE_VERSION.json (LiteRT 2.5.0, androidx, libtilawa.so)
        val aarLibs = parsed["aar_native_libs"] as? Map<*, *>
        if (aarLibs != null) {
            for ((rawKey, rawVal) in aarLibs) {
                val key = rawKey?.toString()?.trim().orEmpty()
                val art = rawVal as? Map<*, *>
                if (art == null) {
                    failures += "Malformed aar_native_libs entry '$key' in ENGINE_VERSION.json"
                    continue
                }
                val fname = art["filename"]?.toString()?.trim().orEmpty()
                val sha = art["sha256"]?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val sizeBytes = (art["size_bytes"] as? Number)?.toLong() ?: -1L
                if (!fname.endsWith(".so") || !hex64Regex.matches(sha) || sizeBytes <= 0L) {
                    failures += "Invalid aar_native_libs pin '$key' ($fname) in ENGINE_VERSION.json"
                }
            }
        }
        val cmakeLibs = parsed["cmake_native_libs"] as? Map<*, *>
        if (cmakeLibs != null) {
            for ((rawKey, rawVal) in cmakeLibs) {
                val key = rawKey?.toString()?.trim().orEmpty()
                val art = rawVal as? Map<*, *>
                val fname = art?.get("filename")?.toString()?.trim().orEmpty()
                if (!fname.endsWith(".so")) {
                    failures += "Invalid cmake_native_libs entry '$key' in ENGINE_VERSION.json"
                }
            }
        }

        if (assetsManifestFiles.isNotEmpty()) {
            val rootSha = sha256Hex(rootManifestFile)
            for (assetsManifestFile in assetsManifestFiles) {
                val assetsSha = sha256Hex(assetsManifestFile)
                if (rootSha != assetsSha) {
                    val rel = assetsManifestFile.relativeTo(repoRootDir).invariantSeparatorsPath
                    failures += "Stale $rel (sha256=$assetsSha != root sha256=$rootSha)"
                }
            }
        }

        val presentRelPaths = HashSet<String>()
        for (stagedFile in stagedFiles) {
            val relPath = stagedFile.relativeTo(repoRootDir).invariantSeparatorsPath
            presentRelPaths += relPath
            val expected = expectedByRelPath[relPath]
            if (expected == null) {
                failures += "Unexpected staged native binary not pinned in ENGINE_VERSION.json: $relPath"
                continue
            }
            val actualSize = stagedFile.length()
            val actualSha = sha256Hex(stagedFile)
            if (expected.sizeBytes > 0L && actualSize != expected.sizeBytes) {
                failures += "Size mismatch for $relPath (${expected.key}): expected ${expected.sizeBytes} B, actual $actualSize B (sha256=$actualSha)"
            } else if (actualSha != expected.sha256) {
                failures += "SHA-256 mismatch for $relPath (${expected.key}): expected ${expected.sha256}, actual $actualSha"
            }
            if (relPath.contains("/jniLibs/arm64-v8a/") && stagedFile.name.endsWith(".so", ignoreCase = true)) {
                auditHarmonyArm64Elf(relPath, stagedFile.name, stagedFile.readBytes(), failures)
            } else if (relPath.contains("/assets/hexagon/") && stagedFile.name.endsWith(".so", ignoreCase = true)) {
                val archDir = relPath.substringAfter("/assets/hexagon/").substringBefore('/')
                auditHarmonyHexagonElf(relPath, archDir, stagedFile.readBytes(), failures)
            }
        }

        val missingRequired = expectedByRelPath.entries
            .filter { (relPath, expected) -> expected.required && relPath !in presentRelPaths }

        if (requireAllStaged) {
            for ((relPath, expected) in missingRequired) {
                failures += "Missing required staged native binary (${expected.key}): $relPath"
            }
        } else if (missingRequired.isNotEmpty()) {
            logger.warn(
                "[verifyStagedEngineSha256] Skipping missing-required check for ${missingRequired.size} required native binary(ies) (requireAllStaged=false, non-release build or explicit opt-out).",
            )
        }

        if (failures.isNotEmpty()) {
            throw GradleException(
                "Staged native engine SHA-256 verification FAILED (${failures.size} error(s)) against ENGINE_VERSION.json ($releaseTag):\n - " +
                    failures.joinToString("\n - "),
            )
        }

        logger.lifecycle(
            "[verifyStagedEngineSha256] Verified ${stagedFiles.size} staged native binary file(s) against ENGINE_VERSION.json (tag=$releaseTag, requireAllStaged=$requireAllStaged).",
        )
    }
}

tasks.matching { task ->
    task.name.startsWith("merge") &&
        (task.name.endsWith("JniLibFolders") || task.name.endsWith("Assets"))
}.configureEach {
    dependsOn(verifyStagedEngineSha256)
}

tasks.withType<ExtractNativeDebugMetadataTask>().configureEach {
    inputs.files(fileTree(prebuiltNativeDebugSymbolsDir))
        .optional()
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stagedDir = prebuiltNativeDebugSymbolsDir
    val outDirProp = outputDir
    doLast {
        if (!stagedDir.isDirectory) return@doLast
        val targetRoot = outDirProp.get().asFile
        val abiDirs = stagedDir.listFiles()?.filter { it.isDirectory } ?: return@doLast
        var injected = 0
        for (abiDir in abiDirs) {
            val symbolFiles = abiDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".so.dbg") || it.name.endsWith(".so.sym"))
            } ?: continue
            if (symbolFiles.isEmpty()) continue
            val destAbiDir = File(targetRoot, abiDir.name)
            destAbiDir.mkdirs()
            for (symFile in symbolFiles) {
                val baseLib = symFile.name.removeSuffix(".dbg").removeSuffix(".sym")
                val altExt = if (symFile.name.endsWith(".dbg")) ".sym" else ".dbg"
                File(destAbiDir, "$baseLib$altExt").delete()
                symFile.copyTo(File(destAbiDir, symFile.name), overwrite = true)
                injected += 1
            }
        }
        if (injected > 0) {
            logger.lifecycle(
                "[harmony-debug-symbols] Injected $injected prebuilt engine symbol file(s) into ${targetRoot.path}",
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.window:window:1.5.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    // Official Google AI Edge LiteRT 2.5.0 (Apache-2.0, 16 KB PT_LOAD aligned, arm64-v8a via abiFilters,
    // 0 GMS/Firebase deps) — sole permitted external ML runtime, strictly for Tilawa v3.2.0 Quran Hifz.
    implementation("com.google.ai.edge.litert:litert:2.5.0")
    // Zero-CAMERA Google Play Services QR code scanner (Play flavor ONLY; 0 CAMERA permission in Play manifest,
    // and ZERO GMS / ML Kit / Firebase / DataTransport modules in the sideload APK!).
    "playImplementation"("com.google.android.gms:play-services-code-scanner:16.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core-ktx:1.7.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
