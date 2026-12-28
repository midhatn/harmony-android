// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Result of a bounded sideload shell execution (`ADB_TLS` or `SHIZUKU`).
 */
data class SideloadShellResult(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
) {
    val ok: Boolean get() = exitCode == 0 && !timedOut
}

/**
 * Pure JVM-testable shell runner interface with bounded execution timeout and instant cancel.
 */
interface SideloadShellRunner {
    fun run(command: List<String>, timeoutMs: Long = SideloadAdbShizukuDriver.DEFAULT_TIMEOUT_MS): SideloadShellResult
    fun cancelActive()
}

/**
 * Real Android `ProcessBuilder` runner enforcing strict bounded timeouts and immediate child
 * destruction on kill switch (`app/src/sideload/` ONLY — NEVER compiled into Play AAB).
 */
class ProcessSideloadShellRunner : SideloadShellRunner {
    private val activeProcess = AtomicReference<Process?>(null)

    override fun run(command: List<String>, timeoutMs: Long): SideloadShellResult {
        if (command.isEmpty()) return SideloadShellResult(exitCode = -1, stderr = "empty command")
        if (!isAndroidRuntime()) {
            return SideloadShellResult(exitCode = -1, stderr = "host_jvm_shell_disabled")
        }
        var proc: Process? = null
        return try {
            val started = ProcessBuilder(command).redirectErrorStream(false).start()
            proc = started
            activeProcess.set(started)
            val safeTimeout = timeoutMs.coerceIn(250L, 15_000L)
            // Drain stdout and stderr concurrently BEFORE waitFor() so >64 KiB outputs
            // (e.g. `uiautomator dump /dev/tty`) never deadlock on full OS pipes.
            val outRef = AtomicReference("")
            val errRef = AtomicReference("")
            val outThread = thread(start = true, isDaemon = true, name = "harmony-cua-stdout") {
                outRef.set(readBoundedUtf8(started.inputStream, MAX_CAPTURED_BYTES))
            }
            val errThread = thread(start = true, isDaemon = true, name = "harmony-cua-stderr") {
                errRef.set(readBoundedUtf8(started.errorStream, MAX_CAPTURED_BYTES))
            }
            val finished = started.waitFor(safeTimeout, TimeUnit.MILLISECONDS)
            if (!finished) {
                started.destroyForcibly()
                activeProcess.compareAndSet(started, null)
                runCatching { outThread.join(200L) }
                runCatching { errThread.join(200L) }
                return SideloadShellResult(exitCode = -124, stderr = "command timed out", timedOut = true)
            }
            runCatching { outThread.join(500L) }
            runCatching { errThread.join(500L) }
            activeProcess.compareAndSet(started, null)
            SideloadShellResult(
                exitCode = started.exitValue(),
                stdout = outRef.get().trim(),
                stderr = errRef.get().trim(),
            )
        } catch (t: Throwable) {
            SideloadShellResult(exitCode = -1, stderr = t.message ?: t.javaClass.simpleName)
        } finally {
            proc?.let { activeProcess.compareAndSet(it, null) }
        }
    }

    private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String = runCatching {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val toKeep = minOf(n, (maxBytes - total).coerceAtLeast(0))
                if (toKeep > 0) {
                    out.write(buf, 0, toKeep)
                    total += toKeep
                }
            }
        }
        out.toString(Charsets.UTF_8.name())
    }.getOrDefault("")

    companion object {
        private const val MAX_CAPTURED_BYTES: Int = 512 * 1024
    }

    override fun cancelActive() {
        val p = activeProcess.getAndSet(null)
        runCatching { p?.destroyForcibly() }
    }

    private fun isAndroidRuntime(): Boolean {
        val vendor = System.getProperty("java.vendor").orEmpty()
        val vm = System.getProperty("java.vm.name").orEmpty()
        return vendor.contains("Android", ignoreCase = true) || vm.contains("Dalvik", ignoreCase = true)
    }
}

/**
 * Real Sideload-Only ADB-TLS / Shizuku OS-wide CUA action driver (`AND-05`):
 * - Executes strictly allowlisted `input tap/swipe/text/keyevent`, `uiautomator dump`, and
 *   `am start` commands with strict metacharacter sanitization and bounded timeouts.
 * - Supports instant cancel (`cancelImmediate()`) triggered by hardware touch kill switch.
 * - Strictly isolated inside `app/src/sideload/` (ZERO classes compiled into Play flavor DEX).
 */
class SideloadAdbShizukuDriver(
    override val backend: SideloadCuaBackend = SideloadCuaBackend.ADB_TLS,
    private val shellRunner: SideloadShellRunner = ProcessSideloadShellRunner(),
    private val screenWidthPxProvider: () -> Int = { SideloadCuaController.resolveLiveDisplaySizePx().first },
    private val screenHeightPxProvider: () -> Int = { SideloadCuaController.resolveLiveDisplaySizePx().second },
    private val adbEndpointProvider: () -> String = { "" },
    private val commandTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : SideloadCuaExecutionDriver {

    @Volatile
    var lastProbeOutput: String = ""
        private set

    fun buildShellPrefix(): List<String> = when (backend) {
        SideloadCuaBackend.ADB_TLS -> {
            val ep = adbEndpointProvider().trim()
            if (ep.isNotEmpty() && isValidAdbEndpoint(ep)) {
                listOf("adb", "-s", ep, "shell")
            } else {
                listOf("adb", "shell")
            }
        }
        SideloadCuaBackend.SHIZUKU -> listOf("rish", "-c")
        SideloadCuaBackend.VIRTUAL_DISPLAY_MIRROR -> listOf("sh", "-c")
    }

    fun buildWrappedCommand(deviceArgs: List<String>): List<String> {
        val prefix = buildShellPrefix()
        return when (prefix.lastOrNull()) {
            "-c" -> {
                // Single-quote any argument containing shell metacharacters, globbing, comments,
                // parentheses, or `$` inner-class names before passing to `rish -c` / `sh -c`.
                prefix + listOf(deviceArgs.joinToString(" ") { quotePosixArgIfNeeded(it) })
            }
            "shell" -> {
                // `adb shell <args...>` concatenates trailing args with spaces and passes them to
                // `/system/bin/sh -c` on the device; quote each token identically to prevent `$Inner`
                // variable expansion, globbing, and shell metacharacter interpretation.
                prefix + deviceArgs.map { quotePosixArgIfNeeded(it) }
            }
            else -> prefix + deviceArgs
        }
    }

    override fun isBackendReady(): Boolean {
        val probeCmd = when (backend) {
            SideloadCuaBackend.ADB_TLS -> {
                val ep = adbEndpointProvider().trim()
                if (ep.isNotEmpty() && isValidAdbEndpoint(ep)) {
                    listOf("adb", "-s", ep, "get-state")
                } else {
                    listOf("adb", "get-state")
                }
            }
            SideloadCuaBackend.SHIZUKU -> buildWrappedCommand(listOf("id"))
            // VirtualDisplay Mirror requires shell UID (uid=2000) for INJECT_EVENTS; never report ready under unprivileged app UID!
            SideloadCuaBackend.VIRTUAL_DISPLAY_MIRROR -> buildWrappedCommand(listOf("id"))
        }
        val res = shellRunner.run(probeCmd, timeoutMs = PROBE_TIMEOUT_MS)
        lastProbeOutput = res.stdout.ifBlank { res.stderr }
        return when (backend) {
            SideloadCuaBackend.ADB_TLS -> res.ok && res.stdout.contains("device", ignoreCase = true)
            // Enforce non-root shell UID (uid=2000) only — reject uid=0 root execution.
            SideloadCuaBackend.SHIZUKU -> res.ok && res.stdout.contains("uid=2000") && !res.stdout.contains("uid=0(")
            SideloadCuaBackend.VIRTUAL_DISPLAY_MIRROR -> res.ok && res.stdout.contains("uid=2000") && !res.stdout.contains("uid=0(")
        }
    }

    fun normToScreenPxOrNull(normX: Int, normY: Int): Pair<Int, Int>? {
        val rawW = screenWidthPxProvider()
        val rawH = screenHeightPxProvider()
        if (rawW <= 0 || rawH <= 0) return null
        val w = rawW.coerceIn(320, 4096)
        val h = rawH.coerceIn(320, 4096)
        val px = ((normX.coerceIn(0, 1000).toLong() * (w - 1).toLong()) / 1000L).toInt()
        val py = ((normY.coerceIn(0, 1000).toLong() * (h - 1).toLong()) / 1000L).toInt()
        return px to py
    }

    fun normToScreenPx(normX: Int, normY: Int): Pair<Int, Int> =
        normToScreenPxOrNull(normX, normY)
            ?: throw IllegalStateException("Live display resolution unavailable; attach Android Context before mapping NORM1000 coordinates")

    fun tap(xPx: Int, yPx: Int): SideloadShellResult =
        shellRunner.run(
            buildWrappedCommand(listOf("input", "tap", xPx.coerceAtLeast(0).toString(), yPx.coerceAtLeast(0).toString())),
            timeoutMs = commandTimeoutMs,
        )

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 260): SideloadShellResult =
        shellRunner.run(
            buildWrappedCommand(
                listOf(
                    "input",
                    "swipe",
                    x1.coerceAtLeast(0).toString(),
                    y1.coerceAtLeast(0).toString(),
                    x2.coerceAtLeast(0).toString(),
                    y2.coerceAtLeast(0).toString(),
                    durationMs.coerceIn(50, 3000).toString(),
                ),
            ),
            timeoutMs = commandTimeoutMs,
        )

    fun inputText(rawText: String): SideloadShellResult {
        val sanitized = sanitizeInputText(rawText)
        if (sanitized.isEmpty()) {
            return SideloadShellResult(exitCode = -2, stderr = "empty or unsafe input text")
        }
        return shellRunner.run(
            buildWrappedCommand(listOf("input", "text", sanitized)),
            timeoutMs = commandTimeoutMs,
        )
    }

    fun keyEvent(keyCode: Int): SideloadShellResult {
        if (keyCode !in 0..512) {
            return SideloadShellResult(exitCode = -2, stderr = "invalid keyevent code")
        }
        return shellRunner.run(
            buildWrappedCommand(listOf("input", "keyevent", keyCode.toString())),
            timeoutMs = commandTimeoutMs,
        )
    }

    fun dumpUiHierarchy(): SideloadShellResult =
        shellRunner.run(
            buildWrappedCommand(listOf("uiautomator", "dump", "/dev/tty")),
            timeoutMs = commandTimeoutMs,
        )

    fun launchActivity(componentOrPackage: String): SideloadShellResult {
        val clean = componentOrPackage.trim()
        if (!SAFE_COMPONENT_RE.matches(clean)) {
            return SideloadShellResult(exitCode = -2, stderr = "unsafe component/package '$clean'")
        }
        val args = if (clean.contains('/')) {
            listOf("am", "start", "-n", clean)
        } else {
            listOf("monkey", "-p", clean, "-c", "android.intent.category.LAUNCHER", "1")
        }
        return shellRunner.run(buildWrappedCommand(args), timeoutMs = commandTimeoutMs)
    }

    override fun dispatchAction(actionSummary: String, normX: Int, normY: Int): Boolean {
        val lower = actionSummary.trim().lowercase()
        val res = when {
            lower.startsWith("text:") -> inputText(actionSummary.substringAfter(':'))
            lower.startsWith("keyevent:") -> keyEvent(actionSummary.substringAfter(':').trim().toIntOrNull() ?: -1)
            lower.startsWith("dump_ui") -> dumpUiHierarchy()
            lower.startsWith("am_start:") -> launchActivity(actionSummary.substringAfter(':').trim())
            lower.startsWith("swipe:") -> {
                val parts = lower.removePrefix("swipe:").split(",")
                if (parts.size >= 4) {
                    val fallbackCoords = normToScreenPxOrNull(normX, normY)
                    val x1 = parts[0].trim().toIntOrNull() ?: fallbackCoords?.first ?: return false
                    val y1 = parts[1].trim().toIntOrNull() ?: fallbackCoords?.second ?: return false
                    val x2 = parts[2].trim().toIntOrNull() ?: fallbackCoords?.first ?: return false
                    val y2 = parts[3].trim().toIntOrNull() ?: fallbackCoords?.second ?: return false
                    val dur = parts.getOrNull(4)?.trim()?.toIntOrNull() ?: 260
                    swipe(x1, y1, x2, y2, dur)
                } else {
                    val (px, py) = normToScreenPxOrNull(normX, normY) ?: return false
                    tap(px, py)
                }
            }
            else -> {
                val (px, py) = normToScreenPxOrNull(normX, normY) ?: return false
                tap(px, py)
            }
        }
        return res.ok
    }

    override fun cancelImmediate() {
        shellRunner.cancelActive()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5_000L
        const val PROBE_TIMEOUT_MS: Long = 1_500L

        private val SAFE_COMPONENT_RE = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+(/[A-Za-z0-9_.$]+)?$""")
        private val SAFE_UNQUOTED_POSIX_TOKEN_RE = Regex("""^[A-Za-z0-9_./:%+=,-]+$""")
        private val SHELL_META_RE = Regex("""[;&|`$<>\\'"\n\r\t\u0000^@()\[\]*?#~{}]""")

        fun isValidAdbEndpoint(endpoint: String): Boolean {
            val trimmed = endpoint.trim()
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx <= 0 || colonIdx != trimmed.lastIndexOf(':')) return false
            val host = trimmed.substring(0, colonIdx)
            val portStr = trimmed.substring(colonIdx + 1)
            if (portStr.isEmpty() || portStr.length > 5 || !portStr.all { it.isDigit() }) return false
            val port = portStr.toIntOrNull() ?: return false
            if (port !in 1..65535) return false
            if (host == "localhost") return true
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = IntArray(4)
            for (i in 0..3) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return false
                if (p.length > 1 && p[0] == '0') return false
                val v = p.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            return when {
                octets[0] == 127 && octets[1] == 0 && octets[2] == 0 && octets[3] == 1 -> true
                octets[0] == 10 -> true
                octets[0] == 192 && octets[1] == 168 -> true
                octets[0] == 172 && octets[1] in 16..31 -> true
                else -> false
            }
        }

        fun quotePosixArgIfNeeded(arg: String): String {
            if (arg.isNotEmpty() && SAFE_UNQUOTED_POSIX_TOKEN_RE.matches(arg)) return arg
            return "'" + arg.replace("'", "'\\''") + "'"
        }

        fun sanitizeInputText(raw: String, maxLen: Int = 256): String {
            val stripped = SHELL_META_RE.replace(raw, "").trim().take(maxLen)
            return stripped.replace(" ", "%s")
        }
    }
}
