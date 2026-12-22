// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Pure-Kotlin, zero-dependency ISO/IEC 18004 QR Code matrix encoder (Byte Mode, Error Correction
 * Level L, Versions 1..10 up to 271 UTF-8 bytes).
 *
 * Powers offline QR pairing in Harmony API Hub with zero third-party camera/MLKit dependencies
 * and full host-JVM testability.
 */
data class QrMatrix(
    val version: Int,
    val size: Int,
    val modules: BooleanArray,
) {
    operator fun get(x: Int, y: Int): Boolean {
        if (x !in 0 until size || y !in 0 until size) return false
        return modules[y * size + x]
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return version == other.version && size == other.size && modules.contentEquals(other.modules)
    }

    override fun hashCode(): Int {
        var r = version
        r = 31 * r + size
        r = 31 * r + modules.contentHashCode()
        return r
    }
}

object QrCodeEncoder {

    // ISO/IEC 18004 EC Level L table for Versions 1..10:
    // (totalCodewords, ecCodewordsPerBlock, group1Blocks, group1DataCw, group2Blocks, group2DataCw)
    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1Data: Int,
        val g2Blocks: Int,
        val g2Data: Int,
    ) {
        val totalDataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
        val maxByteCapacity: Int
            get() {
                val countBits = if (version <= 9) 8 else 16
                return (totalDataCodewords * 8 - 4 - countBits) / 8
            }
    }

    private val VERSION_SPECS = arrayOf(
        VersionSpec(1, 26, 7, 1, 19, 0, 0),
        VersionSpec(2, 44, 10, 1, 34, 0, 0),
        VersionSpec(3, 70, 15, 1, 55, 0, 0),
        VersionSpec(4, 100, 20, 1, 80, 0, 0),
        VersionSpec(5, 134, 26, 1, 108, 0, 0),
        VersionSpec(6, 172, 18, 2, 68, 0, 0),
        VersionSpec(7, 196, 20, 2, 78, 0, 0),
        VersionSpec(8, 242, 24, 2, 97, 0, 0),
        VersionSpec(9, 292, 30, 2, 116, 0, 0),
        VersionSpec(10, 346, 18, 2, 68, 2, 69),
    )

    private val ALIGNMENT_CENTERS = arrayOf(
        intArrayOf(), // v1
        intArrayOf(6, 18), // v2
        intArrayOf(6, 22), // v3
        intArrayOf(6, 26), // v4
        intArrayOf(6, 30), // v5
        intArrayOf(6, 34), // v6
        intArrayOf(6, 22, 38), // v7
        intArrayOf(6, 24, 42), // v8
        intArrayOf(6, 26, 46), // v9
        intArrayOf(6, 28, 50), // v10
    )

    // Precomputed 15-bit format info for EC Level L (indicator 01) across masks 0..7 (masked with 0x5412)
    private val FORMAT_INFO_L = intArrayOf(
        0x77C4,
        0x72F3,
        0x7DAA,
        0x789D,
        0x662F,
        0x6318,
        0x6C41,
        0x6976,
    )

    // Precomputed 18-bit version info for Versions 7..10
    private val VERSION_INFO_7_TO_10 = intArrayOf(
        0x07C94, // v7
        0x085BC, // v8
        0x09A99, // v9
        0x0A4D3, // v10
    )

    const val MAX_PAYLOAD_BYTES: Int = 271

    /**
     * Encodes [text] as UTF-8 Byte-Mode QR matrix (EC Level L).
     * Throws [IllegalArgumentException] if empty or larger than [MAX_PAYLOAD_BYTES].
     */
    fun encode(text: String): QrMatrix {
        val data = text.toByteArray(Charsets.UTF_8)
        require(data.isNotEmpty()) { "QR payload must not be empty" }
        val spec = VERSION_SPECS.firstOrNull { data.size <= it.maxByteCapacity }
            ?: throw IllegalArgumentException("QR payload too large (${data.size} B > $MAX_PAYLOAD_BYTES B)")

        val dataCodewords = buildDataCodewords(data, spec)
        val finalCodewords = interleaveWithEcc(dataCodewords, spec)
        val size = spec.version * 4 + 17

        val baseModules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)
        placeFunctionPatterns(spec.version, size, baseModules, isFunction)
        placeDataBits(size, finalCodewords, baseModules, isFunction)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = baseModules
        for (mask in 0 until 8) {
            val candidate = baseModules.copyOf()
            applyMask(size, candidate, isFunction, mask)
            drawFormatBits(size, candidate, FORMAT_INFO_L[mask])
            if (spec.version >= 7) {
                drawVersionBits(size, candidate, VERSION_INFO_7_TO_10[spec.version - 7])
            }
            val penalty = computePenalty(size, candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestModules = candidate
            }
        }
        // Keep bestMask referenced cleanly
        if (bestMask < 0) bestModules = baseModules
        return QrMatrix(version = spec.version, size = size, modules = bestModules)
    }

    private fun buildDataCodewords(data: ByteArray, spec: VersionSpec): IntArray {
        val totalBits = spec.totalDataCodewords * 8
        val bits = BooleanArray(totalBits)
        var pos = 0

        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                if (pos < totalBits) {
                    bits[pos++] = ((value ushr i) and 1) != 0
                }
            }
        }

        // Byte mode indicator (0100)
        appendBits(0b0100, 4)
        // Character count indicator (8 bits for v1..9, 16 bits for v10)
        appendBits(data.size, if (spec.version <= 9) 8 else 16)
        for (b in data) {
            appendBits(b.toInt() and 0xFF, 8)
        }
        // Up to 4 terminator zero bits
        val term = minOf(4, totalBits - pos)
        pos += term
        // Align to byte boundary
        val rem = pos % 8
        if (rem != 0) pos += (8 - rem)
        // Alternate pad codewords 0xEC, 0x11
        var padIdx = 0
        while (pos + 8 <= totalBits) {
            appendBits(if ((padIdx++ and 1) == 0) 0xEC else 0x11, 8)
        }

        val out = IntArray(spec.totalDataCodewords)
        for (i in out.indices) {
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or if (bits[i * 8 + b]) 1 else 0
            }
            out[i] = v
        }
        return out
    }

    private fun interleaveWithEcc(dataCw: IntArray, spec: VersionSpec): IntArray {
        val totalBlocks = spec.g1Blocks + spec.g2Blocks
        val dataBlocks = ArrayList<IntArray>(totalBlocks)
        val eccBlocks = ArrayList<IntArray>(totalBlocks)
        val genPoly = reedSolomonGenerator(spec.ecPerBlock)

        var offset = 0
        repeat(spec.g1Blocks) {
            val blk = dataCw.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            dataBlocks += blk
            eccBlocks += reedSolomonRemainder(blk, genPoly)
        }
        repeat(spec.g2Blocks) {
            val blk = dataCw.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            dataBlocks += blk
            eccBlocks += reedSolomonRemainder(blk, genPoly)
        }

        val result = IntArray(spec.totalCodewords)
        var idx = 0
        val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
        for (i in 0 until maxDataLen) {
            for (blk in dataBlocks) {
                if (i < blk.size) result[idx++] = blk[i]
            }
        }
        for (i in 0 until spec.ecPerBlock) {
            for (ecc in eccBlocks) {
                result[idx++] = ecc[i]
            }
        }
        return result
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a
        var y = b
        var res = 0
        while (y != 0) {
            if ((y and 1) != 0) res = res xor x
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
            y = y ushr 1
        }
        return res
    }

    private fun reedSolomonGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        var root = 1
        repeat(degree) {
            val next = IntArray(poly.size + 1)
            for (i in poly.indices) {
                next[i] = next[i] xor poly[i]
                next[i + 1] = next[i + 1] xor gfMul(poly[i], root)
            }
            poly = next
            root = gfMul(root, 2)
        }
        // Drop leading x^degree coefficient (= 1)
        return poly.copyOfRange(1, poly.size)
    }

    private fun reedSolomonRemainder(data: IntArray, gen: IntArray): IntArray {
        val rem = IntArray(gen.size)
        for (b in data) {
            val factor = b xor rem[0]
            System.arraycopy(rem, 1, rem, 0, rem.size - 1)
            rem[rem.lastIndex] = 0
            for (i in gen.indices) {
                rem[i] = rem[i] xor gfMul(gen[i], factor)
            }
        }
        return rem
    }

    private fun setFunc(size: Int, modules: BooleanArray, isFunc: BooleanArray, x: Int, y: Int, dark: Boolean) {
        if (x in 0 until size && y in 0 until size) {
            modules[y * size + x] = dark
            isFunc[y * size + x] = true
        }
    }

    private fun drawFinder(size: Int, modules: BooleanArray, isFunc: BooleanArray, cx: Int, cy: Int) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                val dark = dist != 2 && dist != 4
                setFunc(size, modules, isFunc, cx + dx, cy + dy, dark)
            }
        }
    }

    private fun drawAlignment(size: Int, modules: BooleanArray, isFunc: BooleanArray, cx: Int, cy: Int) {
        for (dy in -2..2) {
            for (dx in -2..2) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(size, modules, isFunc, cx + dx, cy + dy, dist != 1)
            }
        }
    }

    private fun placeFunctionPatterns(version: Int, size: Int, modules: BooleanArray, isFunc: BooleanArray) {
        // 3 Finder patterns + separators
        drawFinder(size, modules, isFunc, 3, 3)
        drawFinder(size, modules, isFunc, size - 4, 3)
        drawFinder(size, modules, isFunc, 3, size - 4)

        // Timing patterns
        for (i in 8 until size - 8) {
            val dark = (i and 1) == 0
            setFunc(size, modules, isFunc, i, 6, dark)
            setFunc(size, modules, isFunc, 6, i, dark)
        }

        // Alignment patterns
        val centers = ALIGNMENT_CENTERS[version - 1]
        for (cy in centers) {
            for (cx in centers) {
                val overlapsFinder =
                    (cx <= 8 && cy <= 8) ||
                        (cx >= size - 9 && cy <= 8) ||
                        (cx <= 8 && cy >= size - 9)
                if (!overlapsFinder) {
                    drawAlignment(size, modules, isFunc, cx, cy)
                }
            }
        }

        // Reserve format info strips + fixed dark module
        for (i in 0..8) {
            if (i != 6) {
                setFunc(size, modules, isFunc, 8, i, false)
                setFunc(size, modules, isFunc, i, 8, false)
            }
        }
        for (i in 0 until 8) {
            setFunc(size, modules, isFunc, size - 1 - i, 8, false)
        }
        for (i in 0 until 7) {
            setFunc(size, modules, isFunc, 8, size - 1 - i, false)
        }
        setFunc(size, modules, isFunc, 8, size - 8, true) // Dark module

        // Reserve version info areas for Versions 7..10
        if (version >= 7) {
            for (i in 0 until 6) {
                for (j in 0 until 3) {
                    setFunc(size, modules, isFunc, size - 11 + j, i, false)
                    setFunc(size, modules, isFunc, i, size - 11 + j, false)
                }
            }
        }
    }

    private fun placeDataBits(size: Int, codewords: IntArray, modules: BooleanArray, isFunc: BooleanArray) {
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right-- // Skip vertical timing column
            for (step in 0 until size) {
                val y = if (upward) (size - 1 - step) else step
                for (dx in 0..1) {
                    val x = right - dx
                    val idx = y * size + x
                    if (!isFunc[idx]) {
                        val dark = if (bitIdx < totalBits) {
                            val cw = codewords[bitIdx ushr 3]
                            ((cw ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[idx] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun applyMask(size: Int, modules: BooleanArray, isFunc: BooleanArray, mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (isFunc[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) modules[idx] = !modules[idx]
            }
        }
    }

    private fun drawFormatBits(size: Int, modules: BooleanArray, bits: Int) {
        // Bit 0 is LSB, bit 14 is MSB
        for (i in 0..5) {
            modules[i * size + 8] = ((bits ushr i) and 1) != 0
        }
        modules[7 * size + 8] = ((bits ushr 6) and 1) != 0
        modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
        modules[8 * size + 7] = ((bits ushr 8) and 1) != 0
        for (i in 9..14) {
            modules[8 * size + (14 - i)] = ((bits ushr i) and 1) != 0
        }
        for (i in 0..7) {
            modules[8 * size + (size - 1 - i)] = ((bits ushr i) and 1) != 0
        }
        for (i in 8..14) {
            modules[(size - 15 + i) * size + 8] = ((bits ushr i) and 1) != 0
        }
        modules[(size - 8) * size + 8] = true
    }

    private fun drawVersionBits(size: Int, modules: BooleanArray, bits: Int) {
        for (i in 0 until 18) {
            val dark = ((bits ushr i) and 1) != 0
            val a = size - 11 + (i % 3)
            val b = i / 3
            modules[b * size + a] = dark
            modules[a * size + b] = dark
        }
    }

    private fun computePenalty(size: Int, modules: BooleanArray): Int {
        var penalty = 0
        // Rule 1: adjacent runs >= 5
        for (y in 0 until size) {
            var runColor = modules[y * size]
            var runLen = 1
            for (x in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (x in 0 until size) {
            var runColor = modules[x]
            var runLen = 1
            for (y in 1 until size) {
                val c = modules[y * size + x]
                if (c == runColor) {
                    runLen++
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        // Rule 2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }
        // Rule 4: dark module balance
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val total = size * size
        val k = kotlin.math.abs(darkCount * 20 - total * 10) / total
        penalty += k * 10
        return penalty
    }
}
