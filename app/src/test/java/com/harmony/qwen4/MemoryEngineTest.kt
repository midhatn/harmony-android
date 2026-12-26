// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ArabicTextNormalizer
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.InMemoryMemoryStore
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.MemoryItem
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MemoryEngineTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. ArabicTextNormalizer ----

    @Test
    fun arabicTextNormalizerStripsTashkeelUnifiesAlefDigitsAndProclitics() {
        val raw = "أُفضِّلُ الإجابات المُختَصَرة بـالريال السعودي ١٥٠٫٥ ﷼"
        val norm = ArabicTextNormalizer.normalize(raw)
        assertTrue(norm.contains("افضل"))
        assertTrue(norm.contains("الاجابات"))
        assertTrue(norm.contains("المختصره"))
        assertTrue(norm.contains("بالريال"))
        assertTrue(norm.contains("150.5"))
        // Tatweel and Tashkeel completely removed
        assertFalse(norm.contains("\u0640"))
        assertFalse(norm.contains("\u064F"))

        // Proclitic stripping emits BOTH full token and stem for len >= 5
        val tokens = ArabicTextNormalizer.tokenize("بالرياض والبرمجة للمطورين الكتاب")
        assertTrue(tokens.contains("بالرياض"))
        assertTrue(tokens.contains("رياض"))
        assertTrue(tokens.contains("والبرمجه"))
        assertTrue(tokens.contains("برمجه"))
        assertTrue(tokens.contains("للمطورين"))
        assertTrue(tokens.contains("مطورين"))
        assertTrue(tokens.contains("الكتاب"))
        assertTrue(tokens.contains("كتاب"))

        // Char trigrams & safe FTS OR query
        val grams = ArabicTextNormalizer.charTrigrams("الرياض")
        assertTrue(grams.contains("ريا"))
        assertTrue(grams.contains("ياض"))
        val indexDoc = ArabicTextNormalizer.buildIndexDocument("بالرياض")
        assertTrue(indexDoc.contains("رياض"))
        assertTrue(indexDoc.contains("grxريا"))
        assertFalse("Underscore trigram prefix must not be emitted (breaks SQLite FTS4 unicode61)", indexDoc.contains("g_ريا"))

        val ftsQ = ArabicTextNormalizer.buildFtsOrQuery("What about الرياض?! \"OR\" (SQL)")
        assertTrue(ftsQ.contains("رياض*"))
        assertFalse("Reserved FTS keyword must be filtered out", ftsQ.contains("or*"))
    }

    // ---- 2. FTS5/BM25 Retrieval, Composite Re-Ranking & Arabic Proclitic Recall ----

    @Test
    fun ftsBm25RetrievalMatchesArabicProcliticsAndBoostsCorrectionsAndRules() {
        val repo = MemoryRepository(InMemoryMemoryStore())
        val now = 1_750_000_000_000L

        repo.addOrUpdateMemory(
            category = MemoryCategory.FACT,
            rawContent = "المستخدم مهندس برمجيات يعيش في مدينة الرياض",
            nowMs = now,
        )
        repo.addOrUpdateMemory(
            category = MemoryCategory.FACT,
            rawContent = "User likes drinking espresso in the morning",
            nowMs = now,
        )
        repo.addOrUpdateMemory(
            category = MemoryCategory.CORRECTION,
            rawContent = "Never use Python 2 syntax in code examples; always use Python 3.12",
            confidence = 0.95,
            nowMs = now,
        )
        repo.addOrUpdateMemory(
            category = MemoryCategory.FACT,
            rawContent = "User writes Python 3.12 code examples occasionally",
            confidence = 0.80,
            nowMs = now - 60L * 24L * 3600L * 1000L, // 60 days older
        )

        // Query with Arabic proclitic + diacritics matches normalized Riyadh memory
        val arHits = repo.retrieveRelevant(query = "أقترح مطعماً بالرِّياض", limit = 4, nowMs = now)
        assertTrue(arHits.isNotEmpty())
        assertTrue(arHits.first().item.content.contains("الرياض"))

        // CORRECTION + fresh boosts Python 3.12 correction above older FACT
        val pyHits = repo.retrieveRelevant(query = "Give me a Python 3.12 code example", limit = 4, nowMs = now)
        assertEquals(2, pyHits.size)
        assertEquals(MemoryCategory.CORRECTION, pyHits.first().item.category)
        assertTrue(pyHits[0].score > pyHits[1].score)
    }

    // ---- 3. Exact Hash NOOP, Jaccard >= 0.68 Soft-Invalidation & 1-Tap Undo ----

    @Test
    fun exactHashIsNoopAndJaccardSupersedesWithSoftInvalidationAndUndo() {
        val store = InMemoryMemoryStore()
        val repo = MemoryRepository(store)
        val t0 = 1_750_000_000_000L

        val m1 = repo.addOrUpdateMemory(
            category = MemoryCategory.RULE,
            rawContent = "Always reply in concise bullet points for technical summaries",
            pinned = true,
            nowMs = t0,
        )
        assertEquals(MemoryMutationKind.ADDED, m1.kind)
        val id1 = m1.item!!.id

        // Exact normalized duplicate -> NOOP
        val dup = repo.addOrUpdateMemory(
            category = MemoryCategory.RULE,
            rawContent = "  always reply in concise bullet points for technical summaries  ",
            nowMs = t0 + 1000L,
        )
        assertEquals(MemoryMutationKind.NOOP, dup.kind)
        assertEquals(1, repo.listActive().size)

        // High Jaccard (>= 0.68) revision -> soft-invalidates old row & preserves pin
        val revised = repo.addOrUpdateMemory(
            category = MemoryCategory.RULE,
            rawContent = "Always reply in concise bullet points for technical summaries please",
            nowMs = t0 + 2000L,
        )
        assertEquals(MemoryMutationKind.UPDATED, revised.kind)
        assertEquals(1, repo.listActive().size)
        val oldRow = store.getMemoryById(id1)
        assertNotNull(oldRow)
        assertFalse(oldRow!!.active)
        assertEquals(revised.item!!.id, oldRow.supersededBy)
        assertTrue(revised.item!!.pinned)

        // Instant 1-tap Undo restores old row and deactivates superseded row
        assertTrue(repo.undoLastMemoryMutation(nowMs = t0 + 3000L))
        val activeAfterUndo = repo.listActive()
        assertEquals(1, activeAfterUndo.size)
        assertEquals(id1, activeAfterUndo.first().id)
        assertTrue(store.getMemoryById(id1)!!.active)
        assertFalse(store.getMemoryById(revised.item!!.id)!!.active)

        // Soft delete + Undo restores item cleanly
        val del = repo.softDeleteMemory(id1, nowMs = t0 + 4000L)
        assertEquals(MemoryMutationKind.DELETED, del.kind)
        assertEquals(0, repo.listActive().size)
        assertTrue(repo.undoLastMemoryMutation(nowMs = t0 + 5000L))
        assertEquals(1, repo.listActive().size)
    }

    @Test
    fun forgetMatchingSoftDeletesClosestMemoryAndSupportsUndo() {
        val repo = MemoryRepository(InMemoryMemoryStore())
        repo.addOrUpdateMemory(MemoryCategory.FACT, "I live in Jeddah Saudi Arabia")
        repo.addOrUpdateMemory(MemoryCategory.PREFERENCE, "Use dark AMOLED theme")

        val forgot = repo.forgetMatching("Jeddah Saudi Arabia")
        assertEquals(MemoryMutationKind.DELETED, forgot.kind)
        assertEquals(1, repo.listActive().size)
        assertFalse(repo.listActive().any { it.content.contains("Jeddah") })

        assertTrue(repo.undoLastMemoryMutation())
        assertEquals(2, repo.listActive().size)
    }

    @Test
    fun activeMemoryCapPrunesOldestUnpinnedAndKeepsPinnedRules() {
        val store = InMemoryMemoryStore()
        val repo = MemoryRepository(store)
        val base = 1_700_000_000_000L

        val pinned = repo.addOrUpdateMemory(
            category = MemoryCategory.RULE,
            rawContent = "Pinned standing rule must never be pruned by cap",
            pinned = true,
            nowMs = base,
            recordUndo = false,
        ).item!!

        for (i in 1..505) {
            store.upsertMemory(
                MemoryItem(
                    id = "mem_$i",
                    category = MemoryCategory.FACT,
                    content = "Unique synthetic fact number $i for cap pruning check",
                    pinned = false,
                    createdAtMs = base + i * 1000L,
                    updatedAtMs = base + i * 1000L,
                    lastUsedAtMs = base + i * 1000L,
                ),
            )
        }
        store.pruneActiveMemoriesToCap(MemoryRepository.MAX_ACTIVE_MEMORIES)
        val active = repo.listActive()
        assertEquals(MemoryRepository.MAX_ACTIVE_MEMORIES, active.size)
        assertTrue("Pinned rule must survive cap pruning", active.any { it.id == pinned.id })
    }

    // ---- 4. Zone A Determinism & Zone B Session Deduplication (Q4PC Prefix Stability) ----

    @Test
    fun zoneAFrozenSnapshotIsDeterministicAndIgnoresMutableLastUsedAndUseCount() {
        val base = 1_750_000_000_000L
        val mRule1 = MemoryItem(
            id = "a_rule",
            category = MemoryCategory.RULE,
            content = "Always keep answers concise",
            pinned = true,
            createdAtMs = base + 100L,
            lastUsedAtMs = base + 100L,
            useCount = 1,
        )
        val mRule2 = MemoryItem(
            id = "b_corr",
            category = MemoryCategory.CORRECTION,
            content = "Never include boilerplate intros",
            pinned = false,
            confidence = 0.95,
            createdAtMs = base + 200L,
            lastUsedAtMs = base + 200L,
            useCount = 0,
        )
        val mFact = MemoryItem(
            id = "c_fact",
            category = MemoryCategory.FACT,
            content = "User works on Android NPU kernels",
            pinned = false,
            confidence = 0.90,
            createdAtMs = base + 50L,
        )

        val snap1 = MemoryPromptComposer.buildSessionCoreSnapshot(listOf(mRule2, mFact, mRule1))
        // Mutate lastUsedAtMs and useCount heavily -> Zone A MUST stay 100% byte-identical!
        val mutated = listOf(
            mRule2.copy(lastUsedAtMs = base + 999_999L, useCount = 42),
            mRule1.copy(lastUsedAtMs = base + 1L, useCount = 0),
            mFact.copy(lastUsedAtMs = base + 888_888L, useCount = 99),
        )
        val snap2 = MemoryPromptComposer.buildSessionCoreSnapshot(mutated)

        assertEquals(snap1.text, snap2.text)
        assertTrue("Zone A must stay <= 180 tokens, got ${snap1.estimatedTokens}", snap1.estimatedTokens <= MemoryPromptComposer.MAX_ZONE_A_TOKENS)
        assertTrue(snap1.text.indexOf("Always keep answers concise") < snap1.text.indexOf("Never include boilerplate intros"))
        assertFalse("Unpinned FACT must stay in Zone B, not Zone A", snap1.text.contains("Android NPU kernels"))

        // Personalization places Zone A right after custom instructions
        val sys = Personalization.composeSystemDirective(
            style = ResponseStyle.CONCISE,
            customInstructions = "Reply in MSA Arabic.",
            memorySnapshot = snap1.text,
        )
        assertTrue(sys.indexOf("Reply in MSA Arabic.") < sys.indexOf("Standing user rules & preferences:"))
    }

    @Test
    fun zoneBRecallDeduplicatesAcrossTurnsWiredVerbatimAndHiddenFromMarkdownExport() {
        val repo = MemoryRepository(InMemoryMemoryStore())
        repo.addOrUpdateMemory(MemoryCategory.RULE, "Always format Saudi prices with SAR", pinned = true)
        repo.addOrUpdateMemory(MemoryCategory.FACT, "User is building a Kotlin Android app in Riyadh")
        repo.addOrUpdateMemory(MemoryCategory.FACT, "User prefers Hexagon NPU benchmarks")

        val zoneA = MemoryPromptComposer.buildSessionCoreSnapshot(repo.listActive())
        val alreadyAfterZoneA = MemoryPromptComposer.collectAlreadyInjectedNormalizedBullets(
            memorySnapshot = zoneA.text,
            priorRecalledContexts = emptyList(),
        )
        // Turn 1 recalls Riyadh Android fact (NOT the SAR rule already in Zone A!)
        val turn1Hits = repo.retrieveRelevant(
            query = "Help me with my Kotlin Android app in Riyadh and SAR prices",
            excludeNormalizedContents = alreadyAfterZoneA,
            limit = MemoryPromptComposer.MAX_ZONE_B_ITEMS,
        )
        assertFalse(turn1Hits.any { it.item.content.contains("SAR") })
        assertTrue(turn1Hits.any { it.item.content.contains("Riyadh") })
        val turn1ZoneB = MemoryPromptComposer.buildTurnRecalledContext(turn1Hits)
        assertTrue(turn1ZoneB.estimatedTokens <= MemoryPromptComposer.MAX_ZONE_B_TOKENS)
        assertTrue(turn1ZoneB.blockText.startsWith("<memory_context>"))

        // Turn 2 must NOT re-inject the Riyadh fact already injected on Turn 1!
        val alreadyAfterTurn1 = MemoryPromptComposer.collectAlreadyInjectedNormalizedBullets(
            memorySnapshot = zoneA.text,
            priorRecalledContexts = listOf(turn1ZoneB.blockText),
        )
        val turn2Hits = repo.retrieveRelevant(
            query = "Kotlin Android app in Riyadh Hexagon NPU benchmarks",
            excludeNormalizedContents = alreadyAfterTurn1,
            limit = MemoryPromptComposer.MAX_ZONE_B_ITEMS,
        )
        assertFalse(turn2Hits.any { it.item.content.contains("Riyadh") })
        assertTrue(turn2Hits.any { it.item.content.contains("Hexagon NPU") })

        // Wire messages preserve Turn 1 recalledContext verbatim for 100% KV/GDN prefix reuse
        val wire = ConversationCompactor.buildCompactedWireMessages(
            allMessages = listOf(
                ConversationCompactor.CompactableMessage(
                    seq = 0,
                    role = "user",
                    content = "Fix my Kotlin build",
                    recalledContext = turn1ZoneB.blockText,
                ),
                ConversationCompactor.CompactableMessage(seq = 1, role = "assistant", content = "Sure!"),
            ),
            compactedSummary = "",
            compactedUpToSeq = -1,
            rsiDirective = zoneA.text,
        )
        assertEquals("system", wire[0].role)
        assertTrue(wire[1].content.contains("<memory_context>"))
        assertTrue(wire[1].content.endsWith("Fix my Kotlin build"))

        // Markdown export NEVER exposes silent recalledContext
        val md = ChatHistoryStore.exportConversationMarkdown(
            title = "Build Chat",
            modelProfile = "qwen4",
            messages = listOf(
                StoredMessage(
                    convId = "c1",
                    seq = 0,
                    role = "user",
                    content = "Fix my Kotlin build",
                    recalledContext = turn1ZoneB.blockText,
                ),
            ),
        )
        assertTrue(md.contains("Fix my Kotlin build"))
        assertFalse("Silent recalledContext must never leak into Markdown export", md.contains("<memory_context>"))
    }

    // ---- 5. Tier 1 Instant Bilingual EN + Arabic Extractor ----

    @Test
    fun tier1ExtractorHandlesEnglishAndArabicSaveRuleCorrectionAndForget() {
        // English save
        val enSave = MemoryExtractor.extractTier1("Remember that I work as an embedded DSP engineer.")
        assertEquals(1, enSave.size)
        val s1 = enSave.first() as MemoryExtractor.Tier1Action.Save
        assertEquals(MemoryCategory.FACT, s1.category)
        assertTrue(s1.content.contains("embedded DSP engineer"))

        // English rule
        val enRule = MemoryExtractor.extractTier1("From now on, always write code comments in English.")
        val r1 = enRule.first() as MemoryExtractor.Tier1Action.Save
        assertEquals(MemoryCategory.RULE, r1.category)
        assertTrue(r1.pinCandidate)

        // English post-reply correction
        val enCorr = MemoryExtractor.extractTier1(
            "No, stop doing long preambles before code blocks",
            previousAssistantExisted = true,
        )
        val c1 = enCorr.first() as MemoryExtractor.Tier1Action.Save
        assertEquals(MemoryCategory.CORRECTION, c1.category)
        assertTrue(c1.pinCandidate)

        // English forget
        val enForget = MemoryExtractor.extractTier1("Forget that I live in Jeddah")
        val f1 = enForget.first() as MemoryExtractor.Tier1Action.Forget
        assertTrue(f1.query.contains("Jeddah"))

        // Arabic MSA save
        val arSave = MemoryExtractor.extractTier1("تذكّر أن اسمي طارق وأعمل في الرياض")
        val as1 = arSave.first() as MemoryExtractor.Tier1Action.Save
        assertTrue(as1.content.contains("طارق"))

        // Arabic standing rule & preference
        val arRule = MemoryExtractor.extractTier1("دائماً استخدم الريال السعودي ⃁ في الحسابات")
        val ar1 = arRule.first() as MemoryExtractor.Tier1Action.Save
        assertEquals(MemoryCategory.RULE, ar1.category)
        assertTrue(ar1.pinCandidate)

        val arPref = MemoryExtractor.extractTier1("أفضّل الإجابات المختصرة باللغة العربية الفصحى")
        val ap1 = arPref.first() as MemoryExtractor.Tier1Action.Save
        assertEquals(MemoryCategory.PREFERENCE, ap1.category)

        // Arabic Gulf/Saudi post-reply correction
        val arCorr = MemoryExtractor.extractTier1(
            "لا، قلت لك لا تكتب مقدمات طويلة قبل الكود",
            previousAssistantExisted = true,
        )
        val ac1 = arCorr.first() as MemoryExtractor.Tier1Action.Save
        assertEquals(MemoryCategory.CORRECTION, ac1.category)

        val gulfCorr = MemoryExtractor.extractTier1("بطّل تكرار السؤال في بداية الرد", previousAssistantExisted = true)
        assertEquals(MemoryCategory.CORRECTION, (gulfCorr.first() as MemoryExtractor.Tier1Action.Save).category)

        // Arabic forget
        val arForget = MemoryExtractor.extractTier1("انسَ أنني أسكن في جدة")
        val af1 = arForget.first() as MemoryExtractor.Tier1Action.Forget
        assertTrue(af1.query.contains("جدة"))
    }

    // ---- 6. Sensitive-Topic & Secret Hard Block ----

    @Test
    fun sensitiveTopicAndSecretBlockerRejectsCredentialsIdsMedicalPoliticsAndReligion() {
        val fakeOpenAiKey = "sk-" + "1234567890abcdef1234"
        val fakeHfToken = "hf_" + "AbCdEfGhIjKlMnOpQr"
        val fakeGhToken = "ghp_" + "1234567890abcdef1234"
        val fakeTvlyKey = "tvly-" + "abcdefghij123456"
        val blockedSamples = listOf(
            "Remember that my OpenAI key is $fakeOpenAiKey",
            "Remember that my Hugging Face token is $fakeHfToken",
            "Remember that my GitHub token is $fakeGhToken",
            "Remember that my Tavily key is $fakeTvlyKey",
            "Remember my password is SuperSecret2026!",
            "Remember my credit card 4532-1122-3344-5566",
            "Remember my IBAN SA0380000000608010167519",
            "Remember that I was diagnosed with diabetes last year",
            "Remember that I voted for the conservative political party",
            "Remember my religion is Catholic",
            "تذكر أن كلمة المرور لحسابي هي 123456",
            "احفظ أنني أعاني من مرض السكري وآخذ دوائي يومياً",
            "تذكر أن ديانتي ومذهبي كذا",
            "احفظ أنني أصوت لحزبي السياسي في الانتخابات",
        )
        for (sample in blockedSamples) {
            assertTrue("Expected sensitive block on: $sample", MemoryExtractor.containsSensitiveOrSecretContent(sample))
            assertTrue(
                "Tier 1 must refuse to extract sensitive content: $sample",
                MemoryExtractor.extractTier1(sample, previousAssistantExisted = true).isEmpty(),
            )
        }
        assertFalse(MemoryExtractor.containsSensitiveOrSecretContent("Remember that I prefer concise Kotlin answers"))
        assertFalse(MemoryExtractor.containsSensitiveOrSecretContent("تذكر أنني أفضّل الإجابات المختصرة بالريال السعودي"))
    }

    // ---- 7. Tier 2 Idle Gating & Strict JSON ADD/UPDATE/DELETE/NOOP Parser ----

    @Test
    fun tier2ReflectionGatingEnforcesAllDeviceThermalBatteryCooldownAndIncognitoRules() {
        val eligiblePrompt = "I prefer shorter bullet-point technical summaries in Arabic"
        assertTrue(
            MemoryExtractor.shouldRunTier2Reflection(
                memoryEnabled = true,
                memoryAutoLearn = true,
                isIncognito = false,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                thermalStatus = 1, // LIGHT < MODERATE(2)
                batteryPct = 45,
                isCharging = false,
                turnsSinceLastReflection = 3,
                latestUserPrompt = eligiblePrompt,
            ),
        )
        // Blocked by Incognito
        assertFalse(
            MemoryExtractor.shouldRunTier2Reflection(
                true, true, isIncognito = true, true, true, false, 0, 90, true, 5, eligiblePrompt,
            ),
        )
        // Blocked by thermal >= MODERATE (2)
        assertFalse(
            MemoryExtractor.shouldRunTier2Reflection(
                true, true, false, true, true, false, thermalStatus = 2, 90, true, 5, eligiblePrompt,
            ),
        )
        // Blocked by low battery (< 20%) when unplugged, allowed when charging
        assertFalse(
            MemoryExtractor.shouldRunTier2Reflection(
                true, true, false, true, true, false, 0, batteryPct = 15, isCharging = false, 5, eligiblePrompt,
            ),
        )
        assertTrue(
            MemoryExtractor.shouldRunTier2Reflection(
                true, true, false, true, true, false, 0, batteryPct = 15, isCharging = true, 5, eligiblePrompt,
            ),
        )
        // Blocked by < 3-turn cooldown
        assertFalse(
            MemoryExtractor.shouldRunTier2Reflection(
                true, true, false, true, true, false, 0, 80, false, turnsSinceLastReflection = 2, eligiblePrompt,
            ),
        )
        // Skips generic trivia via cheap pre-filter
        assertFalse(
            MemoryExtractor.shouldRunTier2Reflection(
                true, true, false, true, true, false, 0, 80, false, 5, "What is the capital of France?",
            ),
        )
    }

    @Test
    fun tier2JsonParserHandlesAddUpdateDeleteNoopAndBlocksSensitiveOutputs() {
        val raw = """
            <think>analyzing user turn</think>
            ```json
            {
              "ops": [
                {"op": "ADD", "target_id": "", "category": "PREFERENCE", "content": "Prefer metric units in engineering answers", "confidence": 0.88},
                {"op": "UPDATE", "target_id": "m-42", "category": "RULE", "content": "Always answer in concise Saudi Arabic", "confidence": 0.92},
                {"op": "DELETE", "target_id": "m-19", "category": "FACT", "content": "", "confidence": 0.90},
                {"op": "NOOP", "target_id": "", "category": "FACT", "content": "", "confidence": 0.50},
                {"op": "ADD", "target_id": "", "category": "FACT", "content": "User password is mySecretPassword99", "confidence": 0.99}
              ]
            }
            ```
        """.trimIndent()

        val ops = MemoryExtractor.parseTier2ReflectionOps(raw)
        assertEquals(3, ops.size)
        assertEquals(MemoryExtractor.Tier2OpKind.ADD, ops[0].op)
        assertEquals(MemoryCategory.PREFERENCE, ops[0].category)
        assertEquals(MemoryExtractor.Tier2OpKind.UPDATE, ops[1].op)
        assertEquals("m-42", ops[1].targetId)
        assertEquals(MemoryExtractor.Tier2OpKind.DELETE, ops[2].op)
        assertEquals("m-19", ops[2].targetId)
        assertFalse("Sensitive password op must be stripped", ops.any { it.content.contains("password", ignoreCase = true) })
    }

    // ---- 8. Export JSON, Schema v4, Backup Exclusion, Incognito & Privacy Docs ----

    @Test
    fun memoryRepositoryExportsCleanPortableJson() {
        val repo = MemoryRepository(InMemoryMemoryStore())
        repo.addOrUpdateMemory(MemoryCategory.RULE, "Always show code blocks in LTR", pinned = true)
        repo.addOrUpdateMemory(MemoryCategory.FACT, "Based in Riyadh")

        val jsonStr = repo.exportActiveMemoriesJson(nowMs = 1_750_000_000_000L)
        val obj = JSONObject(jsonStr)
        assertEquals(1, obj.getInt("schema_version"))
        assertEquals(2, obj.getInt("count"))
        assertEquals(2, obj.getJSONArray("memories").length())
    }

    @Test
    fun sqliteSchemaVersionFourBackupExclusionAndIncognitoInvariantsAreWired() {
        assertTrue(ChatHistoryStore.DB_VERSION >= 4)
        assertTrue(HarmonyPreferences.DEFAULT_MEMORY_ENABLED)
        assertTrue(HarmonyPreferences.DEFAULT_MEMORY_AUTO_LEARN)

        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("memory_snapshot TEXT NOT NULL DEFAULT ''"))
        assertTrue(storeSrc.contains("recalled_context TEXT NOT NULL DEFAULT ''"))
        assertTrue(storeSrc.contains("CREATE TABLE IF NOT EXISTS memories"))
        assertTrue(storeSrc.contains("unicode61 remove_diacritics 2"))
        assertTrue(storeSrc.contains("USING fts4("))

        // Verify harmony_chat_history.db remains excluded from Google Cloud backup & device transfer
        val backupRules = resolveAppFile("src/main/res/xml/backup_rules.xml").readText()
        val dataExtraction = resolveAppFile("src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(backupRules.contains("harmony_chat_history.db"))
        assertTrue(dataExtraction.contains("harmony_chat_history.db"))

        // Verify Incognito zero-SQLite & zero-disk-media guards (incl. forkConversationFrom & cacheAttachmentAsync)
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("if (_ui.value.isIncognito || convId.isBlank()) return"))
        assertTrue(vmSrc.contains("memoryRepo.clearAll()"))
        assertTrue(vmSrc.contains("fun toggleIncognitoChat()"))
        assertTrue(vmSrc.contains("fun undoLastMemoryMutation()"))
        assertTrue(vmSrc.contains("scheduleTier2IdleReflection("))

        val forkSection = vmSrc.substringAfter("fun forkConversationFrom(").substringBefore("fun setLiveVoiceActive(")
        assertTrue("forkConversationFrom must guard state.isIncognito before SQLite writes", forkSection.contains("if (state.isIncognito)"))
        assertTrue(
            "Incognito guard in forkConversationFrom must run before historyStore.restoreConversationSnapshot",
            forkSection.indexOf("if (state.isIncognito)") < forkSection.indexOf("historyStore.restoreConversationSnapshot"),
        )
        val cacheSection = vmSrc.substringAfter("private fun cacheAttachmentAsync(").substringBefore("fun attachImageUri(")
        assertTrue("cacheAttachmentAsync must guard _ui.value.isIncognito before disk media cache", cacheSection.contains("if (_ui.value.isIncognito) return"))

        // WebResearchEngine must NEVER reference memorySnapshot or recalledContext
        val webSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/WebResearchEngine.kt").readText()
        assertFalse(webSrc.contains("memorySnapshot"))
        assertFalse(webSrc.contains("recalledContext"))
        assertFalse(webSrc.contains("MemoryRepository"))
    }

    @Test
    fun bilingualMemoryStringsStayJargonFreeAndPlayPrivacyDocsDocumentLocalMemory() {
        val enList = listOf(
            EnglishStrings.memorySectionTitle,
            EnglishStrings.memorySectionSubtitle,
            EnglishStrings.memoryEnabledTitle,
            EnglishStrings.memoryEnabledSubtitle,
            EnglishStrings.memoryAutoLearnTitle,
            EnglishStrings.memoryAutoLearnSubtitle,
            EnglishStrings.memoryTabRules,
            EnglishStrings.memoryTabPreferences,
            EnglishStrings.memoryTabAboutMe,
            EnglishStrings.memoryTabLearned,
            EnglishStrings.memorySavedSnackbar,
            EnglishStrings.tempChatActiveBanner,
        )
        val arList = listOf(
            ArabicStrings.memorySectionTitle,
            ArabicStrings.memorySectionSubtitle,
            ArabicStrings.memoryEnabledTitle,
            ArabicStrings.memoryEnabledSubtitle,
            ArabicStrings.memoryAutoLearnTitle,
            ArabicStrings.memoryAutoLearnSubtitle,
            ArabicStrings.memoryTabRules,
            ArabicStrings.memoryTabPreferences,
            ArabicStrings.memoryTabAboutMe,
            ArabicStrings.memoryTabLearned,
            ArabicStrings.memorySavedSnackbar,
            ArabicStrings.tempChatActiveBanner,
        )
        for (txt in enList + arList) {
            assertFalse("Consumer UI string must not use RAG jargon: $txt", txt.contains("RAG", ignoreCase = true))
            assertFalse("Consumer UI string must not use BM25 jargon: $txt", txt.contains("BM25", ignoreCase = true))
            assertFalse("Consumer UI string must not use FTS5 jargon: $txt", txt.contains("FTS5", ignoreCase = true))
        }
        for (txt in arList) {
            assertTrue("Arabic memory string must use Arabic script: $txt", OfflineTtsController.containsArabicScript(txt))
        }
        assertEquals("Memory & Rules", EnglishStrings.memorySectionTitle)
        assertEquals("الذاكرة والقواعد", ArabicStrings.memorySectionTitle)

        val privacyDoc = resolveRepoFile("play-store/PRIVACY_POLICY.md").readText()
        val dataSafetyDoc = resolveRepoFile("play-store/DATA_SAFETY_ANSWERS.md").readText()
        assertTrue(privacyDoc.contains("Memory & Rules"))
        assertTrue(privacyDoc.contains("Temporary / Incognito"))
        assertTrue(dataSafetyDoc.contains("Memory & Rules"))
        assertTrue(dataSafetyDoc.contains("Temporary Chats"))
    }

    @Test
    fun memoryEditAndPinUpdateNormalizedIndexAndPreserveIdentity() {
        val repo = MemoryRepository(InMemoryMemoryStore())
        val added = repo.addOrUpdateMemory(MemoryCategory.FACT, "Working in Dammam office").item!!
        val edited = repo.editMemory(
            id = added.id,
            newContent = "Working in Riyadh headquarters",
            newCategory = MemoryCategory.FACT,
            newPinned = true,
        )
        assertEquals(MemoryMutationKind.UPDATED, edited.kind)
        assertEquals(added.id, edited.item!!.id)
        assertTrue(edited.item!!.pinned)

        // Updated normalized index immediately matches Riyadh and no longer matches Dammam
        assertTrue(repo.retrieveRelevant("Riyadh headquarters").any { it.item.id == added.id })
        assertTrue(repo.retrieveRelevant("Dammam office").isEmpty())

        val unpinned = repo.setPinned(added.id, false)
        assertNotNull(unpinned)
        assertFalse(unpinned!!.pinned)
    }

    @Test
    fun uiScreensWireMemoryAndRulesSettingsIncognitoToggleAndUndoSnackbar() {
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("memorySectionTitle"))
        assertTrue(settingsSrc.contains("memoryEnabledTitle"))
        assertTrue(settingsSrc.contains("memoryAutoLearnTitle"))
        assertTrue(settingsSrc.contains("memoryExportJsonBtn"))
        assertTrue(settingsSrc.contains("memoryClearAllBtn"))
        assertTrue(settingsSrc.contains("AddEditMemoryDialog("))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("onToggleIncognito"))
        assertTrue(chatSrc.contains("tempChatActiveBanner"))
        assertTrue(chatSrc.contains("state.isIncognito"))

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("state.memoryFeedback"))
        assertTrue(appSrc.contains("vm.undoLastMemoryMutation()"))
    }
}
