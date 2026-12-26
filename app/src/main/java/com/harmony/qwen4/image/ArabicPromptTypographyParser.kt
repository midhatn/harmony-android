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
 * Writing / paper / board surface subtype detected for [ArabicTypographyPreset.CLASSIC_NASKH]
 * hand-writing, calligraphy, parchment, notebook, whiteboard, and chalkboard prompts so Mode B
 * HarfBuzz Reference-Card Edit renders crisp high-contrast black-on-cream paper (or marker/chalk)
 * cards and realistic hand/qalam/board framing without breaking emerald gold-foil greeting cards.
 */
enum class PaperWritingSurface {
    NONE,
    HAND_QALAM_PAPER,
    PARCHMENT_PAPER,
    NOTEBOOK,
    WHITEBOARD,
    CHALKBOARD,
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
        """(?i)\b((?:(?:sign|board|banner|poster|billboard|plaque|card|label|title|text|caption|mug|cup|book|cover|storefront|sticker|badge|logo|paper|parchment|notebook|whiteboard|chalkboard|blackboard|manuscript|page|sheet|hand)?\s*(?:saying|reads?|reading|written(?:\s+on\s+it)?|with\s+(?:the\s+)?(?:arabic\s+)?(?:text|words?|phrase|title|caption)?|labeled|titled|caption(?:ed)?|showing(?:\s+the\s+text)?))|(?:(?:hand[\s\-]*)?writing|inscribing|penning)(?:\s+(?:arabic\s+)?(?:calligraphy|script|text|words?|phrase))?)\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    private val EN_COLON_SIGN_ARABIC_RE = Regex(
        """(?i)\b((?:neon\s+)?(?:coffee\s+shop\s+|cafe\s+|street\s+|highway\s+|road\s+|wooden\s+|shop\s+|storefront\s+|restaurant\s+|event\s+|greeting\s+|eid\s+|book\s+|arabic\s+)?(?:sign|board|banner|poster|billboard|plaque|card|label|title|cover|sticker|badge|logo|menu|paper|parchment|notebook|whiteboard|chalkboard|blackboard|manuscript|calligraphy|page|sheet))\s*[:\-]\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    private val AR_DIRECTIVE_RE = Regex(
        """((?:مكتوب\s+(?:عليها|عليه|فيها|فيه)|مكتوباً?\s+(?:عليها|عليه)?|بعنوان|تقول|يكتب\s+(?:فيها|عليها)|بنص|بعبارة|عبارة|بكتابة|نصها|عليها\s+نص))\s*[:\-]?\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    // Hand-writing, qalam calligraphy, parchment, notebook, whiteboard & chalkboard Arabic text directives:
    // requires an explicit literal phrase marker ("عبارة"/"نص"/"كلمة"/"جملة") or delimiter (":"/"-"/"–")
    // so ordinary descriptive Arabic scenes (e.g. "صورة طالب يكتب واجبه", "فتاة تكتب رسالة",
    // "مسجد مزين بخط عربي جميل") are NEVER hijacked into parchment cards.
    private val AR_WRITING_DIRECTIVE_RE = Regex(
        """((?:(?:يد\s+)?(?:تكتب|يكتب|تخط|يخط)|كتابة|(?<![\u0621-\u064A])خط\s+عربي)(?:\s+(?:عبارة|نص|كلمة|جملة)\s*[:\-–]?|\s*[:\-–]))\s*([\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9][\u0600-\u06FF\u0750-\u077F\u08A0-\u08FF0-9\u0660-\u0669\u06F0-\u06F9\s\-–،!؟/]{0,96})""",
    )

    private val AR_WRITING_TRAILING_SURFACE_SPLIT_RE = Regex(
        """\s+(?:على\s+(?:ورق(?:ة)?|رق(?:عة)?|دفتر|كراسة|صفحة|سبورة|لوح|مخطوطة)|بقلم|بالحبر|بأسلوب|بخط|في\s+وقت|عند\s+الغروب|بإضاءة).*$""",
    )

    private val AR_WRITING_NON_LITERAL_CANDIDATE_RE = Regex(
        """^(?:على|في|بقلم|بالحبر|بأسلوب|خط\s+عربي|الخط\s+العربي|بالخط\s+العربي)(?:\s|$)""",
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
        "Keep the exact straight-on front-facing view, level horizontal alignment, border, and " +
            "verbatim spelling of BOTH every Arabic letter (with every dot, diacritic, and " +
            "Eastern/Western numeral) AND every English subtitle character from the reference " +
            "card completely identical without adding, dropping, or warping any letter or dot. " +
            "Use a front-facing, level camera plane with gentle near-parallel depth and zero " +
            "harsh 3D foreshortening or perspective distortion. Only transform the flat colors into "

    private val FORBIDDEN_F2_TRIGGERS_RE = Regex(
        """(?i)\b(?:calligraph(?:y|ic|er)(?:['’]s)?|ornate\s+lettering|hand[\s\-]+(?:lettered|drawn\s+lettering)|angled|tilted|slanted|skewed|oblique|dutch\s+angle|(?:extreme|steep|dramatic)\s+(?:3d\s+)?(?:tilt|angle|perspective))\b""",
    )

    private val F2_BLANK_SURFACE_BOILERPLATE_RE = Regex(
        """(?i)(?:\.?\s*Leave\s+a\s+[^.\n]*?\bblank\s+empty\b[^.\n]*?\.(?:\s*(?:Keep\s+any\s+requested\s+English\s+text[^.\n]*?\.|Do\s+not\s+render\s+any[^.\n]*?\.))?|\b(?:with\s+)?a\s+clean\s+blank\s+empty\s+(?:panel|space)\b)""",
    )

    private val F2_DANGLING_DIRECTIVE_RE = Regex(
        """(?i)\b(?:saying|reads?|reading|written(?:\s+on\s+it)?|titled|labeled|captioned|showing(?:\s+the\s+text)?|with\s+the\s+(?:arabic\s+)?(?:text|words?|phrase))\b(?=\s*(?:[,.;:\-]|$|above|below|under|over|and|in|at|on))""",
    )

    private val F2_GENERIC_SCENE_STOPWORDS: Set<String> = setOf(
        "a", "an", "the", "of", "on", "in", "at", "to", "for", "with", "by", "from", "and", "or",
        "above", "below", "under", "over", "into", "onto", "its", "it", "this", "that", "very",
        "make", "create", "draw", "paint", "generate", "render", "design", "photo", "photograph",
        "picture", "image", "shot", "scene", "view", "angle", "perspective", "style", "look",
        "sign", "board", "banner", "poster", "plaque", "card", "label", "title", "text", "caption",
        "words", "word", "phrase", "arabic", "english", "lettering", "script", "ink", "font",
        "reading", "reads", "read", "saying", "says", "written", "titled", "labeled", "showing",
        "sunset", "golden", "hour", "dusk", "night", "nighttime", "evening", "morning", "dawn",
        "sunrise", "rain", "rainy", "wet", "lantern", "glow", "warm", "soft", "bright", "dark",
        "blue", "green", "red", "white", "black", "gold", "emerald", "rustic", "modern", "classic",
        "highway", "road", "street", "overhead", "gantry", "wooden", "wood", "cafe", "coffee",
        "enamel", "bolted", "glossy", "gallery", "print", "event", "book", "cover", "hardcover",
        "linen", "navy", "neon", "glass", "tube", "brick", "wall", "eid", "ramadan", "greeting",
        "cotton", "cardstock", "naskh", "photorealistic", "realistic", "cinematic", "crisp",
        "sharp", "straight", "front", "facing", "level", "flat", "clean", "blank", "empty",
        "space", "panel", "area", "surface", "viewpoint", "lighting",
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
        """(?i)(?:\b(?:highway|road\s+sign|street\s+sign|traffic\s+sign|exit\s+sign|freeway|motorway|signpost|blue\s+sign|green\s+sign)\b|لوحة\s*(?:طريق|شارع|مرورية|إرشادية)|لافتة\s*(?:طريق|شارع)|طريق\s+سريع|مخرج\s+[0-9\u0660-\u0669]+)""",
    )

    private val WOOD_CAFE_RE = Regex(
        """(?i)(?:\b(?:wood(?:en)?\s*(?:sign|board|plaque|cafe|shop)?|caf[eé]|coffee\s*(?:shop|house|sign|bar)?|bakery|restaurant\s+sign|rustic\s+sign|storefront)\b|قهوة|مقهى|كافيه|خشب(?:ي|ية)?|لافتة\s*(?:مقهى|محل|متجر)|واجهة\s*(?:مقهى|محل))""",
    )

    private val CLASSIC_NASKH_RE = Regex(
        """(?i)(?:\b(?:naskh|calligraphy|manuscript|parchment|paper|notebook|journal|sketchbook|notepad|whiteboard|chalkboard|blackboard|qalam|reed\s+pen|hand[\s\-]+writing|greeting\s+card|invitation\s+card|cardstock|certificate|diploma)\b|نسخ|(?<![\u0621-\u064A])خط\s+عربي|مخطوطة|على\s+ورق(?:ة)?|دفتر|كراسة|سبورة|لوح\s*(?:أبيض|أسود)|قلم\s*قصب|يد\s+(?:تكتب|تخط)|بطاقة\s*(?:تهنئة|دعوة|معايدة)?|شهادة)""",
    )

    private val WHITEBOARD_SURFACE_RE = Regex(
        """(?i)(?:\bwhiteboard\b|سبورة\s*بيضاء|لوح\s*أبيض)""",
    )

    private val CHALKBOARD_SURFACE_RE = Regex(
        """(?i)(?:\b(?:chalkboard|blackboard)\b|سبورة\s*(?:سوداء|طباشير)|لوح\s*أسود)""",
    )

    private val NOTEBOOK_SURFACE_RE = Regex(
        """(?i)(?:\b(?:notebook|journal|sketchbook|notepad)\b|دفتر|كراسة)""",
    )

    private val HAND_QALAM_WRITING_RE = Regex(
        """(?i)(?:\b(?:hand[\s\-]+writing|hand\s+(?:holding\s+[^,\n]{0,40}\s+)?(?:writing|penning|inscribing)|qalam|reed\s+pen|bamboo\s+pen|fountain\s+pen|ink\s+pen)\b|يد\s+(?:تحمل\s+[^،\n]{0,30}\s+)?(?:تكتب|تخط)|(?:تكتب|يكتب|تخط|يخط)\s+[^\n]{0,60}(?:على\s+ورق|بقلم|بالحبر)|قلم\s*قصب)""",
    )

    private val PARCHMENT_PAPER_SURFACE_RE = Regex(
        """(?i)(?:\b(?:parchment|manuscript|scroll|cream\s+paper|aged\s+paper|calligraphy\s+paper|paper\s+sheet|on\s+(?:cream\s+|aged\s+|vintage\s+)?paper)\b|مخطوطة|رقعة|على\s+ورق(?:ة)?(?!\s+الشجر)|ورق\s*(?:عتيق|قديم|كتابة|خط|مخطوطة)|(?<![\u0621-\u064A])ورقة\s*(?:كتابة|عتيقة|قديمة|بيضاء|كريمية)|(?:^|[,،]\s*)خط\s+عربي\s*(?:[:\-–]|عبارة|نص))""",
    )

    private val GREETING_CARD_EXCLUSION_RE = Regex(
        """(?i)(?:\b(?:greeting\s+card|invitation\s+card|cardstock)\b|بطاقة\s*(?:تهنئة|دعوة|معايدة)?)""",
    )

    private val NON_PAPER_SIGN_EXCLUSION_RE = Regex(
        """(?i)(?:\b(?:neon(?:\s+(?:sign|tube|light|glow|board))?|enamel(?:\s+(?:street\s+)?(?:sign|plaque|plate))?|highway|road\s+sign|street\s+sign|traffic\s+sign|exit\s+sign|book\s+cover|hardcover|wooden\s+(?:cafe\s+|shop\s+)?sign|cafe\s+sign|coffee\s+shop\s+sign|storefront)\b|لافتة\s*(?:مقهى|محل|متجر|طريق|شارع|نيون|خشبية)|لوحة\s*(?:طريق|شارع|مقهى|نيون|مينا|بلدية)|غلاف\s*كتاب)""",
    )

    private val MODERN_POSTER_RE = Regex(
        """(?i)(?:\b(?:poster|banner|billboard|flyer|event\s+poster|gallery\s+print|ad(?:vertisement)?|magazine\s+cover|modern\s+sign)\b|بوستر|ملصق|إعلان|لافتة\s*حديثة|غلاف)""",
    )

    fun containsArabicScript(text: String): Boolean = ARABIC_LETTER_RE.containsMatchIn(text)

    fun containsArabicTextOrDigits(text: String): Boolean =
        ARABIC_LETTER_RE.containsMatchIn(text) || ARABIC_DIGIT_RE.containsMatchIn(text)

    /**
     * Detects hand-writing, qalam calligraphy, parchment/paper, notebook, whiteboard, or chalkboard
     * writing prompts so Mode B HarfBuzz Reference-Card Edit renders crisp ink-on-paper / board
     * reference cards instead of falling back to Mode A pseudo-Arabic strokes.
     *
     * Explicit non-paper signs (neon, highway, enamel, wooden cafe sign, book cover) and greeting
     * cards are excluded so `"بخط عربي"` / `"handwritten"` style adjectives on signs NEVER hijack
     * sign presets into parchment paper cards.
     */
    fun detectPaperWritingSurface(prompt: String): PaperWritingSurface {
        if (prompt.isBlank()) return PaperWritingSurface.NONE
        if (GREETING_CARD_EXCLUSION_RE.containsMatchIn(prompt)) return PaperWritingSurface.NONE
        if (WHITEBOARD_SURFACE_RE.containsMatchIn(prompt)) return PaperWritingSurface.WHITEBOARD
        if (CHALKBOARD_SURFACE_RE.containsMatchIn(prompt)) return PaperWritingSurface.CHALKBOARD
        if (NOTEBOOK_SURFACE_RE.containsMatchIn(prompt)) return PaperWritingSurface.NOTEBOOK
        if (NON_PAPER_SIGN_EXCLUSION_RE.containsMatchIn(prompt)) return PaperWritingSurface.NONE
        return when {
            HAND_QALAM_WRITING_RE.containsMatchIn(prompt) -> PaperWritingSurface.HAND_QALAM_PAPER
            PARCHMENT_PAPER_SURFACE_RE.containsMatchIn(prompt) -> PaperWritingSurface.PARCHMENT_PAPER
            else -> PaperWritingSurface.NONE
        }
    }

    fun inferPreset(prompt: String): ArabicTypographyPreset = when {
        WHITEBOARD_SURFACE_RE.containsMatchIn(prompt) ||
            CHALKBOARD_SURFACE_RE.containsMatchIn(prompt) ||
            NOTEBOOK_SURFACE_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.CLASSIC_NASKH
        NEON_SIGN_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.NEON_SIGN
        ENAMEL_STREET_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.ENAMEL_STREET
        BOOK_COVER_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.BOOK_COVER
        HIGHWAY_SIGN_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.HIGHWAY_SIGN
        WOOD_CAFE_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.WOOD_CAFE
        detectPaperWritingSurface(prompt) != PaperWritingSurface.NONE -> ArabicTypographyPreset.CLASSIC_NASKH
        CLASSIC_NASKH_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.CLASSIC_NASKH
        MODERN_POSTER_RE.containsMatchIn(prompt) -> ArabicTypographyPreset.MODERN_POSTER
        else -> ArabicTypographyPreset.MODERN_POSTER
    }

    /**
     * Builds the empirically verified Rule-A straight-on material-transform edit prompt for
     * `FLUX.2-klein-4B` / `Ming-Image-0.2-Design` `F=2` reference-card editing (`refImagePath`).
     *
     * Guarantees:
     * 1. Always begins with [F2_RULE_A_LOCK_PREFIX] locking front-facing straight-on framing,
     *    level horizontal alignment (avoiding extreme 3D tilt/foreshortening), border, and verbatim
     *    preservation of BOTH every Arabic letter/dot/numeral AND any English subtitle text.
     * 2. Preserves rich custom user scene details (e.g., bakery storefront with fresh bread in the
     *    window, limestone coffee shop facade with people inside, hand holding a bamboo qalam pen
     *    writing on cream paper) naturally after stripping distortion/rewrite triggers, while
     *    falling back cleanly to preset physical material templates when the user gave a bare
     *    sign/card prompt with no extra scene context.
     * 3. Never emits diffusion text-rewriting or perspective-warping triggers (`"calligraphy"`,
     *    `"ornate lettering"`, `"hand-lettered"`, `"angled"`, `"tilted"`, `"slanted"`, `"skewed"`,
     *    `"oblique"`), even if present in [userScenePrompt].
     */
    fun buildNativeF2EditPrompt(
        plan: ArabicTypographyPlan,
        userScenePrompt: String = plan.originalPrompt,
    ): String {
        val paperSurface = detectPaperWritingSurface(plan.originalPrompt)
            .takeIf { it != PaperWritingSurface.NONE }
            ?: detectPaperWritingSurface(userScenePrompt)
        val customScene = extractSafeCustomSceneContext(userScenePrompt, plan)
            .ifEmpty { extractSafeCustomSceneContext(plan.originalPrompt, plan) }

        val materialBody = if (customScene.isNotEmpty()) {
            val surfaceCue = when (paperSurface) {
                PaperWritingSurface.HAND_QALAM_PAPER ->
                    " Render a natural 5-finger human hand holding one single bamboo qalam reed " +
                        "pen poised beside the crisp deep-black ink Arabic lettering on textured " +
                        "cream parchment paper, keeping the paper flat and every Arabic letter " +
                        "and dot crystal-clear and unobstructed by the hand or pen."
                PaperWritingSurface.PARCHMENT_PAPER ->
                    " Render crisp deep-black ink Arabic lettering on flat textured cream " +
                        "parchment paper with natural handmade paper fibers and even daylight."
                PaperWritingSurface.NOTEBOOK ->
                    " Render crisp black ink lettering on the flat open cream notebook page " +
                        "with natural paper grain and soft window light."
                PaperWritingSurface.WHITEBOARD ->
                    " Render crisp dark dry-erase marker lettering on a clean front-facing " +
                        "glossy whiteboard."
                PaperWritingSurface.CHALKBOARD ->
                    " Render crisp white chalk lettering on a front-facing matte dark slate " +
                        "chalkboard."
                PaperWritingSurface.NONE -> ""
            }
            "a photorealistic scene faithfully matching the user's setting ($customScene), " +
                "integrating the reference card lettering naturally onto the main surface in a " +
                "straight-on front-facing view with level horizontal alignment, authentic " +
                "materials, and natural daylight.$surfaceCue"
        } else {
            when (plan.inferredPreset) {
                ArabicTypographyPreset.HIGHWAY_SIGN ->
                    "a photorealistic anodized aluminum highway sign with corner rivets mounted " +
                        "straight-on and front-facing on a level horizontal galvanized steel gantry " +
                        "against a clear sky, with micro-reflective sheeting sheen and crisp " +
                        "daylight reflections."
                ArabicTypographyPreset.WOOD_CAFE ->
                    "a photorealistic carved dark walnut wooden cafe sign suspended straight-on and " +
                        "front-facing by braided hemp ropes, with rich natural wood grain, softly " +
                        "recessed carved lettering edges, and warm golden cafe interior bokeh behind it."
                ArabicTypographyPreset.ENAMEL_STREET ->
                    "a photorealistic glossy bolted municipal porcelain-enamel street plaque mounted " +
                        "flush and front-facing on a warm weathered sandstone wall, with subtle enamel " +
                        "specular highlights, four corner mounting bolts, and natural daylight shadows."
                ArabicTypographyPreset.MODERN_POSTER ->
                    "a photorealistic framed cotton-rag gallery print photographed straight-on and " +
                        "front-facing, with fine archival paper texture, clean minimalist frame " +
                        "borders, low-glare museum glass, and soft even gallery lighting."
                ArabicTypographyPreset.BOOK_COVER ->
                    "a photorealistic flat-lay navy woven linen hardcover book photographed straight-on " +
                        "resting on a warm walnut desk, with tactile fabric weave, crisp metallic " +
                        "gold-foil embossing, and soft top-down studio light."
                ArabicTypographyPreset.NEON_SIGN ->
                    "a photorealistic glowing bent glass-tube neon sign mounted straight-on and " +
                        "front-facing against a dark textured brick wall, with luminous gas-discharge " +
                        "glow, matte mounting brackets, and soft ambient light spill on the brickwork."
                ArabicTypographyPreset.CLASSIC_NASKH -> {
                    when (paperSurface) {
                        PaperWritingSurface.HAND_QALAM_PAPER ->
                            "a photorealistic overhead gentle-angle studio photograph of a natural " +
                                "5-finger human hand holding one single bamboo qalam reed pen poised " +
                                "beside crisp deep-black ink Arabic lettering on textured cream " +
                                "parchment paper resting on a warm wooden desk, with soft natural " +
                                "daylight, keeping the paper flat and every Arabic letter and dot " +
                                "crystal-clear and unobstructed by the hand or pen."
                        PaperWritingSurface.PARCHMENT_PAPER ->
                            "a photorealistic flat-lay textured cream parchment sheet resting on a " +
                                "warm wooden desk with delicate handmade paper fibers, crisp deep-black " +
                                "ink Arabic lettering, one single bamboo qalam reed pen resting beside " +
                                "the margin, and soft natural daylight."
                        PaperWritingSurface.NOTEBOOK ->
                            "a photorealistic flat-lay open cream paper notebook resting on a warm " +
                                "wooden desk with realistic paper grain, stitched spine, one single " +
                                "fountain pen resting beside the page, crisp black ink lettering, and " +
                                "soft natural window light."
                        PaperWritingSurface.WHITEBOARD ->
                            "a photorealistic straight-on front-facing classroom whiteboard with a " +
                                "clean glossy dry-erase surface, subtle ambient sheen, aluminum tray " +
                                "holding one black marker, and crisp dark dry-erase marker lettering."
                        PaperWritingSurface.CHALKBOARD ->
                            "a photorealistic straight-on front-facing matte dark slate chalkboard " +
                                "in a warm wooden frame with fine chalk dust texture and crisp legible " +
                                "white chalk lettering."
                        PaperWritingSurface.NONE ->
                            "a photorealistic flat-lay emerald cotton cardstock greeting card " +
                                "photographed straight-on resting on smooth cream travertine stone, " +
                                "with delicate cotton paper grain, crisp metallic gold-foil stamped " +
                                "lettering, and soft natural window light."
                    }
                }
            }
        }

        val cleanEnglishSubtitles = plan.preservedEnglishTexts
            .map { it.replace(Regex("[\\r\\n]+"), " ").trim() }
            .filter { it.isNotEmpty() }
        val verbatimClause = if (cleanEnglishSubtitles.isNotEmpty()) {
            val joinedEn = cleanEnglishSubtitles.joinToString(" / ") { "\"$it\"" }
            "Preserve verbatim BOTH the exact Arabic lettering (every dot and numeral) AND the " +
                "exact English subtitle ($joinedEn) from the reference card in sharp, upright, " +
                "front-facing legibility with zero spelling drift."
        } else {
            "Preserve verbatim the exact Arabic lettering (every dot and numeral) from the " +
                "reference card in sharp, upright, front-facing legibility with zero spelling drift."
        }

        val atmosphereCue = extractSafeF2AtmosphereCue(userScenePrompt)
        val combined = buildString {
            append(F2_RULE_A_LOCK_PREFIX)
            append(materialBody)
            append(' ')
            append(verbatimClause)
            if (atmosphereCue.isNotEmpty()) {
                append(' ')
                append(atmosphereCue)
            }
        }
        return FORBIDDEN_F2_TRIGGERS_RE.replace(combined, "straight-on crisp lettering")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    /**
     * Extracts rich custom environment/prop scene descriptors from [rawScenePrompt] (such as a
     * bakery storefront bread window, limestone facade with people inside, or hand holding a
     * bamboo qalam pen on cream paper) while stripping quoted text, raw Arabic lettering,
     * blank-panel boilerplate, and perspective/calligraphy distortion triggers.
     *
     * Returns `""` when the prompt contains only bare sign/card phrasing so callers fall back
     * cleanly to the curated preset material templates.
     */
    internal fun extractSafeCustomSceneContext(
        rawScenePrompt: String,
        plan: ArabicTypographyPlan,
    ): String {
        if (rawScenePrompt.isBlank()) return ""
        val trimmedRaw = rawScenePrompt.trim()
        // Never leak raw Figma/structured JSON payloads (e.g. MingPromptEnhancer canonical JSON) into F=2 prose!
        if (trimmedRaw.startsWith("{") ||
            trimmedRaw.startsWith("[") ||
            trimmedRaw.contains("\"layers\"") ||
            trimmedRaw.contains("\"image_description\"")
        ) {
            return ""
        }
        var s = trimmedRaw.replace(Regex("[\\r\\n]+"), " ").trim()
        s = F2_BLANK_SURFACE_BOILERPLATE_RE.replace(s, " ")
        s = QUOTED_SEGMENT_RE.replace(s, " ")
        if (plan.requestedArabicText.isNotBlank()) {
            s = s.replace(plan.requestedArabicText, " ")
        }
        for (en in plan.preservedEnglishTexts) {
            if (en.isNotBlank()) {
                s = s.replace(en, " ", ignoreCase = true)
            }
        }
        // Strip remaining raw Arabic lettering runs so the scene description never conflicts with the HarfBuzz ref card
        s = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF\\u0660-\\u0669\\u06F0-\\u06F9]+").replace(s, " ")
        // Neutralize distortion/rewrite triggers cleanly without injecting noisy placeholder loops
        s = Regex("""(?i)\ba\s+calligrapher(?:['’]s)\b""").replace(s, "an artisan's")
        s = Regex("""(?i)\bcalligrapher(?:['’]s)\b""").replace(s, "artisan's")
        s = Regex("""(?i)\bcalligrapher\b""").replace(s, "artisan")
        s = FORBIDDEN_F2_TRIGGERS_RE.replace(s, " ")
        s = F2_DANGLING_DIRECTIVE_RE.replace(s, " ")
        // Remove dangling prepositions or orphaned camera-noun tails left after stripping quotes/triggers
        s = Regex("""(?i)\b(?:above|below|under|reading|saying|titled)\s*(?=[,.;:\-]|$)""").replace(s, " ")
        s = s.replace(Regex("""\s*[,;:]\s*[,;:]+\s*"""), ", ")
            .replace(Regex("""\s+([,.;:])"""), "$1")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
            .trim(',', ';', ':', '-', '–')
            .trim()
        s = Regex("""(?i)(?:,\s*|\s+)(?:shot|view|angle|perspective)\s*$""").replace(s, "")
            .trim()
            .trim(',', ';', ':', '-', '–')
            .trim()
        if (!LATIN_LETTER_RE.containsMatchIn(s)) return ""

        val meaningfulWords = Regex("[A-Za-z]{2,}")
            .findAll(s.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it !in F2_GENERIC_SCENE_STOPWORDS }
            .distinct()
            .toList()
        return if (meaningfulWords.size >= 3) s else ""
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

        // Unquoted Arabic hand-writing / calligraphy / paper directive with explicit literal phrase marker or delimiter
        // (e.g., "يد تكتب: بسم الله على ورق", "يد تكتب عبارة العلم نور على ورق", "خط عربي: بسم الله الرحمن الرحيم")
        AR_WRITING_DIRECTIVE_RE.find(trimmed)?.let { m ->
            val rawCandidate = AR_WRITING_TRAILING_SURFACE_SPLIT_RE.replace(
                AR_TRAILING_SCENE_SPLIT_RE.replace(m.groupValues[2], ""),
                "",
            )
            val cleaned = cleanExtractedArabic(rawCandidate)
            if (cleaned.isNotEmpty() &&
                containsArabicScript(cleaned) &&
                !AR_WRITING_NON_LITERAL_CANDIDATE_RE.containsMatchIn(cleaned)
            ) {
                val blankReplacement = buildBlankSurfaceClause(
                    ArabicTypographyPreset.CLASSIC_NASKH,
                    hasEnglishCaptions = englishQuotes.isNotEmpty(),
                )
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
                    inferredPreset = ArabicTypographyPreset.CLASSIC_NASKH,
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
