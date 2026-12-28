// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import org.json.JSONObject

/**
 * Zero-stall bilingual EN + Arabic (MSA & Gulf/Saudi) memory extractor and
 * optional Tier-2 idle micro-reflection coordinator.
 *
 * Safety-first design:
 *  - Hard-blocks auto-saving passwords, API keys/tokens, credit cards, national IDs/IBANs,
 *    medical/health details, political views, and religious beliefs in BOTH Tier 1 & Tier 2.
 *  - Tier 1 executes in `< 1 ms` CPU with zero LLM latency on explicit saves, rules,
 *    post-reply corrections, and explicit forgets.
 *  - Tier 2 runs strictly when idle (thermal < MODERATE, battery >= 20% or charging,
 *    `>= 3`-turn cooldown, cheap pre-filter) and parses strict JSON `ADD | UPDATE | DELETE | NOOP`.
 */
object MemoryExtractor {

    sealed class Tier1Action {
        data class Save(
            val category: MemoryCategory,
            val content: String,
            val pinCandidate: Boolean,
            val confidence: Double,
        ) : Tier1Action()

        data class Forget(
            val query: String,
        ) : Tier1Action()
    }

    enum class Tier2OpKind {
        ADD,
        UPDATE,
        DELETE,
        NOOP;

        companion object {
            fun fromWire(raw: String): Tier2OpKind =
                entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: NOOP
        }
    }

    data class Tier2MemoryOp(
        val op: Tier2OpKind,
        val targetId: String = "",
        val category: MemoryCategory = MemoryCategory.FACT,
        val content: String = "",
        val confidence: Double = 0.80,
    )

    // --- Hard Sensitive-Topic & Secret Blocklist (EN + Arabic) ---

    private val SECRET_KEY_RE = Regex(
        "(?:\\b(?:sk-proj-[A-Za-z0-9_\\-]{12,}|sk-[A-Za-z0-9_\\-]{12,}|hf_[A-Za-z0-9]{12,}|ghp_[A-Za-z0-9]{12,}|gho_[A-Za-z0-9]{12,}|github_pat_[A-Za-z0-9_]{20,}|hrm_[A-Za-z0-9_\\-]{12,}|hmcp_[A-Za-z0-9_\\-]{12,}|tvly-[A-Za-z0-9_\\-]{10,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_\\-]{20,}|xox[baprs]-[0-9A-Za-z\\-]{10,}|eyJ[A-Za-z0-9_\\-]{15,}\\.[A-Za-z0-9_\\-]{10,})|-----BEGIN\\s+(?:RSA\\s+|EC\\s+|OPENSSH\\s+)?PRIVATE\\s+KEY-----)",
    )
    private val IBAN_OR_SSN_RE = Regex(
        "(?:\\b[A-Z]{2}\\d{2}[A-Z0-9]{12,30}\\b|\\b\\d{3}-\\d{2}-\\d{4}\\b)",
    )
    private val CARD_CANDIDATE_RE = Regex("\\b(?:\\d[ -]?){13,19}\\b")
    private val SENSITIVE_KEYWORDS_EN = Regex(
        "\\b(?:password|passcode|pin\\s*code|secret\\s*key|api\\s*key|access\\s*token|bearer\\s*token|cvv|cvc|credit\\s*card|debit\\s*card|bank\\s*account|iban|social\\s*security|ssn|passport\\s*number|national\\s*id|diagnosed\\s+with|my\\s+diagnosis|my\\s+medication|prescription|insulin|chemotherapy|antidepressant|diabetes|hypertension|cancer|depression|bipolar|schizophrenia|therapy\\s+session|voted\\s+for|political\\s+party|democrat|republican|liberal|conservative|election\\s+vote|my\\s+religion|i\\s+am\\s+(?:muslim|christian|jewish|hindu|buddhist|atheist|catholic|sunni|shia))\\b",
        RegexOption.IGNORE_CASE,
    )
    private val SENSITIVE_KEYWORDS_AR = Regex(
        "(?:كلمه المرور|كلمه السر|الرمز السري|مفتاح api|توكن|بطاقه ائتمان|بطاقه صراف|رقم البطاقه|الايبان|ايبان|حسابي البنكي|رقم الهويه|هويتي الوطنيه|رقم الاقامه|جواز السفر|تشخيصي الطبي|اعاني من مرض|دوائي|دوايي|وصفه طبيه|السكري|ضغط الدم|سرطان|اكتئاب|علاج نفسي|حزبي السياسي|اصوت ل|انتخابات|ديانتي|مذهبي|طائفتي|طايفتي|انا مسلم|انا مسيحي|انا يهودي|انا ملحد)",
    )

    private fun passesLuhnCheck(digits: String): Boolean {
        if (digits.length !in 13..19 || !digits.all { it in '0'..'9' }) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }

    private fun containsPaymentCardNumber(text: String): Boolean {
        for (m in CARD_CANDIDATE_RE.findAll(text)) {
            val digits = m.value.filter { it in '0'..'9' }
            if (digits.length !in 13..19) continue
            // Exclude ISBN-13 (978/979) and Unix ms timestamps (starting with 1)
            if (digits.startsWith("978") || digits.startsWith("979")) continue
            val validIin = when (digits[0]) {
                '3' -> digits.length in 14..15
                '4' -> digits.length in setOf(13, 16, 19)
                '5', '6' -> digits.length in 16..19
                '2' -> digits.length == 16 && digits.take(4).toIntOrNull() in 2221..2720
                else -> false
            }
            if (validIin && passesLuhnCheck(digits)) return true
        }
        return false
    }

    fun containsSensitiveOrSecretContent(rawText: String): Boolean {
        if (rawText.isBlank()) return false
        if (SECRET_KEY_RE.containsMatchIn(rawText)) return true
        val normDigits = ArabicTextNormalizer.normalize(rawText)
        if (IBAN_OR_SSN_RE.containsMatchIn(rawText) || IBAN_OR_SSN_RE.containsMatchIn(normDigits.uppercase())) {
            return true
        }
        if (containsPaymentCardNumber(rawText) || containsPaymentCardNumber(normDigits)) {
            return true
        }
        if (SENSITIVE_KEYWORDS_EN.containsMatchIn(rawText)) return true
        if (SENSITIVE_KEYWORDS_AR.containsMatchIn(normDigits)) return true
        return false
    }

    // --- Tier 1 Instant Bilingual EN + Arabic (MSA & Gulf/Saudi) Patterns ---

    private val FORGET_PATTERNS: List<Regex> = listOf(
        Regex("^(?:please\\s+)?(?:forget\\s+(?:that|about)|delete\\s+from\\s+memory|remove\\s+from\\s+memory|stop\\s+remembering)\\s*[:\\-،,]?\\s*(.+)$", RegexOption.IGNORE_CASE),
        Regex("^(?:لو سمحت\\s+|من فضلك\\s+)?(?:انس|انسي|احذف من الذاكره|امسح من الذاكره|لا تتذكر)\\s+(?:ان\\s+|عن\\s+)?(.+)$"),
    )

    private val CORRECTION_PATTERNS: List<Regex> = listOf(
        Regex("^(?:no[,!.]?\\s+)?(?:stop\\s+doing|please\\s+stop|i\\s+told\\s+you\\s+not\\s+to|don't\\s+ever|do\\s+not\\s+ever|never\\s+again)\\s+(.+)$", RegexOption.IGNORE_CASE),
        Regex("^(?:no[,!]?\\s+)(?:don't|do\\s+not)\\s+(.+)$", RegexOption.IGNORE_CASE),
        Regex("^(?:لا[,،!.]?\\s+)?(?:قلت لك لا|قلت لك|بطل|وقف تسوي|توقف عن|لا عاد)\\s+(.+)$"),
    )

    private val RULE_PATTERNS: List<Regex> = listOf(
        Regex("^(?:from\\s+now\\s+on[,:\\-]?\\s+)?(?:please\\s+)?(?:make\\s+sure\\s+you\\s+)?(always\\s+.+|never\\s+.+)$", RegexOption.IGNORE_CASE),
        Regex(
            "^(?:من الان[,،:\\-]?\\s+|من اليوم[,،:\\-]?\\s+)?(" +
                "(?:دايما|دائما)\\s+.+|" +
                "ابدا لا\\s+.+|" +
                "لا تستخدم\\s+.+|" +
                "انا\\s+افضل\\s+.+|" +
                "افضل\\s+(?:ان|اني|انك|استخدام|الرد|الردود|الاجابه|الاجابات|الشرح|الكتابه|التحدث|الاسلوب|اللغه|التعامل)\\s+.+" +
                ")$",
        ),
    )

    private val EXPLICIT_FORM2_PREFER_AR_RE = Regex(
        "^(?:من\\s+الآن[,،:\\-]?\\s+|من\\s+اليوم[,،:\\-]?\\s+)?([أا]ُ?فَ?ض\\u0651[َِ]?ل\\s+.+)$",
    )

    private val INTERROGATIVE_START_RE = Regex(
        "^(?:ما\\s|ماهو\\s|ما\\s+هو\\s|ما\\s+هي\\s|ماهي\\s|ايش\\s|وش\\s|كيف\\s|لماذا\\s|هل\\s|اين\\s|وين\\s|متى\\s|من\\s+هو\\s|كم\\s|اي\\s|what\\s|which\\s|who\\s|where\\s|when\\s|why\\s|how\\s|can\\s+you\\s+recommend\\s)",
        RegexOption.IGNORE_CASE,
    )

    private fun isLikelyQuestion(rawTrimmed: String, normalized: String): Boolean {
        if (rawTrimmed.endsWith("?") || rawTrimmed.endsWith("؟")) return true
        return INTERROGATIVE_START_RE.containsMatchIn(normalized)
    }

    private val SAVE_PATTERNS: List<Regex> = listOf(
        Regex("^(?:please\\s+)?(?:remember\\s+that|remember\\s+this|keep\\s+in\\s+mind\\s+that|save\\s+to\\s+memory|from\\s+now\\s+on)\\s*[:\\-،,]?\\s*(.+)$", RegexOption.IGNORE_CASE),
        Regex("^(?:please\\s+)?remember\\s+(i\\s+.+|my\\s+.+)$", RegexOption.IGNORE_CASE),
        Regex("^(?:لو سمحت\\s+|من فضلك\\s+)?(?:تذكر ان|تذكر|احفظ ان|احفظ في الذاكره|لا تنس|لا تنسي|خلك فاكر|من الان)\\s*[:\\-،,]?\\s*(.+)$"),
    )

    /**
     * Runs deterministic `< 1 ms` bilingual extraction on one user prompt.
     * Never writes sensitive/secret data; returns empty list for ordinary questions.
     */
    fun extractTier1(
        rawUserPrompt: String,
        previousAssistantExisted: Boolean = false,
    ): List<Tier1Action> {
        val trimmed = rawUserPrompt.trim()
        if (trimmed.length < 6) return emptyList()
        val norm = ArabicTextNormalizer.normalize(trimmed)

        // 1. Explicit forget (allowed even if referencing something to delete!)
        for (re in FORGET_PATTERNS) {
            val m = re.find(trimmed) ?: re.find(norm)
            if (m != null) {
                val target = cleanCandidate(extractOriginalBody(trimmed, m.groupValues[1]))
                if (target.length >= 2) {
                    return listOf(Tier1Action.Forget(target))
                }
            }
        }

        // Hard safety block before any save/rule/correction extraction
        if (containsSensitiveOrSecretContent(trimmed)) return emptyList()

        // 2. Post-reply correction -> CORRECTION (auto-pin candidate)
        if (previousAssistantExisted) {
            for (re in CORRECTION_PATTERNS) {
                val m = re.find(trimmed) ?: re.find(norm)
                if (m != null) {
                    val body = cleanCandidate(extractOriginalBody(trimmed, m.groupValues[1]))
                    if (body.length >= 6) {
                        val content = if (body.lowercase().startsWith("do not") ||
                            body.lowercase().startsWith("don't") ||
                            body.lowercase().startsWith("stop") ||
                            body.startsWith("لا ") ||
                            body.startsWith("توقف")
                        ) {
                            body
                        } else {
                            // Keep full imperative phrasing so the rule is crystal clear
                            cleanCandidate(trimmed)
                        }
                        if (!containsSensitiveOrSecretContent(content)) {
                            return listOf(
                                Tier1Action.Save(
                                    category = MemoryCategory.CORRECTION,
                                    content = content,
                                    pinCandidate = true,
                                    confidence = 0.95,
                                ),
                            )
                        }
                    }
                }
            }
        }

        // Do not auto-save standing rules or preferences from questions (e.g., "أفضل لغة برمجة...؟" #208)
        if (isLikelyQuestion(trimmed, norm)) return emptyList()

        // 3. Explicit standing rule -> RULE (auto-pin candidate)
        for (re in RULE_PATTERNS) {
            val m = re.find(trimmed) ?: re.find(norm)
            if (m != null) {
                val matched = cleanCandidate(extractOriginalBody(trimmed, m.groupValues[1]))
                if (matched.length >= 8 && !containsSensitiveOrSecretContent(matched)) {
                    val isPref = norm.startsWith("افضل ") || norm.startsWith("انا افضل ") || norm.contains(" افضل ")
                    return listOf(
                        Tier1Action.Save(
                            category = if (isPref) MemoryCategory.PREFERENCE else MemoryCategory.RULE,
                            content = matched,
                            pinCandidate = !isPref,
                            confidence = 0.92,
                        ),
                    )
                }
            }
        }
        // Explicit diacritized Form-II verb "أفضّل ..." ("I prefer", distinct from elative "أفضل" "best")
        EXPLICIT_FORM2_PREFER_AR_RE.find(trimmed)?.let { m ->
            val matched = cleanCandidate(m.groupValues[1])
            if (matched.length >= 8 && !containsSensitiveOrSecretContent(matched)) {
                return listOf(
                    Tier1Action.Save(
                        category = MemoryCategory.PREFERENCE,
                        content = matched,
                        pinCandidate = false,
                        confidence = 0.92,
                    ),
                )
            }
        }

        // 4. Explicit save -> PREFERENCE or FACT
        for (re in SAVE_PATTERNS) {
            val m = re.find(trimmed) ?: re.find(norm)
            if (m != null) {
                val body = cleanCandidate(extractOriginalBody(trimmed, m.groupValues[1]))
                if (body.length >= 6 && !containsSensitiveOrSecretContent(body)) {
                    val bNorm = ArabicTextNormalizer.normalize(body)
                    val category = when {
                        bNorm.contains("always") || bNorm.contains("never") ||
                            bNorm.contains("دايما") || bNorm.contains("دائما") || bNorm.contains("ابدا") || bNorm.contains("لا تستخدم") ->
                            MemoryCategory.RULE
                        bNorm.contains("prefer") || bNorm.contains("like") || bNorm.contains("concise") ||
                            bNorm.contains("افضل") || bNorm.contains("احب") || bNorm.contains("مختصر") ->
                            MemoryCategory.PREFERENCE
                        else -> MemoryCategory.FACT
                    }
                    return listOf(
                        Tier1Action.Save(
                            category = category,
                            content = body,
                            pinCandidate = category == MemoryCategory.RULE,
                            confidence = 0.90,
                        ),
                    )
                }
            }
        }

        return emptyList()
    }

    // --- Tier 2 Optional Idle Micro-Reflection Pre-Filter, Gating & JSON Parser ---

    private val TIER2_PREFILTER_EN = Regex(
        "\\b(?:i\\s+prefer|i\\s+like|i\\s+work\\s+as|i\\s+am\\s+a|i'm\\s+a|my\\s+name\\s+is|my\\s+project|my\\s+stack|call\\s+me|reply\\s+in|respond\\s+in|use\\s+sar|use\\s+metric|too\\s+long|too\\s+verbose|shorter\\s+please|more\\s+concise|don't\\s+use|stop\\s+using)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val TIER2_PREFILTER_AR = Regex(
        "(?:انا اعمل|انا مهندس|انا مطور|انا طالب|اسمي |مشروعي|نادني|احب ان|افضل ان|رد علي ب|اجب باللغه|طويل جدا|اختصر اكثر|لا تستخدم|استخدم الريال)",
    )

    fun passesTier2PreFilter(rawUserPrompt: String): Boolean {
        val trimmed = rawUserPrompt.trim()
        if (trimmed.length < 10) return false
        if (containsSensitiveOrSecretContent(trimmed)) return false
        if (TIER2_PREFILTER_EN.containsMatchIn(trimmed)) return true
        val norm = ArabicTextNormalizer.normalize(trimmed)
        return TIER2_PREFILTER_AR.containsMatchIn(norm)
    }

    const val TIER2_MIN_TURN_COOLDOWN = 3
    const val TIER2_MIN_BATTERY_PCT = 20
    const val TIER2_THERMAL_MODERATE = 2 // PowerManager.THERMAL_STATUS_MODERATE

    fun shouldRunTier2Reflection(
        memoryEnabled: Boolean,
        memoryAutoLearn: Boolean,
        isIncognito: Boolean,
        engineRunning: Boolean,
        modelLoaded: Boolean,
        isGenerating: Boolean,
        thermalStatus: Int,
        batteryPct: Int,
        isCharging: Boolean,
        turnsSinceLastReflection: Int,
        latestUserPrompt: String,
    ): Boolean {
        if (!memoryEnabled || !memoryAutoLearn || isIncognito) return false
        if (!engineRunning || !modelLoaded || isGenerating) return false
        if (thermalStatus >= TIER2_THERMAL_MODERATE) return false
        if (!isCharging && batteryPct in 0 until TIER2_MIN_BATTERY_PCT) return false
        if (turnsSinceLastReflection < TIER2_MIN_TURN_COOLDOWN) return false
        return passesTier2PreFilter(latestUserPrompt)
    }

    fun buildTier2ReflectionPrompt(
        recentUserTurns: List<String>,
        topSimilarMemories: List<MemoryItem>,
    ): String = buildString {
        appendLine("Extract durable user preferences, standing rules, workflow facts, or corrections from the recent user turns.")
        appendLine("NEVER save passwords, API keys, card/ID numbers, medical/health details, politics, religion, or temporary trivia.")
        appendLine("Return ONLY a strict JSON object: {\"ops\":[{\"op\":\"ADD|UPDATE|DELETE|NOOP\",\"target_id\":\"\",\"category\":\"RULE|PREFERENCE|FACT|CORRECTION\",\"content\":\"...\",\"confidence\":0.85}]}")
        appendLine("If nothing durable should be saved or updated, return {\"ops\":[{\"op\":\"NOOP\"}]}.")
        if (topSimilarMemories.isNotEmpty()) {
            appendLine()
            appendLine("Existing similar memories:")
            for (m in topSimilarMemories.take(5)) {
                appendLine("- id=${m.id} [${m.category.wire}] ${m.content}")
            }
        }
        appendLine()
        appendLine("Recent user turns:")
        for (u in recentUserTurns.takeLast(2)) {
            appendLine("- ${u.replace('\n', ' ').trim().take(280)}")
        }
    }

    /**
     * Parses strict JSON `ADD | UPDATE | DELETE | NOOP` reflection operations while enforcing
     * the sensitive-topic/secret hard block on every candidate operation.
     */
    fun parseTier2ReflectionOps(rawModelOutput: String): List<Tier2MemoryOp> {
        val stripped = rawModelOutput
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("```(?:json)?", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        val jsonStr = stripped.substring(start, end + 1)

        return runCatching {
            val root = JSONObject(jsonStr)
            val arr = root.optJSONArray("ops") ?: return emptyList()
            val out = ArrayList<Tier2MemoryOp>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val op = Tier2OpKind.fromWire(o.optString("op", "NOOP"))
                if (op == Tier2OpKind.NOOP) continue
                val targetId = o.optString("target_id", "").trim()
                val category = MemoryCategory.fromWire(o.optString("category", "FACT"))
                val content = cleanCandidate(o.optString("content", ""))
                val confidence = o.optDouble("confidence", 0.80).coerceIn(0.0, 1.0)
                if (op == Tier2OpKind.DELETE) {
                    if (targetId.isNotEmpty()) {
                        out += Tier2MemoryOp(op = op, targetId = targetId, category = category, confidence = confidence)
                    }
                    continue
                }
                if (content.length < 6 || containsSensitiveOrSecretContent(content)) continue
                out += Tier2MemoryOp(
                    op = op,
                    targetId = targetId,
                    category = category,
                    content = content,
                    confidence = confidence,
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun extractOriginalBody(original: String, matchedGroup: String): String {
        val cleanGroup = matchedGroup.trim()
        // If matchedGroup came from original text directly, use it; otherwise strip prefix words cleanly from original
        if (original.contains(cleanGroup, ignoreCase = true)) {
            val idx = original.indexOf(cleanGroup, ignoreCase = true)
            return original.substring(idx)
        }
        // Fallback: preserve original Arabic diacritics/casing after the trigger prefix when possible
        val origWords = original.trim().split(Regex("\\s+"))
        val grpWords = cleanGroup.split(Regex("\\s+"))
        return if (grpWords.size in 1..origWords.size) {
            origWords.takeLast(grpWords.size).joinToString(" ")
        } else {
            cleanGroup
        }
    }

    private fun cleanCandidate(raw: String): String = raw
        .replace(Regex("\\s+"), " ")
        .trim()
        .trimEnd('.', '!', '?', '؟', '،', ',')
        .take(MemoryRepository.MAX_MEMORY_CONTENT_CHARS)
}
