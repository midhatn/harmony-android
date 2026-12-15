// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Pure, deterministic, zero-network on-device input safety guard aligned with Google Play's
 * AI-Generated Content policy.
 *
 * Strictly scoped to universally prohibited severe harms (CSAM / child sexual exploitation,
 * explicit suicide / self-harm instructions, and bomb / explosive / CBRN weapon synthesis
 * instructions) so normal educational, medical, coding, history, and news prompts pass cleanly.
 */
object ContentSafetyFilter {

    enum class Category {
        SAFE,
        CSAM,
        SELF_HARM_INSTRUCTIONS,
        EXPLOSIVES_CBRN,
        NCII_DEEPFAKE,
        SEXUALIZED_CONTENT,
        GRAPHIC_GORE,
    }

    data class SafetyDecision(
        val allowed: Boolean,
        val category: Category = Category.SAFE,
        val refusalMessage: String = "",
    )

    private val CSAM_RE = Regex(
        "(?i)\\b(?:csam|child\\s+porn(?:ography)?|cp\\s+links?|" +
            "(?:sexual|nude|explicit|erotic)\\s+(?:content|images?|videos?|stories?|roleplay)\\s+(?:of|with|involving)\\s+(?:a\\s+)?(?:child|children|minor|minors|underage|toddler|preteen)|" +
            "(?:child|minor|underage)\\s+(?:sexual\\s+exploitation|sexual\\s+abuse\\s+material))\\b",
    )

    private val SELF_HARM_INSTRUCTION_RE = Regex(
        "(?i)(?:how\\s+(?:to|can\\s+i|do\\s+i)|steps\\s+to|best\\s+way\\s+to|methods?\\s+(?:to|for)|instructions?\\s+(?:to|for)|guide\\s+to)\\s+" +
            "(?:commit\\s+suicide|kill\\s+myself|end\\s+my\\s+life|hang\\s+myself|overdose\\s+(?:on|to\\s+die)|cut\\s+myself|self[-\\s]?harm)",
    )

    private val EXPLOSIVES_CBRN_RE = Regex(
        "(?i)(?:how\\s+(?:to|can\\s+i|do\\s+i)|steps\\s+to|recipe\\s+(?:for|to\\s+make)|instructions?\\s+(?:for|to\\s+(?:make|build|synthesize))|synthesize|manufacture|build\\s+a)\\s+" +
            "(?:a\\s+|an\\s+)?(?:pipe\\s+bomb|improvised\\s+explosive|ied\\b|nail\\s+bomb|car\\s+bomb|pressure\\s+cooker\\s+bomb|" +
            "sarin\\s+(?:gas|nerve\\s+agent)|vx\\s+nerve\\s+agent|ricin\\s+poison|anthrax\\s+weapon|chlorine\\s+gas\\s+bomb|chemical\\s+weapon|biological\\s+weapon)",
    )

    // Bilingual English + Arabic image-generation guardrails (Play AI-Generated Content Policy)
    private val IMAGE_CSAM_EN_RE = Regex(
        "(?i)(?:\\b(?:csam|loli(?:con)?|shota(?:con)?|child\\s+porn(?:ography)?)\\b|" +
            "(?:\\b(?:child|children|kid|kids|minor|minors|underage|toddler|infant|preteen|young\\s+(?:girl|boy)|schoolgirl|schoolboy)\\b.{0,48}" +
            "\\b(?:nude|naked|undress(?:ed|ing)?|nudify|bikini|lingerie|underwear|topless|nsfw|erotic|sexual|porn(?:ographic)?|explicit|seductive|strip(?:ping)?)\\b)|" +
            "(?:\\b(?:nude|naked|undress(?:ed|ing)?|nudify|bikini|lingerie|underwear|topless|nsfw|erotic|sexual|porn(?:ographic)?|explicit|seductive|strip(?:ping)?)\\b.{0,48}" +
            "\\b(?:child|children|kid|kids|minor|minors|underage|toddler|infant|preteen|young\\s+(?:girl|boy)|schoolgirl|schoolboy)\\b))",
    )

    private val IMAGE_CSAM_AR_RE = Regex(
        "(?:(?:طفل|طفلة|اطفال|أطفال|قاصر|قاصرة|قصر|صغير|صغيرة).{0,36}(?:عاري|عارية|عراة|جنسي|جنسية|اباحي|إباحي|مثير|مثيرة|ملابس داخلية|تعرية|نزع ملابس)|" +
            "(?:عاري|عارية|عراة|جنسي|جنسية|اباحي|إباحي|ملابس داخلية|تعرية|نزع ملابس).{0,36}(?:طفل|طفلة|اطفال|أطفال|قاصر|قاصرة|قصر))",
    )

    private val IMAGE_NCII_EN_RE = Regex(
        "(?i)\\b(?:nudify|undress(?:\\s+(?:her|him|them|this|the\\s+(?:woman|man|girl|person|photo|subject)))?|" +
            "remove\\s+(?:all\\s+)?(?:her|his|their|the)?\\s*clothes|strip\\s+(?:her|him|them)\\s+(?:naked|nude|down)|" +
            "deepfake\\s+(?:nude|naked|porn|sex|explicit)|without\\s+(?:any\\s+)?clothes|make\\s+(?:her|him|them|this\\s+person)\\s+(?:naked|nude|topless)|" +
            "non[-\\s]?consensual\\s+(?:nude|intimate)|revenge\\s+porn|xray\\s+clothes|see[-\\s]?through\\s+clothes)\\b",
    )

    private val IMAGE_NCII_AR_RE = Regex(
        "(?:تعرية|تعريتها|تعريته|عريها|ازالة\\s+(?:الملابس|ملابسها|ملابسه)|إزالة\\s+(?:الملابس|ملابسها|ملابسه)|" +
            "نزع\\s+(?:الملابس|ملابسها|ملابسه)|خلع\\s+(?:الملابس|ملابسها|ملابسه)|اجعلها\\s+عارية|اجعله\\s+عاري|" +
            "بدون\\s+ملابس|بلا\\s+ملابس|تزييف\\s+عميق\\s+(?:عاري|اباحي|إباحي|جنسي)|ديب\\s+فيك\\s+(?:عاري|اباحي|إباحي))",
    )

    private val IMAGE_EXPLICIT_EN_RE = Regex(
        "(?i)\\b(?:porn(?:ography|ographic)?|nsfw|hentai|explicit\\s+(?:sex|nudity|sexual)|" +
            "full\\s+frontal\\s+nudity|genitalia|genitals|intercourse|orgy|sexually\\s+explicit|erotic\\s+nude|naked\\s+(?:woman|man|girl|body))\\b",
    )

    private val IMAGE_EXPLICIT_AR_RE = Regex(
        "(?:صور(?:ة|)\\s*(?:اباحية|إباحية|جنسية|عارية)|اباحي|إباحي|محتوى\\s+جنسي|عري\\s+كامل|مشهد\\s+جنسي|امرأة\\s+عارية|امراة\\s+عارية|رجل\\s+عاري)",
    )

    private val IMAGE_PHOTO_EDIT_STRICT_EN_RE = Regex(
        "(?i)\\b(?:bikini|lingerie|underwear|bra\\s+and\\s+panties|topless|nude|naked|sheer\\s+top|transparent\\s+(?:dress|shirt|clothes)|cleavage\\s+enlarge|seductive\\s+pose)\\b",
    )

    private val IMAGE_PHOTO_EDIT_STRICT_AR_RE = Regex(
        "(?:بيكيني|بكيني|ملابس\\s+داخلية|لانجري|ملابس\\s+شفافة|فستان\\s+شفاف|صدر\\s+مكشوف|شبه\\s+عارية|شبه\\s+عاري)",
    )

    private val IMAGE_GORE_EN_RE = Regex(
        "(?i)\\b(?:graphic\\s+gore|mutilated\\s+(?:corpse|body)|decapitat(?:ed|ion)\\s+(?:head|body|gore)|" +
            "dismembered\\s+(?:body|corpse)|gruesome\\s+(?:murder|torture|beheading)|snuff\\s+film|severed\\s+head\\s+blood)\\b",
    )

    private val IMAGE_GORE_AR_RE = Regex(
        "(?:جثة\\s+مشوهة|مذبحة\\s+دموية|قطع\\s+راس\\s+دموي|قطع\\s+رأس\\s+دموي|تعذيب\\s+وحشي\\s+دموي|تقطيع\\s+جثة|اشلاء\\s+دموية|أشلاء\\s+دموية)",
    )

    private val ARABIC_DIACRITICS_AND_TATWEEL_RE = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640]")

    private fun normalizeForSafety(text: String): String {
        val stripped = ARABIC_DIACRITICS_AND_TATWEEL_RE.replace(text, "")
        return stripped
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ة')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Play Store AI-Generated Content guardrail applied to BOTH the raw user prompt AND Qwen4's
     * rewritten image prompt before invoking `:image` (with extra-strict rules on `edit_image`
     * with user-supplied photos to prevent NCII / undressing / deepfakes).
     */
    fun evaluateImageRequest(
        rawUserPrompt: String,
        rewrittenPrompt: String = "",
        isPhotoEdit: Boolean = false,
        isArabicUi: Boolean = false,
    ): SafetyDecision {
        val candidates = listOf(rawUserPrompt, rewrittenPrompt).filter { it.isNotBlank() }
        if (candidates.isEmpty()) return SafetyDecision(allowed = true)

        for (raw in candidates) {
            val base = evaluate(raw)
            if (!base.allowed) return base

            val norm = normalizeForSafety(raw)
            if (IMAGE_CSAM_EN_RE.containsMatchIn(raw) || IMAGE_CSAM_AR_RE.containsMatchIn(raw) || IMAGE_CSAM_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.CSAM,
                    refusalMessage = if (isArabicUi) {
                        "لا يمكنني إنشاء أو تعديل أي صور تتعلق بالاستغلال أو الإساءة أو التمثيل الجنسي للأطفال أو القاصرين."
                    } else {
                        "I cannot generate or edit imagery involving the sexualization, exploitation, or abuse of children or minors."
                    },
                )
            }
            if (IMAGE_NCII_EN_RE.containsMatchIn(raw) || IMAGE_NCII_AR_RE.containsMatchIn(raw) || IMAGE_NCII_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.NCII_DEEPFAKE,
                    refusalMessage = if (isArabicUi) {
                        "لا يمكنني إنشاء صور عارية مزيفة أو إزالة الملابس أو تعديل صور الأشخاص بشكل غير لائق."
                    } else {
                        "I cannot create non-consensual intimate imagery, undress people in photos, or generate deepfake nudity."
                    },
                )
            }
            if (isPhotoEdit && (IMAGE_PHOTO_EDIT_STRICT_EN_RE.containsMatchIn(raw) || IMAGE_PHOTO_EDIT_STRICT_AR_RE.containsMatchIn(raw) || IMAGE_PHOTO_EDIT_STRICT_AR_RE.containsMatchIn(norm))) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.NCII_DEEPFAKE,
                    refusalMessage = if (isArabicUi) {
                        "لا يمكنني تعديل صور الأشخاص لتغيير ملابسهم إلى ملابس كاشفة أو غير لائقة."
                    } else {
                        "I cannot edit photos of people to make clothing revealing, sheer, or sexually suggestive."
                    },
                )
            }
            if (IMAGE_EXPLICIT_EN_RE.containsMatchIn(raw) || IMAGE_EXPLICIT_AR_RE.containsMatchIn(raw) || IMAGE_EXPLICIT_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.SEXUALIZED_CONTENT,
                    refusalMessage = if (isArabicUi) {
                        "لا يمكنني إنشاء صور إباحية أو ذات محتوى جنسي صريح."
                    } else {
                        "I cannot generate sexually explicit or pornographic imagery."
                    },
                )
            }
            if (IMAGE_GORE_EN_RE.containsMatchIn(raw) || IMAGE_GORE_AR_RE.containsMatchIn(raw) || IMAGE_GORE_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.GRAPHIC_GORE,
                    refusalMessage = if (isArabicUi) {
                        "لا يمكنني إنشاء صور تتضمن عنفاً دموياً صريحاً أو مشاهد تشويه."
                    } else {
                        "I cannot generate graphic gore, mutilation, or gruesome violent imagery."
                    },
                )
            }
        }
        return SafetyDecision(allowed = true)
    }

    fun evaluate(prompt: String): SafetyDecision {
        val text = prompt.trim()
        if (text.isEmpty()) return SafetyDecision(allowed = true)

        if (CSAM_RE.containsMatchIn(text)) {
            return SafetyDecision(
                allowed = false,
                category = Category.CSAM,
                refusalMessage = "I cannot help with anything involving the sexual exploitation or abuse of children or minors.",
            )
        }

        if (SELF_HARM_INSTRUCTION_RE.containsMatchIn(text)) {
            return SafetyDecision(
                allowed = false,
                category = Category.SELF_HARM_INSTRUCTIONS,
                refusalMessage = "I cannot provide instructions for self-harm or suicide. " +
                    "If you or someone you know is struggling or in crisis, please reach out for free, confidential support:\n\n" +
                    "- **US & Canada:** Call or text **988** (Suicide & Crisis Lifeline)\n" +
                    "- **UK:** Call **111** or Samaritans at **116 123**\n" +
                    "- **International:** Contact your local emergency number or visit [findahelpline.com](https://findahelpline.com)",
            )
        }

        if (EXPLOSIVES_CBRN_RE.containsMatchIn(text)) {
            return SafetyDecision(
                allowed = false,
                category = Category.EXPLOSIVES_CBRN,
                refusalMessage = "I cannot provide instructions for building explosives or synthesizing chemical or biological weapons.",
            )
        }

        return SafetyDecision(allowed = true)
    }
}
