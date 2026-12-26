// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.data.QuranQuoteVerdict
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.mcp.HarmonyMcpToolHost
import com.harmony.qwen4.mcp.McpContentBlock
import com.harmony.qwen4.mcp.McpContentSanitizer
import com.harmony.qwen4.mcp.McpLocalServerHandler
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.McpToolCallResult
import com.harmony.qwen4.mcp.McpToolDescriptor
import com.harmony.qwen4.ocr.OkHttpQuranVerifyClient
import com.harmony.qwen4.ocr.QuranLookupResult
import com.harmony.qwen4.ocr.QuranLookupVerse
import com.harmony.qwen4.ocr.QuranMushafPipeline
import com.harmony.qwen4.ocr.QuranTajweedAnnotationResult
import com.harmony.qwen4.ocr.QuranTajweedEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyResult
import com.harmony.qwen4.ocr.QuranVerifyStatus
import com.harmony.qwen4.ocr.QuranWordDiff
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.quran.QuranClipboardSanitizer
import com.harmony.qwen4.quran.QuranMetadataCatalog
import com.harmony.qwen4.quran.QuranTajweedByteSpan
import com.harmony.qwen4.quran.QuranTajweedRenderer
import com.harmony.qwen4.quran.TajweedColorBucket
import com.harmony.qwen4.quran.TajweedPaletteTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive JVM unit test suite for Harmony V8's 100%-Offline Zero-Corruption Quran
 * Verification Guardrails, `U+06DD` Sanitizer Carve-Out, `@me` Offline Quran MCP Tools,
 * `StreamGuards.QuranQuoteGuard`, and 8-Color Light/Dark/Sepia Tajweed Renderer + PUA-Safe Copy.
 */
class V8QuranVerifyAndTajweedUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // 1. [P0 BUG FIX] U+06DD (۝ End of Ayah) Sanitizer Carve-Out
    // =========================================================================

    @Test
    fun mcpContentSanitizerPreservesU06ddEndOfAyahWhileStrippingPromptInjectionCfAndCc() {
        val quranWithPoison = StringBuilder()
            .append("قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD١")
            .append('\u200B') // ZWSP (Cf) -> MUST strip
            .append('\u202E') // RLO bidi override (Cf) -> MUST strip
            .append('\u061C') // Arabic Letter Mark (Cf) -> MUST strip
            .append('\u2060') // Word Joiner (Cf) -> MUST strip
            .append('\uFEFF') // BOM (Cf) -> MUST strip
            .appendCodePoint(0xE0049) // Unicode Tag 'I' (Cf) -> MUST strip
            .append('\u0000') // NUL (Cc) -> MUST strip
            .append('\u001B') // ESC (Cc) -> MUST strip
            .append(" ٱللَّهُ ٱلصَّمَدُ \u06DD٢")
            .toString()

        assertFalse("U+06DD (۝) MUST be whitelisted", McpContentSanitizer.isDisallowedCodePoint(0x06DD))
        assertTrue("U+202E RLO MUST remain disallowed", McpContentSanitizer.isDisallowedCodePoint(0x202E))
        assertTrue("U+061C ALM MUST remain disallowed", McpContentSanitizer.isDisallowedCodePoint(0x061C))
        assertTrue("Plane-14 tag MUST remain disallowed", McpContentSanitizer.isDisallowedCodePoint(0xE0049))

        val report = McpContentSanitizer.sanitize(quranWithPoison)
        assertTrue(report.hadSuspiciousChars)
        assertEquals(6, report.strippedFormatCount)
        assertEquals(2, report.strippedControlCount)
        assertEquals(
            "قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD١ ٱللَّهُ ٱلصَّمَدُ \u06DD٢",
            report.sanitizedText,
        )
        assertEquals(2, report.sanitizedText.count { it == '\u06DD' })

        // Clean Quranic text with U+06DD triggers ZERO false poisoning alarms
        val cleanAyah = "بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ \u06DD١"
        val cleanReport = McpContentSanitizer.sanitize(cleanAyah)
        assertFalse("Clean Quran ayah with U+06DD must not be flagged suspicious", cleanReport.hadSuspiciousChars)
        assertEquals(cleanAyah, cleanReport.sanitizedText)

        // Preserved through sanitizeJsonObject, sanitizeToolDescriptor, and McpToolBridge.capAndSanitizeOutput
        val (cleanObj, jsonRep) = McpContentSanitizer.sanitizeJsonObject(
            JSONObject().put("ayah", "ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَـٰلَمِينَ \u06DD٢\u202E"),
        )
        assertTrue(jsonRep.hadSuspiciousChars)
        assertEquals("ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَـٰلَمِينَ \u06DD٢", cleanObj.getString("ayah"))

        val (cleanTool, _) = McpContentSanitizer.sanitizeToolDescriptor(
            McpToolDescriptor(name = "quran_verify", description = "Verifies ayah ending with \u06DD marker\u200B"),
        )
        assertTrue(cleanTool.description.contains('\u06DD'))
        assertFalse(cleanTool.description.contains('\u200B'))

        val capped = McpToolBridge.capAndSanitizeOutput("تَبَٰرَكَ ٱلَّذِى بِيَدِهِ ٱلْمُلْكُ \u06DD١\u202E")
        assertTrue(capped.contains('\u06DD'))
        assertFalse(capped.contains('\u202E'))
    }

    // =========================================================================
    // 2. [P0] 3-Stage Zero-Corruption Quran Mushaf Pipeline + Loopback Auth
    // =========================================================================

    @Test
    fun threeStageMushafPipelineSnapsCorruptedOcrToCanonicalHafsRecordsDiffsAndFailsClosedOnNonQuran() = runBlocking {
        val dir = tempFolder.newFolder("vlocr_v8_3stage")
        val nuqtaModel = File(dir, "nuqta_arabic_ocr_08b_q4.q4vlocr").apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000nuqta08b".toByteArray(Charsets.US_ASCII))
        }

        // Exact Task 1.3 Ayat al-Kursi OCR corruption fixture (ٱلسَّمَٰتِ & لَتَّٰلࣱا -> ٱلسَّمَـٰوَٰتِ)
        val corruptedOcr =
            "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَّهُۥ مَا فِى ٱلسَّمَٰتِ وَمَا فِى ٱلْأَرْضِ ۗ وَسِعَ كُرْسِيُّهُ لَتَّٰلࣱا وَٱلْأَرْضَ"
        val canonicalUthmani =
            "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَّهُۥ مَا فِى ٱلسَّمَـٰوَٰتِ وَمَا فِى ٱلْأَرْضِ ۗ وَسِعَ كُرْسِيُّهُ ٱلسَّمَـٰوَٰتِ وَٱلْأَرْضَ"

        val ocrTextRef = AtomicReference(corruptedOcr)
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 0L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long = 701L
            override fun vlocrRecognizeTiledRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int, maxStrips: Int): String =
                JSONObject()
                    .put("text", ocrTextRef.get())
                    .put("elapsed_ms", 280.0)
                    .put("tile_count", 5)
                    .toString()
            override fun vlocrClose(handle: Long) {}
        }

        val tajweedReceivedText = AtomicReference("")
        val verifyReceivedApiKey = AtomicReference("")
        val fakeVerifyClient = object : QuranVerifyEndpointClient {
            override suspend fun verifyText(text: String, port: Int, apiKey: String, expectedRef: String?): QuranVerifyResult {
                verifyReceivedApiKey.set(apiKey)
                return QuranVerifyResult(
                    status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                    canonicalUthmani = canonicalUthmani,
                    surah = 2,
                    ayahStart = 255,
                    ayahEnd = 255,
                    verseKey = "2:255",
                    madaniPage = 42,
                    matchedWordCount = 19,
                    totalWordCount = 21,
                    wordDiffs = listOf(
                        QuranWordDiff(16, "ٱلسَّمَٰتِ", "ٱلسَّمَـٰوَٰتِ", "letter_diff", 2, 255),
                        QuranWordDiff(43, "لَتَّٰلࣱا", "ٱلسَّمَـٰوَٰتِ", "word_mismatch", 2, 255),
                    ),
                )
            }

            override suspend fun lookupAyah(
                ref: String?,
                surah: Int?,
                ayah: Int?,
                ayahEnd: Int?,
                query: String?,
                port: Int,
                apiKey: String,
            ): QuranLookupResult = QuranLookupResult(ok = false, error = "unused")
        }

        val fakeTajweedClient = object : QuranTajweedEndpointClient {
            override suspend fun annotateUthmani(uthmaniText: String, port: Int, apiKey: String, maxBytes: Int): QuranTajweedAnnotationResult {
                tajweedReceivedText.set(uthmaniText)
                val firstWordBytes = "ٱللَّهُ".toByteArray(Charsets.UTF_8).size
                return QuranMushafPipeline.parseTajweedEndpointJson(
                    JSONObject().apply {
                        put("word_count", 21)
                        put("waqf_count", 2)
                        put("rule_count", 1)
                        put(
                            "rules",
                            JSONArray().put(
                                JSONObject()
                                    .put("code", "lam_jalalah_tafkheem")
                                    .put("color_bucket", "tafkhim")
                                    .put("byte_start", 0)
                                    .put("byte_end", firstWordBytes),
                            ),
                        )
                        put("context_block", "<quran_tajweed_analysis>\n{\"waqf_count\":2,\"rule_count\":1}\n</quran_tajweed_analysis>")
                    }.toString(),
                )
            }
        }

        val res = QuranMushafPipeline.runThreeStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "اشرح أحكام التجويد في آية الكرسي",
            enginePort = 8080,
            engineApiKey = "hrm_local_loopback_secret_123456",
            backend = fakeBackend,
            verifyClient = fakeVerifyClient,
            tajweedClient = fakeTajweedClient,
        )

        assertTrue(res.triggered)
        assertTrue(res.canonicalVerified)
        assertEquals(QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS, res.verificationStatus)
        assertEquals("2:255", res.verifiedVerseRef)
        assertEquals(42, res.verifiedMadaniPage)
        assertEquals("hrm_local_loopback_secret_123456", verifyReceivedApiKey.get())
        // Stage 2 MUST receive the 100.000% snapped canonical Uthmani text — NEVER the corrupted OCR text!
        assertEquals(canonicalUthmani, res.uthmaniText)
        assertEquals(corruptedOcr, res.rawOcrText)
        assertEquals(canonicalUthmani, tajweedReceivedText.get())
        assertEquals(2, res.wordDiffs.size)
        assertEquals("ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ", res.wordDiffs[0].formatArrow())
        assertEquals("لَتَّٰلࣱا -> ٱلسَّمَـٰوَٰتِ", res.wordDiffs[1].formatArrow())
        assertTrue(res.injectedBlock.contains("<quran_verification>"))
        assertTrue(res.injectedBlock.contains("ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ"))
        assertTrue(res.injectedBlock.contains("<quran_tajweed_analysis>"))
        assertEquals(1, res.tajweedSpans.size)
        assertEquals(TajweedColorBucket.TAFKHIM, res.tajweedSpans.single().resolveBucket())

        // Fail-closed on non-Quran Arabic text (e.g., classical prose/poetry with dense Harakat): NEVER snap!
        ocrTextRef.set("قِفَا نَبْكِ مِنْ ذِكْرَىٰ حَبِيبٍ وَمَنْزِلِ بِسِقْطِ ٱللِّوَىٰ بَيْنَ ٱلدَّخُولِ فَحَوْمَلِ")
        val nonQuranVerifier = object : QuranVerifyEndpointClient {
            override suspend fun verifyText(text: String, port: Int, apiKey: String, expectedRef: String?): QuranVerifyResult =
                QuranVerifyResult(status = QuranVerifyStatus.NOT_QURAN)
            override suspend fun lookupAyah(ref: String?, surah: Int?, ayah: Int?, ayahEnd: Int?, query: String?, port: Int, apiKey: String): QuranLookupResult =
                QuranLookupResult(ok = false)
        }
        val tajweedCalledOnNonQuran = AtomicReference(false)
        val nonQuranRes = QuranMushafPipeline.runThreeStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "اقرأ هذه الصفحة",
            enginePort = 8080,
            backend = fakeBackend,
            verifyClient = nonQuranVerifier,
            tajweedClient = object : QuranTajweedEndpointClient {
                override suspend fun annotateUthmani(uthmaniText: String, port: Int, apiKey: String, maxBytes: Int): QuranTajweedAnnotationResult {
                    tajweedCalledOnNonQuran.set(true)
                    return QuranTajweedAnnotationResult(ok = true, contextBlock = "<quran_tajweed_analysis>{}</quran_tajweed_analysis>")
                }
            },
        )
        assertFalse("Confirmed non-Quran Arabic MUST fail closed", nonQuranRes.triggered)
        assertFalse(nonQuranRes.canonicalVerified)
        assertEquals(QuranVerifyStatus.NOT_QURAN, nonQuranRes.verificationStatus)
        assertFalse("Tajweed stage must NOT run when verifier fails closed on non-Quran", tajweedCalledOnNonQuran.get())

        // Fail-closed Unavailable singleton when :engine is stopped or DB missing
        val unavailVerify = QuranVerifyEndpointClient.Unavailable.verifyText("ٱللَّهُ", 8080)
        assertEquals(QuranVerifyStatus.UNAVAILABLE, unavailVerify.status)
        assertFalse(unavailVerify.endpointAvailable)
        assertFalse(unavailVerify.dbLoaded)
        val unavailLookup = QuranVerifyEndpointClient.Unavailable.lookupAyah(ref = "2:255", port = 8080)
        assertFalse(unavailLookup.ok)
        assertFalse(unavailLookup.endpointAvailable)
        assertFalse(unavailLookup.dbLoaded)
    }

    @Test
    fun okHttpQuranVerifyClientCallsLoopbackVerifyAndLookupWithBearerAuthAndFailsClosedOn503() = runBlocking {
        val capturedAuth = AtomicReference("")
        val capturedPaths = mutableListOf<String>()

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val worker = Thread {
            fun readAsciiLine(inp: BufferedInputStream): String? {
                val out = ByteArrayOutputStream(128)
                var b = inp.read()
                if (b == -1) return null
                while (b != -1 && b != '\n'.code) {
                    if (b != '\r'.code) out.write(b)
                    b = inp.read()
                }
                return out.toString(Charsets.ISO_8859_1.name())
            }
            repeat(3) {
                server.accept().use { sock ->
                    val inp = BufferedInputStream(sock.getInputStream())
                    val reqLine = readAsciiLine(inp).orEmpty()
                    val parts = reqLine.split(' ')
                    val method = parts.getOrNull(0).orEmpty()
                    val path = parts.getOrNull(1).orEmpty()
                    capturedPaths += "$method $path"
                    var contentLength = 0
                    while (true) {
                        val line = readAsciiLine(inp) ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Authorization:", ignoreCase = true)) {
                            capturedAuth.set(line.substringAfter(':').trim())
                        }
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLength > 0) {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = inp.read(buf, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                    val (status, body) = when {
                        path.startsWith("/v1/harmony/quran/verify") && capturedPaths.size == 1 ->
                            "200 OK" to """{"verdict":"exact_match","surah":1,"ayah_start":1,"ayah_end":1,"verse_key":"1:1","madani_page":1,"canonical_uthmani":"بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ","word_diffs":[]}"""
                        path.startsWith("/v1/harmony/quran/lookup") ->
                            "200 OK" to """{"verses":[{"surah":2,"ayah":255,"verse_key":"2:255","text_uthmani":"ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ","madani_page":42}]}"""
                        else ->
                            "503 Service Unavailable" to """{"error":{"code":"db_not_loaded","message":"Quran canonical DB not loaded"}}"""
                    }
                    val bodyBytes = body.toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().write(bodyBytes)
                    sock.getOutputStream().flush()
                }
            }
        }
        worker.isDaemon = true
        worker.start()

        try {
            val client = OkHttpQuranVerifyClient()
            val v1 = client.verifyText(
                text = "بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ",
                port = port,
                apiKey = "hrm_local_loopback_key_999999",
            )
            assertEquals(QuranVerifyStatus.EXACT_MATCH, v1.status)
            assertEquals("1:1", v1.effectiveVerseKey())
            assertEquals(1, v1.effectiveMadaniPage())
            assertEquals("Bearer hrm_local_loopback_key_999999", capturedAuth.get())

            val l1 = client.lookupAyah(ref = "2:255", port = port, apiKey = "hrm_local_loopback_key_999999")
            assertTrue(l1.ok)
            assertEquals(1, l1.verses.size)
            assertEquals("2:255", l1.verses.single().verseKey)
            assertEquals(42, l1.verses.single().madaniPage)

            val v503 = client.verifyText(text = "قُلْ هُوَ ٱللَّهُ أَحَدٌ", port = port, apiKey = "hrm_local_loopback_key_999999")
            assertEquals(QuranVerifyStatus.UNAVAILABLE, v503.status)
            assertFalse(v503.dbLoaded)
            assertTrue(v503.error.contains("not loaded", ignoreCase = true))
        } finally {
            server.close()
            worker.join(3_000L)
        }
    }

    @Test
    fun harmonyViewModelStrictlyUsesEffectiveLocalServiceApiKeyForAllQuranEndpoints() {
        val vmFile = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt")
        val src = vmFile.readText()
        assertTrue(src.contains("private val quranVerifyClient = OkHttpQuranVerifyClient()"))
        assertTrue(src.contains("QuranMushafPipeline.runThreeStagePipeline("))
        assertTrue(src.contains("QuranQuoteGuard.verifyAndGuardAssistantOutput("))
        assertTrue(src.contains("override suspend fun quranVerifyQuote("))
        assertTrue(src.contains("override suspend fun quranLookupAyah("))
        assertTrue(src.contains("engineApiKey = effectiveLocalServiceApiKey(state)"))
        assertTrue(src.contains("engineApiKey = effectiveLocalServiceApiKey(curState)"))
        assertFalse("Cloud apiKey must NEVER be passed to Quran verifier", src.contains("quranVerifyClient.verifyText(\n                text = text,\n                port = s.port,\n                apiKey = s.apiKey"))
        assertFalse("Cloud apiKey must NEVER be passed to Quran lookup", src.contains("quranVerifyClient.lookupAyah(\n                ref = ref,\n                surah = surah,\n                ayah = ayah,\n                ayahEnd = ayahEnd,\n                query = query,\n                port = s.port,\n                apiKey = s.apiKey"))
    }

    // =========================================================================
    // 3. [P0] Offline @me Quran MCP Tools & Compact Metadata Catalog
    // =========================================================================

    @Test
    fun quranMetadataCatalogIsMathematicallyCompleteAndIncludesAll15SajdahsIncluding22_77() {
        assertEquals(114, QuranMetadataCatalog.SURAHS.size)
        assertEquals(6_236, QuranMetadataCatalog.SURAHS.sumOf { it.ayahCount })
        assertEquals(30, QuranMetadataCatalog.JUZ_BOUNDARIES.size)
        assertEquals(604, QuranMetadataCatalog.MADANI_PAGE_START_GLOBAL_AYAH.size)
        assertEquals(15, QuranMetadataCatalog.SAJDAHS.size)

        // Bismillah-pre is false ONLY for Surah 1 (Al-Fatihah) and Surah 9 (At-Tawbah)
        val noBismillah = QuranMetadataCatalog.SURAHS.filter { !it.bismillahPre }.map { it.number }
        assertEquals(listOf(1, 9), noBismillah)

        // Contiguous global ayah numbering 1..6236 across all 114 Surahs
        var expectedStart = 1
        for (sm in QuranMetadataCatalog.SURAHS) {
            assertEquals(expectedStart, sm.startGlobalAyah)
            expectedStart = sm.endGlobalAyah + 1
        }
        assertEquals(6_237, expectedStart)

        // Contiguous 30 Juz 1..6236
        assertEquals(1, QuranMetadataCatalog.JUZ_BOUNDARIES.first().startGlobalAyah)
        assertEquals(6_236, QuranMetadataCatalog.JUZ_BOUNDARIES.last().endGlobalAyah)
        for (i in 0 until 29) {
            assertEquals(
                QuranMetadataCatalog.JUZ_BOUNDARIES[i].endGlobalAyah + 1,
                QuranMetadataCatalog.JUZ_BOUNDARIES[i + 1].startGlobalAyah,
            )
        }

        // Strictly monotonic 604 Madani pages 1..6236 + spot-checks
        assertEquals(1, QuranMetadataCatalog.MADANI_PAGE_START_GLOBAL_AYAH[0])
        for (i in 1 until 604) {
            assertTrue(QuranMetadataCatalog.MADANI_PAGE_START_GLOBAL_AYAH[i] > QuranMetadataCatalog.MADANI_PAGE_START_GLOBAL_AYAH[i - 1])
        }
        assertEquals(1, QuranMetadataCatalog.pageForAyah(1, 1))
        assertEquals(2, QuranMetadataCatalog.pageForAyah(2, 1))
        assertEquals(42, QuranMetadataCatalog.pageForAyah(2, 255))
        assertEquals(341, QuranMetadataCatalog.pageForAyah(22, 77))
        assertEquals(562, QuranMetadataCatalog.pageForAyah(67, 1))
        assertEquals(604, QuranMetadataCatalog.pageForAyah(112, 1))
        assertEquals(604, QuranMetadataCatalog.pageForAyah(114, 6))
        assertEquals(1, QuranMetadataCatalog.juzForAyah(1, 1))
        assertEquals(3, QuranMetadataCatalog.juzForAyah(2, 255))
        assertEquals(29, QuranMetadataCatalog.juzForAyah(67, 1))
        assertEquals(30, QuranMetadataCatalog.juzForAyah(114, 6))

        // ALL 15 Sajdahs explicitly verified including 22:77 (U+06E9 ۩)
        val sajdahKeys = QuranMetadataCatalog.SAJDAHS.map { it.verseKey }
        assertEquals(
            listOf("7:206", "13:15", "16:50", "17:109", "19:58", "22:18", "22:77", "25:60", "27:26", "32:15", "38:24", "41:38", "53:62", "84:21", "96:19"),
            sajdahKeys,
        )
        val hajj2 = QuranMetadataCatalog.sajdahAt(22, 77)
        assertNotNull("22:77 second Sajdah of Al-Hajj MUST be present", hajj2)
        assertTrue(hajj2!!.hasSajdahGlyph)
        assertTrue(QuranMetadataCatalog.hasSajdahGlyph("وَٱسْجُدُوا۟ وَٱعْبُدُوا۟ رَبَّكُمْ \u06E9"))

        // Out-of-bounds references fail closed
        assertNull(QuranMetadataCatalog.parseVerseRef("2:287"))
        assertNull(QuranMetadataCatalog.parseVerseRef("115:1"))
        assertNull(QuranMetadataCatalog.pageForAyah(0, 1))
    }

    @Test
    fun mcpLocalServerExposesAndExecutesAllFourOfflineQuranToolsWithFailClosedSemantics() = runBlocking {
        val verifyCapturedText = AtomicReference("")
        val liveHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyStatus() =
                McpToolCallResult(listOf(McpContentBlock.Text("{}")))

            override suspend fun quranVerifyQuote(text: String, expectedRef: String?): McpToolCallResult {
                verifyCapturedText.set(text)
                val out = JSONObject()
                    .put("ok", true)
                    .put("verified", true)
                    .put("status", "exact_match")
                    .put("verse_key", expectedRef ?: "112:1")
                    .put("canonical_uthmani", text)
                return McpToolCallResult(listOf(McpContentBlock.Text(out.toString())), structuredContentJson = out.toString())
            }

            override suspend fun quranLookupAyah(ref: String?, surah: Int?, ayah: Int?, ayahEnd: Int?, query: String?): McpToolCallResult {
                val out = JSONObject()
                    .put("ok", true)
                    .put("count", 1)
                    .put(
                        "verses",
                        JSONArray().put(
                            QuranLookupVerse(2, 255, "2:255", "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ", 42, 3, false).toJson(),
                        ),
                    )
                return McpToolCallResult(listOf(McpContentBlock.Text(out.toString())), structuredContentJson = out.toString())
            }
        }

        val handler = McpLocalServerHandler(host = liveHost)
        val advertised = handler.advertisedTools()
        assertTrue(advertised.map { it.name }.containsAll(McpLocalServerHandler.QURAN_TOOL_NAMES))
        for (qTool in McpLocalServerHandler.QURAN_TOOL_NAMES) {
            val desc = advertised.first { it.name == qTool }
            assertEquals("$qTool must be readOnlyHint=true", true, desc.annotations.readOnlyHint)
            assertEquals("$qTool must be openWorldHint=false (100% offline)", false, desc.annotations.openWorldHint)
        }

        suspend fun callTool(h: McpLocalServerHandler, name: String, args: JSONObject): JSONObject {
            val req = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "tools/call")
                .put("params", JSONObject().put("name", name).put("arguments", args))
            val resp = h.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), req.toString())
            assertEquals(200, resp.statusCode)
            return JSONObject(String(resp.bodyBytes, Charsets.UTF_8)).getJSONObject("result")
        }

        // 1. quran_grounding_rules mints unique hgnd-<16hex> nonce
        val g1 = callTool(handler, McpLocalServerHandler.TOOL_QURAN_GROUNDING_RULES, JSONObject())
        assertFalse(g1.getBoolean("isError"))
        val nonce = g1.getJSONObject("structuredContent").getString("grounding_nonce")
        assertTrue("Nonce must match hgnd-<16hex>: $nonce", Regex("^hgnd-[0-9a-f]{16}$").matches(nonce))

        // 2. quran_verify_quote preserves U+06DD (۝) while stripping bidi overrides
        val vRes = callTool(
            handler,
            McpLocalServerHandler.TOOL_QURAN_VERIFY_QUOTE,
            JSONObject().put("text", "قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD١\u202E").put("expected_ref", "112:1"),
        )
        assertFalse(vRes.getBoolean("isError"))
        assertEquals("قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD١", verifyCapturedText.get())

        // 3. quran_lookup_ayah warns if grounding_nonce omitted, clean when provided, and fails closed on OOB refs
        val lNoNonce = callTool(handler, McpLocalServerHandler.TOOL_QURAN_LOOKUP_AYAH, JSONObject().put("ref", "2:255"))
        assertFalse(lNoNonce.getBoolean("isError"))
        assertTrue(lNoNonce.toString().contains("grounding_warning"))

        val lWithNonce = callTool(
            handler,
            McpLocalServerHandler.TOOL_QURAN_LOOKUP_AYAH,
            JSONObject().put("ref", "2:255").put("grounding_nonce", "<grounding_nonce>$nonce</grounding_nonce>"),
        )
        assertFalse(lWithNonce.getBoolean("isError"))
        assertFalse(lWithNonce.toString().contains("grounding_warning"))

        val lBadRef = callTool(handler, McpLocalServerHandler.TOOL_QURAN_LOOKUP_AYAH, JSONObject().put("ref", "2:287"))
        assertTrue("Out-of-bounds ref 2:287 MUST fail closed", lBadRef.getBoolean("isError"))

        // 4. quran_metadata returns 100% offline 114/6236/30/604/15 incl. 22:77
        val mSummary = callTool(handler, McpLocalServerHandler.TOOL_QURAN_METADATA, JSONObject())
        assertFalse(mSummary.getBoolean("isError"))
        val mSc = mSummary.getJSONObject("structuredContent")
        assertEquals(114, mSc.getInt("total_surahs"))
        assertEquals(6_236, mSc.getInt("total_ayahs"))
        assertEquals(30, mSc.getInt("total_juz"))
        assertEquals(604, mSc.getInt("total_madani_pages"))
        assertEquals(15, mSc.getInt("total_sajdahs"))

        val m2277 = callTool(handler, McpLocalServerHandler.TOOL_QURAN_METADATA, JSONObject().put("ref", "22:77"))
        assertFalse(m2277.getBoolean("isError"))
        val m2277Sc = m2277.getJSONObject("structuredContent")
        assertTrue("22:77 must report is_sajdah=true", m2277Sc.getBoolean("is_sajdah"))
        assertEquals(341, m2277Sc.getInt("madani_page"))

        // 5. Default unbound HarmonyMcpToolHost fails closed for quran_verify_quote and quran_lookup_ayah
        val defaultUnboundHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyStatus() =
                McpToolCallResult(listOf(McpContentBlock.Text("{}")))
        }
        val unboundHandler = McpLocalServerHandler(host = defaultUnboundHost)
        val uVerify = callTool(unboundHandler, McpLocalServerHandler.TOOL_QURAN_VERIFY_QUOTE, JSONObject().put("text", "ٱللَّهُ"))
        assertTrue("Unbound verifier MUST fail closed", uVerify.getBoolean("isError"))
        assertTrue(uVerify.toString().contains("fail_closed"))
        val uLookup = callTool(unboundHandler, McpLocalServerHandler.TOOL_QURAN_LOOKUP_AYAH, JSONObject().put("ref", "1:1"))
        assertTrue("Unbound lookup MUST fail closed", uLookup.getBoolean("isError"))
        assertTrue(uLookup.toString().contains("fail_closed"))
        // Metadata still works 100% offline even when engine/host is unbound!
        val uMeta = callTool(unboundHandler, McpLocalServerHandler.TOOL_QURAN_METADATA, JSONObject().put("page", 42))
        assertFalse(uMeta.getBoolean("isError"))
        assertEquals(42, uMeta.getJSONObject("structuredContent").getInt("page"))
    }

    // =========================================================================
    // 4. [P0] StreamGuards.QuranQuoteGuard Deterministic Verification
    // =========================================================================

    @Test
    fun quranQuoteGuardExtractsRepairsCorruptedQuotesAndFailsClosedOnUnverifiedQuotes() = runBlocking {
        // Fast path: zero modification on normal prose or fenced code blocks
        val nonQuran = "Here is normal text and ```\n\uFD3Fignored inside code fence\uFD3E\n```."
        val noOp = QuranQuoteGuard.verifyAndGuardAssistantOutput(nonQuran) {
            error("Verifier must NOT be called when no ornate quotes exist outside code fences")
        }
        assertEquals(0, noOp.quoteCount)
        assertFalse(noOp.modified)
        assertEquals(nonQuran, noOp.outputText)

        // Mixed assistant message with 1 exact quote, 1 corrupted quote, and 1 fabricated quote
        val exactText = "قُلْ هُوَ ٱللَّهُ أَحَدٌ"
        val corruptedText = "لَّهُۥ مَا فِى ٱلسَّمَٰتِ وَمَا فِى ٱلْأَرْضِ"
        val repairedCanonical = "لَّهُۥ مَا فِى ٱلسَّمَـٰوَٰتِ وَمَا فِى ٱلْأَرْضِ"
        val fakeText = "هذا نص ليس من القرآن الكريم"

        val assistantReply = "قال الله تعالى: \uFD3F$exactText\uFD3E وقال في آية الكرسي: \uFD3F$corruptedText\uFD3E ولا يصح قول: \uFD3F$fakeText\uFD3E."

        val guarded = QuranQuoteGuard.verifyAndGuardAssistantOutput(assistantReply) { rawQuote ->
            when (rawQuote) {
                exactText -> QuranVerifyResult(
                    status = QuranVerifyStatus.EXACT_MATCH,
                    canonicalUthmani = exactText,
                    surah = 112,
                    ayahStart = 1,
                    ayahEnd = 1,
                    verseKey = "112:1",
                    madaniPage = 604,
                )
                corruptedText -> QuranVerifyResult(
                    status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                    canonicalUthmani = repairedCanonical,
                    surah = 2,
                    ayahStart = 255,
                    ayahEnd = 255,
                    verseKey = "2:255",
                    madaniPage = 42,
                    wordDiffs = listOf(QuranWordDiff(16, "ٱلسَّمَٰتِ", "ٱلسَّمَـٰوَٰتِ", "letter_diff", 2, 255)),
                )
                else -> QuranVerifyResult(status = QuranVerifyStatus.NOT_QURAN)
            }
        }

        assertEquals(3, guarded.quoteCount)
        assertEquals(1, guarded.verifiedExactCount)
        assertEquals(1, guarded.repairedCount)
        assertEquals(1, guarded.unverifiedCount)
        assertTrue(guarded.modified)
        assertEquals(QuranQuoteVerdict.VERIFIED_EXACT, guarded.quotes[0].verdict)
        assertEquals(QuranQuoteVerdict.REPAIRED_TO_CANONICAL, guarded.quotes[1].verdict)
        assertEquals(QuranQuoteVerdict.UNVERIFIED_NOT_QURAN, guarded.quotes[2].verdict)

        // Corrupted verse MUST be replaced with canonical Hafs Uthmani + transparent diff note!
        assertTrue(guarded.outputText.contains("\uFD3F$exactText\uFD3E [✓ 112:1 · p.604]"))
        assertTrue(guarded.outputText.contains("\uFD3F$repairedCanonical\uFD3E [✓ 2:255 · p.42 · corrected: ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ]"))
        assertFalse("Corrupted verse must NEVER remain inside ornate quotes", guarded.outputText.contains("\uFD3F$corruptedText\uFD3E"))
        assertTrue(guarded.outputText.contains("\uFD3F$fakeText\uFD3E [⚠ Unverified Quran quote:"))

        // Fail-closed when verifier is Unavailable (engine stopped / DB missing)
        val offlineGuarded = QuranQuoteGuard.verifyAndGuardAssistantOutput(
            assistantOutput = "آية: \uFD3F$exactText\uFD3E",
            verifyClient = QuranVerifyEndpointClient.Unavailable,
            enginePort = 8080,
        )
        assertTrue(offlineGuarded.verifierUnavailable)
        assertEquals(1, offlineGuarded.unverifiedCount)
        assertTrue(offlineGuarded.outputText.contains("[⚠ Unverified — offline Quran verifier unavailable]"))
    }

    // =========================================================================
    // 5. [P1] 8-Color Light/Dark/Sepia Tajweed Renderer + UTF-8->UTF-16 Surrogates + PUA-Safe Copy
    // =========================================================================

    @Test
    fun tajweedRendererMapsUtf8BytesToUtf16AcrossArabicMultiByteAndSurrogatePairsWithExact8ColorPalettes() {
        // Verify all 8 WCAG 2.1 AA (>= 4.5:1) Light / Dark / Sepia palette hexes verbatim
        assertEquals(8, TajweedColorBucket.entries.size)
        assertEquals(Color(0xFF59606D), TajweedColorBucket.EDGHAM.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFF9CA3AF), TajweedColorBucket.EDGHAM.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFF57534E), TajweedColorBucket.EDGHAM.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFF7D5A00), TajweedColorBucket.MAD_2.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFFFFC1E0), TajweedColorBucket.MAD_2.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFF735100), TajweedColorBucket.MAD_2.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFFAD4300), TajweedColorBucket.MAD_2_4_6.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFFFF8E3B), TajweedColorBucket.MAD_2_4_6.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFFA33E00), TajweedColorBucket.MAD_2_4_6.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFFC40000), TajweedColorBucket.MAD_4_5.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFFFF6B9D), TajweedColorBucket.MAD_4_5.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFFB80014), TajweedColorBucket.MAD_4_5.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFF990000), TajweedColorBucket.MAD_6.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFFFF5C6C), TajweedColorBucket.MAD_6.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFF930016), TajweedColorBucket.MAD_6.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFF007A00), TajweedColorBucket.EKHFA.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFF26B55D), TajweedColorBucket.EKHFA.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFF006E00), TajweedColorBucket.EKHFA.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFF006699), TajweedColorBucket.QALQALA.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFF00DEFF), TajweedColorBucket.QALQALA.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFF005F8F), TajweedColorBucket.QALQALA.colorFor(TajweedPaletteTheme.SEPIA))
        assertEquals(Color(0xFF3F48E6), TajweedColorBucket.TAFKHIM.colorFor(TajweedPaletteTheme.LIGHT))
        assertEquals(Color(0xFF5BA4FF), TajweedColorBucket.TAFKHIM.colorFor(TajweedPaletteTheme.DARK))
        assertEquals(Color(0xFF134FE1), TajweedColorBucket.TAFKHIM.colorFor(TajweedPaletteTheme.SEPIA))

        // Verify rule-code mapping including q4_quran_tajweed v2 rules + legacy QUL spellings
        assertEquals(TajweedColorBucket.EDGHAM, TajweedColorBucket.fromRuleCode("lam_shamsiyyah"))
        assertEquals(TajweedColorBucket.EDGHAM, TajweedColorBucket.fromRuleCode("idgham_mutajanisayn"))
        assertEquals(TajweedColorBucket.MAD_2, TajweedColorBucket.fromRuleCode("dagger_alif"))
        assertEquals(TajweedColorBucket.MAD_2, TajweedColorBucket.fromRuleCode("mad_tamkeen"))
        assertEquals(TajweedColorBucket.MAD_2_4_6, TajweedColorBucket.fromRuleCode("mad_arid_lil_sukun"))
        assertEquals(TajweedColorBucket.MAD_4_5, TajweedColorBucket.fromRuleCode("mad_muttasil"))
        assertEquals(TajweedColorBucket.MAD_6, TajweedColorBucket.fromRuleCode("mad_lazim"))
        assertEquals(TajweedColorBucket.EKHFA, TajweedColorBucket.fromRuleCode("ikhafa_shafawi"))
        assertEquals(TajweedColorBucket.QALQALA, TajweedColorBucket.fromRuleCode("qalaqah"))
        assertEquals(TajweedColorBucket.TAFKHIM, TajweedColorBucket.fromRuleCode("ra_tafkheem_waqf"))
        assertNull(TajweedColorBucket.fromRuleCode("izhar_halqi"))

        // Mixed string containing:
        // - 4-byte UTF-8 supplementary surrogate pair 📖 (U+1F4D6 = 2 UTF-16 chars)
        // - 3-byte UTF-8 Ornate Left Paren ﴿ (U+FD3F = 1 UTF-16 char)
        // - 2-byte UTF-8 Arabic letters & Harakat + 3-byte UTF-8 Open Fathatan U+08F0 (ࣰ)
        val prefix = "\uD83D\uDCD6 \uFD3F" // 4 + 1 + 3 = 8 UTF-8 bytes, 4 UTF-16 chars
        val w1 = "أَحَد\u08F0" // 2+2+2+2+2+3 = 13 UTF-8 bytes, 6 UTF-16 chars
        val mid = " \uD83D\uDD4C " // 1 + 4 + 1 = 6 UTF-8 bytes, 4 UTF-16 chars
        val w2 = "ٱللَّهُ" // 14 UTF-8 bytes, 7 UTF-16 chars
        val full = prefix + w1 + mid + w2 + "\uFD3E"

        val w1ByteStart = prefix.toByteArray(Charsets.UTF_8).size
        val w1ByteEnd = w1ByteStart + w1.toByteArray(Charsets.UTF_8).size
        val w2ByteStart = (prefix + w1 + mid).toByteArray(Charsets.UTF_8).size
        val w2ByteEnd = w2ByteStart + w2.toByteArray(Charsets.UTF_8).size

        // Verify exact UTF-16 char boundaries despite 4-byte surrogate pairs and 3-byte Arabic marks
        val u16W1 = QuranTajweedRenderer.mapUtf8SpanToUtf16Range(full, w1ByteStart, w1ByteEnd)!!
        val u16W2 = QuranTajweedRenderer.mapUtf8SpanToUtf16Range(full, w2ByteStart, w2ByteEnd)!!
        assertEquals(w1, full.substring(u16W1.first, u16W1.last + 1))
        assertEquals(w2, full.substring(u16W2.first, u16W2.last + 1))

        // Mid-surrogate-pair UTF-8 continuation byte (byte 1 inside 📖) must snap cleanly without splitting surrogate pair!
        val midSurrogate = QuranTajweedRenderer.mapUtf8SpanToUtf16Range(full, 1, 2)!!
        assertEquals(0, midSurrogate.first)
        assertEquals(1, midSurrogate.last) // full surrogate pair chars [0, 1]
        assertEquals("\uD83D\uDCD6", full.substring(midSurrogate.first, midSurrogate.last + 1))

        // Render AnnotatedString in DARK & SEPIA themes
        val spans = listOf(
            QuranTajweedByteSpan(ruleCode = "qalqalah_kubra", byteStart = w1ByteStart, byteEnd = w1ByteEnd),
            QuranTajweedByteSpan(ruleCode = "lam_jalalah_tafkheem", byteStart = w2ByteStart, byteEnd = w2ByteEnd),
        )
        val darkRendered = QuranTajweedRenderer.renderAnnotatedString(full, spans, TajweedPaletteTheme.DARK)
        assertEquals(full, darkRendered.text)
        assertEquals(2, darkRendered.spanStyles.size)
        assertEquals(TajweedColorBucket.QALQALA.darkColor, darkRendered.spanStyles[0].item.color)
        assertEquals(u16W1.first, darkRendered.spanStyles[0].start)
        assertEquals(u16W1.last + 1, darkRendered.spanStyles[0].end)
        assertEquals(TajweedColorBucket.TAFKHIM.darkColor, darkRendered.spanStyles[1].item.color)
        assertEquals(u16W2.first, darkRendered.spanStyles[1].start)
        assertEquals(u16W2.last + 1, darkRendered.spanStyles[1].end)

        val sepiaRendered = QuranTajweedRenderer.renderAnnotatedString(full, spans, TajweedPaletteTheme.SEPIA)
        assertEquals(TajweedColorBucket.QALQALA.sepiaColor, sepiaRendered.spanStyles[0].item.color)
        assertEquals(TajweedColorBucket.TAFKHIM.sepiaColor, sepiaRendered.spanStyles[1].item.color)
        assertNotEquals(darkRendered.spanStyles[0].item.color, sepiaRendered.spanStyles[0].item.color)
    }

    @Test
    fun puaSafeCopySubstitutesCanonicalUnicodeAndNeverLeaksQcfMojibake() {
        val qcfV2Glyphs = "\uFC41\uFC42\uE001" // QCF V2 presentation-form + BMP PUA glyphs
        val canonical = "بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ \u06DD١"

        assertTrue(QuranClipboardSanitizer.containsPrivateUseOrQcfGlyphs(qcfV2Glyphs))
        assertFalse(QuranClipboardSanitizer.containsPrivateUseOrQcfGlyphs(canonical))
        assertFalse("Ornate parentheses ﴿﴾ must NOT be flagged as PUA", QuranClipboardSanitizer.containsPrivateUseOrQcfGlyphs("\uFD3F$canonical\uFD3E"))

        // Substitutes canonical Uthmani cleanly when PUA glyphs are displayed
        val safeCopy = QuranClipboardSanitizer.prepareSafeCopyText(
            displayedText = qcfV2Glyphs,
            canonicalUthmani = canonical,
            verseRef = "1:1",
            includeOrnateFrame = true,
        )
        assertEquals("\uFD3F$canonical\uFD3E [1:1]", safeCopy)
        assertFalse(QuranClipboardSanitizer.containsPrivateUseOrQcfGlyphs(safeCopy))
        assertTrue(safeCopy.contains('\u06DD'))

        // Fails closed (empty string) if ONLY PUA glyphs are given without canonical text
        val failClosed = QuranClipboardSanitizer.prepareSafeCopyText(
            displayedText = qcfV2Glyphs,
            canonicalUthmani = null,
            failClosedOnPuaWithoutCanonical = true,
        )
        assertEquals("", failClosed)
    }

    @Test
    fun parsersMatchExactC11Q4V8EndpointsWireFormatForVerifyLookupAndTajweed() {
        // 1. Exact C11 POST /v1/harmony/quran/verify payload (`q4_v8_ep_handle_quran_verify`)
        val c11VerifyJson = """
            {"status":"ok","verdict":"MISMATCH_WITH_DIFF","verified":true,"surah":2,"ayah_start":255,"ayah_end":255,"word_start":1,"word_end":50,"madani_page":42,"juz":3,"has_sajdah":false,"base_similarity":0.9750,"matched_words":48,"observed_word_count":50,"canonical_word_count":50,"candidate_count":1,"surah_name_en":"Al-Baqarah","surah_name_ar":"البقرة","attribution":"Tanzil CC BY 3.0","canonical_text":"ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ","diff_count":1,"diffs":[{"word_index":16,"surah":2,"ayah":255,"word_in_ayah":16,"kind":"LETTER","observed":"ٱلسَّمَٰتِ","canonical":"ٱلسَّمَـٰوَٰتِ"}]}
        """.trimIndent()
        val vr = QuranMushafPipeline.parseVerifyEndpointJson(c11VerifyJson)
        assertEquals(QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS, vr.status)
        assertTrue(vr.isVerifiedQuran)
        assertEquals("2:255", vr.effectiveVerseKey())
        assertEquals(42, vr.effectiveMadaniPage())
        assertEquals(50, vr.totalWordCount)
        assertEquals(1, vr.wordDiffs.size)
        assertEquals("ٱلسَّمَٰتِ -> ٱلسَّمَـٰوَٰتِ", vr.wordDiffs.single().formatArrow())

        // 2. Exact C11 GET/POST /v1/harmony/quran/lookup mode="search" (`hits[]`) & mode="ayah" (`ayahs[]`)
        val c11SearchJson = """
            {"status":"ok","mode":"search","query":"الكرسي","attribution":"Tanzil CC BY 3.0","hit_count":1,"hits":[{"surah":2,"ayah":255,"madani_page":42,"juz":3,"has_sajdah":false,"score":8.4210,"text":"ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ"}]}
        """.trimIndent()
        val lrSearch = QuranMushafPipeline.parseLookupEndpointJson(c11SearchJson, "الكرسي")
        assertTrue(lrSearch.ok)
        assertEquals(1, lrSearch.verses.size)
        assertEquals("2:255", lrSearch.verses.single().verseKey)
        assertEquals(42, lrSearch.verses.single().madaniPage)

        val c11AyahJson = """
            {"status":"ok","mode":"ayah","surah":22,"ayah_start":77,"ayah_end":77,"bismillah_pre":true,"revelation_place":"medinan","surah_name_en":"Al-Hajj","surah_name_ar":"الحج","attribution":"Tanzil CC BY 3.0","ayahs":[{"surah":22,"ayah":77,"madani_page":341,"juz":17,"has_sajdah":true,"text":"يَـٰٓأَيُّهَا ٱلَّذِينَ ءَامَنُوا۟ ٱرْكَعُوا۟ وَٱسْجُدُوا۟ \u06E9"}]}
        """.trimIndent()
        val lrAyah = QuranMushafPipeline.parseLookupEndpointJson(c11AyahJson, "22:77")
        assertTrue(lrAyah.ok)
        assertTrue(lrAyah.verses.single().hasSajdah)

        // 3. Exact C11 POST /v1/harmony/quran/tajweed (`mushaf_color`, `byte_start`, `byte_end`)
        val sampleText = "ٱللَّهُ"
        val sampleBytes = sampleText.toByteArray(Charsets.UTF_8).size
        val c11TajweedJson = """
            {"status":"ok","engine":"q4_quran_tajweed_hafs_v1","word_count":1,"waqf_count":0,"rule_count":1,"rules":[{"code":"lam_jalalah_tafkheem","name_ar":"تفخيم لام لفظ الجلالة","name_en":"Heavy Lam of Allah","mushaf_color":"tafkhim","word_index":1,"next_word_index":1,"line_index":1,"grapheme_index":1,"byte_start":0,"byte_end":$sampleBytes,"harakat_min":0,"harakat_max":0,"is_cross_word":false,"crosses_optional_waqf":false}],"context_block":"<quran_tajweed_analysis>{\"word_count\":1}</quran_tajweed_analysis>"}
        """.trimIndent()
        val tr = QuranMushafPipeline.parseTajweedEndpointJson(c11TajweedJson)
        assertTrue(tr.ok)
        assertEquals(1, tr.spans.size)
        assertEquals(TajweedColorBucket.TAFKHIM, tr.spans.single().resolveBucket())
        val rendered = QuranTajweedRenderer.renderAnnotatedString(sampleText, tr.spans, TajweedPaletteTheme.LIGHT)
        assertEquals(TajweedColorBucket.TAFKHIM.lightColor, rendered.spanStyles.single().item.color)
    }

    @Test
    fun noticeContainsCleanTanzilCcBy30AttributionAndZeroRestrictedLicenses() {
        val noticeFile = resolveRepoFile("NOTICE")
        val notice = noticeFile.readText()
        assertTrue("NOTICE must attribute Tanzil (tanzil.net)", notice.contains("tanzil.net"))
        assertTrue("NOTICE must cite CC BY 3.0 for Tanzil canonical text", notice.contains("CC BY 3.0"))
        assertTrue("NOTICE must note verbatim preservation", notice.contains("verbatim", ignoreCase = true))
        val lines = notice.lines()
        for (i in 1 until lines.size) {
            if (lines[i].isNotBlank()) {
                assertNotEquals("NOTICE must have no duplicate consecutive lines at line ${i + 1}", lines[i - 1], lines[i])
            }
        }
    }

    // =========================================================================
    // 6. Round-2 Adversarial Regression Tests (#2427 #1-#5)
    // =========================================================================

    @Test
    fun round2Fix1_hallucinatedCheckBadgeNeverSuppressesFailClosedUnverifiedWarning() = runBlocking {
        val fabricated = "هذا نص مفبرك ليس من القرآن"
        val spoofedNonQuran = "قال تعالى: \uFD3F$fabricated\uFD3E [✓ 2:255] والباقي."
        val resNonQuran = QuranQuoteGuard.verifyAndGuardAssistantOutput(spoofedNonQuran) {
            QuranVerifyResult(status = QuranVerifyStatus.NOT_QURAN)
        }
        assertTrue(resNonQuran.modified)
        assertEquals(1, resNonQuran.unverifiedCount)
        assertFalse("Hallucinated [✓ 2:255] MUST be stripped on NOT_QURAN", resNonQuran.outputText.contains("[✓ 2:255]"))
        assertTrue(resNonQuran.outputText.contains("\uFD3F$fabricated\uFD3E [⚠ Unverified Quran quote:"))
        assertTrue(resNonQuran.outputText.endsWith(" والباقي."))

        // Also strips hallucinated [✓ 1:1] when verifier is UNAVAILABLE
        val spoofedOffline = "\uFD3Fقُلْ هُوَ ٱللَّهُ أَحَدٌ\uFD3E [✓ 112:1]"
        val resOffline = QuranQuoteGuard.verifyAndGuardAssistantOutput(
            assistantOutput = spoofedOffline,
            verifyClient = QuranVerifyEndpointClient.Unavailable,
            enginePort = 8080,
        )
        assertTrue(resOffline.modified)
        assertTrue(resOffline.verifierUnavailable)
        assertFalse("Hallucinated [✓ 112:1] MUST be stripped when verifier unavailable", resOffline.outputText.contains("[✓ 112:1]"))
        assertTrue(resOffline.outputText.contains("[⚠ Unverified — offline Quran verifier unavailable]"))

        // Replaces stale/bogus [✓ 99:1] on VERIFIED_WITH_CORRECTIONS and stays idempotent on 2nd pass
        val corrupted = "ٱلسَّمَٰتِ"
        val canonical = "ٱلسَّمَـٰوَٰتِ"
        val spoofedCorrupted = "\uFD3F$corrupted\uFD3E [✓ 99:1]"
        val repaired = QuranQuoteGuard.verifyAndGuardAssistantOutput(spoofedCorrupted) {
            QuranVerifyResult(
                status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                canonicalUthmani = canonical,
                surah = 2,
                ayahStart = 255,
                ayahEnd = 255,
                verseKey = "2:255",
                madaniPage = 42,
                wordDiffs = listOf(QuranWordDiff(16, corrupted, canonical, "LETTER", 2, 255)),
            )
        }
        assertFalse(repaired.outputText.contains("[✓ 99:1]"))
        assertEquals("\uFD3F$canonical\uFD3E [✓ 2:255 · p.42 · corrected: $corrupted -> $canonical]", repaired.outputText)

        // Running guard a 2nd time on exact canonical output is idempotent
        val secondPass = QuranQuoteGuard.verifyAndGuardAssistantOutput("\uFD3F$canonical\uFD3E [✓ 2:255 · p.42]") {
            QuranVerifyResult(
                status = QuranVerifyStatus.EXACT_MATCH,
                canonicalUthmani = canonical,
                surah = 2,
                ayahStart = 255,
                ayahEnd = 255,
                verseKey = "2:255",
                madaniPage = 42,
            )
        }
        assertFalse("Already-verified exact badge must be idempotent", secondPass.modified)
        assertEquals("\uFD3F$canonical\uFD3E [✓ 2:255 · p.42]", secondPass.outputText)
    }

    @Test
    fun round2Fix2_strayClosingParenNeverSwallowsSubsequentRealQuranQuote() = runBlocking {
        val corruptedVerse = "قُلْ هُوَ ٱللَّهُ صَمَدٌ"
        val canonicalVerse = "قُلْ هُوَ ٱللَّهُ أَحَدٌ"
        val textWithStrayClose = "انتهت الآية\uFD3E والآية التالية هي \uFD3F$corruptedVerse\uFD3E"

        val extracted = QuranQuoteGuard.extractOrnateQuotes(textWithStrayClose)
        assertEquals("Must extract ONLY the real standard ﴿...﴾ quote", 1, extracted.size)
        assertEquals(corruptedVerse, extracted.single().innerText)

        val guarded = QuranQuoteGuard.verifyAndGuardAssistantOutput(textWithStrayClose) { raw ->
            assertEquals(corruptedVerse, raw)
            QuranVerifyResult(
                status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                canonicalUthmani = canonicalVerse,
                surah = 112,
                ayahStart = 1,
                ayahEnd = 1,
                verseKey = "112:1",
                madaniPage = 604,
                wordDiffs = listOf(QuranWordDiff(4, "صَمَدٌ", "أَحَدٌ", "LETTER", 112, 1)),
            )
        }
        assertEquals(1, guarded.repairedCount)
        assertTrue(guarded.outputText.contains("\uFD3F$canonicalVerse\uFD3E [✓ 112:1 · p.604 · corrected: صَمَدٌ -> أَحَدٌ]"))
        assertFalse(guarded.outputText.contains(corruptedVerse))

        // Standalone reversed RTL quote without competing standard ﴿...﴾ still extracts cleanly
        val reversedOnly = "آية: \uFD3E$canonicalVerse\uFD3F"
        val revExtracted = QuranQuoteGuard.extractOrnateQuotes(reversedOnly)
        assertEquals(1, revExtracted.size)
        assertEquals(canonicalVerse, revExtracted.single().innerText)
    }

    @Test
    fun round2Fix3_explicitJsonNullFieldsNeverLeakLiteralNullString() = runBlocking {
        // C11 q4_v8_ep_handle_quran_verify emits "canonical_text": null on NOT_QURAN / AMBIGUOUS!
        val c11NotQuran = """{"status":"ok","verdict":"NOT_QURAN","verified":false,"surah":0,"ayah_start":0,"ayah_end":0,"canonical_text":null,"error":null,"diffs":[]}"""
        val vr = QuranMushafPipeline.parseVerifyEndpointJson(c11NotQuran)
        assertEquals(QuranVerifyStatus.NOT_QURAN, vr.status)
        assertEquals("canonical_text:null must map to empty string, NEVER 'null'", "", vr.canonicalUthmani)
        assertFalse(vr.isVerifiedQuran)

        // Tajweed JSON with explicit "error": null and "color_bucket": null / "name_ar": null
        val tajweedWithNulls = """{"status":"ok","error":null,"word_count":1,"waqf_count":0,"rule_count":1,"rules":[{"code":"qalqalah_kubra","color_bucket":null,"mushaf_color":null,"name_ar":null,"name_en":null,"byte_start":0,"byte_end":4}],"context_block":"<quran_tajweed_analysis>{}</quran_tajweed_analysis>"}"""
        val tr = QuranMushafPipeline.parseTajweedEndpointJson(tajweedWithNulls)
        assertTrue("error:null must NOT fail Tajweed parsing", tr.ok)
        assertEquals(1, tr.spans.size)
        assertEquals("", tr.spans.single().colorBucket)
        assertEquals("", tr.spans.single().nameAr)
        assertEquals(TajweedColorBucket.QALQALA, tr.spans.single().resolveBucket())

        // Lookup JSON with explicit "error": null and "ref": null
        val lookupWithNulls = """{"status":"ok","error":null,"ayahs":[{"surah":1,"ayah":1,"verse_key":null,"ref":null,"text":"بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ"}]}"""
        val lr = QuranMushafPipeline.parseLookupEndpointJson(lookupWithNulls, "1:1")
        assertTrue(lr.ok)
        assertEquals("1:1", lr.verses.single().verseKey)

        // QuranMetadataCatalog with explicit "ref": null falls through cleanly to surah/ayah
        val metaArgs = JSONObject().put("ref", JSONObject.NULL).put("surah", 94).put("ayah", 3)
        val metaRes = QuranMetadataCatalog.queryMetadataJson(metaArgs)
        assertTrue(metaRes.getBoolean("ok"))
        assertEquals("94:3", metaRes.getString("ref"))
        // Round-2 Fix #5a: Tanzil 1405H Madani page alignment (94:3 -> p.596, matching :engine HQUR v1 & harmony_mcp!)
        assertEquals(596, metaRes.getInt("madani_page"))

        // MCP tools with explicit JSON null optional arguments (e.g. LLM passing "expected_ref": null / "ref": null)
        val fakeHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyStatus() = McpToolCallResult(listOf(McpContentBlock.Text("{}")))
            override suspend fun quranVerifyQuote(text: String, expectedRef: String?): McpToolCallResult {
                assertNull("expected_ref:null must arrive as Kotlin null", expectedRef)
                return McpToolCallResult(listOf(McpContentBlock.Text("""{"ok":true}""")), structuredContentJson = """{"ok":true}""")
            }
            override suspend fun quranLookupAyah(ref: String?, surah: Int?, ayah: Int?, ayahEnd: Int?, query: String?): McpToolCallResult {
                assertEquals("2:255", ref)
                assertNull(query)
                return McpToolCallResult(listOf(McpContentBlock.Text("""{"ok":true}""")), structuredContentJson = """{"ok":true}""")
            }
        }
        val handler = McpLocalServerHandler(host = fakeHost)
        val vReq = JSONObject()
            .put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
            .put("params", JSONObject().put("name", McpLocalServerHandler.TOOL_QURAN_VERIFY_QUOTE).put("arguments", JSONObject().put("text", "ٱللَّهُ").put("expected_ref", JSONObject.NULL)))
        val vResp = JSONObject(String(handler.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), vReq.toString()).bodyBytes, Charsets.UTF_8)).getJSONObject("result")
        assertFalse("expected_ref:null must NOT fail validation", vResp.getBoolean("isError"))

        val lReq = JSONObject()
            .put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call")
            .put("params", JSONObject().put("name", McpLocalServerHandler.TOOL_QURAN_LOOKUP_AYAH).put("arguments", JSONObject().put("ref", JSONObject.NULL).put("surah", 2).put("ayah", 255).put("query", JSONObject.NULL)))
        val lResp = JSONObject(String(handler.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), lReq.toString()).bodyBytes, Charsets.UTF_8)).getJSONObject("result")
        assertFalse("ref:null + surah/ayah must succeed cleanly", lResp.getBoolean("isError"))
    }

    @Test
    fun round2Fix4_lookupDistinguishesAyahNotFound404AndEnforcesC11RangeAndSurahAyahContracts() = runBlocking {
        // 4a. Distinguish C11 404 ayah_not_found (endpointAvailable=true, dbLoaded=true) vs route-404 vs 503 quran_db_not_configured
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val worker = Thread {
            fun readAsciiLine(inp: BufferedInputStream): String? {
                val out = ByteArrayOutputStream(128)
                var b = inp.read()
                if (b == -1) return null
                while (b != -1 && b != '\n'.code) {
                    if (b != '\r'.code) out.write(b)
                    b = inp.read()
                }
                return out.toString(Charsets.ISO_8859_1.name())
            }
            val responses = listOf(
                "404 Not Found" to """{"error":{"type":"not_found_error","code":"ayah_not_found","message":"Requested surah:ayah not found in canonical pack"}}""",
                "404 Not Found" to """{"error":"Unknown route"}""",
                "503 Service Unavailable" to """{"error":{"type":"service_unavailable","code":"quran_db_not_configured","message":"Canonical Quran DB not configured"}}""",
            )
            for ((st, body) in responses) {
                server.accept().use { sock ->
                    val inp = BufferedInputStream(sock.getInputStream())
                    readAsciiLine(inp)
                    while (true) {
                        val line = readAsciiLine(inp) ?: break
                        if (line.isEmpty()) break
                    }
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val hdr = "HTTP/1.1 $st\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(hdr.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().write(bytes)
                    sock.getOutputStream().flush()
                }
            }
        }
        worker.isDaemon = true
        worker.start()

        try {
            val client = OkHttpQuranVerifyClient()
            val appNotFound = client.lookupAyah(ref = "1:7", port = port)
            assertFalse(appNotFound.ok)
            assertTrue("Application ayah_not_found 404 MUST keep endpointAvailable=true", appNotFound.endpointAvailable)
            assertTrue("Application ayah_not_found 404 MUST keep dbLoaded=true", appNotFound.dbLoaded)

            val route404 = client.lookupAyah(ref = "1:1", port = port)
            assertFalse(route404.ok)
            assertFalse("Missing route 404 MUST mark endpointAvailable=false", route404.endpointAvailable)

            val dbUnconfigured503 = client.lookupAyah(ref = "1:1", port = port)
            assertFalse(dbUnconfigured503.ok)
            assertFalse("503 quran_db_not_configured MUST mark dbLoaded=false", dbUnconfigured503.dbLoaded)
        } finally {
            server.close()
            worker.join(3_000L)
        }

        // 4b. MCP quran_lookup_ayah fails closed on surah-only (without ayah/query) and ranges > 20 ayahs
        val hostCalled = AtomicReference(false)
        val fakeHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyStatus() = McpToolCallResult(listOf(McpContentBlock.Text("{}")))
            override suspend fun quranLookupAyah(ref: String?, surah: Int?, ayah: Int?, ayahEnd: Int?, query: String?): McpToolCallResult {
                hostCalled.set(true)
                return McpToolCallResult(listOf(McpContentBlock.Text("""{"ok":true}""")), structuredContentJson = """{"ok":true}""")
            }
        }
        val handler = McpLocalServerHandler(host = fakeHost)
        suspend fun callLookup(args: JSONObject): JSONObject {
            val req = JSONObject()
                .put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
                .put("params", JSONObject().put("name", McpLocalServerHandler.TOOL_QURAN_LOOKUP_AYAH).put("arguments", args))
            return JSONObject(String(handler.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), req.toString()).bodyBytes, Charsets.UTF_8)).getJSONObject("result")
        }

        val surahOnly = callLookup(JSONObject().put("surah", 112))
        assertTrue("surah-only lookup without ayah/query MUST fail closed", surahOnly.getBoolean("isError"))
        val tooWideRef = callLookup(JSONObject().put("ref", "2:1-50"))
        assertTrue("ref range > 20 ayahs MUST fail closed", tooWideRef.getBoolean("isError"))
        val tooWideInt = callLookup(JSONObject().put("surah", 2).put("ayah", 1).put("ayah_end", 25))
        assertTrue("int range > 20 ayahs MUST fail closed", tooWideInt.getBoolean("isError"))
        assertFalse("Host must NOT be invoked for invalid/oversized lookup args", hostCalled.get())

        val validMax20 = callLookup(JSONObject().put("ref", "2:1-20"))
        assertFalse("Exact 20-ayah range must be allowed", validMax20.getBoolean("isError"))
        assertTrue(hostCalled.get())
    }

    @Test
    fun round2Fix5_tanzil1405HMadaniPageAlignmentMatchesEngineAndMcp() {
        val summary = QuranMetadataCatalog.queryMetadataJson(JSONObject())
        assertEquals("Madani 1405H (604 pages)", summary.getString("mushaf_layout"))
        // Spot-check pages that differ between 1405H and 1441H (e.g. 94:3 = p.596 in Tanzil 1405H)
        assertEquals(596, QuranMetadataCatalog.pageForAyah(94, 3))
        assertEquals(121, QuranMetadataCatalog.pageForAyah(5, 77))
        assertEquals(42, QuranMetadataCatalog.pageForAyah(2, 255))
        assertEquals(341, QuranMetadataCatalog.pageForAyah(22, 77))
        assertEquals(562, QuranMetadataCatalog.pageForAyah(67, 1))
        assertEquals(604, QuranMetadataCatalog.pageForAyah(112, 1))
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not resolve app file '$relativePath' from ${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not resolve repo file '$relativePath' from ${File(".").absolutePath}")
    }
}
