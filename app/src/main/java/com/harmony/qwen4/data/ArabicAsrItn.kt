// SPDX-License-Identifier: Apache-2.0
//
// Ported from sohaibt/arabic-itn (arabic_itn/__init__.py, commit bd2aed4),
// Copyright (c) 2026 Sohaib Thiab, MIT License.
// See NOTICE for full third-party attribution and license terms.
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import java.util.Locale

/**
 * Single converted inverse-text-normalization span produced by [ArabicAsrItn.normalize].
 *
 * Supported [type] values: `"number"`, `"digits"`, `"phone"`, `"money"`, `"time"`, `"date"`,
 * `"email"`, and `"order_id"`.
 */
@Immutable
data class ArabicItnSpan(
    val type: String,
    val raw: String,
    val value: String,
)

/**
 * Outcome of [ArabicAsrItn.normalize], pairing the rewritten [text] with ordered [spans].
 */
@Immutable
data class ArabicItnResult(
    val text: String,
    val spans: List<ArabicItnSpan>,
)

/**
 * Zero-dependency, `< 0.1 ms`, `0 MB`-RAM pure-Kotlin inverse text normalizer (ITN) for Arabic
 * ASR transcripts, ported from `sohaibt/arabic-itn` (`MIT`) with Harmony's mandatory Sacred Quran
 * & heavy-Tashkeel bypass guard.
 *
 * Covers all 8 spoken span categories:
 * - `number` (cardinals, compounds, spoken decimals, scale halves/quarters, construct hundreds)
 * - `digits` (digit-by-digit runs / OTP codes, preserving idioms like `"ألف مبروك"` & `"واحد صاحبي"`)
 * - `phone` (SA/AE/EG local & landline + Gulf/Jordan international E.164 + double/triple repeats)
 * - `money` (SAR/AED/EGP/USD + subunits + halves/quarters + duals)
 * - `time` (24-hr + period words + MSA ordinals + fractions)
 * - `date` (Gregorian day-first & month-first + Hijri `YYYY-MM-DD AH`)
 * - `email` (Arabic-spelled & Latin tokens + domains)
 * - `order_id` (alphanumeric codes with optional trigger words)
 *
 * **Sacred Quran & Heavy-Tashkeel Guard:** Quranic verses, Surah/Ayah references, Uthmani marks
 * (`U+0670`, `U+0671`, `U+0653`, `U+06D6..U+06ED`, `﴿..﴾`, `U+FDF0..U+FDFD`), and heavy-Tashkeel
 * classical Arabic text are returned 100% verbatim without rewriting.
 */
object ArabicAsrItn {

    const val DEFAULT_COUNTRY: String = "SA"

    private enum class NumKind {
        ZERO,
        UNIT,
        TEN,
        PRE_TEN,
        HPREFIX,
        TEEN,
        TENS,
        HUNDRED,
        BIG,
        PLURAL,
    }

    private data class NumEntry(val value: Long, val kind: NumKind)
    private data class NumMatch(val end: Int, val value: Long?, val digits: String)
    private data class SpanMatch(val end: Int, val type: String, val value: String, val startIdx: Int = -1)
    private data class DecimalMatch(val end: Int, val whole: Long, val frac: String)
    private data class IntMatch(val end: Int, val value: Int)
    private data class StringMatch(val end: Int, val value: String)
    private data class EmailPieceMatch(val end: Int, val text: String, val isWord: Boolean)

    private class Tok(
        var start: Int,
        val end: Int,
        val core: String,
        val post: String,
    ) {
        var key: String = norm(core)
        var conj: Boolean = false
        val digits: String? = if (LITERAL_DIGITS_RE.matches(core)) {
            buildString(core.length) {
                for (ch in core) {
                    if (ch in '0'..'9') append(ch)
                }
            }
        } else {
            null
        }
        val plus: Boolean = core.startsWith("+")
    }

    private const val PUNCT_CHARS: String = ".,!?\u061F\u060C\u061B:;\"'()[]{}\u00AB\u00BB\u2026"
    private const val MAX_EMAIL_CHARS: Int = 254
    private const val MAX_EMAIL_PIECES: Int = 64
    private const val MAX_MATCH_DIGITS: Int = 24
    private val NON_WS_RE = Regex("\\S+")
    private val LITERAL_DIGITS_RE = Regex("^\\+?\\d+(?:-\\d+)*$")
    private val EMAIL_TLD_RE = Regex("^[a-z]{2,6}$")
    private val EMAIL_RE = Regex(
        "^[a-z0-9]([a-z0-9._%+-]*[a-z0-9])?@[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9-]+)*\\.[a-z]{2,6}$",
    )
    private val EMAIL_WORD_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._%+-]*$")

    private val NAT_SA_RE = Regex("^5\\d{8}|1[123467]\\d{7}$")
    private val NAT_AE_RE = Regex("^5\\d{8}|[234679]\\d{7}$")
    private val NAT_EG_RE = Regex("^1[0125]\\d{8}|2\\d{8}|3\\d{7}$")
    private val NAT_8_RE = Regex("^\\d{8}$")
    private val NAT_JO_RE = Regex("^7\\d{8}|[2356]\\d{7}$")

    private val EG_MOB_RE = Regex("^01[0125]\\d{8}$")
    private val EG_CAIRO_RE = Regex("^02\\d{8}$")
    private val EG_ALEX_RE = Regex("^03\\d{7}$")
    private val GULF_MOB_RE = Regex("^05\\d{8}$")
    private val SA_LAND_RE = Regex("^01[123467]\\d{7}$")
    private val AE_LAND_RE = Regex("^0[234679]\\d{7}$")

    private val INTL_CCS: List<String> = listOf("966", "971", "965", "974", "973", "968", "962", "20")
    private val INTL_CC3: Set<String> = setOf("966", "971", "965", "974", "973", "968", "962")
    private val SEQUENTIAL_OTP_RUNS: Set<String> = setOf("0123456789", "123456789")

    // Sacred Quran / classical citation phrases (checked on diacritic-stripped, Alef/Ta-Marbuta-normalized text)
    private val QURAN_PHRASES: List<String> = listOf(
        "بسم الله الرحمن الرحيم",
        "اعوذ بالله من الشيطان الرجيم",
        "صدق الله العظيم",
        "قال تعالي",
        "قوله تعالي",
        "قال الله تعالي",
        "القران الكريم",
        // Unvocalized ASR-transcribed Sacred Quran numeric collocations (Cohere 2.0 Nano emits 0 harakat)
        "تسع وتسعون نعجه",
        "احد عشر كوكبا",
        "ثلاث مايه سنين",
        "ثلاثمايه سنين",
        "ثلاث ميه سنين",
        "خمسين الف سنه",
        "عليها تسعه عشر",
        "سبع سماوات",
        "سبع سموات",
        "ثمانيه ازواج",
        "خير من الف شهر",
        "ستين مسكينا",
        "اربعين ليله",
        "سبعين ذراعا",
    )

    // Sacred Quran / classical citation words (checked on diacritic-stripped text WITHOUT
    // folding آ->ا or ة->ه so "آية"/"اية" never collides with spoken letter A "ايه"/"إيه").
    private val QURAN_CONTEXT_WORDS: Set<String> = setOf(
        "سورة",
        "سوره",
        "السورة",
        "آية",
        "اية",
        "أية",
        "الآية",
        "الاية",
        "آيات",
        "ايات",
        "الآيات",
        "الايات",
        "القرآن",
        "القران",
        "المصحف",
    )

    private fun translateDigits1To1(text: String): String {
        var changed = false
        for (i in 0 until text.length) {
            val c = text[i]
            if (c in '\u0660'..'\u0669' || c in '\u06F0'..'\u06F9' || c == '\u066B') {
                changed = true
                break
            }
        }
        if (!changed) return text
        val sb = StringBuilder(text.length)
        for (i in 0 until text.length) {
            val c = text[i]
            val mapped = when {
                c in '\u0660'..'\u0669' -> ('0'.code + (c.code - 0x0660)).toChar()
                c in '\u06F0'..'\u06F9' -> ('0'.code + (c.code - 0x06F0)).toChar()
                c == '\u066B' -> '.'
                else -> c
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    private fun isDiacriticOrTatweel(c: Char): Boolean =
        c in '\u064B'..'\u0652' || c == '\u0670' || c == '\u0640'

    private fun stripDiacritics(s: String): String {
        var hasAny = false
        for (i in 0 until s.length) {
            if (isDiacriticOrTatweel(s[i])) {
                hasAny = true
                break
            }
        }
        if (!hasAny) return s
        val sb = StringBuilder(s.length)
        for (i in 0 until s.length) {
            val c = s[i]
            if (!isDiacriticOrTatweel(c)) sb.append(c)
        }
        return sb.toString()
    }

    private fun norm(s: String): String {
        val sb = StringBuilder(s.length)
        for (i in 0 until s.length) {
            val c = s[i]
            if (isDiacriticOrTatweel(c)) continue
            val low = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            val mapped = when (low) {
                '\u0623', '\u0625', '\u0622', '\u0671' -> '\u0627' // أ إ آ ٱ -> ا
                '\u0649', '\u0626' -> '\u064A' // ى ئ -> ي
                '\u0629' -> '\u0647' // ة -> ه
                '\u0624' -> '\u0648' // ؤ -> و
                else -> low
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    private fun <V> buildWordTable(vararg entries: Pair<String, V>): Map<String, V> {
        val out = HashMap<String, V>()
        for ((words, value) in entries) {
            for (w in words.split(' ')) {
                if (w.isNotEmpty()) {
                    out[norm(w)] = value
                }
            }
        }
        return out
    }

    private fun buildWordSet(words: String): Set<String> {
        val out = HashSet<String>()
        for (w in words.split(' ')) {
            if (w.isNotEmpty()) out.add(norm(w))
        }
        return out
    }

    // Number words: "PRE_TEN" only counts before عشر, "HPREFIX" only before مية.
    private val NUMS: Map<String, NumEntry> = buildWordTable(
        "صفر زيرو" to NumEntry(0L, NumKind.ZERO),
        "واحد واحدة" to NumEntry(1L, NumKind.UNIT),
        "اثنين اثنان اتنين ثنين تنين اثنتين اثنتان ثنتين اتنتين" to NumEntry(2L, NumKind.UNIT),
        "ثلاثة ثلاث تلاتة تلات" to NumEntry(3L, NumKind.UNIT),
        "أربعة أربع" to NumEntry(4L, NumKind.UNIT),
        "خمسة خمس" to NumEntry(5L, NumKind.UNIT),
        "ستة ست" to NumEntry(6L, NumKind.UNIT),
        "سبعة سبع" to NumEntry(7L, NumKind.UNIT),
        "ثمانية ثماني ثمان تمانية تمنية تمان" to NumEntry(8L, NumKind.UNIT),
        "تسعة تسع" to NumEntry(9L, NumKind.UNIT),
        "عشرة عشر" to NumEntry(10L, NumKind.TEN),
        "أحد إحدى حادي" to NumEntry(1L, NumKind.PRE_TEN),
        "اثنا اثني اثنتا اثنتي" to NumEntry(2L, NumKind.PRE_TEN),
        "تلت" to NumEntry(3L, NumKind.HPREFIX),
        "ربع" to NumEntry(4L, NumKind.HPREFIX),
        "تمن ثمن" to NumEntry(8L, NumKind.HPREFIX),
        "حداشر احداشر احدعش حدعش احدعشر" to NumEntry(11L, NumKind.TEEN),
        "اتناشر اطناشر اثنعش اطنعش ثنعش اتنعش اثناشر" to NumEntry(12L, NumKind.TEEN),
        "تلتاشر ثلطعش تلطعش تلاتاشر" to NumEntry(13L, NumKind.TEEN),
        "أربعتاشر اربطعش اربعطعش" to NumEntry(14L, NumKind.TEEN),
        "خمستاشر خمسطعش خمسطاشر" to NumEntry(15L, NumKind.TEEN),
        "ستاشر سطاشر سطعش ستطعش" to NumEntry(16L, NumKind.TEEN),
        "سبعتاشر سبعطعش سبعطاشر" to NumEntry(17L, NumKind.TEEN),
        "تمنتاشر ثمنطعش تمنطاشر ثمنتاشر" to NumEntry(18L, NumKind.TEEN),
        "تسعتاشر تسعطعش تسعطاشر" to NumEntry(19L, NumKind.TEEN),
        "عشرين عشرون" to NumEntry(20L, NumKind.TENS),
        "ثلاثين ثلاثون تلاتين" to NumEntry(30L, NumKind.TENS),
        "أربعين أربعون" to NumEntry(40L, NumKind.TENS),
        "خمسين خمسون" to NumEntry(50L, NumKind.TENS),
        "ستين ستون" to NumEntry(60L, NumKind.TENS),
        "سبعين سبعون" to NumEntry(70L, NumKind.TENS),
        "ثمانين ثمانون تمانين" to NumEntry(80L, NumKind.TENS),
        "تسعين تسعون" to NumEntry(90L, NumKind.TENS),
        "مية مئة مائة ميت" to NumEntry(100L, NumKind.HUNDRED),
        "مئتين مئتان ميتين متين مائتين مائتان مئتا مائتا ميتا" to NumEntry(200L, NumKind.HUNDRED),
        "ثلاثمائة ثلاثمئة ثلاثمية تلتمية تلاتمية ثلثمية" to NumEntry(300L, NumKind.HUNDRED),
        "أربعمائة أربعمئة أربعمية ربعمية" to NumEntry(400L, NumKind.HUNDRED),
        "خمسمائة خمسمئة خمسمية" to NumEntry(500L, NumKind.HUNDRED),
        "ستمائة ستمئة ستمية" to NumEntry(600L, NumKind.HUNDRED),
        "سبعمائة سبعمئة سبعمية" to NumEntry(700L, NumKind.HUNDRED),
        "ثمانمائة ثمانمئة ثمانمية تمنمية ثمنمية تمانمية" to NumEntry(800L, NumKind.HUNDRED),
        "تسعمائة تسعمئة تسعمية" to NumEntry(900L, NumKind.HUNDRED),
        "ألف" to NumEntry(1_000L, NumKind.BIG),
        "ألفين ألفان" to NumEntry(2_000L, NumKind.BIG),
        "آلاف ألاف تلاف" to NumEntry(1_000L, NumKind.PLURAL),
        "مليون" to NumEntry(1_000_000L, NumKind.BIG),
        "مليونين مليونان" to NumEntry(2_000_000L, NumKind.BIG),
        "ملايين" to NumEntry(1_000_000L, NumKind.PLURAL),
    )

    private val DECIMAL_WORDS: Set<String> = buildWordSet("فاصلة فاصله نقطة بوينت point")
    private val EN_DIGITS: Map<String, String> = mapOf(
        "zero" to "0",
        "oh" to "0",
        "one" to "1",
        "two" to "2",
        "three" to "3",
        "four" to "4",
        "five" to "5",
        "six" to "6",
        "seven" to "7",
        "eight" to "8",
        "nine" to "9",
    )
    private val HALF_WORDS: Set<String> = setOf("نص", "نصف")
    private val QUARTER_WORDS: Set<String> = setOf("ربع")

    private val PLUS_WORDS: Set<String> = buildWordSet("زائد زايد plus بلس")
    private val REPEAT_WORDS: Map<String, Int> = buildWordTable(
        "دبل دوبل double" to 2,
        "تريبل تربل triple" to 3,
    )
    private val COUNTRY_CODES: Map<String, String> = mapOf("SA" to "966", "AE" to "971", "EG" to "20")

    private val CURRENCY: Map<String, String> = buildWordTable(
        "ريال ريالات ريالا" to "SAR",
        "درهم دراهم درهما" to "AED",
        "جنيه جنيهات جنيها" to "EGP",
        "دولار دولارات دولارا" to "USD",
    )
    private val DUAL_CURRENCY: Map<String, String> = buildWordTable(
        "ريالين ريالان" to "SAR",
        "درهمين درهمان" to "AED",
        "جنيهين جنيهان" to "EGP",
        "دولارين دولاران" to "USD",
    )
    private val SUBUNIT: Map<String, String> = buildWordTable(
        "هللة هللات هلل" to "SAR",
        "فلس فلوس فلسا" to "AED",
        "قرش قروش قرشا" to "EGP",
        "سنت سنتات" to "USD",
    )
    private val CUR_ADJ: Set<String> = buildWordSet("سعودي سعودية إماراتي مصري أمريكي امريكي")

    private val TEN_WORDS: Set<String> = setOf("عشر", "عشره")
    private val ORDINALS: Map<String, Int> = buildWordTable(
        "الأول أول الواحدة الحادي الحادية" to 1,
        "الثاني الثانية" to 2,
        "الثالث الثالثة" to 3,
        "الرابع الرابعة" to 4,
        "الخامس الخامسة" to 5,
        "السادس السادسة" to 6,
        "السابع السابعة" to 7,
        "الثامن الثامنة" to 8,
        "التاسع التاسعة" to 9,
        "العاشر العاشرة" to 10,
        "العشرين" to 20,
        "الثلاثين" to 30,
    )

    private val TIME_FRACTIONS: Map<String, Int> = buildWordTable(
        "نص نصف النص النصف" to 30,
        "ربع الربع ربعا" to 15,
        "ثلث الثلث ثلثا تلت التلت" to 20,
    )
    private val MINUS_WORDS: Set<String> = buildWordSet("إلا الا غير")
    private val MINUTE_WORDS: Set<String> = buildWordSet("دقيقة دقايق دقائق")
    private val PERIOD_WORDS: Map<String, String> = buildWordTable(
        "الصبح الصباح صباحا الفجر فجرا" to "am",
        "الظهر الضهر ظهرا" to "noon",
        "العصر عصرا المغرب المسا المساء مساء مسا بالمسا" to "pm",
        "بالليل الليل ليلا" to "night",
    )

    private val WEEKDAY_WORDS: Set<String> = buildWordSet(
        "السبت الأحد الإثنين الاتنين الثلاثاء الثلاثا التلات الأربعاء الخميس الجمعة",
    )
    private val MONTHS: Map<String, Int> = buildWordTable(
        "يناير" to 1,
        "فبراير شباط" to 2,
        "مارس آذار" to 3,
        "أبريل نيسان" to 4,
        "مايو أيار" to 5,
        "يونيو يونيه حزيران" to 6,
        "يوليو يوليه تموز" to 7,
        "أغسطس آب" to 8,
        "سبتمبر أيلول" to 9,
        "أكتوبر" to 10,
        "نوفمبر" to 11,
        "ديسمبر" to 12,
    )
    private val MONTHS_TWO_WORD: Map<Pair<String, String>, Int> = mapOf(
        ("كانون" to "الثاني") to 1,
        ("تشرين" to "الاول") to 10,
        ("تشرين" to "الثاني") to 11,
        ("كانون" to "الاول") to 12,
    )

    private val HIJRI_MONTHS: Map<String, Int> = buildWordTable(
        "محرم" to 1,
        "صفر" to 2,
        "رجب" to 7,
        "شعبان" to 8,
        "رمضان" to 9,
        "شوال" to 10,
    )
    private val HIJRI_TWO_WORD: Map<Pair<String, String>, Int> = mapOf(
        ("ربيع" to "الاول") to 3,
        ("ربيع" to "الثاني") to 4,
        ("ربيع" to "الاخر") to 4,
        ("جمادي" to "الاولي") to 5,
        ("جمادي" to "الاول") to 5,
        ("جمادي" to "الاخره") to 6,
        ("جمادي" to "الثانيه") to 6,
        ("جمادي" to "الاخر") to 6,
        ("ذو" to "القعده") to 11,
        ("ذي" to "القعده") to 11,
        ("ذو" to "الحجه") to 12,
        ("ذي" to "الحجه") to 12,
    )
    private val HIJRI_ERA: Set<String> = setOf("هجري", "هجريه")

    // English letter names as spoken in Arabic script; keyed WITHOUT alef normalization so
    // "إي" (E) and "آي" (I) remain distinct.
    private val LETTER_MAP: Map<String, String> = buildMap {
        val pairs = listOf(
            "A" to "إيه ايه أيه",
            "B" to "بي بى",
            "C" to "سي سى",
            "D" to "دي دى",
            "E" to "إي ئي",
            "F" to "إف اف",
            "G" to "جي جى",
            "H" to "إتش اتش ايتش إيتش",
            "I" to "آي اي",
            "J" to "جيه جاي",
            "K" to "كيه كاي كي",
            "L" to "إل ال",
            "M" to "إم ام",
            "N" to "إن ان",
            "O" to "أو او",
            "P" to "پي",
            "Q" to "كيو",
            "R" to "آر ار",
            "S" to "إس اس",
            "T" to "تي تى",
            "U" to "يو",
            "V" to "ڤي في",
            "W" to "دبليو",
            "X" to "إكس اكس",
            "Y" to "واي",
            "Z" to "زد زي زيد",
        )
        for ((ch, words) in pairs) {
            for (w in words.split(' ')) {
                if (w.isNotEmpty()) put(w, ch)
            }
        }
    }

    // Letter names that are also common Arabic words: recognized as letters only adjacent to another letter.
    private val AMBIG_LETTERS: Set<String> =
        "في او أو ان إن ال دي بي اي سي ام كي زي إيه ايه".split(' ').toHashSet()

    private val DOT_WORDS: Map<String, String> = buildWordTable("dot دوت نقطة" to ".")
    private val AT_WORDS: Map<String, String> = buildWordTable("at آت أت @" to "@")
    private val UNDERSCORE_WORDS: Map<String, String> = buildWordTable("underscore اندرسكور أندرسكور" to "_")
    private val DASH_WORDS: Map<String, String> = buildWordTable("dash داش شرطة -" to "-")
    private val DOMAIN_WORDS: Map<String, String> = buildWordTable(
        "جيميل" to "gmail",
        "ميل" to "mail",
        "هوتميل" to "hotmail",
        "ياهو" to "yahoo",
        "أوتلوك آوتلوك" to "outlook",
        "كوم" to "com",
        "نت" to "net",
        "أورج" to "org",
    )
    private val ORDER_TRIGGER_WORDS: Set<String> = buildWordSet(
        "الطلب طلب order الكود كود code المرجع مرجع رقم id الحجز حجز",
    )

    private val KNOWN_KEYS: Set<String> = HashSet<String>().apply {
        addAll(NUMS.keys)
        addAll(PLUS_WORDS)
        addAll(REPEAT_WORDS.keys)
        addAll(CURRENCY.keys)
        addAll(DUAL_CURRENCY.keys)
        addAll(SUBUNIT.keys)
        addAll(ORDINALS.keys)
        addAll(TIME_FRACTIONS.keys)
        addAll(DECIMAL_WORDS)
        addAll(MONTHS.keys)
        addAll(HIJRI_MONTHS.keys)
    }

    /**
     * Resolves `SA` / `AE` / `EG` phone-formatting region from [locale], defaulting to `"SA"` when
     * the country is another region or empty.
     */
    fun resolveCountryFromLocale(locale: Locale = Locale.getDefault()): String =
        when (locale.country.uppercase(Locale.ROOT)) {
            "SA" -> "SA"
            "AE" -> "AE"
            "EG" -> "EG"
            else -> DEFAULT_COUNTRY
        }

    /**
     * Fast `O(N)` check for any Arabic script characters (including Eastern/Persian Arabic digits).
     */
    fun containsArabicScript(text: CharSequence): Boolean {
        for (i in 0 until text.length) {
            val cp = text[i].code
            if (cp in 0x0600..0x06FF ||
                cp in 0x0750..0x077F ||
                cp in 0x0870..0x08FF ||
                cp in 0xFB50..0xFDFF ||
                cp in 0xFE70..0xFEFF
            ) {
                return true
            }
        }
        return false
    }

    /**
     * **Mandatory Sacred Quran & Heavy-Tashkeel Guard:**
     * returns `true` whenever [text] contains:
     * 1. Canonical Quran/Tajweed markers (`﴿`/`﴾`, Mushaf waqf/ayah/sajdah `U+06D6..U+06ED`,
     *    Harmony verifier tags via [TashkeelKitabEngine.isSacredQuranOrTajweedText]).
     * 2. Uthmani Mushaf orthography (`U+0670` Dagger Alif, `U+0671` Alif Wasla, `U+0653` Maddah Above,
     *    `U+0610..U+061A` Quranic honorific signs, `U+FDF0..U+FDFD` ligatures including `﷽`).
     * 3. Canonical Quranic invocations or Surah/Ayah citations (e.g., Basmalah, `"سورة ..."`, `"آية ..."`).
     * 4. Heavy-Tashkeel classical Arabic verses/prose (`>= 3` Arabic words, `>= 6` harakat marks,
     *    and harakat-to-Arabic-letter ratio `>= 0.35`), protecting vocalized verses while keeping
     *    short 2-word spoken numbers like `"خَمْسَةٌ وَعِشْرُونَ"` normalizable.
     */
    fun isSacredQuranOrHeavyTashkeel(text: CharSequence): Boolean {
        if (text.isEmpty()) return false
        if (TashkeelKitabEngine.isSacredQuranOrTajweedText(text)) return true

        var arabicLetters = 0
        var harakat = 0
        var arabicWords = 0
        var inArabicWord = false

        for (i in 0 until text.length) {
            val cp = text[i].code
            // Uthmani script markers: Dagger Alif, Alif Wasla, Maddah Above, Quranic signs/ligatures
            if (cp == 0x0670 || cp == 0x0671 || cp == 0x0653 ||
                cp in 0x0610..0x061A || cp in 0xFDF0..0xFDFD
            ) {
                return true
            }
            if (cp in 0x064B..0x0652) {
                harakat++
            } else if (cp in 0x0621..0x064A) {
                arabicLetters++
                if (!inArabicWord) {
                    inArabicWord = true
                    arabicWords++
                }
            } else if (Character.isWhitespace(text[i]) || text[i] in PUNCT_CHARS) {
                inArabicWord = false
            }
        }

        // Heavy-Tashkeel classical Arabic verse / prose guard (3+ Arabic words with dense harakat)
        if (arabicWords >= 3 && harakat >= 6 && arabicLetters > 0 &&
            (harakat.toDouble() / arabicLetters.toDouble()) >= 0.35
        ) {
            return true
        }

        if (arabicLetters == 0) return false

        // Canonical Quranic phrases & Surah/Ayah reference words
        val normalized = norm(text.toString())
        for (phrase in QURAN_PHRASES) {
            if (normalized.contains(phrase)) return true
        }
        val stripped = stripDiacritics(text.toString())
        var tokStart = 0
        while (tokStart < stripped.length) {
            while (tokStart < stripped.length &&
                (Character.isWhitespace(stripped[tokStart]) || stripped[tokStart] in PUNCT_CHARS)
            ) {
                tokStart++
            }
            if (tokStart >= stripped.length) break
            var tokEnd = tokStart
            while (tokEnd < stripped.length &&
                !Character.isWhitespace(stripped[tokEnd]) && stripped[tokEnd] !in PUNCT_CHARS
            ) {
                tokEnd++
            }
            val word = stripped.substring(tokStart, tokEnd)
            if (word in QURAN_CONTEXT_WORDS) return true
            tokStart = tokEnd
        }
        return false
    }

    /**
     * Fail-open post-ASR wrapper for Harmony's offline voice pipeline (`Cohere Transcribe 2.0`).
     *
     * - Leaves blank text, English-only transcripts (zero Arabic script), and Sacred Quran /
     *   heavy-Tashkeel text 100% untouched.
     * - Maps [locale] country to `SA` / `AE` / `EG` (defaulting to `SA`).
     * - Wraps normalization in `try/catch` so any unexpected error returns raw [text] untouched.
     */
    fun normalizePostAsrSafe(
        text: String,
        languageHint: String = "",
        locale: Locale = Locale.getDefault(),
    ): String {
        if (text.isBlank()) return text
        if (!containsArabicScript(text)) return text
        return try {
            val trimmedHint = languageHint.trim().lowercase(Locale.ROOT)
            // Keep explicit English-only transcripts untouched even if a stray punctuation mark appears
            if (trimmedHint == "en" && !containsArabicLetters(text)) {
                text
            } else {
                normalize(text = text, country = resolveCountryFromLocale(locale)).text
            }
        } catch (_: Throwable) {
            text
        }
    }

    private fun containsArabicLetters(text: CharSequence): Boolean {
        for (i in 0 until text.length) {
            val cp = text[i].code
            if (cp in 0x0621..0x064A || cp in 0x0660..0x0669 || cp in 0x06F0..0x06F9) {
                return true
            }
        }
        return false
    }

    /**
     * Normalizes spoken-form values in an Arabic transcript into canonical written values.
     *
     * @param text Raw ASR transcript.
     * @param country `"SA"`, `"AE"`, or `"EG"` (default `"SA"`) selecting the local calling code
     *   for national mobile/landline phone numbers.
     */
    fun normalize(text: String, country: String = DEFAULT_COUNTRY): ArabicItnResult {
        if (text.isEmpty()) return ArabicItnResult(text = text, spans = emptyList())
        if (isSacredQuranOrHeavyTashkeel(text)) {
            return ArabicItnResult(text = text, spans = emptyList())
        }
        val effectiveCountry = when (country.uppercase(Locale.ROOT)) {
            "SA" -> "SA"
            "AE" -> "AE"
            "EG" -> "EG"
            else -> DEFAULT_COUNTRY
        }
        val conv = translateDigits1To1(text)
        val toks = tokenize(conv)
        if (toks.isEmpty()) return ArabicItnResult(text = conv, spans = emptyList())

        val out = StringBuilder(conv.length)
        val spans = ArrayList<ArabicItnSpan>(4)
        var pos = 0
        var i = 0
        while (i < toks.size) {
            val m = matchEmail(toks, i)
                ?: matchOrder(toks, i)
                ?: matchDate(toks, i)
                ?: matchTime(toks, i)
                ?: matchMoney(toks, i)
                ?: matchDigits(toks, i, effectiveCountry)
                ?: matchNumber(toks, i)
            if (m == null) {
                i++
                continue
            }
            val startTokIdx = if (m.startIdx >= i) m.startIdx else i
            val a = toks[startTokIdx].start
            val b = toks[m.end - 1].end
            out.append(conv, pos, a)
            out.append(m.value)
            spans.add(ArabicItnSpan(type = m.type, raw = text.substring(a, b), value = m.value))
            pos = b
            i = m.end
        }
        out.append(conv, pos, conv.length)
        return ArabicItnResult(text = out.toString(), spans = spans)
    }

    private fun tokenize(text: String): List<Tok> {
        val toks = ArrayList<Tok>()
        for (m in NON_WS_RE.findAll(text)) {
            val raw = m.value
            val startIdx = m.range.first
            val endExclusive = m.range.last + 1
            var lead = 0
            while (lead < raw.length && raw[lead] in PUNCT_CHARS) lead++
            var trail = raw.length
            while (trail > lead && raw[trail - 1] in PUNCT_CHARS) trail--
            if (lead >= trail) {
                toks.add(Tok(start = startIdx, end = endExclusive, core = "", post = raw))
                continue
            }
            val core = raw.substring(lead, trail)
            val post = raw.substring(trail)
            val t = Tok(
                start = startIdx + lead,
                end = startIdx + trail,
                core = core,
                post = post,
            )
            if (t.key !in KNOWN_KEYS && t.key.startsWith("و") && t.key.substring(1) in KNOWN_KEYS) {
                val wawOffset = findConjWawAdvance(t.core)
                if (wawOffset > 0 && t.start + wawOffset < t.end) {
                    t.key = t.key.substring(1)
                    t.start += wawOffset
                    t.conj = true
                }
            } else if (t.key in KNOWN_KEYS && toks.isNotEmpty() &&
                toks.last().key == "و" && toks.last().post.isEmpty()
            ) {
                toks.removeAt(toks.lastIndex)
                t.conj = true
            }
            toks.add(t)
        }
        return toks
    }

    /**
     * Computes exact character advance in [core] past the leading conjunction `'و'` and any
     * immediately following Arabic diacritics/tatweel (skipping any leading tatweel/diacritics
     * before `'و'`), preventing `t.start += 1` from slicing through `"ـوخمسة"` or `"وَخَمْسَة"` (#201).
     */
    private fun findConjWawAdvance(core: String): Int {
        var idx = 0
        while (idx < core.length && isDiacriticOrTatweel(core[idx])) idx++
        if (idx >= core.length || core[idx] != 'و') return 0
        idx++ // advance past 'و'
        while (idx < core.length && isDiacriticOrTatweel(core[idx])) idx++
        return idx
    }

    private fun place(v: Long): Long {
        var p = 1L
        var x = if (v < 0L) -v else v
        while (x >= 10L) {
            x /= 10L
            p *= 10L
        }
        return p
    }

    private fun numEntryOf(t: Tok): NumEntry? =
        if (t.digits == null) NUMS[t.key] else null

    private fun leadFraction(toks: List<Tok>, i: Int): Pair<Int, Long>? {
        val key = toks[i].key
        val div = when {
            key in HALF_WORDS -> 2L
            key in QUARTER_WORDS -> 4L
            else -> return null
        }
        if (i + 1 >= toks.size || toks[i].post.isNotEmpty() || toks[i + 1].conj) return null
        val entry = numEntryOf(toks[i + 1]) ?: return null
        if (entry.kind != NumKind.BIG || (entry.value != 1_000L && entry.value != 1_000_000L)) {
            return null
        }
        var end = i + 2
        var value = entry.value / div
        if (end < toks.size && toks[end].conj && toks[end - 1].post.isEmpty()) {
            val r = parseNumber(toks, end)
            if (r != null && r.value != null && r.value < value) {
                end = r.end
                value += r.value
            }
        }
        return end to value
    }

    private fun parseNumber(toks: List<Tok>, i: Int): NumMatch? {
        val t0 = toks[i]
        if (t0.digits != null) {
            return NumMatch(end = i + 1, value = t0.digits.toLongOrNull(), digits = t0.digits)
        }
        val lead = leadFraction(toks, i)
        if (lead != null) {
            return NumMatch(end = lead.first, value = lead.second, digits = lead.second.toString())
        }
        val first = numEntryOf(t0) ?: return null
        if (first.kind == NumKind.PLURAL) return null
        if (first.kind == NumKind.ZERO) return NumMatch(end = i + 1, value = 0L, digits = "0")

        var total = 0L
        var cur = 0L
        var level: Long? = null
        val comps = ArrayList<Long>(6)
        var j = i
        while (j < toks.size) {
            val t = toks[j]
            val entry = numEntryOf(t) ?: break
            val v = entry.value
            val kind = entry.kind
            if (kind == NumKind.ZERO && j > i) break
            if (j > i && toks[j - 1].post.isNotEmpty()) break
            val prev = if (j > i) numEntryOf(toks[j - 1]) else null

            if (j == i || t.conj) {
                if (j > i) {
                    val last = if (comps.isNotEmpty()) comps.last() else (level ?: 0L)
                    val unitTens = kind == NumKind.TENS && comps.isNotEmpty() && comps.last() < 10L &&
                        (comps.size == 1 || comps[comps.size - 2] >= 100L)
                    if (kind == NumKind.PLURAL || !(v < place(last) || unitTens)) {
                        break
                    }
                }
                if (kind == NumKind.PRE_TEN || kind == NumKind.HPREFIX) {
                    val nxtEntry = if (j + 1 < toks.size) numEntryOf(toks[j + 1]) else null
                    val need = if (kind == NumKind.PRE_TEN) NumKind.TEN else NumKind.HUNDRED
                    if (nxtEntry == null || nxtEntry.kind != need ||
                        toks[j + 1].conj || (need == NumKind.HUNDRED && nxtEntry.value != 100L)
                    ) {
                        break
                    }
                }
                if (kind == NumKind.BIG) {
                    if (cur != 0L) break
                    val m = if (v < 1_000_000L) 1_000L else 1_000_000L
                    total += v
                    level = m
                    comps.clear()
                    comps.add(m)
                } else if (kind == NumKind.TENS && comps.isNotEmpty() && comps.last() < 10L && j > i) {
                    cur += v
                    comps.add(1L) // unit + tens closes the group
                } else {
                    cur += v
                    comps.add(v)
                }
            } else if (kind == NumKind.TEN && prev != null &&
                (prev.kind == NumKind.UNIT || prev.kind == NumKind.PRE_TEN) &&
                comps.isNotEmpty() && comps.last() == prev.value
            ) {
                cur += 10L
                comps.add(1L)
            } else if (kind == NumKind.HUNDRED && v == 100L && prev != null &&
                (prev.kind == NumKind.UNIT || prev.kind == NumKind.HPREFIX) &&
                prev.value in 3L..9L && comps.isNotEmpty() && comps.last() == prev.value
            ) {
                cur += prev.value * 99L
                comps[comps.lastIndex] = prev.value * 100L
            } else if ((kind == NumKind.BIG || kind == NumKind.PLURAL) && cur != 0L &&
                (v == 1_000L || v == 1_000_000L)
            ) {
                if ((level != null && v >= level) || (kind == NumKind.PLURAL && cur !in 3L..10L)) {
                    break
                }
                total += cur * v
                cur = 0L
                level = v
                comps.clear()
                comps.add(v)
            } else {
                break
            }
            j++
        }
        if (j == i) return null
        val sum = total + cur
        return NumMatch(end = j, value = sum, digits = sum.toString())
    }

    private fun oneDigit(t: Tok): String? {
        if (t.digits != null && t.digits.length == 1) return t.digits
        val entry = numEntryOf(t)
        if (entry != null && (entry.kind == NumKind.ZERO || entry.kind == NumKind.UNIT)) {
            return entry.value.toString()
        }
        return EN_DIGITS[t.key]
    }

    private fun parseFracPart(toks: List<Tok>, j: Int): StringMatch? {
        val n = toks.size
        val digits = StringBuilder()
        var k = j
        while (k < n && !(k > j && (toks[k].conj || toks[k - 1].post.isNotEmpty()))) {
            val d = oneDigit(toks[k]) ?: break
            digits.append(d)
            k++
        }
        if (digits.isNotEmpty() && (digits[0] == '0' || digits.length > 1)) {
            return StringMatch(end = k, value = digits.toString())
        }
        val r = if (j < n) parseNumber(toks, j) else null
        if (r != null && r.value != null) {
            return StringMatch(end = r.end, value = r.value.toString())
        }
        if (digits.isNotEmpty()) {
            return StringMatch(end = k, value = digits.toString())
        }
        return null
    }

    private fun parseDecimal(toks: List<Tok>, i: Int): DecimalMatch? {
        val r = parseNumber(toks, i) ?: return null
        val whole = r.value ?: return null
        if (r.end >= toks.size || toks[r.end - 1].post.isNotEmpty()) return null
        if (toks[r.end].key !in DECIMAL_WORDS || toks[r.end].conj) return null
        val frac = parseFracPart(toks, r.end + 1) ?: return null
        return DecimalMatch(end = frac.end, whole = whole, frac = frac.value)
    }

    private fun scaleHalf(toks: List<Tok>, start: Int, end: Int, value: Long): Pair<Int, Long> {
        if (end >= toks.size || toks[end - 1].post.isNotEmpty() || !toks[end].conj) {
            return end to value
        }
        if (toks[start].key in HALF_WORDS || toks[start].key in QUARTER_WORDS) {
            return end to value
        }
        val div = when (toks[end].key) {
            in HALF_WORDS -> 2L
            in QUARTER_WORDS -> 4L
            else -> return end to value
        }
        if (value >= 1_000_000L && value % 1_000_000L == 0L) {
            return (end + 1) to (value + 1_000_000L / div)
        }
        if (value >= 1_000L && value % 1_000L == 0L) {
            return (end + 1) to (value + 1_000L / div)
        }
        return end to value
    }

    private fun matchNumber(toks: List<Tok>, i: Int): SpanMatch? {
        if (toks[i].digits != null) return null
        val dec = parseDecimal(toks, i)
        if (dec != null) {
            return SpanMatch(end = dec.end, type = "number", value = "${dec.whole}.${dec.frac}")
        }
        val r = parseNumber(toks, i) ?: return null
        val rawVal = r.value ?: return null
        val (end, value) = scaleHalf(toks, i, r.end, rawVal)
        if (end - i == 1 && (value < 11L || value == 100L || value == 1_000L)) {
            return null // preserve lone small words ("واحد صاحبي", "ألف مبروك")
        }
        return SpanMatch(end = end, type = "number", value = value.toString())
    }

    private fun isValidNationalPhone(cc: String, nat: String): Boolean = when (cc) {
        "966" -> NAT_SA_RE.matches(nat)
        "971" -> NAT_AE_RE.matches(nat)
        "20" -> NAT_EG_RE.matches(nat)
        "965", "974", "973", "968" -> NAT_8_RE.matches(nat)
        "962" -> NAT_JO_RE.matches(nat)
        else -> false
    }

    private fun formatE164(rawDigits: String, initialPlus: Boolean, country: String): String? {
        var d = rawDigits
        var plus = initialPlus
        if (d.startsWith("00")) {
            d = d.substring(2)
            plus = true
        }
        if (plus || d.take(3) in INTL_CC3 || d.take(2) == "20") {
            for (cc in INTL_CCS) {
                if (d.startsWith(cc)) {
                    var nat = d.substring(cc.length)
                    if (nat.startsWith("0")) nat = nat.substring(1)
                    if (cc != "966" && cc != "971" && cc != "20" && !plus) {
                        return null
                    }
                    return if (isValidNationalPhone(cc, nat)) "+$cc$nat" else null
                }
            }
            if (plus) return null
        }
        if (country == "EG") {
            if (EG_MOB_RE.matches(d) || EG_CAIRO_RE.matches(d) || EG_ALEX_RE.matches(d)) {
                return "+20${d.substring(1)}"
            }
            return null
        }
        if (GULF_MOB_RE.matches(d) && (country == "SA" || country == "AE")) {
            return "+${COUNTRY_CODES[country]}${d.substring(1)}"
        }
        val sequential = d in SEQUENTIAL_OTP_RUNS
        if (country == "SA" && !sequential && SA_LAND_RE.matches(d)) {
            return "+966${d.substring(1)}"
        }
        if (country == "AE" && !sequential && AE_LAND_RE.matches(d)) {
            return "+971${d.substring(1)}"
        }
        return null
    }

    private fun matchDigits(toks: List<Tok>, i: Int, country: String): SpanMatch? {
        var j = i
        val plus = toks[i].key in PLUS_WORDS
        if (plus) j++
        val parts = ArrayList<String>(12)
        var single = true
        var literal = false
        var totalDigits = 0
        while (j < toks.size && totalDigits <= MAX_MATCH_DIGITS) {
            val t = toks[j]
            if (parts.isNotEmpty() && (t.conj || toks[j - 1].post.trim('\u060C', ',', '-').isNotEmpty())) {
                break
            }
            val repeatCount = REPEAT_WORDS[t.key]
            if (repeatCount != null) {
                val nxt = if (j + 1 < toks.size) toks[j + 1] else null
                val en = if (nxt != null) EN_DIGITS[nxt.key] else null
                if (en != null && !nxt!!.conj) {
                    val rep = en.repeat(repeatCount)
                    parts.add(rep)
                    totalDigits += rep.length
                    j += 2
                    continue
                }
                val r = if (nxt != null) parseNumber(toks, j + 1) else null
                if (r == null || r.digits.length != 1 || nxt!!.conj) {
                    break
                }
                val rep = r.digits.repeat(repeatCount)
                parts.add(rep)
                totalDigits += rep.length
                j = r.end
                continue
            }
            val en = EN_DIGITS[t.key]
            if (en != null) {
                parts.add(en)
                totalDigits += en.length
                j++
                continue
            }
            val r = parseNumber(toks, j) ?: break
            if (t.digits != null) {
                literal = true
            } else if (r.end - j > 1 || r.digits.length > 1) {
                single = false
            }
            parts.add(r.digits)
            totalDigits += r.digits.length
            j = r.end
        }
        if (parts.isEmpty() || totalDigits > MAX_MATCH_DIGITS) return null
        val d = parts.joinToString("")
        if (parts.size > 1 || plus || literal) {
            val phone = formatE164(d, plus || toks[i].plus, country)
            if (phone != null) return SpanMatch(end = j, type = "phone", value = phone)
        }
        var english = false
        for (k in i until j) {
            if (toks[k].key in EN_DIGITS) {
                english = true
                break
            }
        }
        if (parts.size > 1 && single && !literal && d.length >= 3) {
            return SpanMatch(end = j, type = "digits", value = d)
        }
        if (english && parts.size > 1 && single && d.length >= 3) {
            return SpanMatch(end = j, type = "digits", value = d)
        }
        return null
    }

    private fun moneyCents(frac: String): Int? = when (frac.length) {
        1 -> frac.toIntOrNull()?.times(10)
        2 -> frac.toIntOrNull()
        else -> null
    }

    private fun halfCents(toks: List<Tok>, j: Int): IntMatch? {
        if (j >= toks.size || toks[j - 1].post.isNotEmpty() || !toks[j].conj) return null
        return when (toks[j].key) {
            in HALF_WORDS -> IntMatch(end = j + 1, value = 50)
            in QUARTER_WORDS -> IntMatch(end = j + 1, value = 25)
            else -> null
        }
    }

    private fun matchMoney(toks: List<Tok>, i: Int): SpanMatch? {
        val t = toks[i]
        val n = toks.size
        var bare = false
        var frac: String? = null
        val amount: Long
        val code: String
        var j: Int

        val dualCode = DUAL_CURRENCY[t.key]
        val bareCode = CURRENCY[t.key]
        if (dualCode != null) {
            amount = 2L
            code = dualCode
            j = i + 1
        } else if (bareCode != null) {
            amount = 1L
            code = bareCode
            j = i + 1
            bare = true
        } else {
            val dec = parseDecimal(toks, i)
            if (dec != null && dec.end < n && toks[dec.end - 1].post.isEmpty() && toks[dec.end].key in CURRENCY) {
                amount = dec.whole
                frac = dec.frac
                code = CURRENCY[toks[dec.end].key]!!
                j = dec.end + 1
            } else {
                val r = parseNumber(toks, i) ?: return null
                val rawVal = r.value ?: return null
                if (r.end >= n || toks[r.end - 1].post.isNotEmpty()) return null
                val (scaledEnd, scaledAmt) = scaleHalf(toks, i, r.end, rawVal)
                if (scaledEnd >= n || toks[scaledEnd - 1].post.isNotEmpty()) return null
                val unit = toks[scaledEnd].key
                val subCode = SUBUNIT[unit]
                if (subCode != null && scaledAmt in 0L..99L) {
                    return SpanMatch(
                        end = scaledEnd + 1,
                        type = "money",
                        value = String.format(Locale.US, "0.%02d %s", scaledAmt.toInt(), subCode),
                    )
                }
                val curCode = CURRENCY[unit] ?: return null
                amount = scaledAmt
                code = curCode
                j = scaledEnd + 1
            }
        }

        if (j < n && toks[j].key in CUR_ADJ && toks[j - 1].post.isEmpty()) {
            j++
        }
        var cents: Int? = if (frac != null) moneyCents(frac) else null
        if (cents == null && frac != null) return null

        if (cents == null && j < n && toks[j].conj && toks[j - 1].post.isEmpty()) {
            val r = parseNumber(toks, j)
            if (r != null && r.value != null && r.value in 0L..99L && r.end < n && SUBUNIT[toks[r.end].key] == code) {
                cents = r.value.toInt()
                j = r.end + 1
            } else {
                val half = halfCents(toks, j)
                if (half != null) {
                    cents = half.value
                    j = half.end
                    bare = false
                }
            }
        } else if (cents != null) {
            bare = false
        }

        if (cents == null && j < n) {
            val half = halfCents(toks, j)
            if (half != null) {
                cents = half.value
                j = half.end
                bare = false
            }
        }

        if (cents == null) {
            return if (bare) null else SpanMatch(end = j, type = "money", value = "$amount $code")
        }
        return SpanMatch(
            end = j,
            type = "money",
            value = String.format(Locale.US, "%d.%02d %s", amount, cents, code),
        )
    }

    private fun parseOrdinal(toks: List<Tok>, j: Int): IntMatch {
        var v = ORDINALS[toks[j].key]!!
        var end = j + 1
        if (v < 10 && end < toks.size && toks[j].post.isEmpty()) {
            val nxt = toks[end]
            if (nxt.key in TEN_WORDS && !nxt.conj) {
                v += 10
                end++
            } else if (nxt.conj && (nxt.key == "العشرين" || nxt.key == "الثلاثين")) {
                v += ORDINALS[nxt.key]!!
                end++
            }
        }
        return IntMatch(end = end, value = v)
    }

    private fun matchTime(toks: List<Tok>, i: Int): SpanMatch? {
        val n = toks.size
        val t = toks[i]
        if (t.conj) return null
        var j: Int
        var h: Int
        var allow24h = false
        val numEntry = numEntryOf(t)
        when {
            t.key in ORDINALS -> {
                val ord = parseOrdinal(toks, i)
                j = ord.end
                h = ord.value
            }
            t.digits != null && t.digits.length <= 2 -> {
                j = i + 1
                h = t.digits.toIntOrNull() ?: return null
                allow24h = true
            }
            numEntry != null && numEntry.kind == NumKind.PRE_TEN &&
                i + 1 < n && toks[i].post.isEmpty() && !toks[i + 1].conj && toks[i + 1].key in TEN_WORDS -> {
                // MSA compound 11/12 hours: "إحدى عشرة", "أحد عشر", "اثنتا عشرة", "اثنا عشر"
                j = i + 2
                h = (10L + numEntry.value).toInt()
            }
            numEntry != null && numEntry.kind == NumKind.UNIT && numEntry.value in 3L..9L &&
                i + 1 < n && toks[i].post.isEmpty() && !toks[i + 1].conj && toks[i + 1].key in TEN_WORDS -> {
                // MSA compound 24h 13..19 hours: "الساعة ثلاثة عشر" -> 13:00 (never "03:00 عشر"!)
                j = i + 2
                h = (10L + numEntry.value).toInt()
                allow24h = true
            }
            numEntry != null && (numEntry.kind == NumKind.UNIT || numEntry.kind == NumKind.TEN || numEntry.kind == NumKind.TEEN) -> {
                j = i + 1
                h = numEntry.value.toInt()
            }
            else -> return null
        }
        val maxHour = if (allow24h) 23 else 12
        if (h !in 1..maxHour) return null

        fun at(k: Int): Tok? = if (k < n && toks[k - 1].post.isEmpty()) toks[k] else null

        var m = 0
        val nxt = at(j)
        if (nxt != null && nxt.conj && nxt.key in TIME_FRACTIONS) {
            m = TIME_FRACTIONS[nxt.key]!!
            j++
            val nx = at(j)
            if (m == 30 && nx != null && (nx.conj || nx.key in MINUS_WORDS)) {
                val k = if (nx.conj) j else j + 1
                val r = if (k < n) parseNumber(toks, k) else null
                if (r != null && (r.value == 5L || r.value == 10L)) {
                    val delta = r.value.toInt()
                    m += if (nx.conj) delta else -delta
                    j = r.end
                }
            }
        } else if (nxt != null && nxt.conj) {
            val r = parseNumber(toks, j)
            if (r != null && r.value != null && r.value in 1L..59L) {
                m = r.value.toInt()
                j = r.end
                if (at(j)?.key in MINUTE_WORDS) j++
            }
        } else if (nxt != null && nxt.key in MINUS_WORDS && j + 1 < n) {
            val x = toks[j + 1]
            val fracMin = TIME_FRACTIONS[x.key]
            val d: Int
            if (fracMin == 15 || fracMin == 20) {
                d = fracMin
                j += 2
            } else {
                val r = parseNumber(toks, j + 1)
                d = if (r != null && r.value != null && r.value in 1L..29L) r.value.toInt() else 0
                if (d > 0 && r != null) {
                    j = r.end + if (at(r.end)?.key in MINUTE_WORDS) 1 else 0
                }
            }
            if (d > 0) {
                h = if (h - 1 == 0) 12 else h - 1
                m = 60 - d
            }
        }

        val period = at(j)?.let { PERIOD_WORDS[it.key] }
        if (period != null) {
            j++
        } else if (!(i > 0 && toks[i - 1].key == "الساعه" && toks[i - 1].post.isEmpty())) {
            return null
        }

        when {
            period == "am" && h == 12 -> h = 0
            (period == "pm" && h < 12) || (period == "noon" && h <= 5) -> h += 12
            period == "night" -> h = when {
                h in 6..11 -> h + 12
                h == 12 -> 0
                else -> h
            }
        }
        return SpanMatch(end = j, type = "time", value = String.format(Locale.US, "%02d:%02d", h, m))
    }

    private fun parseMonth(toks: List<Tok>, j: Int): IntMatch? {
        val n = toks.size
        if (j >= n) return null
        val t = toks[j]
        MONTHS[t.key]?.let { return IntMatch(end = j + 1, value = it) }
        if (j + 1 < n) {
            MONTHS_TWO_WORD[t.key to toks[j + 1].key]?.let { return IntMatch(end = j + 2, value = it) }
        }
        if (t.key == "شهر" && j + 1 < n) {
            val r = parseNumber(toks, j + 1)
            if (r != null && r.value != null && r.value in 1L..12L) {
                return IntMatch(end = r.end, value = r.value.toInt())
            }
        }
        return null
    }

    private fun parseHijriMonth(toks: List<Tok>, j: Int): IntMatch? {
        val n = toks.size
        if (j >= n) return null
        val t = toks[j]
        HIJRI_MONTHS[t.key]?.let { return IntMatch(end = j + 1, value = it) }
        if (j + 1 < n) {
            HIJRI_TWO_WORD[t.key to toks[j + 1].key]?.let { return IntMatch(end = j + 2, value = it) }
        }
        return null
    }

    private fun parseDay(toks: List<Tok>, j: Int): IntMatch? {
        if (j >= toks.size) return null
        if (toks[j].key in ORDINALS) return parseOrdinal(toks, j)
        val r = parseNumber(toks, j) ?: return null
        val v = r.value ?: return null
        if (v !in 1L..99L) return null
        return IntMatch(end = r.end, value = v.toInt())
    }

    private fun parseYear(toks: List<Tok>, startIdx: Int, lo: Int, hi: Int, hijri: Boolean = false): IntMatch? {
        val n = toks.size
        var j = startIdx
        if (j < n && (toks[j].key == "سنه" || toks[j].key == "عام")) j++
        val r = if (j < n) parseNumber(toks, j) else null
        val yr = r?.value ?: return null
        if (yr !in lo.toLong()..hi.toLong()) return null
        var end = r.end
        if (hijri && end < n) {
            val nt = toks[end]
            if (nt.key in HIJRI_ERA || (nt.key == "ه" && ('\u0640' in nt.core || nt.core == "ه"))) {
                end++
            }
        }
        return IntMatch(end = end, value = yr.toInt())
    }

    private fun gregorianIso(year: Int, month: Int, day: Int): String? {
        if (month !in 1..12 || day < 1) return null
        val isLeap = (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
        val maxDay = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isLeap) 29 else 28
            else -> return null
        }
        if (day > maxDay) return null
        return String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
    }

    private fun matchDate(toks: List<Tok>, i: Int): SpanMatch? {
        val n = toks.size
        var j = i
        if (toks[j].key == "يوم" && j + 1 < n && toks[j + 1].key in WEEKDAY_WORDS) j++
        if (toks[j].key in WEEKDAY_WORDS) j++
        if (j >= n) return null

        // Day-first: خمسة عشر [من] أكتوبر/رمضان [سنة] YEAR
        val dayFirst = parseDay(toks, j)
        if (dayFirst != null) {
            var k = dayFirst.end
            if (k < n && toks[k].key == "من") k++
            val monthR = parseMonth(toks, k)
            if (monthR != null) {
                val yearR = parseYear(toks, monthR.end, 1900, 2100)
                if (yearR != null) {
                    val iso = gregorianIso(yearR.value, monthR.value, dayFirst.value)
                    if (iso != null) return SpanMatch(end = yearR.end, type = "date", value = iso)
                }
            }
            val hMonth = parseHijriMonth(toks, k)
            if (hMonth != null && dayFirst.value in 1..30) {
                val yearR = parseYear(toks, hMonth.end, 1300, 1600, hijri = true)
                if (yearR != null) {
                    return SpanMatch(
                        end = yearR.end,
                        type = "date",
                        value = String.format(Locale.US, "%04d-%02d-%02d AH", yearR.value, hMonth.value, dayFirst.value),
                        startIdx = j,
                    )
                }
            }
        }

        // Month-first: أكتوبر/رمضان DAY YEAR
        val monthFirst = parseMonth(toks, j)
        if (monthFirst != null) {
            val dayR = parseDay(toks, monthFirst.end)
            if (dayR != null) {
                val yearR = parseYear(toks, dayR.end, 1900, 2100)
                if (yearR != null) {
                    val iso = gregorianIso(yearR.value, monthFirst.value, dayR.value)
                    if (iso != null) return SpanMatch(end = yearR.end, type = "date", value = iso)
                }
            }
        }
        val hMonthFirst = parseHijriMonth(toks, j)
        if (hMonthFirst != null) {
            val dayR = parseDay(toks, hMonthFirst.end)
            if (dayR != null && dayR.value in 1..30) {
                val yearR = parseYear(toks, dayR.end, 1300, 1600, hijri = true)
                if (yearR != null) {
                    return SpanMatch(
                        end = yearR.end,
                        type = "date",
                        value = String.format(Locale.US, "%04d-%02d-%02d AH", yearR.value, hMonthFirst.value, dayR.value),
                        startIdx = j,
                    )
                }
            }
        }
        return null
    }

    private fun isSingleAsciiLetter(s: String): Boolean =
        s.length == 1 && (s[0] in 'A'..'Z' || s[0] in 'a'..'z')

    private fun isLetterToken(t: Tok): Boolean =
        isSingleAsciiLetter(t.core) || stripDiacritics(t.core) in LETTER_MAP

    private fun parseLetter(toks: List<Tok>, j: Int): StringMatch? {
        val t = toks[j]
        val n = toks.size
        if (t.conj) return null
        if (isSingleAsciiLetter(t.core)) {
            return StringMatch(end = j + 1, value = t.core.uppercase(Locale.ROOT))
        }
        if (t.key == "دبل" && j + 1 < n && toks[j + 1].key == "يو") {
            return StringMatch(end = j + 2, value = "W")
        }
        val light = stripDiacritics(t.core)
        val mapped = LETTER_MAP[light] ?: return null
        if (light in AMBIG_LETTERS &&
            !((j > 0 && isLetterToken(toks[j - 1])) || (j + 1 < n && isLetterToken(toks[j + 1])))
        ) {
            return null
        }
        return StringMatch(end = j + 1, value = mapped)
    }

    private fun parseEmailPiece(toks: List<Tok>, j: Int): EmailPieceMatch? {
        val t = toks[j]
        if (t.conj) return null
        AT_WORDS[t.key]?.let { return EmailPieceMatch(j + 1, it, false) }
        DOT_WORDS[t.key]?.let { return EmailPieceMatch(j + 1, it, false) }
        UNDERSCORE_WORDS[t.key]?.let { return EmailPieceMatch(j + 1, it, false) }
        DASH_WORDS[t.key]?.let { return EmailPieceMatch(j + 1, it, false) }
        DOMAIN_WORDS[t.key]?.let { return EmailPieceMatch(j + 1, it, true) }
        val letter = parseLetter(toks, j)
        if (letter != null) {
            return EmailPieceMatch(letter.end, letter.value.lowercase(Locale.ROOT), false)
        }
        if (t.digits != null) return EmailPieceMatch(j + 1, t.digits, false)
        if (EMAIL_WORD_RE.matches(t.core)) {
            return EmailPieceMatch(j + 1, t.core.lowercase(Locale.ROOT), true)
        }
        val entry = numEntryOf(t)
        return if (entry != null && (entry.kind == NumKind.ZERO || entry.kind == NumKind.UNIT)) {
            EmailPieceMatch(j + 1, entry.value.toString(), false)
        } else {
            null
        }
    }

    private fun matchEmail(toks: List<Tok>, i: Int): SpanMatch? {
        val pieces = ArrayList<String>(10)
        val ends = ArrayList<Int>(10)
        var j = i
        var at = false
        var prevWord = false
        var totalChars = 0
        while (j < toks.size &&
            pieces.size < MAX_EMAIL_PIECES &&
            !(pieces.isNotEmpty() && toks[j - 1].post.isNotEmpty())
        ) {
            val p = parseEmailPiece(toks, j) ?: break
            if (!at && p.isWord && prevWord) return null
            if (totalChars + p.text.length > MAX_EMAIL_CHARS) break
            at = at || p.text == "@"
            prevWord = p.isWord
            pieces.add(p.text)
            ends.add(p.end)
            totalChars += p.text.length
            j = p.end
        }
        if (!at) return null
        for (k in pieces.size downTo 3) {
            if (pieces[k - 2] != "." || !EMAIL_TLD_RE.matches(pieces[k - 1])) continue
            val candidate = buildString(totalChars) {
                for (idx in 0 until k) append(pieces[idx])
            }
            if (EMAIL_RE.matches(candidate)) {
                return SpanMatch(end = ends[k - 1], type = "email", value = candidate)
            }
        }
        return null
    }

    private fun matchOrder(toks: List<Tok>, i: Int): SpanMatch? {
        val n = toks.size
        val letters = StringBuilder()
        var j = i
        while (j < n && !(letters.isNotEmpty() && toks[j - 1].post.isNotEmpty())) {
            val letter = parseLetter(toks, j) ?: break
            letters.append(letter.value)
            j = letter.end
        }
        if (letters.isEmpty()) return null
        if (j < n && toks[j].key in DASH_WORDS && toks[j - 1].post.isEmpty()) {
            j++
        }
        val digits = StringBuilder()
        while (j < n && toks[j - 1].post.isEmpty() && !toks[j].conj) {
            val t = toks[j]
            val entry = numEntryOf(t)
            when {
                t.digits != null -> digits.append(t.digits)
                entry != null && (entry.kind == NumKind.ZERO || entry.kind == NumKind.UNIT) -> digits.append(entry.value)
                else -> break
            }
            j++
        }
        val trigger = i > 0 && toks[i - 1].key in ORDER_TRIGGER_WORDS
        if (digits.isEmpty() || (!trigger && (letters.length < 2 || digits.length < 2))) {
            return null
        }
        return SpanMatch(end = j, type = "order_id", value = "$letters-$digits")
    }
}
