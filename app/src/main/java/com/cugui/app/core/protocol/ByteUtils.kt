package com.cugui.app.core.protocol

import com.cugui.app.core.model.TagType

object ByteUtils {
    private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

    fun bytesToHex(bytes: ByteArray, spaced: Boolean = false): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * if (spaced) 3 else 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
            if (spaced && i < bytes.lastIndex) sb.append(' ')
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun isValidHex(hex: String): Boolean {
        val clean = hex.replace(" ", "").trim()
        return clean.isNotEmpty() && clean.length % 2 == 0 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun u16ToBytesBE(value: Int): ByteArray = byteArrayOf(
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    fun u32ToBytesBE(value: Long): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    fun u32ToBytesLE(value: Long): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )

    fun u48ToBytes(value: Long): ByteArray = byteArrayOf(
        ((value shr 40) and 0xFF).toByte(),
        ((value shr 32) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    fun bytesToU16BE(bytes: ByteArray, offset: Int = 0): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    fun bytesToU16LE(bytes: ByteArray, offset: Int = 0): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    fun bytesToU32BE(bytes: ByteArray, offset: Int = 0): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    fun bytesToU32LE(bytes: ByteArray, offset: Int = 0): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    fun bytesToU64BE(bytes: ByteArray, offset: Int = 0): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return v
    }

    fun bcc(data: ByteArray): Int {
        var res = 0
        for (b in data) res = res xor (b.toInt() and 0xFF)
        return res and 0xFF
    }

    fun evenParity32(v: Long): Int {
        var x = v and 0xFFFFFFFFL
        x = x xor (x ushr 16)
        x = x xor (x ushr 8)
        x = x xor (x ushr 4)
        x = x xor (x ushr 2)
        x = x xor (x ushr 1)
        return (x and 1L).toInt()
    }

    fun parityToInt(ntParErr: Int): Int {
        val b3 = (ntParErr shr 3) and 1
        val b2 = (ntParErr shr 2) and 1
        val b1 = (ntParErr shr 1) and 1
        val b0 = ntParErr and 1
        return b3 * 1000 + b2 * 100 + b1 * 10 + b0
    }

    private fun swapEndian32(x: Long): Long {
        var v = ((x ushr 8) and 0x00FF00FFL) or ((x and 0x00FF00FFL) shl 8)
        v = (v ushr 16) or (v shl 16)
        return v and 0xFFFFFFFFL
    }

    fun prngSuccessor(xIn: Long, steps: Int): Long {
        var x = swapEndian32(xIn and 0xFFFFFFFFL)
        var n = steps
        while (n > 0) {
            val bit = ((x ushr 16) xor (x ushr 18) xor (x ushr 19) xor (x ushr 21)) and 1L
            x = ((x ushr 1) or (bit shl 31)) and 0xFFFFFFFFL
            n--
        }
        return swapEndian32(x)
    }

    fun reconstructFullNt(data: ByteArray, offset: Int): Long {
        val nt = bytesToU16BE(data, offset).toLong()
        return ((nt shl 16) or prngSuccessor(nt, 16)) and 0xFFFFFFFFL
    }

    fun crc32(bytes: ByteArray, initial: Long = 0L): Long {
        var crc = 0xFFFFFFFFL - initial
        for (b in bytes) {
            var c = (crc xor (b.toLong() and 0xFF)) and 0xFF
            repeat(8) {
                c = if ((c and 1L) != 0L) 0xEDB88320L xor (c ushr 1) else c ushr 1
            }
            crc = (crc ushr 8) xor c
        }
        return (crc xor 0xFFFFFFFFL) and 0xFFFFFFFFL
    }

    fun uidSizeForLfTag(type: TagType): Int = when (type) {
        TagType.EM410X, TagType.EM410X_16, TagType.EM410X_32, TagType.EM410X_64 -> 5
        TagType.EM410X_ELECTRA -> 13
        TagType.HID_PROX -> 13
        TagType.VIKING -> 4
        TagType.JABLOTRON -> 5
        TagType.PAC -> 4
        TagType.IO_PROX -> 16
        TagType.IDTECK -> 8
        else -> 0
    }

    fun decodeHidProxSummary(bytes: ByteArray): String {
        if (bytes.size < 13) return bytesToHex(bytes, spaced = true)
        val hidType = bytes[0].toInt() and 0xFF
        val fc = bytesToU32BE(bytes, 1)
        val uid = bytes.copyOfRange(5, 10)
        val issueLevel = bytes[10].toInt() and 0xFF
        val oem = bytesToU16BE(bytes, 11)
        val cnHigh = uid[0].toLong() and 0xFF
        val cnLow = bytesToU32BE(uid, 1)
        val cardNum = (cnHigh shl 32) or cnLow
        val typeName = when (hidType) {
            1 -> "H10301 26-bit"
            2 -> "Indala 26-bit"
            3 -> "Corporate 1000 35-bit"
            4 -> "Corporate 1000 48-bit"
            5 -> "H10302 37-bit"
            6 -> "H10304 37-bit"
            else -> "Type $hidType"
        }
        return buildString {
            append("$cardNum ($typeName")
            if (fc != 0L) append(", FC: $fc")
            if (issueLevel != 0) append(", IL: $issueLevel")
            if (oem != 0) append(", OEM: $oem")
            append(")")
        }
    }

    fun decodeIoProxSummary(bytes: ByteArray): String {
        if (bytes.size < 4) return bytesToHex(bytes, spaced = true)
        val version = bytes[0].toInt() and 0xFF
        val fc = bytes[1].toInt() and 0xFF
        val cardNum = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        return "$cardNum (Ver: $version, FC: $fc)"
    }

    fun composeIoProx(version: Int, facilityCode: Int, cardNumber: Int): ByteArray {
        val high = (cardNumber shr 8) and 0xFF
        val low = cardNumber and 0xFF
        val checksum = 0xFF - ((0xF0 + facilityCode + version + high + low) and 0xFF)
        val data = ByteArray(16)
        data[0] = version.toByte()
        data[1] = facilityCode.toByte()
        data[2] = high.toByte()
        data[3] = low.toByte()
        val groups = intArrayOf(0, 0xF0, facilityCode, version, high, low, checksum)
        for (group in groups.indices) {
            for (bit in 0 until 9) {
                val value = if (bit == 8) (if (group == 0) 0 else 1) else ((groups[group] shr (7 - bit)) and 1)
                val pos = group * 9 + bit
                data[4 + pos / 8] = (data[4 + pos / 8].toInt() or (value shl (7 - pos % 8))).toByte()
            }
        }
        data[11] = (data[11].toInt() or 1).toByte()
        return data
    }
}
