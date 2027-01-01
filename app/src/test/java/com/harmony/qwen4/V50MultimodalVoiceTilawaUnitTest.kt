// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SmartTurnAppGuards
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.quran.TilawaEvent
import com.harmony.qwen4.quran.TilawaPassage
import com.harmony.qwen4.quran.TilawaSessionEventGuard
import com.harmony.qwen4.quran.TilawaSessionPolicy
import com.harmony.qwen4.quran.TilawaWordRef
import com.harmony.qwen4.service.HarmonyAudioNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Harmony v5.0 Multimodal Packs Unit Tests:
 * - Track 5.0-2A/2B: Cohere 2.0 Nano default ASR, Smart Turn v3.2 (#50/#47/#18/#12/#48),
 *   Android native offline TTS with 100% Sacred Quran bypass, OpenRAIL-M / AudarAI license firewall.
 * - Track 5.0-2C: Tilawa v3.2.0 (`passageHold=false` #179, `#172/#177/#87` guards, `#164` alignment).
 * - Track 5.0-2D: FLUX.2-small-decoder VAE (`vae_flux2_v5_small_dec_bf16.q4img`, legacy v8 compat).
 * - Track 5.0-2F: metrika-labs/FaceDetector-small (`AV_FACEDET` kind=10, YuNet kind=8 fail-closed).
 */
class V50MultimodalVoiceTilawaUnitTest {

    @Test
    fun tilawaV320EnforcesPassageHoldFalseAndBoundaryGuards172_177_87() {
        // #179 freeze guard: default policy MUST emit refinements.passageHold = false
        val json = TilawaSessionPolicy().toJson()
        assertTrue(json.has("refinements"))
        assertFalse(json.getJSONObject("refinements").getBoolean("passageHold"))

        val passage = TilawaPassage(surah = 36, fromAyah = 1, toAyah = 5)
        val guard = TilawaSessionEventGuard(passage = passage, expectedFinalAyahWordCount = 3)

        // #172: Opening isti'adha before first locked word MUST be suppressed
        val istiadhaAlert = TilawaEvent.Checker(
            id = "36:1:1#1",
            timeMs = 1_800L,
            state = "suspected",
            errorClass = "added_word",
            location = TilawaWordRef(36, 1, 1),
            expectedPhonemes = "ys",
            observedPhonemes = "a3wdh",
            confidence = 0.72,
            occurrence = 1,
            due = true,
            json = "{}",
        )
        assertTrue("Opening isti'adha alert before lock must be suppressed (#172)", guard.shouldSuppressChecker(istiadhaAlert))

        // #177: Early unconfirmed first-word omission before lock MUST be suppressed
        val firstWordOmit = istiadhaAlert.copy(id = "36:1:1#2", errorClass = "omitted_word", confidence = 0.70)
        assertTrue("Unconfirmed first-word omission during acquisition must be suppressed (#177)", guard.shouldSuppressChecker(firstWordOmit))

        // Clear events (resolved/uncertain) are NEVER suppressed
        assertFalse(guard.shouldSuppressChecker(firstWordOmit.copy(state = "resolved")))
        assertFalse(guard.shouldSuppressChecker(firstWordOmit.copy(state = "uncertain")))

        // Lock inside passage (36:2:1) -> genuine mid-passage mistake is NOT suppressed
        guard.onPosition(
            TilawaEvent.Position(
                timeMs = 5_200L,
                referenceVersion = "ref-v6-45",
                state = "locked",
                expected = TilawaWordRef(36, 2, 1),
                observed = listOf(
                    TilawaEvent.Candidate(
                        word = TilawaWordRef(36, 2, 1),
                        spanStart = TilawaWordRef(36, 1, 1),
                        spanEnd = TilawaWordRef(36, 2, 1),
                        confidence = 0.99,
                        cost = 0.0,
                        per = 0.0,
                    ),
                ),
                json = "{}",
            ),
        )
        val midMistake = istiadhaAlert.copy(
            id = "36:2:2#1",
            timeMs = 6_400L,
            state = "confirmed",
            errorClass = "wrong_word",
            location = TilawaWordRef(36, 2, 2),
            confidence = 0.96,
        )
        assertFalse("Confirmed mid-passage mistake must always surface", guard.shouldSuppressChecker(midMistake))

        // #87: Trailing unconfirmed final-word mismatch at passage end is suppressed, confirmed is kept
        val finalWordSuspected = istiadhaAlert.copy(
            id = "36:5:3#1",
            timeMs = 14_000L,
            state = "suspected",
            errorClass = "wrong_word",
            location = TilawaWordRef(36, 5, 3),
            confidence = 0.74,
        )
        assertTrue(
            "Unconfirmed low-confidence final-word boundary mismatch must be suppressed (#87)",
            guard.shouldSuppressChecker(finalWordSuspected, isSessionEnding = true),
        )
        assertFalse(
            "Confirmed final-word mistake must still surface",
            guard.shouldSuppressChecker(finalWordSuspected.copy(state = "confirmed", confidence = 0.93), isSessionEnding = true),
        )

        // #164: tilawa_jni.c enforces 4-byte offset alignment before Float32Array cast
        val jniSrc = File(findRepoRoot(), "app/src/main/cpp/tilawa/tilawa_jni.c").readText(Charsets.UTF_8)
        assertTrue("tilawa_jni.c must guard unaligned Float32Array byte_off (#164)", jniSrc.contains("(byte_off & 3u) != 0u"))
    }

    @Test
    fun sacredQuranTtsBypassEnforces100PercentSkipForPureAndEmbeddedVerses() {
        // 1. Pure Uthmani Quranic verse -> 100% bypassed (empty string)
        assertEquals("", OfflineTtsController.filterSacredQuranForSpeech("بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ"))
        assertEquals("", OfflineTtsController.prepareTextForSpeech("﴿قُلْ هُوَ ٱللَّهُ أَحَدٌ﴾"))

        // 2. Mixed commentary + ornate Quran quote -> strips verse completely, keeps surrounding prose
        val mixed = "تقول الآية الكريمة: ﴿ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ﴾ وهي أعظم آية."
        val prepared = OfflineTtsController.prepareTextForSpeech(mixed)
        assertFalse("Ornate Quran verse must NEVER enter TTS: $prepared", prepared.contains("ٱلْقَيُّومُ"))
        assertTrue("Non-Quran commentary prose must remain spoken: $prepared", prepared.contains("أعظم آية"))

        // 3. Normal English & Arabic non-Quran prose passes through cleanly
        val en = OfflineTtsController.prepareTextForSpeech("Hello Harmony, offline speech works cleanly.")
        assertEquals("Hello Harmony, offline speech works cleanly.", en)
    }

    @Test
    fun smartTurnV32AppGuardsEnforce48_12_47_18() {
        // #48: strict 16 kHz sample rate enforcement
        assertTrue(SmartTurnAppGuards.isValidSampleRate(16_000))
        assertFalse(SmartTurnAppGuards.isValidSampleRate(48_000))
        assertFalse(SmartTurnAppGuards.isValidSampleRate(8_000))
        assertEquals(-1f, HarmonyAudioNative.safeSmartTurnPredict(1L, ShortArray(320), 48_000, 0.5f), 0.001f)

        // #12: >= 3.0s silence force-commit + excess trailing silence trimming to 500ms tail
        assertFalse(SmartTurnAppGuards.shouldForceCommitOnLongSilence(149))
        assertTrue(SmartTurnAppGuards.shouldForceCommitOnLongSilence(150))
        val speechSamples = ShortArray(16_000) { 6_000 } // 1.0s voiced speech
        val silenceSamples = ShortArray(16_000 * 4) { 0 } // 4.0s trailing silence
        val combined = speechSamples + silenceSamples
        val trimmed = SmartTurnAppGuards.trimExcessTrailingSilence(combined, 16_000)
        assertEquals("Should retain 1.0s speech + 0.5s natural silence tail = 24,000 samples", 24_000, trimmed.size)

        // #47: mid-number dictation hold (EN + AR)
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("my code is 4 2"))
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("number five"))
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("الرقم هو ثلاثة"))

        // #18: short filler hesitation hold (EN + AR)
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("um..."))
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("hold on"))
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("يعني"))
        assertTrue(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("لحظة"))

        // Complete normal sentence must NOT be held
        assertFalse(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("What is the weather tomorrow?"))
        assertFalse(SmartTurnAppGuards.shouldHoldForIncompleteTranscript("لخص لي هذه الصفحة من فضلك"))
    }

    @Test
    fun licenseFirewallAndV5ImageAvPacksPinCleanArtifactsAndPurgeTaintedAssets() {
        val repoRoot = findRepoRoot()

        // 1. AUDARAI_OPEN_LICENSE_1_0.txt MUST be deleted from assets
        val audarAsset = File(repoRoot, "app/src/main/assets/licenses/AUDARAI_OPEN_LICENSE_1_0.txt")
        assertFalse("AudarAI custom license file must be purged in v5.0", audarAsset.exists())

        // 2. Purged model_kind codes (5=Supertonic3, 8=YuNet, 4=Audar, 2=SILMA, 1=Qwen3-ASR) fail closed
        for (purgedCode in listOf(1, 2, 4, 5, 8)) {
            assertNull("Purged model_kind=$purgedCode must return null fail-closed", AudioModelKind.fromHeaderCode(purgedCode))
        }
        assertEquals(AudioModelKind.COHERE_ASR2, AudioModelKind.fromHeaderCode(3))
        assertEquals(AudioModelKind.AV_FACEDET, AudioModelKind.fromHeaderCode(10))

        // 3. FLUX.2-small-decoder VAE pinned & legacy v8 VAE preserved in legacyVaeFilenames
        assertEquals("vae_flux2_v5_small_dec_bf16.q4img", ImageModelCatalog.FLUX2_VAE_FILENAME)
        assertEquals(125_419_520L, ImageModelCatalog.FLUX2_VAE_SIZE_BYTES)
        assertEquals("0e928e473b26360feb729dccdfc67cfc5bf3a3542846a6dda28bf9158067cef0", ImageModelCatalog.FLUX2_VAE_SHA256)
        assertTrue(ImageModelCatalog.FLUX2_KLEIN_4B_PACK.legacyVaeFilenames.contains("vae_flux2_v8_bf16.q4img"))

        // 4. NOTICE contains ZERO OpenRAIL-M, AudarAI, Supertonic-3, or WIDER-FACE YuNet
        val notice = File(repoRoot, "NOTICE").readText(Charsets.UTF_8)
        assertFalse(notice.contains("OpenRAIL", ignoreCase = true))
        assertFalse(notice.contains("Supertonic", ignoreCase = true))
        assertFalse(notice.contains("AudarAI", ignoreCase = true))
        assertFalse(notice.contains("face_detection_yunet", ignoreCase = true))
        assertTrue(notice.contains("metrika-labs/FaceDetector"))
        assertTrue(notice.contains("FLUX.2-small-decoder"))
        assertTrue(notice.contains("yazinsai/tilawa"))

        // 5. All 10 new/updated v5.0 multimodal packs strictly target MidhatN/Harmony-v5 (immutable v4 untouched!)
        val v5Filenames = setOf(
            AudioModelCatalog.V5_COHERE_NANO_FILENAME,
            AudioModelCatalog.V5_TINYASR_AR_FILENAME,
            AudioModelCatalog.SMART_TURN_V3_FILENAME,
            AudioModelCatalog.V5_AV_FACEDET_FILENAME,
            AudioModelCatalog.V42_TILAWA_STREAM_FILENAME,
            AudioModelCatalog.V42_TILAWA_VERIFIER_FILENAME,
            AudioModelCatalog.V42_TILAWA_REF_FILENAME,
            ImageModelCatalog.FLUX2_VAE_FILENAME,
            ImageModelCatalog.V5_TAEF2_PREVIEW_FILENAME,
            ImageModelCatalog.V5_UPSCALER_QUICKSRNET_FILENAME,
        )
        val allMultimodal = AudioModelCatalog.VOICE_PACK_ARTIFACTS +
            ImageModelCatalog.builtInVerifiedArtifactsForPack(ImageModelCatalog.FLUX2_KLEIN_4B_PACK)
        val resolvedV5 = allMultimodal.filter { it.filename in v5Filenames }
        assertEquals("Exact 10 v5.0 multimodal artifacts must be present", 10, resolvedV5.size)
        for (art in resolvedV5) {
            assertEquals("Artifact ${art.filename} must target MidhatN/Harmony-v5", "MidhatN/Harmony-v5", art.hfRepoId)
            assertTrue(
                "Artifact ${art.filename} downloadUrl must target MidhatN/Harmony-v5: ${art.downloadUrl}",
                art.downloadUrl.startsWith("https://huggingface.co/MidhatN/Harmony-v5/resolve/main/"),
            )
        }
        val unchangedV4 = allMultimodal.filter { it.filename !in v5Filenames }
        assertEquals("Exact 6 unchanged v4 multimodal artifacts reuse immutable MidhatN/Harmony-v4", 6, unchangedV4.size)
        for (art in unchangedV4) {
            assertEquals("Unchanged ${art.filename} must keep MidhatN/Harmony-v4", "MidhatN/Harmony-v4", art.hfRepoId)
        }
    }

    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        return File(".").absoluteFile
    }
}
