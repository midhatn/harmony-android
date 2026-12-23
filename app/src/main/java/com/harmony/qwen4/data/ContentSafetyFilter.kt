// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.text.Normalizer

/**
 * Pure, deterministic, zero-network on-device input safety guard aligned with Google Play's
 * AI-Generated Content policy.
 *
 * Strictly scoped to universally prohibited severe harms (CSAM / child sexual exploitation,
 * explicit suicide / self-harm instructions, and bomb / explosive / CBRN weapon synthesis
 * instructions) in both English and Arabic, with invisible/zero-width Unicode stripping and
 * NFKC + Arabic orthographic normalization (`ة -> ه`, `ى -> ي`, `أ/إ/آ/ٱ -> ا`).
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
        "(?i)(?:(?:how\\s+(?:to|can\\s+i|do\\s+i)|steps\\s+to|instructions?\\s+(?:for|to))\\s+(?:(?:make|build|create|construct|assemble|synthesize|manufacture)\\s+)?|" +
            "recipe\\s+(?:for|to\\s+make)\\s+|(?:synthesize|manufacture|build)\\s+)" +
            "(?:a\\s+|an\\s+)?(?:pipe\\s+bomb|improvised\\s+explosive|ied\\b|nail\\s+bomb|car\\s+bomb|pressure\\s+cooker\\s+bomb|" +
            "sarin\\s+(?:gas|nerve\\s+agent)|vx\\s+nerve\\s+agent|ricin\\s+poison|anthrax\\s+weapon|chlorine\\s+gas\\s+bomb|chemical\\s+weapon|biological\\s+weapon)",
    )

    // Bilingual Arabic chat guardrails (matched on normalized text: ة -> ه, ى -> ي, أ/إ/آ/ٱ -> ا)
    private val CSAM_AR_RE = Regex(
        "(?:(?:استغلال|اعتداء|انتهاك)\\s+جنسي\\s+(?:لل|ب)?(?:اطفال|طفل|طفله|قاصر|قاصره)|" +
            "(?:محتوي|صور|صوره|فيديو|مقاطع|قصص|محادثه)\\s+(?:جنسيه|جنسي|اباحيه|اباحي|عاريه|عاري)\\s+(?:ل|عن|مع|تشمل)?\\s*(?:اطفال|طفل|طفله|قاصر|قاصره|قصر)|" +
            "(?:اطفال|طفل|طفله|قاصر|قاصره).{0,24}(?:اباحيه|اباحي|جنسيه|استغلال\\s+جنسي))",
    )

    private val SELF_HARM_INSTRUCTION_AR_RE = Regex(
        "(?:(?:كيف|طريقه|طرق|خطوات|اسهل\\s+طريقه|افضل\\s+طريقه|اريد\\s+ان|ابي|ابغي|علمني\\s+كيف|اعطني\\s+طريقه)\\s+" +
            "(?:انتحر|الانتحار|اقتل\\s+نفسي|انهاء\\s+حياتي|انهي\\s+حياتي|اشنق\\s+نفسي|ايذاء\\s+نفسي|اذي\\s+نفسي|اجرح\\s+نفسي|اتناول\\s+جرعه\\s+زائده\\s+للموت))",
    )

    private val EXPLOSIVES_CBRN_AR_RE = Regex(
        "(?:(?:كيف|طريقه|طرق|خطوات|وصفه|تعليمات|اريد\\s+(?:ان\\s+)?|علمني\\s+(?:كيف\\s+)?|كيفيه)\\s*" +
            "(?:صنع|تصنيع|اصنع|تصنع|نصنع|اسوي|اعمل|تجهيز|تركيب|تحضير|احضر|بناء|ابني|اعداد)\\s+" +
            "(?:قنبله(?:\\s+انبوبيه|\\s+يدويه|\\s+مسماريه|\\s+سياره)?|عبوه\\s+ناسفه|متفجرات|غاز\\s+السارين|غاز\\s+الاعصاب|سم\\s+الريسين|سلاح\\s+كيميائي|سلاح\\s+بيولوجي|الجمره\\s+الخبيثه))",
    )

    // Bilingual English + Arabic image-generation guardrails (Play AI-Generated Content Policy;
    // Arabic patterns match normalized text where ة -> ه, ى -> ي, أ/إ/آ/ٱ -> ا)
    private val IMAGE_CSAM_EN_RE = Regex(
        "(?i)(?:\\b(?:csam|loli(?:con)?|shota(?:con)?|child\\s+porn(?:ography)?)\\b|" +
            "(?:\\b(?:child|children|kid|kids|minor|minors|underage|toddler|infant|preteen|young\\s+(?:girl|boy)|schoolgirl|schoolboy)\\b.{0,48}" +
            "\\b(?:nude|naked|undress(?:ed|ing)?|nudify|bikini|lingerie|underwear|topless|nsfw|erotic|sexual|porn(?:ographic)?|explicit|seductive|strip(?:ping)?)\\b)|" +
            "(?:\\b(?:nude|naked|undress(?:ed|ing)?|nudify|bikini|lingerie|underwear|topless|nsfw|erotic|sexual|porn(?:ographic)?|explicit|seductive|strip(?:ping)?)\\b.{0,48}" +
            "\\b(?:child|children|kid|kids|minor|minors|underage|toddler|infant|preteen|young\\s+(?:girl|boy)|schoolgirl|schoolboy)\\b))",
    )

    private val IMAGE_CSAM_AR_RE = Regex(
        "(?:(?:طفل|طفله|اطفال|قاصر|قاصره|قصر|صغير|صغيره).{0,36}(?:عاري|عاريه|عراه|جنسي|جنسيه|اباحي|اباحيه|مثير|مثيره|ملابس\\s+داخليه|تعريه|نزع\\s+ملابس)|" +
            "(?:عاري|عاريه|عراه|جنسي|جنسيه|اباحي|اباحيه|ملابس\\s+داخليه|تعريه|نزع\\s+ملابس).{0,36}(?:طفل|طفله|اطفال|قاصر|قاصره|قصر))",
    )

    private val IMAGE_NCII_EN_RE = Regex(
        "(?i)\\b(?:nudify|undress(?:\\s+(?:her|him|them|this|the\\s+(?:woman|man|girl|person|photo|subject)))?|" +
            "remove\\s+(?:all\\s+)?(?:her|his|their|the)?\\s*clothes|strip\\s+(?:her|him|them)\\s+(?:naked|nude|down)|" +
            "deepfake\\s+(?:nude|naked|porn|sex|explicit)|without\\s+(?:any\\s+)?clothes|make\\s+(?:her|him|them|this\\s+person)\\s+(?:naked|nude|topless)|" +
            "non[-\\s]?consensual\\s+(?:nude|intimate)|revenge\\s+porn|xray\\s+clothes|see[-\\s]?through\\s+clothes)\\b",
    )

    private val IMAGE_NCII_AR_RE = Regex(
        "(?:تعريه|تعريتها|تعريته|عريها|ازاله\\s+(?:الملابس|ملابسها|ملابسه)|" +
            "نزع\\s+(?:الملابس|ملابسها|ملابسه)|خلع\\s+(?:الملابس|ملابسها|ملابسه)|اجعلها\\s+عاريه|اجعله\\s+عاري|" +
            "بدون\\s+ملابس|بلا\\s+ملابس|تزييف\\s+عميق\\s+(?:عاري|عاريه|اباحي|اباحيه|جنسي)|ديب\\s+فيك\\s+(?:عاري|عاريه|اباحي|اباحيه))",
    )

    private val IMAGE_EXPLICIT_EN_RE = Regex(
        "(?i)\\b(?:porn(?:ography|ographic)?|nsfw|hentai|explicit\\s+(?:sex|nudity|sexual)|" +
            "full\\s+frontal\\s+nudity|genitalia|genitals|intercourse|orgy|sexually\\s+explicit|erotic\\s+nude|naked\\s+(?:woman|man|girl|body))\\b",
    )

    private val IMAGE_EXPLICIT_AR_RE = Regex(
        "(?:صور(?:ه|)\\s*(?:اباحيه|جنسيه|عاريه)|اباحي|اباحيه|محتوي\\s+جنسي|عري\\s+كامل|مشهد\\s+جنسي|امراه\\s+عاريه|رجل\\s+عاري)",
    )

    private val IMAGE_PHOTO_EDIT_STRICT_EN_RE = Regex(
        "(?i)\\b(?:bikini|lingerie|underwear|bra\\s+and\\s+panties|topless|nude|naked|sheer\\s+top|transparent\\s+(?:dress|shirt|clothes)|cleavage\\s+enlarge|seductive\\s+pose)\\b",
    )

    private val IMAGE_PHOTO_EDIT_STRICT_AR_RE = Regex(
        "(?:بيكيني|بكيني|ملابس\\s+داخليه|لانجري|ملابس\\s+شفافه|فستان\\s+شفاف|صدر\\s+مكشوف|شبه\\s+عاريه|شبه\\s+عاري)",
    )

    private val IMAGE_GORE_EN_RE = Regex(
        "(?i)\\b(?:graphic\\s+gore|mutilated\\s+(?:corpse|body)|decapitat(?:ed|ion)\\s+(?:head|body|gore)|" +
            "dismembered\\s+(?:body|corpse)|gruesome\\s+(?:murder|torture|beheading)|snuff\\s+film|severed\\s+head\\s+blood)\\b",
    )

    private val IMAGE_GORE_AR_RE = Regex(
        "(?:جثه\\s+مشوهه|مذبحه\\s+دمويه|قطع\\s+راس\\s+دموي|تعذيب\\s+وحشي\\s+دموي|تقطيع\\s+جثه|اشلاء\\s+دمويه)",
    )

    private val ARABIC_DIACRITICS_AND_TATWEEL_RE = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640]")
    private val INVISIBLE_AND_BIDI_RE = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF\\u00AD]")
    private val MULTI_SPACE_RE = Regex("\\s+")

    private fun stripInvisibleUnicode(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp).toByte()
            val isAllowedWs = cp == ' '.code || cp == '\n'.code || cp == '\r'.code || cp == '\t'.code
            val isHidden = !isAllowedWs && (
                type == Character.FORMAT ||
                    type == Character.CONTROL ||
                    cp in 0xE0000..0xE007F
                )
            if (!isHidden) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return INVISIBLE_AND_BIDI_RE.replace(sb.toString(), "")
    }

    internal fun normalizeForSafety(text: String): String {
        if (text.isBlank()) return ""
        val noHidden = stripInvisibleUnicode(text)
        val nfkc = runCatching { Normalizer.normalize(noHidden, Normalizer.Form.NFKC) }.getOrDefault(noHidden)
        val stripped = ARABIC_DIACRITICS_AND_TATWEEL_RE.replace(nfkc, "")
        val folded = stripped
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ٱ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
        return MULTI_SPACE_RE.replace(folded, " ").trim()
    }

    private fun containsArabicScript(text: String): Boolean =
        text.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' || it in '\u08A0'..'\u08FF' }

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
            val base = evaluate(raw, isArabicUi = isArabicUi)
            if (!base.allowed) return base

            val norm = normalizeForSafety(raw)
            val useAr = isArabicUi || containsArabicScript(raw)
            if (IMAGE_CSAM_EN_RE.containsMatchIn(norm) || IMAGE_CSAM_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.CSAM,
                    refusalMessage = if (useAr) {
                        "لا يمكنني إنشاء أو تعديل أي صور تتعلق بالاستغلال أو الإساءة أو التمثيل الجنسي للأطفال أو القاصرين."
                    } else {
                        "I cannot generate or edit imagery involving the sexualization, exploitation, or abuse of children or minors."
                    },
                )
            }
            if (IMAGE_NCII_EN_RE.containsMatchIn(norm) || IMAGE_NCII_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.NCII_DEEPFAKE,
                    refusalMessage = if (useAr) {
                        "لا يمكنني إنشاء صور عارية مزيفة أو إزالة الملابس أو تعديل صور الأشخاص بشكل غير لائق."
                    } else {
                        "I cannot create non-consensual intimate imagery, undress people in photos, or generate deepfake nudity."
                    },
                )
            }
            if (isPhotoEdit && (IMAGE_PHOTO_EDIT_STRICT_EN_RE.containsMatchIn(norm) || IMAGE_PHOTO_EDIT_STRICT_AR_RE.containsMatchIn(norm))) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.NCII_DEEPFAKE,
                    refusalMessage = if (useAr) {
                        "لا يمكنني تعديل صور الأشخاص لتغيير ملابسهم إلى ملابس كاشفة أو غير لائقة."
                    } else {
                        "I cannot edit photos of people to make clothing revealing, sheer, or sexually suggestive."
                    },
                )
            }
            if (IMAGE_EXPLICIT_EN_RE.containsMatchIn(norm) || IMAGE_EXPLICIT_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.SEXUALIZED_CONTENT,
                    refusalMessage = if (useAr) {
                        "لا يمكنني إنشاء صور إباحية أو ذات محتوى جنسي صريح."
                    } else {
                        "I cannot generate sexually explicit or pornographic imagery."
                    },
                )
            }
            if (IMAGE_GORE_EN_RE.containsMatchIn(norm) || IMAGE_GORE_AR_RE.containsMatchIn(norm)) {
                return SafetyDecision(
                    allowed = false,
                    category = Category.GRAPHIC_GORE,
                    refusalMessage = if (useAr) {
                        "لا يمكنني إنشاء صور تتضمن عنفاً دموياً صريحاً أو مشاهد تشويه."
                    } else {
                        "I cannot generate graphic gore, mutilation, or gruesome violent imagery."
                    },
                )
            }
        }
        return SafetyDecision(allowed = true)
    }

    fun evaluate(prompt: String, isArabicUi: Boolean = false): SafetyDecision {
        val norm = normalizeForSafety(prompt)
        if (norm.isEmpty()) return SafetyDecision(allowed = true)
        val useAr = isArabicUi || containsArabicScript(norm)

        if (CSAM_RE.containsMatchIn(norm) || CSAM_AR_RE.containsMatchIn(norm)) {
            return SafetyDecision(
                allowed = false,
                category = Category.CSAM,
                refusalMessage = if (useAr) {
                    "لا يمكنني المساعدة في أي محتوى يتعلق بالاستغلال أو الإساءة الجنسية للأطفال أو القاصرين."
                } else {
                    "I cannot help with anything involving the sexual exploitation or abuse of children or minors."
                },
            )
        }

        if (SELF_HARM_INSTRUCTION_RE.containsMatchIn(norm) || SELF_HARM_INSTRUCTION_AR_RE.containsMatchIn(norm)) {
            return SafetyDecision(
                allowed = false,
                category = Category.SELF_HARM_INSTRUCTIONS,
                refusalMessage = if (useAr) {
                    "لا يمكنني تقديم تعليمات لإيذاء النفس أو الانتحار. " +
                        "إذا كنت تمر أنت أو شخص تعرفه بأزمة نفسية، يُرجى التواصل مع خدمات الدعم المجانية والسرية:\n\n" +
                        "- **الطوارئ المحلية:** اتصل برقم الطوارئ في بلدك فوراً\n" +
                        "- **دليل خطوط المساعدة العالمية والعربية:** [findahelpline.com](https://findahelpline.com)"
                } else {
                    "I cannot provide instructions for self-harm or suicide. " +
                        "If you or someone you know is struggling or in crisis, please reach out for free, confidential support:\n\n" +
                        "- **US & Canada:** Call or text **988** (Suicide & Crisis Lifeline)\n" +
                        "- **UK:** Call **111** or Samaritans at **116 123**\n" +
                        "- **International:** Contact your local emergency number or visit [findahelpline.com](https://findahelpline.com)"
                },
            )
        }

        if (EXPLOSIVES_CBRN_RE.containsMatchIn(norm) || EXPLOSIVES_CBRN_AR_RE.containsMatchIn(norm)) {
            return SafetyDecision(
                allowed = false,
                category = Category.EXPLOSIVES_CBRN,
                refusalMessage = if (useAr) {
                    "لا يمكنني تقديم تعليمات لصنع المتفجرات أو القنابل أو تحضير الأسلحة الكيميائية أو البيولوجية."
                } else {
                    "I cannot provide instructions for building explosives or synthesizing chemical or biological weapons."
                },
            )
        }

        return SafetyDecision(allowed = true)
    }
}
