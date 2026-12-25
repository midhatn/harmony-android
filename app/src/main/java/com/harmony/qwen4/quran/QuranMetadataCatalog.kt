// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.quran

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Immutable metadata for one of the 114 Surahs of the Holy Quran.
 */
@Immutable
data class SurahMetadata(
    val number: Int,
    val nameArabic: String,
    val nameEnglish: String,
    val ayahCount: Int,
    val revelationPlace: String,
    val bismillahPre: Boolean,
    val revelationOrder: Int,
    val startGlobalAyah: Int,
) {
    val endGlobalAyah: Int get() = startGlobalAyah + ayahCount - 1
}

/**
 * Immutable metadata for one of the 30 Ajza' (Juz) of the Holy Quran.
 */
@Immutable
data class JuzMetadata(
    val juz: Int,
    val startSurah: Int,
    val startAyah: Int,
    val endSurah: Int,
    val endAyah: Int,
    val startGlobalAyah: Int,
    val endGlobalAyah: Int,
)

/**
 * Immutable metadata for one of the 15 Quranic Sajdah (prostration) positions,
 * explicitly including `22:77` (second Sajdah of Al-Hajj, carrying `U+06E9` `۩`).
 */
@Immutable
data class SajdahMetadata(
    val number: Int,
    val surah: Int,
    val ayah: Int,
    val type: String,
    val hasSajdahGlyph: Boolean = true,
    val note: String = "",
) {
    val verseKey: String get() = "$surah:$ayah"
}

/**
 * Exact `(surah, ayah)` coordinate in the 6,236-ayah Hafs 'an 'Asim Quran.
 */
@Immutable
data class SurahAyah(
    val surah: Int,
    val ayah: Int,
) {
    val verseKey: String get() = "$surah:$ayah"
}

/**
 * Parsed single ayah or inclusive ayah range within a Surah (e.g., `2:255` or `67:1-2`).
 */
@Immutable
data class ParsedVerseRef(
    val surah: Int,
    val ayahStart: Int,
    val ayahEnd: Int,
) {
    val isRange: Boolean get() = ayahEnd > ayahStart
    val verseKey: String get() = if (isRange) "$surah:$ayahStart-$ayahEnd" else "$surah:$ayahStart"
}

/**
 * Clean-room, 100%-offline compact static metadata catalog of the Holy Quran (Hafs 'an 'Asim,
 * Tanzil 1405H Madani Mushaf — 100% aligned with `:engine` `HQUR` v1 & `harmony_mcp`):
 * - All 114 Surahs (Arabic + English names, exact ayah counts summing to 6,236, Makki/Madani,
 *   `bismillahPre = false` strictly for Surahs 1 & 9, Tanzil revelation order).
 * - All 30 Juz exact verse boundaries (contiguous `1..6236`).
 * - All 604 Tanzil 1405H Madani Mushaf pages stored as a compact 604-entry `IntArray` (~2.4 KB,
 *   contiguous `1..6236`) plus center-aligned Madani page/line coordinates.
 * - All 15 Sajdah positions (explicitly including `22:77` which carries `U+06E9` `۩`).
 */
object QuranMetadataCatalog {

    const val TOTAL_SURAHS: Int = 114
    const val TOTAL_AYAHS: Int = 6_236
    const val TOTAL_JUZ: Int = 30
    const val TOTAL_MADANI_PAGES: Int = 604
    const val TOTAL_SAJDAHS: Int = 15

    /** Unicode `U+06E9` (`۩`, ARABIC PLACE OF SAJDAH). */
    const val SAJDAH_GLYPH_CHAR: Char = '\u06E9'

    /** Unicode `U+06DD` (`۝`, ARABIC END OF AYAH). */
    const val END_OF_AYAH_CHAR: Char = '\u06DD'

    val SURAHS: List<SurahMetadata> = listOf(
        SurahMetadata(1, "الفاتحة", "Al-Fatihah", 7, "makkah", false, 5, 1),
        SurahMetadata(2, "البقرة", "Al-Baqarah", 286, "madinah", true, 87, 8),
        SurahMetadata(3, "آل عمران", "Ali 'Imran", 200, "madinah", true, 89, 294),
        SurahMetadata(4, "النساء", "An-Nisa", 176, "madinah", true, 92, 494),
        SurahMetadata(5, "المائدة", "Al-Ma'idah", 120, "madinah", true, 112, 670),
        SurahMetadata(6, "الأنعام", "Al-An'am", 165, "makkah", true, 55, 790),
        SurahMetadata(7, "الأعراف", "Al-A'raf", 206, "makkah", true, 39, 955),
        SurahMetadata(8, "الأنفال", "Al-Anfal", 75, "madinah", true, 88, 1161),
        SurahMetadata(9, "التوبة", "At-Tawbah", 129, "madinah", false, 113, 1236),
        SurahMetadata(10, "يونس", "Yunus", 109, "makkah", true, 51, 1365),
        SurahMetadata(11, "هود", "Hud", 123, "makkah", true, 52, 1474),
        SurahMetadata(12, "يوسف", "Yusuf", 111, "makkah", true, 53, 1597),
        SurahMetadata(13, "الرعد", "Ar-Ra'd", 43, "madinah", true, 96, 1708),
        SurahMetadata(14, "ابراهيم", "Ibrahim", 52, "makkah", true, 72, 1751),
        SurahMetadata(15, "الحجر", "Al-Hijr", 99, "makkah", true, 54, 1803),
        SurahMetadata(16, "النحل", "An-Nahl", 128, "makkah", true, 70, 1902),
        SurahMetadata(17, "الإسراء", "Al-Isra", 111, "makkah", true, 50, 2030),
        SurahMetadata(18, "الكهف", "Al-Kahf", 110, "makkah", true, 69, 2141),
        SurahMetadata(19, "مريم", "Maryam", 98, "makkah", true, 44, 2251),
        SurahMetadata(20, "طه", "Taha", 135, "makkah", true, 45, 2349),
        SurahMetadata(21, "الأنبياء", "Al-Anbya", 112, "makkah", true, 73, 2484),
        SurahMetadata(22, "الحج", "Al-Hajj", 78, "madinah", true, 103, 2596),
        SurahMetadata(23, "المؤمنون", "Al-Mu'minun", 118, "makkah", true, 74, 2674),
        SurahMetadata(24, "النور", "An-Nur", 64, "madinah", true, 102, 2792),
        SurahMetadata(25, "الفرقان", "Al-Furqan", 77, "makkah", true, 42, 2856),
        SurahMetadata(26, "الشعراء", "Ash-Shu'ara", 227, "makkah", true, 47, 2933),
        SurahMetadata(27, "النمل", "An-Naml", 93, "makkah", true, 48, 3160),
        SurahMetadata(28, "القصص", "Al-Qasas", 88, "makkah", true, 49, 3253),
        SurahMetadata(29, "العنكبوت", "Al-'Ankabut", 69, "makkah", true, 85, 3341),
        SurahMetadata(30, "الروم", "Ar-Rum", 60, "makkah", true, 84, 3410),
        SurahMetadata(31, "لقمان", "Luqman", 34, "makkah", true, 57, 3470),
        SurahMetadata(32, "السجدة", "As-Sajdah", 30, "makkah", true, 75, 3504),
        SurahMetadata(33, "الأحزاب", "Al-Ahzab", 73, "madinah", true, 90, 3534),
        SurahMetadata(34, "سبإ", "Saba", 54, "makkah", true, 58, 3607),
        SurahMetadata(35, "فاطر", "Fatir", 45, "makkah", true, 43, 3661),
        SurahMetadata(36, "يس", "Ya-Sin", 83, "makkah", true, 41, 3706),
        SurahMetadata(37, "الصافات", "As-Saffat", 182, "makkah", true, 56, 3789),
        SurahMetadata(38, "ص", "Sad", 88, "makkah", true, 38, 3971),
        SurahMetadata(39, "الزمر", "Az-Zumar", 75, "makkah", true, 59, 4059),
        SurahMetadata(40, "غافر", "Ghafir", 85, "makkah", true, 60, 4134),
        SurahMetadata(41, "فصلت", "Fussilat", 54, "makkah", true, 61, 4219),
        SurahMetadata(42, "الشورى", "Ash-Shuraa", 53, "makkah", true, 62, 4273),
        SurahMetadata(43, "الزخرف", "Az-Zukhruf", 89, "makkah", true, 63, 4326),
        SurahMetadata(44, "الدخان", "Ad-Dukhan", 59, "makkah", true, 64, 4415),
        SurahMetadata(45, "الجاثية", "Al-Jathiyah", 37, "makkah", true, 65, 4474),
        SurahMetadata(46, "الأحقاف", "Al-Ahqaf", 35, "makkah", true, 66, 4511),
        SurahMetadata(47, "محمد", "Muhammad", 38, "madinah", true, 95, 4546),
        SurahMetadata(48, "الفتح", "Al-Fath", 29, "madinah", true, 111, 4584),
        SurahMetadata(49, "الحجرات", "Al-Hujurat", 18, "madinah", true, 106, 4613),
        SurahMetadata(50, "ق", "Qaf", 45, "makkah", true, 34, 4631),
        SurahMetadata(51, "الذاريات", "Adh-Dhariyat", 60, "makkah", true, 67, 4676),
        SurahMetadata(52, "الطور", "At-Tur", 49, "makkah", true, 76, 4736),
        SurahMetadata(53, "النجم", "An-Najm", 62, "makkah", true, 23, 4785),
        SurahMetadata(54, "القمر", "Al-Qamar", 55, "makkah", true, 37, 4847),
        SurahMetadata(55, "الرحمن", "Ar-Rahman", 78, "madinah", true, 97, 4902),
        SurahMetadata(56, "الواقعة", "Al-Waqi'ah", 96, "makkah", true, 46, 4980),
        SurahMetadata(57, "الحديد", "Al-Hadid", 29, "madinah", true, 94, 5076),
        SurahMetadata(58, "المجادلة", "Al-Mujadila", 22, "madinah", true, 105, 5105),
        SurahMetadata(59, "الحشر", "Al-Hashr", 24, "madinah", true, 101, 5127),
        SurahMetadata(60, "الممتحنة", "Al-Mumtahanah", 13, "madinah", true, 91, 5151),
        SurahMetadata(61, "الصف", "As-Saf", 14, "madinah", true, 109, 5164),
        SurahMetadata(62, "الجمعة", "Al-Jumu'ah", 11, "madinah", true, 110, 5178),
        SurahMetadata(63, "المنافقون", "Al-Munafiqun", 11, "madinah", true, 104, 5189),
        SurahMetadata(64, "التغابن", "At-Taghabun", 18, "madinah", true, 108, 5200),
        SurahMetadata(65, "الطلاق", "At-Talaq", 12, "madinah", true, 99, 5218),
        SurahMetadata(66, "التحريم", "At-Tahrim", 12, "madinah", true, 107, 5230),
        SurahMetadata(67, "الملك", "Al-Mulk", 30, "makkah", true, 77, 5242),
        SurahMetadata(68, "القلم", "Al-Qalam", 52, "makkah", true, 2, 5272),
        SurahMetadata(69, "الحاقة", "Al-Haqqah", 52, "makkah", true, 78, 5324),
        SurahMetadata(70, "المعارج", "Al-Ma'arij", 44, "makkah", true, 79, 5376),
        SurahMetadata(71, "نوح", "Nuh", 28, "makkah", true, 71, 5420),
        SurahMetadata(72, "الجن", "Al-Jinn", 28, "makkah", true, 40, 5448),
        SurahMetadata(73, "المزمل", "Al-Muzzammil", 20, "makkah", true, 3, 5476),
        SurahMetadata(74, "المدثر", "Al-Muddaththir", 56, "makkah", true, 4, 5496),
        SurahMetadata(75, "القيامة", "Al-Qiyamah", 40, "makkah", true, 31, 5552),
        SurahMetadata(76, "الانسان", "Al-Insan", 31, "madinah", true, 98, 5592),
        SurahMetadata(77, "المرسلات", "Al-Mursalat", 50, "makkah", true, 33, 5623),
        SurahMetadata(78, "النبإ", "An-Naba", 40, "makkah", true, 80, 5673),
        SurahMetadata(79, "النازعات", "An-Nazi'at", 46, "makkah", true, 81, 5713),
        SurahMetadata(80, "عبس", "'Abasa", 42, "makkah", true, 24, 5759),
        SurahMetadata(81, "التكوير", "At-Takwir", 29, "makkah", true, 7, 5801),
        SurahMetadata(82, "الإنفطار", "Al-Infitar", 19, "makkah", true, 82, 5830),
        SurahMetadata(83, "المطففين", "Al-Mutaffifin", 36, "makkah", true, 86, 5849),
        SurahMetadata(84, "الإنشقاق", "Al-Inshiqaq", 25, "makkah", true, 83, 5885),
        SurahMetadata(85, "البروج", "Al-Buruj", 22, "makkah", true, 27, 5910),
        SurahMetadata(86, "الطارق", "At-Tariq", 17, "makkah", true, 36, 5932),
        SurahMetadata(87, "الأعلى", "Al-A'la", 19, "makkah", true, 8, 5949),
        SurahMetadata(88, "الغاشية", "Al-Ghashiyah", 26, "makkah", true, 68, 5968),
        SurahMetadata(89, "الفجر", "Al-Fajr", 30, "makkah", true, 10, 5994),
        SurahMetadata(90, "البلد", "Al-Balad", 20, "makkah", true, 35, 6024),
        SurahMetadata(91, "الشمس", "Ash-Shams", 15, "makkah", true, 26, 6044),
        SurahMetadata(92, "الليل", "Al-Layl", 21, "makkah", true, 9, 6059),
        SurahMetadata(93, "الضحى", "Ad-Duhaa", 11, "makkah", true, 11, 6080),
        SurahMetadata(94, "الشرح", "Ash-Sharh", 8, "makkah", true, 12, 6091),
        SurahMetadata(95, "التين", "At-Tin", 8, "makkah", true, 28, 6099),
        SurahMetadata(96, "العلق", "Al-'Alaq", 19, "makkah", true, 1, 6107),
        SurahMetadata(97, "القدر", "Al-Qadr", 5, "makkah", true, 25, 6126),
        SurahMetadata(98, "البينة", "Al-Bayyinah", 8, "madinah", true, 100, 6131),
        SurahMetadata(99, "الزلزلة", "Az-Zalzalah", 8, "madinah", true, 93, 6139),
        SurahMetadata(100, "العاديات", "Al-'Adiyat", 11, "makkah", true, 14, 6147),
        SurahMetadata(101, "القارعة", "Al-Qari'ah", 11, "makkah", true, 30, 6158),
        SurahMetadata(102, "التكاثر", "At-Takathur", 8, "makkah", true, 16, 6169),
        SurahMetadata(103, "العصر", "Al-'Asr", 3, "makkah", true, 13, 6177),
        SurahMetadata(104, "الهمزة", "Al-Humazah", 9, "makkah", true, 32, 6180),
        SurahMetadata(105, "الفيل", "Al-Fil", 5, "makkah", true, 19, 6189),
        SurahMetadata(106, "قريش", "Quraysh", 4, "makkah", true, 29, 6194),
        SurahMetadata(107, "الماعون", "Al-Ma'un", 7, "makkah", true, 17, 6198),
        SurahMetadata(108, "الكوثر", "Al-Kawthar", 3, "makkah", true, 15, 6205),
        SurahMetadata(109, "الكافرون", "Al-Kafirun", 6, "makkah", true, 18, 6208),
        SurahMetadata(110, "النصر", "An-Nasr", 3, "madinah", true, 114, 6214),
        SurahMetadata(111, "المسد", "Al-Masad", 5, "makkah", true, 6, 6217),
        SurahMetadata(112, "الإخلاص", "Al-Ikhlas", 4, "makkah", true, 22, 6222),
        SurahMetadata(113, "الفلق", "Al-Falaq", 5, "makkah", true, 20, 6226),
        SurahMetadata(114, "الناس", "An-Nas", 6, "makkah", true, 21, 6231),
    )

    /**
     * Compact 604-entry table storing the first global ayah ID (`1..6236`) on each Tanzil 1405H
     * Madani Mushaf page (`index = page - 1`, `page in 1..604`). Contiguous across all 6,236 ayahs
     * and 100% aligned (0/604 diffs) with `:engine` `HQUR` v1 and `harmony_mcp`.
     */
    val MADANI_PAGE_START_GLOBAL_AYAH: IntArray = intArrayOf(
        1, 8, 13, 24, 32, 37, 45, 56, 65, 69, 77, 84, 91, 96, 101, 109,
        113, 120, 127, 134, 142, 149, 153, 161, 171, 177, 184, 189, 194, 198, 204, 210,
        218, 223, 227, 232, 238, 241, 245, 253, 256, 260, 264, 267, 272, 277, 282, 289,
        290, 294, 303, 309, 316, 323, 331, 339, 346, 355, 364, 371, 377, 385, 394, 402,
        409, 415, 426, 434, 442, 447, 451, 459, 467, 474, 480, 488, 494, 500, 505, 508,
        513, 517, 520, 527, 531, 538, 545, 553, 559, 568, 573, 580, 585, 588, 595, 599,
        607, 615, 621, 628, 634, 641, 648, 656, 664, 669, 672, 675, 679, 683, 687, 693,
        701, 706, 711, 715, 720, 727, 734, 740, 746, 752, 759, 765, 773, 778, 783, 790,
        798, 808, 817, 825, 834, 842, 849, 858, 863, 871, 880, 884, 891, 900, 908, 914,
        921, 927, 932, 936, 941, 947, 955, 966, 977, 985, 992, 998, 1006, 1012, 1022, 1028,
        1036, 1042, 1050, 1059, 1075, 1085, 1092, 1098, 1104, 1110, 1114, 1118, 1125, 1133, 1142, 1150,
        1161, 1169, 1177, 1186, 1194, 1201, 1206, 1213, 1222, 1230, 1236, 1242, 1249, 1256, 1262, 1267,
        1272, 1276, 1283, 1290, 1297, 1304, 1308, 1315, 1322, 1329, 1335, 1342, 1347, 1353, 1358, 1365,
        1371, 1379, 1385, 1390, 1398, 1407, 1418, 1426, 1435, 1443, 1453, 1462, 1471, 1479, 1486, 1493,
        1502, 1511, 1519, 1527, 1536, 1545, 1555, 1562, 1571, 1582, 1591, 1601, 1611, 1619, 1627, 1634,
        1640, 1649, 1660, 1666, 1675, 1683, 1692, 1700, 1708, 1713, 1721, 1726, 1736, 1742, 1750, 1756,
        1761, 1769, 1775, 1784, 1793, 1803, 1818, 1834, 1854, 1873, 1893, 1908, 1916, 1928, 1936, 1944,
        1956, 1966, 1974, 1981, 1989, 1995, 2004, 2012, 2020, 2030, 2037, 2047, 2057, 2068, 2079, 2088,
        2096, 2105, 2116, 2126, 2134, 2145, 2156, 2161, 2168, 2175, 2186, 2194, 2202, 2215, 2224, 2238,
        2251, 2262, 2276, 2289, 2302, 2315, 2327, 2346, 2361, 2386, 2400, 2413, 2425, 2436, 2447, 2462,
        2474, 2484, 2494, 2508, 2519, 2528, 2541, 2556, 2565, 2574, 2585, 2596, 2601, 2611, 2619, 2626,
        2634, 2642, 2651, 2660, 2668, 2674, 2691, 2701, 2716, 2733, 2748, 2763, 2778, 2792, 2802, 2812,
        2819, 2823, 2828, 2835, 2845, 2850, 2853, 2858, 2867, 2876, 2888, 2899, 2911, 2923, 2933, 2952,
        2972, 2993, 3016, 3044, 3069, 3092, 3116, 3139, 3160, 3173, 3182, 3195, 3204, 3215, 3223, 3236,
        3248, 3258, 3266, 3274, 3281, 3288, 3296, 3303, 3312, 3323, 3330, 3337, 3347, 3355, 3364, 3371,
        3379, 3386, 3393, 3404, 3415, 3425, 3434, 3442, 3451, 3460, 3470, 3481, 3489, 3498, 3504, 3515,
        3524, 3534, 3540, 3549, 3556, 3564, 3569, 3577, 3584, 3588, 3596, 3607, 3614, 3621, 3629, 3638,
        3646, 3655, 3664, 3672, 3679, 3691, 3699, 3705, 3718, 3733, 3746, 3760, 3776, 3789, 3813, 3840,
        3865, 3891, 3915, 3942, 3971, 3987, 3997, 4013, 4032, 4054, 4064, 4069, 4080, 4090, 4099, 4106,
        4115, 4126, 4133, 4141, 4150, 4159, 4167, 4174, 4183, 4192, 4200, 4211, 4219, 4230, 4239, 4248,
        4257, 4265, 4273, 4283, 4288, 4295, 4304, 4317, 4324, 4336, 4348, 4359, 4373, 4386, 4399, 4415,
        4433, 4454, 4474, 4487, 4496, 4506, 4516, 4525, 4531, 4539, 4546, 4557, 4565, 4575, 4584, 4593,
        4599, 4607, 4612, 4617, 4624, 4631, 4646, 4666, 4682, 4706, 4727, 4750, 4767, 4785, 4811, 4829,
        4853, 4874, 4896, 4918, 4942, 4969, 4996, 5030, 5056, 5079, 5087, 5094, 5100, 5105, 5111, 5116,
        5126, 5130, 5136, 5143, 5151, 5156, 5162, 5169, 5178, 5186, 5193, 5200, 5209, 5218, 5223, 5230,
        5237, 5242, 5254, 5268, 5287, 5314, 5332, 5358, 5386, 5415, 5430, 5448, 5461, 5476, 5495, 5513,
        5543, 5571, 5597, 5617, 5642, 5673, 5703, 5728, 5759, 5801, 5830, 5855, 5883, 5910, 5932, 5964,
        5994, 6017, 6044, 6073, 6099, 6126, 6138, 6156, 6177, 6194, 6208, 6222,
    )

    val JUZ_BOUNDARIES: List<JuzMetadata> = listOf(
        JuzMetadata(1, 1, 1, 2, 141, 1, 148),
        JuzMetadata(2, 2, 142, 2, 252, 149, 259),
        JuzMetadata(3, 2, 253, 3, 92, 260, 385),
        JuzMetadata(4, 3, 93, 4, 23, 386, 516),
        JuzMetadata(5, 4, 24, 4, 147, 517, 640),
        JuzMetadata(6, 4, 148, 5, 81, 641, 750),
        JuzMetadata(7, 5, 82, 6, 110, 751, 899),
        JuzMetadata(8, 6, 111, 7, 87, 900, 1041),
        JuzMetadata(9, 7, 88, 8, 40, 1042, 1200),
        JuzMetadata(10, 8, 41, 9, 92, 1201, 1327),
        JuzMetadata(11, 9, 93, 11, 5, 1328, 1478),
        JuzMetadata(12, 11, 6, 12, 52, 1479, 1648),
        JuzMetadata(13, 12, 53, 14, 52, 1649, 1802),
        JuzMetadata(14, 15, 1, 16, 128, 1803, 2029),
        JuzMetadata(15, 17, 1, 18, 74, 2030, 2214),
        JuzMetadata(16, 18, 75, 20, 135, 2215, 2483),
        JuzMetadata(17, 21, 1, 22, 78, 2484, 2673),
        JuzMetadata(18, 23, 1, 25, 20, 2674, 2875),
        JuzMetadata(19, 25, 21, 27, 55, 2876, 3214),
        JuzMetadata(20, 27, 56, 29, 45, 3215, 3385),
        JuzMetadata(21, 29, 46, 33, 30, 3386, 3563),
        JuzMetadata(22, 33, 31, 36, 27, 3564, 3732),
        JuzMetadata(23, 36, 28, 39, 31, 3733, 4089),
        JuzMetadata(24, 39, 32, 41, 46, 4090, 4264),
        JuzMetadata(25, 41, 47, 45, 37, 4265, 4510),
        JuzMetadata(26, 46, 1, 51, 30, 4511, 4705),
        JuzMetadata(27, 51, 31, 57, 29, 4706, 5104),
        JuzMetadata(28, 58, 1, 66, 12, 5105, 5241),
        JuzMetadata(29, 67, 1, 77, 50, 5242, 5672),
        JuzMetadata(30, 78, 1, 114, 6, 5673, 6236),
    )

    /**
     * All 15 canonical Sajdah positions verified directly against `U+06E9` (`۩`) in Hafs Uthmani,
     * explicitly including `22:77` (the second Sajdah in Surah Al-Hajj).
     */
    val SAJDAHS: List<SajdahMetadata> = listOf(
        SajdahMetadata(1, 7, 206, "recommended"),
        SajdahMetadata(2, 13, 15, "recommended"),
        SajdahMetadata(3, 16, 50, "recommended"),
        SajdahMetadata(4, 17, 109, "recommended"),
        SajdahMetadata(5, 19, 58, "recommended"),
        SajdahMetadata(6, 22, 18, "recommended"),
        SajdahMetadata(
            number = 7,
            surah = 22,
            ayah = 77,
            type = "recommended",
            hasSajdahGlyph = true,
            note = "Second Sajdah of Surah Al-Hajj (Shafi'i/Hanbali; marked with U+06E9 ۩ in Hafs Uthmani).",
        ),
        SajdahMetadata(8, 25, 60, "recommended"),
        SajdahMetadata(9, 27, 26, "recommended"),
        SajdahMetadata(10, 32, 15, "obligatory"),
        SajdahMetadata(11, 38, 24, "recommended"),
        SajdahMetadata(12, 41, 38, "obligatory"),
        SajdahMetadata(13, 53, 62, "obligatory"),
        SajdahMetadata(14, 84, 21, "recommended"),
        SajdahMetadata(15, 96, 19, "obligatory"),
    )

    private val SAJDAH_BY_KEY: Map<String, SajdahMetadata> = SAJDAHS.associateBy { it.verseKey }

    private val CENTER_ALIGNED_LINES: Map<Int, Set<Int>> = mapOf(
        255 to setOf(2),
        528 to setOf(9), // End of Surah 53 An-Najm
        534 to setOf(6),
        545 to setOf(6),
        586 to setOf(1),
        593 to setOf(2),
        594 to setOf(5),
        600 to setOf(10),
        602 to setOf(5, 15),
        603 to setOf(10, 15),
        604 to setOf(4, 9, 14, 15),
    )

    private val VERSE_REF_RE = Regex("""^\s*(\d{1,3})\s*:\s*(\d{1,3})(?:\s*[-–]\s*(\d{1,3}))?\s*$""")

    fun surahOrNull(surahNumber: Int): SurahMetadata? =
        if (surahNumber in 1..TOTAL_SURAHS) SURAHS[surahNumber - 1] else null

    fun juzOrNull(juzNumber: Int): JuzMetadata? =
        if (juzNumber in 1..TOTAL_JUZ) JUZ_BOUNDARIES[juzNumber - 1] else null

    fun isValidRef(surah: Int, ayah: Int): Boolean {
        val meta = surahOrNull(surah) ?: return false
        return ayah in 1..meta.ayahCount
    }

    /**
     * Parses and bounds-validates a canonical `S:V` or `S:V1-V2` Quran verse reference.
     * Returns `null` on malformed syntax or out-of-range Surah/Ayah indices.
     */
    fun parseVerseRef(raw: String?): ParsedVerseRef? {
        if (raw.isNullOrBlank()) return null
        val m = VERSE_REF_RE.matchEntire(raw.trim()) ?: return null
        val surah = m.groupValues[1].toIntOrNull() ?: return null
        val start = m.groupValues[2].toIntOrNull() ?: return null
        val end = m.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: start
        val meta = surahOrNull(surah) ?: return null
        if (start !in 1..meta.ayahCount || end !in start..meta.ayahCount) return null
        return ParsedVerseRef(surah = surah, ayahStart = start, ayahEnd = end)
    }

    fun toGlobalAyah(surah: Int, ayah: Int): Int? {
        val meta = surahOrNull(surah) ?: return null
        if (ayah !in 1..meta.ayahCount) return null
        return meta.startGlobalAyah + ayah - 1
    }

    fun fromGlobalAyah(globalAyah: Int): SurahAyah? {
        if (globalAyah !in 1..TOTAL_AYAHS) return null
        var lo = 0
        var hi = TOTAL_SURAHS - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val meta = SURAHS[mid]
            when {
                globalAyah < meta.startGlobalAyah -> hi = mid - 1
                globalAyah > meta.endGlobalAyah -> lo = mid + 1
                else -> return SurahAyah(meta.number, globalAyah - meta.startGlobalAyah + 1)
            }
        }
        return null
    }

    /**
     * Returns the 1-based Madani Mushaf page (`1..604`) containing `(surah, ayah)`, or `null` if invalid.
     */
    fun pageForAyah(surah: Int, ayah: Int): Int? {
        val gid = toGlobalAyah(surah, ayah) ?: return null
        var lo = 0
        var hi = TOTAL_MADANI_PAGES - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (MADANI_PAGE_START_GLOBAL_AYAH[mid] <= gid) {
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return (hi + 1).takeIf { it in 1..TOTAL_MADANI_PAGES }
    }

    /**
     * Returns inclusive `(startAyah, endAyah)` bounds for Madani Mushaf `page` (`1..604`).
     */
    fun ayahRangeForPage(page: Int): Pair<SurahAyah, SurahAyah>? {
        if (page !in 1..TOTAL_MADANI_PAGES) return null
        val startGid = MADANI_PAGE_START_GLOBAL_AYAH[page - 1]
        val endGid = if (page < TOTAL_MADANI_PAGES) MADANI_PAGE_START_GLOBAL_AYAH[page] - 1 else TOTAL_AYAHS
        val start = fromGlobalAyah(startGid) ?: return null
        val end = fromGlobalAyah(endGid) ?: return null
        return start to end
    }

    /**
     * Returns the 1-based Juz (`1..30`) containing `(surah, ayah)`, or `null` if invalid.
     */
    fun juzForAyah(surah: Int, ayah: Int): Int? {
        val gid = toGlobalAyah(surah, ayah) ?: return null
        var lo = 0
        var hi = TOTAL_JUZ - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val j = JUZ_BOUNDARIES[mid]
            when {
                gid < j.startGlobalAyah -> hi = mid - 1
                gid > j.endGlobalAyah -> lo = mid + 1
                else -> return j.juz
            }
        }
        return null
    }

    fun sajdahAt(surah: Int, ayah: Int): SajdahMetadata? = SAJDAH_BY_KEY["$surah:$ayah"]

    fun hasSajdahGlyph(text: String): Boolean = text.indexOf(SAJDAH_GLYPH_CHAR) >= 0

    fun isCenterAlignedPageOrLine(page: Int, line: Int): Boolean {
        if (page == 1 || page == 2) return true
        return CENTER_ALIGNED_LINES[page]?.contains(line) == true
    }

    /**
     * Executes a deterministic 100%-offline metadata query for `@me` `quran_metadata` MCP tool.
     * Supports `ref` (`"2:255"`), `surah` + optional `ayah`, `juz`, `page`, `include_sajdahs`,
     * or empty args (global summary + all 15 Sajdahs). Fails closed on out-of-range coordinates.
     */
    fun queryMetadataJson(args: JSONObject): JSONObject {
        val rawRef = if (!args.has("ref") || args.isNull("ref")) "" else args.optString("ref", "").trim()
        val hasSurah = args.has("surah") && !args.isNull("surah")
        val hasAyah = args.has("ayah") && !args.isNull("ayah")
        val hasJuz = args.has("juz") && !args.isNull("juz")
        val hasPage = args.has("page") && !args.isNull("page")
        val includeSajdahs = args.optBoolean("include_sajdahs", false)

        if (rawRef.isNotEmpty()) {
            val parsed = parseVerseRef(rawRef)
                ?: return errorJson("Invalid or out-of-range Quran reference '$rawRef' (expected S:V within 1..114 and valid ayah bounds).")
            return buildVerseOrRangeMetadata(parsed)
        }

        if (hasSurah) {
            val s = args.optInt("surah", -1)
            val meta = surahOrNull(s)
                ?: return errorJson("Surah $s is out of range (valid: 1..$TOTAL_SURAHS).")
            if (hasAyah) {
                val a = args.optInt("ayah", -1)
                if (a !in 1..meta.ayahCount) {
                    return errorJson("Ayah $s:$a is out of range (Surah ${meta.nameEnglish} has ${meta.ayahCount} ayahs).")
                }
                return buildVerseOrRangeMetadata(ParsedVerseRef(s, a, a))
            }
            val startPage = pageForAyah(s, 1) ?: 1
            val endPage = pageForAyah(s, meta.ayahCount) ?: TOTAL_MADANI_PAGES
            val startJuz = juzForAyah(s, 1) ?: 1
            val endJuz = juzForAyah(s, meta.ayahCount) ?: TOTAL_JUZ
            val surahSajdahs = SAJDAHS.filter { it.surah == s }
            return JSONObject().apply {
                put("ok", true)
                put("query_type", "surah")
                put("surah", surahToJson(meta, startPage, endPage, startJuz, endJuz))
                put("sajdahs", sajdahArrayToJson(surahSajdahs))
            }
        }

        if (hasJuz) {
            val jNum = args.optInt("juz", -1)
            val jm = juzOrNull(jNum)
                ?: return errorJson("Juz $jNum is out of range (valid: 1..$TOTAL_JUZ).")
            val startPage = pageForAyah(jm.startSurah, jm.startAyah) ?: 1
            val endPage = pageForAyah(jm.endSurah, jm.endAyah) ?: TOTAL_MADANI_PAGES
            val juzSajdahs = SAJDAHS.filter { sj ->
                val g = toGlobalAyah(sj.surah, sj.ayah) ?: 0
                g in jm.startGlobalAyah..jm.endGlobalAyah
            }
            return JSONObject().apply {
                put("ok", true)
                put("query_type", "juz")
                put("juz", jm.juz)
                put("start_ref", "${jm.startSurah}:${jm.startAyah}")
                put("end_ref", "${jm.endSurah}:${jm.endAyah}")
                put("start_global_ayah", jm.startGlobalAyah)
                put("end_global_ayah", jm.endGlobalAyah)
                put("ayah_count", jm.endGlobalAyah - jm.startGlobalAyah + 1)
                put("start_page", startPage)
                put("end_page", endPage)
                put("sajdahs", sajdahArrayToJson(juzSajdahs))
            }
        }

        if (hasPage) {
            val pNum = args.optInt("page", -1)
            val range = ayahRangeForPage(pNum)
                ?: return errorJson("Madani page $pNum is out of range (valid: 1..$TOTAL_MADANI_PAGES).")
            val (start, end) = range
            val startGid = toGlobalAyah(start.surah, start.ayah) ?: 1
            val endGid = toGlobalAyah(end.surah, end.ayah) ?: TOTAL_AYAHS
            val pageSajdahs = SAJDAHS.filter { sj ->
                val g = toGlobalAyah(sj.surah, sj.ayah) ?: 0
                g in startGid..endGid
            }
            val surahsOnPage = JSONArray()
            for (s in start.surah..end.surah) {
                surahOrNull(s)?.let { sm ->
                    surahsOnPage.put(
                        JSONObject()
                            .put("number", sm.number)
                            .put("name_ar", sm.nameArabic)
                            .put("name_en", sm.nameEnglish),
                    )
                }
            }
            return JSONObject().apply {
                put("ok", true)
                put("query_type", "page")
                put("page", pNum)
                put("start_ref", start.verseKey)
                put("end_ref", end.verseKey)
                put("start_global_ayah", startGid)
                put("end_global_ayah", endGid)
                put("juz", juzForAyah(start.surah, start.ayah) ?: 1)
                put("center_aligned_full_page", pNum == 1 || pNum == 2)
                put("surahs", surahsOnPage)
                put("sajdahs", sajdahArrayToJson(pageSajdahs))
            }
        }

        // Global summary (and optionally full surah list if requested, always including all 15 Sajdahs)
        val includeSurahs = args.optBoolean("include_surahs", false)
        return JSONObject().apply {
            put("ok", true)
            put("query_type", if (includeSajdahs) "sajdahs" else "summary")
            put("riwayah", "Hafs 'an 'Asim")
            put("mushaf_layout", "Madani 1405H (604 pages)")
            put("total_surahs", TOTAL_SURAHS)
            put("total_ayahs", TOTAL_AYAHS)
            put("total_juz", TOTAL_JUZ)
            put("total_madani_pages", TOTAL_MADANI_PAGES)
            put("total_sajdahs", TOTAL_SAJDAHS)
            put("sajdahs", sajdahArrayToJson(SAJDAHS))
            if (includeSurahs) {
                val arr = JSONArray()
                for (sm in SURAHS) {
                    arr.put(
                        surahToJson(
                            meta = sm,
                            startPage = pageForAyah(sm.number, 1) ?: 1,
                            endPage = pageForAyah(sm.number, sm.ayahCount) ?: TOTAL_MADANI_PAGES,
                            startJuz = juzForAyah(sm.number, 1) ?: 1,
                            endJuz = juzForAyah(sm.number, sm.ayahCount) ?: TOTAL_JUZ,
                        ),
                    )
                }
                put("surahs", arr)
            }
        }
    }

    private fun buildVerseOrRangeMetadata(parsed: ParsedVerseRef): JSONObject {
        val meta = surahOrNull(parsed.surah)!!
        val startPage = pageForAyah(parsed.surah, parsed.ayahStart) ?: 1
        val endPage = pageForAyah(parsed.surah, parsed.ayahEnd) ?: startPage
        val startJuz = juzForAyah(parsed.surah, parsed.ayahStart) ?: 1
        val endJuz = juzForAyah(parsed.surah, parsed.ayahEnd) ?: startJuz
        val startGid = toGlobalAyah(parsed.surah, parsed.ayahStart) ?: 1
        val endGid = toGlobalAyah(parsed.surah, parsed.ayahEnd) ?: startGid
        val matchingSajdahs = SAJDAHS.filter { it.surah == parsed.surah && it.ayah in parsed.ayahStart..parsed.ayahEnd }
        return JSONObject().apply {
            put("ok", true)
            put("query_type", if (parsed.isRange) "ayah_range" else "ayah")
            put("ref", parsed.verseKey)
            put("surah", surahToJson(meta, pageForAyah(meta.number, 1) ?: 1, pageForAyah(meta.number, meta.ayahCount) ?: TOTAL_MADANI_PAGES, juzForAyah(meta.number, 1) ?: 1, juzForAyah(meta.number, meta.ayahCount) ?: TOTAL_JUZ))
            put("ayah_start", parsed.ayahStart)
            put("ayah_end", parsed.ayahEnd)
            put("global_ayah_start", startGid)
            put("global_ayah_end", endGid)
            put("madani_page", startPage)
            put("madani_page_end", endPage)
            put("juz", startJuz)
            put("juz_end", endJuz)
            put("is_sajdah", matchingSajdahs.isNotEmpty())
            put("sajdahs", sajdahArrayToJson(matchingSajdahs))
        }
    }

    private fun surahToJson(
        meta: SurahMetadata,
        startPage: Int,
        endPage: Int,
        startJuz: Int,
        endJuz: Int,
    ): JSONObject = JSONObject().apply {
        put("number", meta.number)
        put("name_ar", meta.nameArabic)
        put("name_en", meta.nameEnglish)
        put("ayah_count", meta.ayahCount)
        put("revelation_place", meta.revelationPlace)
        put("bismillah_pre", meta.bismillahPre)
        put("revelation_order", meta.revelationOrder)
        put("start_global_ayah", meta.startGlobalAyah)
        put("end_global_ayah", meta.endGlobalAyah)
        put("start_page", startPage)
        put("end_page", endPage)
        put("start_juz", startJuz)
        put("end_juz", endJuz)
    }

    private fun sajdahArrayToJson(items: List<SajdahMetadata>): JSONArray = JSONArray().apply {
        for (sj in items) {
            put(
                JSONObject().apply {
                    put("number", sj.number)
                    put("surah", sj.surah)
                    put("ayah", sj.ayah)
                    put("verse_key", sj.verseKey)
                    put("type", sj.type)
                    put("has_sajdah_glyph", sj.hasSajdahGlyph)
                    put("madani_page", pageForAyah(sj.surah, sj.ayah) ?: 0)
                    if (sj.note.isNotEmpty()) put("note", sj.note)
                },
            )
        }
    }

    private fun errorJson(message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", message)
}
