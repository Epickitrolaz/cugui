package com.cugui.app.core.lf

import kotlin.math.roundToInt

/**
 * Analyses raw SAADC samples from the 125 kHz field (0..255, roughly 100 kHz
 * sampling on the Chameleon Ultra). Provides pulse statistics and a best-effort
 * EM4100 Manchester decoder for unknown LF tags.
 */
object LfScopeDecoder {

    private const val ASSUMED_SAMPLE_RATE = 100_000.0 // ~100 kHz PWM-derived SAADC

    data class Analysis(
        val sampleCount: Int,
        val min: Int,
        val max: Int,
        val mean: Double,
        val transitions: Int,
        val halfBitSamples: Int?,
        val estimatedBaud: Double?,
        val em4100Id: String?,
        val runHistogram: List<Pair<Int, Int>>,
        val notes: String
    )

    fun analyze(samples: ByteArray): Analysis {
        if (samples.isEmpty()) {
            return Analysis(0, 0, 0, 0.0, 0, null, null, null, emptyList(), "No samples captured")
        }
        val values = samples.map { it.toInt() and 0xFF }
        val min = values.min()
        val max = values.max()
        val mean = values.average()
        val threshold = (min + max) / 2

        val runs = mutableListOf<Pair<Boolean, Int>>()
        var high = values[0] >= threshold
        var run = 0
        var transitions = 0
        for (v in values) {
            val h = v >= threshold
            if (h == high) {
                run++
            } else {
                runs.add(high to run)
                transitions++
                high = h
                run = 1
            }
        }
        runs.add(high to run)

        val interior = runs.drop(1).dropLast(1).map { it.second }.filter { it > 0 }
        val histogram = interior.groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }
            .take(6)
            .map { it.key to it.value }

        val halfBit = estimateHalfBit(interior)
        val bitPeriod = halfBit?.let { it * 2 }
        val baud = bitPeriod?.takeIf { it > 0 }?.let { ASSUMED_SAMPLE_RATE / it }

        val em4100 = halfBit?.let { decodeEm4100(samples, threshold, it) }

        val notes = buildString {
            if (halfBit != null) {
                append("Half-bit ≈ $halfBit samples, bit period ≈ ${bitPeriod ?: 0} samples")
                if (baud != null) append(" (~${baud.roundToInt()} baud at ~100 kHz sampling)")
            } else {
                append("No stable pulse train detected")
            }
            if (em4100 != null) append("\nValid EM4100 frame found") else append("\nNo complete EM4100 frame in this capture")
        }

        return Analysis(
            sampleCount = samples.size,
            min = min,
            max = max,
            mean = mean,
            transitions = transitions,
            halfBitSamples = halfBit,
            estimatedBaud = baud,
            em4100Id = em4100,
            runHistogram = histogram,
            notes = notes
        )
    }

    private fun estimateHalfBit(lengths: List<Int>): Int? {
        if (lengths.isEmpty()) return null
        val sorted = lengths.sorted()
        val min = sorted.first()
        if (min < 2) return null
        // Use the median of the shortest cluster to reject jitter/noise.
        val cluster = sorted.filter { it <= min * 1.6 + 1 }
        return cluster[cluster.size / 2]
    }

    private fun decodeEm4100(samples: ByteArray, threshold: Int, halfBit: Int): String? {
        // Expand runs into half-bit levels, then pair them into Manchester bits.
        val runs = mutableListOf<Pair<Boolean, Int>>()
        var high = (samples[0].toInt() and 0xFF) >= threshold
        var run = 0
        for (b in samples) {
            val h = (b.toInt() and 0xFF) >= threshold
            if (h == high) {
                run++
            } else {
                runs.add(high to run)
                high = h
                run = 1
            }
        }
        runs.add(high to run)

        val halfBits = mutableListOf<Int>()
        for ((isHigh, length) in runs) {
            val n = (length.toDouble() / halfBit).roundToInt().coerceIn(1, 8)
            repeat(n) { halfBits.add(if (isHigh) 1 else 0) }
        }
        if (halfBits.size < 120) return null

        for (invert in booleanArrayOf(false, true)) {
            val bits = mutableListOf<Int>()
            var i = 0
            while (i + 1 < halfBits.size) {
                val a = halfBits[i]
                val b = halfBits[i + 1]
                val bit = when {
                    a == 1 && b == 0 -> if (invert) 0 else 1
                    a == 0 && b == 1 -> if (invert) 1 else 0
                    else -> {
                        i++
                        continue
                    }
                }
                bits.add(bit)
                i += 2
            }
            decodeFrame(bits)?.let { return it }
        }
        return null
    }

    private fun decodeFrame(bits: List<Int>): String? {
        // EM4100: 9 header 1s, 10 x (4 data + even parity), stop 0.
        for (start in 0..(bits.size - 60)) {
            var ok = true
            for (k in 0 until 9) {
                if (bits[start + k] != 1) {
                    ok = false
                    break
                }
            }
            if (!ok) continue

            var pos = start + 9
            val nibbles = mutableListOf<Int>()
            var parityOk = true
            for (n in 0 until 10) {
                if (pos + 5 > bits.size) {
                    parityOk = false
                    break
                }
                var value = 0
                var ones = 0
                for (b in 0 until 4) {
                    val bit = bits[pos + b]
                    value = (value shl 1) or bit
                    ones += bit
                }
                val parity = bits[pos + 4]
                ones += parity
                if (ones % 2 != 0) parityOk = false
                nibbles.add(value)
                pos += 5
            }
            if (!parityOk || nibbles.size != 10) continue

            val bytes = ByteArray(5)
            for (b in 0 until 5) {
                bytes[b] = (((nibbles[b * 2] shl 4) or nibbles[b * 2 + 1]) and 0xFF).toByte()
            }
            return bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        }
        return null
    }
}
