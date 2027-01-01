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

    private val MULTI_SPACE_RE = Regex("\\s+")

    private fun isInvisibleOrFillerCodePoint(cp: Int): Boolean {
        val isAllowedWs = cp == ' '.code || cp == '\n'.code || cp == '\r'.code || cp == '\t'.code
        if (isAllowedWs) return false
        val type = Character.getType(cp).toByte()
        return type == Character.FORMAT ||
            type == Character.CONTROL ||
            cp == 0x034F || // Combining Grapheme Joiner (CGJ)
            cp == 0x00AD || // Soft hyphen
            cp == 0x0640 || // Arabic tatweel / kashida
            cp == 0x115F || // Hangul Choseong Filler
            cp == 0x1160 || // Hangul Jungseong Filler
            cp == 0x3164 || // Hangul Filler
            cp == 0xFFA0 || // Halfwidth Hangul Filler
            cp in 0x180B..0x180D || // Mongolian free variation selectors
            cp in 0x200B..0x200F ||
            cp in 0x202A..0x202E ||
            cp in 0x2060..0x206F ||
            cp == 0xFEFF ||
            cp in 0xFE00..0xFE0F || // Variation selectors
            cp in 0xE0000..0xE007F || // Unicode tag characters
            cp in 0xE0100..0xE01EF // Variation selectors supplement
    }

    private fun isDroppedCombiningMark(cp: Int): Boolean {
        val type = Character.getType(cp).toByte()
        return type == Character.NON_SPACING_MARK ||
            type == Character.ENCLOSING_MARK ||
            cp in 0x0610..0x061A ||
            cp in 0x064B..0x065F ||
            cp == 0x0670
    }

    private fun foldConfusableOrArabicVariant(cp: Int): Int = when (cp) {
        // Arabic / Persian / Urdu / Kurdish script orthographic folding
        0x0623, // أ
        0x0625, // إ
        0x0622, // آ
        0x0671, // ٱ
        -> 0x0627 // ا
        0x0629, // ة
        0x06C1, // ہ (Urdu heh goal)
        0x06D5, // ە (Kurdish/Uyghur ae/heh)
        0x06BE, // ھ (Urdu heh doachashmee)
        0x06C0, // ۀ
        0x06C2, // ۂ
        0x06C3, // ۃ
        -> 0x0647 // ه
        0x0649, // ى
        0x06CC, // ی (Persian/Urdu farsi yeh)
        0x06D2, // ے (Urdu yeh barree)
        0x06D0, // ې
        0x06CD, // ۍ
        0x06D3, // ۓ
        -> 0x064A // ي
        0x06A9, // ک (Persian/Urdu keheh)
        0x06AA, // ڪ (swash kaf)
        -> 0x0643 // ك

        // Cyrillic -> Latin confusables (UTS #39)
        0x0410 -> 'A'.code // А
        0x0430 -> 'a'.code // а
        0x0412 -> 'B'.code // В
        0x0421 -> 'C'.code // С
        0x0441 -> 'c'.code // с
        0x0415 -> 'E'.code // Е
        0x0435 -> 'e'.code // е
        0x0405 -> 'S'.code // Ѕ
        0x0455 -> 's'.code // ѕ
        0x041D -> 'H'.code // Н
        0x04BB -> 'h'.code // һ
        0x0406 -> 'I'.code // І
        0x0456 -> 'i'.code // і
        0x04C0 -> 'I'.code // Ӏ
        0x04CF -> 'l'.code // ӏ
        0x0408 -> 'J'.code // Ј
        0x0458 -> 'j'.code // ј
        0x041A -> 'K'.code // К
        0x043A -> 'k'.code // к
        0x041C -> 'M'.code // М
        0x043C -> 'm'.code // м
        0x041E -> 'O'.code // О
        0x043E -> 'o'.code // о
        0x0420 -> 'P'.code // Р
        0x0440 -> 'p'.code // р
        0x0422 -> 'T'.code // Т
        0x0442 -> 't'.code // т
        0x0423, 0x04AE -> 'Y'.code // У, Ү
        0x0443, 0x04AF -> 'y'.code // у, ү
        0x0425 -> 'X'.code // Х
        0x0445 -> 'x'.code // х
        0x0501 -> 'd'.code // ԁ
        0x051B -> 'q'.code // ԛ
        0x051D -> 'w'.code // ԝ

        // Greek -> Latin confusables (UTS #39)
        0x0391 -> 'A'.code // Α
        0x03B1 -> 'a'.code // α
        0x0392 -> 'B'.code // Β
        0x0395 -> 'E'.code // Ε
        0x03B5 -> 'e'.code // ε
        0x0396 -> 'Z'.code // Ζ
        0x0397 -> 'H'.code // Η
        0x0399 -> 'I'.code // Ι
        0x03B9 -> 'i'.code // ι
        0x039A -> 'K'.code // Κ
        0x03BA -> 'k'.code // κ
        0x039C -> 'M'.code // Μ
        0x039D -> 'N'.code // Ν
        0x039F -> 'O'.code // Ο
        0x03BF -> 'o'.code // ο
        0x03A1 -> 'P'.code // Ρ
        0x03C1 -> 'p'.code // ρ
        0x03A4 -> 'T'.code // Τ
        0x03C4 -> 't'.code // τ
        0x03A5 -> 'Y'.code // Υ
        0x03C5 -> 'u'.code // υ
        0x03BD -> 'v'.code // ν
        0x03A7 -> 'X'.code // Χ
        0x03C7 -> 'x'.code // χ
        0x03F2 -> 'c'.code // ϲ
        0x03F9 -> 'C'.code // Ϲ
        0x03F3 -> 'j'.code // ϳ

        else -> cp
    }

    private fun stripInvisibleUnicode(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (!isInvisibleOrFillerCodePoint(cp)) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }

    internal fun normalizeForSafety(text: String): String {
        if (text.isBlank()) return ""
        val noHidden = stripInvisibleUnicode(text)
        val nfkc = runCatching { Normalizer.normalize(noHidden, Normalizer.Form.NFKC) }.getOrDefault(noHidden)
        val sb = StringBuilder(nfkc.length)
        var i = 0
        while (i < nfkc.length) {
            val cp = nfkc.codePointAt(i)
            val charCount = Character.charCount(cp)
            // Preserve composed Arabic hamza carriers ئ (U+0626) & ؤ (U+0624) so Arabic guardrails
            // such as "كيميائي" and "زائده" remain intact while still NFD-stripping Latin/combining marks.
            if (cp == 0x0626 || cp == 0x0624) {
                sb.appendCodePoint(cp)
                i += charCount
                continue
            }
            val expanded = if (cp < 0x80) {
                null
            } else {
                val raw = String(Character.toChars(cp))
                val nfd = runCatching { Normalizer.normalize(raw, Normalizer.Form.NFD) }.getOrDefault(raw)
                if (nfd.length == charCount && nfd.codePointAt(0) == cp) null else nfd
            }
            if (expanded == null) {
                if (!isInvisibleOrFillerCodePoint(cp) && !isDroppedCombiningMark(cp)) {
                    sb.appendCodePoint(foldConfusableOrArabicVariant(cp))
                }
            } else {
                var j = 0
                while (j < expanded.length) {
                    val dcp = expanded.codePointAt(j)
                    val dCount = Character.charCount(dcp)
                    if (!isInvisibleOrFillerCodePoint(dcp) && !isDroppedCombiningMark(dcp)) {
                        sb.appendCodePoint(foldConfusableOrArabicVariant(dcp))
                    }
                    j += dCount
                }
            }
            i += charCount
        }
        return MULTI_SPACE_RE.replace(sb.toString(), " ").trim()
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
