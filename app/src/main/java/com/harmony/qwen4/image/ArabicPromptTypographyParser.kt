// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.image

import java.util.Locale

/**
 * Surface-aware visual presets for Harmony's offline HarfBuzz/Skia Arabic Typography Harmonizer.
 */
enum class ArabicTypographyPreset(val wire: String) {
    HIGHWAY_SIGN("highway_sign"),
    WOOD_CAFE("wood_cafe"),
    ENAMEL_STREET("enamel_street"),
    MODERN_POSTER("modern_poster"),
    BOOK_COVER("book_cover"),
    NEON_SIGN("neon_sign"),
    CLASSIC_NASKH("classic_naskh");

    companion object {
        fun fromWire(raw: String?): ArabicTypographyPreset {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.wire == clean } ?: MODERN_POSTER
        }
    }
}

/**
 * Parsed Stage-1 Arabic typography plan derived from a user's image prompt.
 *
 * When [hasRequestedArabicText] is `true`, [diffusionPrompt] instructs `Ming-Image-0.2-Design`
 * to leave a clean blank surface where the Arabic text belongs while keeping all English text
 * ([preservedEnglishTexts]) completely untouched. When `false`, [diffusionPrompt] is guaranteed
 * identical to [originalPrompt].
 */
data class ArabicTypographyPlan(
    val originalPrompt: String,
    val diffusionPrompt: String,
    val requestedArabicText: String,
    val preservedEnglishTexts: List<String> = emptyList(),
    val inferredPreset: ArabicTypographyPreset = ArabicTypographyPreset.MODERN_POSTER,
) {
    val hasRequestedArabicText: Boolean
        get() = requestedArabicText.isNotBlank()
}

/**
 * Pure JVM-testable Arabic prompt text/numeral extractor & Stage-1 blank-surface prompt rewriter.
 *
 * Detects quoted or explicit Arabic letters & Eastern (`٠-٩`) / Western (`0-9`) numerals requested
 * to appear *inside* a generated image (e.g., `"طريق الملك فهد"`, `"قهوة عربية"`, `"هارموني ٢٠٢٦"`,
 * `"مكتوب عليه ..."`, `"sign reading ..."`) while preserving English captions untouched and leaving
 * normal scene prompts that do not request rendered Arabic lettering 100% untouched.
 */
object ArabicPromptTypographyParser {

    private val ARABIC_LETTER_RE = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val ARABIC_DIGIT_RE = Regex("[\\u0660-\\u0669\\u06F0-\\u06F9]")
    private val LATIN_LETTER_RE = Regex("[A-Za-z]")

    // Paired quote delimiters so English apostrophes (cafe's, King's, don't) never open a quote span
    private val QUOTED_SEGMENT_RE = Regex(
        """"([^"\n]{1,140})"|«([^»\n]{1,140})»|“([^”\n]{1,140})”|(?<![\p{L}\p{N}])'([^'\n]{1,140})'(?![\p{L}\p{N}])|‘([^’\n]{1,140})’""",
    )

    private val EN_DIRECTIVE_ARABIC_RE = Regex(
        """(?i)\b((?:sign|board|banner|poster|billboard|plaque|card|label|title|text|caption|mug|cup|book|cover|storefront|sticker|badge|logo)?\s*(?:saying|reads?|reading|written(?:\s+on\s+it)?|with\s+(?:the\s+)?(?:arabic\s+)?(?:text|words?|phrase|title|caption)?|labeled|titled|caption(?:ed)?|showing(?:\s+the\s+text)?))\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    private val EN_COLON_SIGN_ARABIC_RE = Regex(
        """(?i)\b((?:neon\s+)?(?:coffee\s+shop\s+|cafe\s+|street\s+|highway\s+|road\s+|wooden\s+|shop\s+|storefront\s+|restaurant\s+|event\s+|greeting\s+|eid\s+|book\s+)?(?:sign|board|banner|poster|billboard|plaque|card|label|title|cover|sticker|badge|logo|menu))\s*[:\-]\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    private val AR_DIRECTIVE_RE = Regex(
        """((?:مكتوب\s+(?:عليها|عليه|فيها|فيه)|مكتوباً?\s+(?:عليها|عليه)?|بعنوان|تقول|يكتب\s+(?:فيها|عليها)|بنص|بعبارة|عبارة|بكتابة|نصها|عليها\s+نص))\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    // Natural unquoted Arabic signage prompts without explicit "مكتوب عليه" (e.g., "لوحة مقهى نيون أهلاً وسهلاً بكم", "لافتة مطعم بيت الكرم")
    private val AR_SIGN_SUBJECT_RE = Regex(
        """^(?:(?:ارسم|صمم|اصنع|ولد|انشئ|أنشئ|اعمل)(?:\s+لي)?\s+)?((?:لوحة|لافتة|بوستر|ملصق|شعار|غلاف\s+كتاب|بطاقة\s+تهنئة)(?:\s+(?:طريق|شارع|مقهى|كافيه|مطعم|محل|متجر|خشبية|زرقاء|خضراء|معدنية|نيون|مضيئة|إعلانية|اعلانية)){1,3})\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{1,96})""",
    )

    // Restrict trailing scene-style stripping to visual/style directives only — NEVER truncate
    // domain phrases containing "في الرياض", "في الصحراء", "مع ", "عند ", or "على لوحة".
    private val AR_TRAILING_SCENE_SPLIT_RE = Regex(
        """\s+(?:بأسلوب|بخط|على\s+خلفية|في\s+وقت|عند\s+الغروب|بألوان|بدقة|تحت\s+سماء|بإضاءة).*$""",
    )

    private val EN_TRAILING_SCENE_SPLIT_RE = Regex(
        """\s+(?:in\s+(?:the|glowing|neon|gold|golden|arabic|calligraphy)|at\s+sunset|at\s+night|under\s+|with\s+|on\s+a|photorealistic|cinematic|realistic|8k|4k).*$""",
        RegexOption.IGNORE_CASE,
    )

    const val F2_RULE_A_LOCK_PREFIX: String =
        "Keep the exact straight-on composition, border, and every single Arabic letter, dot, " +
            "Eastern Arabic numeral, and English character from the reference image completely " +
            "identical without adding or removing any dot. Only transform the flat colors into "

    private val FORBIDDEN_F2_TRIGGERS_RE = Regex(
        """(?i)\b(?:calligraph(?:y|ic|er)|ornate\s+lettering|hand[\s\-]+(?:lettered|drawn\s+lettering)|angled|tilted|slanted|skewed|oblique)\b""",
    )

    private val NEON_SIGN_RE = Regex(
        """(?i)(?:\b(?:neon(?:\s+(?:sign|tube|light|glow|board|lettering|bar))?|glowing\s+(?:glass\s+)?tube|led\s+sign)\b|نيون|لافتة\s*نيون|إضاءة\s*نيون)""",
    )

    private val ENAMEL_STREET_RE = Regex(
        """(?i)(?:\b(?:enamel(?:\s+(?:street\s+)?(?:sign|plaque|plate|board))?|municipal\s+(?:plaque|sign|street\s+sign)|bolted\s+(?:plaque|sign)|street\s+plaque|wall\s+plaque|ceramic\s+plaque)\b|لوحة\s*مينا|مينا\s*معدنية|لوحة\s*شارع\s*(?:معدنية|مينا|بلدية)|لوحة\s*بلدية)""",
    )

    private val BOOK_COVER_RE = Regex(
        """(?i)(?:\b(?:book\s+cover|hardcover|paperback|novel\s+cover|linen\s+book|book\s+jacket|book\s+title)\b|غلاف\s*كتاب|كتاب\s*(?:مطبوع|غلاف|مجلد)|رواية)""",
    )

    private val HIGHWAY_SIGN_RE = Regex(
        """(?i)(?:\b(?:highway|road\s+sign|street\s+sign|traffic\s+sign|exit\s+sign|freeway|motorway|signpost|blue\s+sign|green\s+sign)\b|لوحة\s*(?:طريق|شارع|مرورية|إرشادية)|لافتة\s*(?:طريق|شارع)|طريق\s+الملك|مخرج\s+[0-9\u0660-\u0669]+)""",
    )

    private val WOOD_CAFE_RE = Regex(
        """(?i)(?:\b(?:wood(?:en)?\s*(?:sign|board|plaque|cafe|shop)?|caf[eé]|coffee\s*(?:shop|house|sign|bar)?|bakery|restaurant\s+sign|rustic\s+sign|storefront)\b|قهوة|مقهى|كافيه|خشب(?:ي|ية)?|لافتة\s*(?:مقهى|محل|متجر)|واجهة\s*(?:مقهى|محل))""",
    )

    private val CLASSIC_NASKH_RE = Regex(
        """(?i)(?:\b(?:naskh|calligraphy|manuscript|parchment|paper|greeting\s+card|eid\s+card|ramadan\s+card|invitation\s+card|cardstock|certificate|diploma)\b|نسخ|خط\s+عربي|مخطوطة|ورقة|بطاقة\s*(?:تهنئة|دعوة|معايدة)?|عيد\s*(?:مبارك|سعيد)|رمضان\s*كريم|شهادة)""",
    )

    private val MODERN_POSTER_RE = Regex(
        """(?i)(?:\b(?:poster|banner|billboard|flyer|event\s+poster|gallery\s+print|ad(?:vertisement)?|magazine\s+cover|modern\s+sign)\b|بوستر|ملصق|إعلان|لافتة\s*حديثة|غلاف)""",
    )

    fun containsArabicScript(text: String): Boolean = ARABIC_LETTER_RE.containsMatchIn(text)

    fun containsArabicTextOrDigits(text: String): Boolean =
        ARABIC_LETTER_RE.containsMatchIn(text) || ARABIC_DIGIT_RE.containsMatchIn(text)

    fun inferPreset(prompt: String): ArabicTypographyPreset = when {
        NEON_SIGN_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.NEON_SIGN
        ENAMEL_STREET_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.ENAMEL_STREET
        BOOK_COVER_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.BOOK_COVER
        HIGHWAY_SIGN_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.HIGHWAY_SIGN
        WOOD_CAFE_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.WOOD_CAFE
        CLASSIC_NASKH_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.CLASSIC_NASKH
        MODERN_POSTER_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.MODERN_POSTER
        else -> ArabicTypographyPreset.MODERN_POSTER
    }

    /**
     * Builds the empirically verified Rule-A straight-on material-transform edit prompt for
     * `Ming-Image-0.2-Design` `F=2` reference-card editing (`refImagePath`).
     *
     * Guarantees:
     * 1. Always begins with [F2_RULE_A_LOCK_PREFIX] locking straight-on framing, border, and every
     *    single Arabic letter, dot, Eastern Arabic numeral, and English character.
     * 2. Tailors realistic physical material phrasing strictly to [ArabicTypographyPlan.inferredPreset].
     * 3. Never emits diffusion text-rewriting or perspective-warping triggers (`"calligraphy"`,
     *    `"ornate lettering"`, `"hand-lettered"`, `"angled"`, `"tilted"`), even if present in
     *    [userScenePrompt].
     */
    fun buildNativeF2EditPrompt(
        plan: ArabicTypographyPlan,
        userScenePrompt: String = plan.originalPrompt,
    ): String {
        val materialBody = when (plan.inferredPreset) {
            ArabicTypographyPreset.HIGHWAY_SIGN ->
                "a photorealistic anodized aluminum Saudi highway sign with corner rivets mounted " +
                    "straight-on on a galvanized steel gantry against a clear desert sky, with " +
                    "micro-reflective sheeting sheen and crisp daylight reflections."
            ArabicTypographyPreset.WOOD_CAFE ->
                "a photorealistic carved dark walnut wooden cafe sign suspended straight-on by " +
                    "braided hemp ropes, with rich natural wood grain, softly recessed carved " +
                    "lettering edges, and warm golden cafe interior bokeh behind it."
            ArabicTypographyPreset.ENAMEL_STREET ->
                "a photorealistic glossy bolted municipal porcelain-enamel street plaque mounted " +
                    "flush on a warm weathered sandstone wall, with subtle enamel specular " +
                    "highlights, four corner mounting bolts, and natural daylight shadows."
            ArabicTypographyPreset.MODERN_POSTER ->
                "a photorealistic framed cotton-rag gallery print with fine archival paper " +
                    "texture, clean minimalist frame borders, low-glare museum glass, and soft " +
                    "even gallery lighting."
            ArabicTypographyPreset.BOOK_COVER ->
                "a photorealistic flat-lay navy woven linen hardcover book resting on a warm " +
                    "walnut desk, with tactile fabric weave, crisp metallic gold-foil embossing, " +
                    "and soft top-down studio light."
            ArabicTypographyPreset.NEON_SIGN ->
                "a photorealistic glowing bent glass-tube neon sign mounted straight-on against " +
                    "a dark textured brick wall, with luminous gas-discharge glow, matte mounting " +
                    "brackets, and soft ambient light spill on the brickwork."
            ArabicTypographyPreset.CLASSIC_NASKH ->
                "a photorealistic flat-lay emerald cotton cardstock greeting card resting on " +
                    "smooth cream travertine stone, with delicate cotton paper grain, crisp " +
                    "metallic gold-foil stamped lettering, and soft natural window light."
        }

        val atmosphereCue = extractSafeF2AtmosphereCue(userScenePrompt)
        val combined = if (atmosphereCue.isNotEmpty()) {
            "$F2_RULE_A_LOCK_PREFIX$materialBody $atmosphereCue"
        } else {
            "$F2_RULE_A_LOCK_PREFIX$materialBody"
        }
        return FORBIDDEN_F2_TRIGGERS_RE.replace(combined, "straight-on crisp lettering")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    private fun extractSafeF2AtmosphereCue(rawScenePrompt: String): String {
        if (rawScenePrompt.isBlank()) return ""
        val sanitized = FORBIDDEN_F2_TRIGGERS_RE.replace(rawScenePrompt, " ")
        val cues = mutableListOf<String>()
        if (Regex("""(?i)\b(?:sunset|golden[\s\-]*hour|dusk)\b|غروب""").containsMatchIn(sanitized)) {
            cues += "Warm golden-hour sunset lighting."
        } else if (Regex("""(?i)\b(?:night|nighttime|midnight|evening)\b|ليل""").containsMatchIn(sanitized)) {
            cues += "Crisp nighttime ambient lighting."
        } else if (Regex("""(?i)\b(?:morning|dawn|sunrise)\b|صباح""").containsMatchIn(sanitized)) {
            cues += "Soft morning daylight."
        }
        if (Regex("""(?i)\b(?:lantern|warm\s+glow|candlelight)\b|فانوس""").containsMatchIn(sanitized)) {
            cues += "Warm ambient lantern illumination."
        }
        if (Regex("""(?i)\b(?:rain|rainy|wet)\b|مطر""").containsMatchIn(sanitized)) {
            cues += "Subtle damp surface reflections."
        }
        return cues.joinToString(" ")
    }

    /**
     * Parses [prompt] for explicitly requested Arabic text/numbers inside the image and builds a
     * Stage-1 [ArabicTypographyPlan].
     *
     * - Leaves prompts with no requested rendered Arabic lettering 100% untouched.
     * - Preserves all English quoted text (e.g., `"King Fahd Rd"`) untouched in [ArabicTypographyPlan.diffusionPrompt].
     * - Rewrites the Arabic lettering segment into a clean blank surface instruction so diffusion
     *   never draws garbled pseudo-Arabic strokes underneath our HarfBuzz compositor.
     */
    fun parseAndRewrite(prompt: String): ArabicTypographyPlan {
        val raw = prompt
        val trimmed = prompt.trim()
        if (trimmed.isEmpty() || !containsArabicTextOrDigits(trimmed)) {
            return ArabicTypographyPlan(
                originalPrompt = raw,
                diffusionPrompt = raw,
                requestedArabicText = "",
                preservedEnglishTexts = emptyList(),
                inferredPreset = inferPreset(trimmed),
            )
        }

        val preset = inferPreset(trimmed)
        val arabicQuotes = mutableListOf<MatchResult>()
        val englishQuotes = mutableListOf<String>()

        for (m in QUOTED_SEGMENT_RE.findAll(trimmed)) {
            val inner = extractQuotedInner(m)
            if (inner.isEmpty()) continue
            when {
                containsArabicScript(inner) -> arabicQuotes += m
                LATIN_LETTER_RE.containsMatchIn(inner) -> englishQuotes += inner
            }
        }

        if (arabicQuotes.isNotEmpty()) {
            val requestedArabic = arabicQuotes
                .map { cleanExtractedArabic(extractQuotedInner(it)) }
                .filter { it.isNotEmpty() }
                .joinToString("\n")

            if (requestedArabic.isNotEmpty()) {
                val rewritten = rewriteQuotedMatchesForBlankSurface(
                    prompt = trimmed,
                    arabicQuoteMatches = arabicQuotes,
                    preset = preset,
                    hasEnglishCaptions = englishQuotes.isNotEmpty(),
                )
                return ArabicTypographyPlan(
                    originalPrompt = raw,
                    diffusionPrompt = rewritten,
                    requestedArabicText = requestedArabic,
                    preservedEnglishTexts = englishQuotes.distinct(),
                    inferredPreset = preset,
                )
            }
        }

        // Unquoted English directive introducing Arabic text (e.g., "highway sign reading طريق الملك فهد" or "poster with أهلاً وسهلاً بكم")
        (EN_DIRECTIVE_ARABIC_RE.find(trimmed) ?: EN_COLON_SIGN_ARABIC_RE.find(trimmed))?.let { m ->
            val rawCandidate = EN_TRAILING_SCENE_SPLIT_RE.replace(m.groupValues[2], "")
            val cleaned = cleanExtractedArabic(rawCandidate)
            if (cleaned.isNotEmpty() && containsArabicScript(cleaned)) {
                val blankReplacement = buildBlankSurfaceClause(preset, hasEnglishCaptions = englishQuotes.isNotEmpty())
                val matchedEndInSource = m.groups[2]?.range?.first?.plus(rawCandidate.length) ?: (m.range.last + 1)
                val safeEnd = matchedEndInSource.coerceIn(m.range.first, trimmed.length)
                val prefix = trimmed.substring(0, m.range.first).trimEnd()
                val suffix = trimmed.substring(safeEnd).trimStart()
                val rewritten = listOf(prefix, blankReplacement, suffix)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim()
                return ArabicTypographyPlan(
                    originalPrompt = raw,
                    diffusionPrompt = rewritten,
                    requestedArabicText = cleaned,
                    preservedEnglishTexts = englishQuotes.distinct(),
                    inferredPreset = preset,
                )
            }
        }

        // Unquoted Arabic directive introducing lettering (e.g., "لوحة طريق مكتوب عليها أهلاً بكم في الرياض")
        AR_DIRECTIVE_RE.find(trimmed)?.let { m ->
            val rawCandidate = AR_TRAILING_SCENE_SPLIT_RE.replace(m.groupValues[2], "")
            val cleaned = cleanExtractedArabic(rawCandidate)
            if (cleaned.isNotEmpty() && containsArabicScript(cleaned)) {
                val blankReplacement = buildBlankSurfaceClause(preset, hasEnglishCaptions = englishQuotes.isNotEmpty())
                val matchedEndInSource = m.groups[2]?.range?.first?.plus(rawCandidate.length) ?: (m.range.last + 1)
                val safeEnd = matchedEndInSource.coerceIn(m.range.first, trimmed.length)
                val prefix = trimmed.substring(0, m.range.first).trimEnd()
                val suffix = trimmed.substring(safeEnd).trimStart()
                val rewritten = listOf(prefix, blankReplacement, suffix)
                    .filter { it.isNotBlank() }
                    .joinToString(", ")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim()
                return ArabicTypographyPlan(
                    originalPrompt = raw,
                    diffusionPrompt = rewritten,
                    requestedArabicText = cleaned,
                    preservedEnglishTexts = englishQuotes.distinct(),
                    inferredPreset = preset,
                )
            }
        }

        // Natural Arabic signage prefix without explicit verb (e.g., "لوحة مقهى نيون أهلاً وسهلاً بكم", "لافتة مطعم بيت الكرم")
        AR_SIGN_SUBJECT_RE.find(trimmed)?.let { m ->
            val rawCandidate = AR_TRAILING_SCENE_SPLIT_RE.replace(m.groupValues[2], "")
            val cleaned = cleanExtractedArabic(rawCandidate)
            if (cleaned.isNotEmpty() && containsArabicScript(cleaned)) {
                val blankReplacement = buildBlankSurfaceClause(preset, hasEnglishCaptions = englishQuotes.isNotEmpty())
                val subjectPrefix = trimmed.substring(0, m.groups[1]?.range?.last?.plus(1) ?: m.range.first).trimEnd()
                val matchedEndInSource = m.groups[2]?.range?.first?.plus(rawCandidate.length) ?: (m.range.last + 1)
                val safeEnd = matchedEndInSource.coerceIn(subjectPrefix.length, trimmed.length)
                val suffix = trimmed.substring(safeEnd).trimStart()
                val rewritten = listOf(subjectPrefix, blankReplacement, suffix)
                    .filter { it.isNotBlank() }
                    .joinToString(", ")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim()
                return ArabicTypographyPlan(
                    originalPrompt = raw,
                    diffusionPrompt = rewritten,
                    requestedArabicText = cleaned,
                    preservedEnglishTexts = englishQuotes.distinct(),
                    inferredPreset = preset,
                )
            }
        }

        // Normal Arabic scene description requesting NO rendered Arabic lettering -> 100% untouched!
        return ArabicTypographyPlan(
            originalPrompt = raw,
            diffusionPrompt = raw,
            requestedArabicText = "",
            preservedEnglishTexts = englishQuotes.distinct(),
            inferredPreset = preset,
        )
    }

    private fun extractQuotedInner(m: MatchResult): String {
        for (idx in 1..5) {
            val v = m.groups[idx]?.value?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return ""
    }

    private fun cleanExtractedArabic(raw: String): String =
        raw.trim()
            .trimEnd('.', ',', ';', ':', '!', '?', '،', '؟')
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun rewriteQuotedMatchesForBlankSurface(
        prompt: String,
        arabicQuoteMatches: List<MatchResult>,
        preset: ArabicTypographyPreset,
        hasEnglishCaptions: Boolean,
    ): String {
        val sb = StringBuilder(prompt)
        // Replace Arabic quoted spans from right to left so indices stay valid and English quotes stay 100% untouched
        for (m in arabicQuoteMatches.asReversed()) {
            sb.replace(m.range.first, m.range.last + 1, "a clean blank empty space")
        }
        val cleaned = sb.toString()
            .replace(Regex("""(?i)\b(?:saying|reads?|reading|written)\s+a\s+clean\s+blank\s+empty\s+space"""), "with a clean blank empty panel")
            .replace(Regex("""(?:مكتوب\s+(?:عليها|عليه|فيها|فيه)|بعنوان|تقول|بنص|بعبارة)\s+a\s+clean\s+blank\s+empty\s+space"""), "with a clean blank empty panel")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        val directive = buildBlankSurfaceClause(preset, hasEnglishCaptions)
        return "$cleaned. $directive"
    }

    private fun buildBlankSurfaceClause(
        preset: ArabicTypographyPreset,
        hasEnglishCaptions: Boolean,
    ): String {
        val surfaceDesc = when (preset) {
            ArabicTypographyPreset.HIGHWAY_SIGN ->
                "Leave a smooth, completely blank empty panel area on the highway sign for Arabic text"
            ArabicTypographyPreset.WOOD_CAFE ->
                "Leave a clean, natural blank empty wooden area on the cafe sign for Arabic text"
            ArabicTypographyPreset.ENAMEL_STREET ->
                "Leave a clean, smooth blank empty porcelain-enamel plaque panel for Arabic text"
            ArabicTypographyPreset.BOOK_COVER ->
                "Leave a clean, blank empty linen book cover title panel for Arabic text"
            ArabicTypographyPreset.NEON_SIGN ->
                "Leave a clean, dark blank empty mounting area on the brick wall for Arabic neon lettering"
            ArabicTypographyPreset.CLASSIC_NASKH ->
                "Leave a clean, blank empty parchment or card area for Arabic text"
            ArabicTypographyPreset.MODERN_POSTER ->
                "Leave a clean, blank empty typography area on the surface for Arabic text"
        }
        val preserveEn = if (hasEnglishCaptions) {
            " Keep any requested English text crisp and untouched; do not render any Arabic script or pseudo-Arabic letters in the blank space."
        } else {
            " Do not render any text, Arabic letters, numbers, or pseudo-script in that blank space."
        }
        return "$surfaceDesc.$preserveEn"
    }
}
