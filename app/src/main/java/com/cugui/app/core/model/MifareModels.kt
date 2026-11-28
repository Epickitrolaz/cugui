package com.cugui.app.core.model

import com.cugui.app.core.protocol.ByteUtils

enum class MifareClassicType(val label: String) {
    NONE("Unknown"),
    MINI("Mini"),
    M1K("1K"),
    M2K("2K"),
    M4K("4K");

    fun sectorCount(isEv1: Boolean = false): Int = when (this) {
        MINI -> 5
        M1K -> if (isEv1) 18 else 16
        M2K -> 32
        M4K -> 40
        NONE -> 0
    }

    fun blockCount(isEv1: Boolean = false): Int = when (this) {
        MINI -> 20
        M1K -> if (isEv1) 72 else 64
        M2K -> 128
        M4K -> 256
        NONE -> 0
    }

    fun toTagType(): TagType = when (this) {
        MINI -> TagType.MIFARE_MINI
        M1K -> TagType.MIFARE_1K
        M2K -> TagType.MIFARE_2K
        M4K -> TagType.MIFARE_4K
        NONE -> TagType.UNKNOWN
    }

    companion object {
        fun fromTagType(tag: TagType): MifareClassicType = when (tag) {
            TagType.MIFARE_MINI -> MINI
            TagType.MIFARE_1K -> M1K
            TagType.MIFARE_2K -> M2K
            TagType.MIFARE_4K -> M4K
            else -> NONE
        }

        fun fromBlockCount(count: Int): MifareClassicType = when (count) {
            20 -> MINI
            64, 72 -> M1K
            128 -> M2K
            256 -> M4K
            else -> NONE
        }
    }
}

enum class NTLevel(val label: String) {
    STATIC("Static PRNG"),
    WEAK("Weak PRNG"),
    HARD("Hardened PRNG"),
    BACKDOOR("Backdoor (Static Encrypted)"),
    UNKNOWN("Unknown")
}

enum class DarksideResult(val label: String) {
    VULNERABLE("Vulnerable"),
    FIXED("Fixed"),
    CANT_FIX_NT("Cannot fix NT"),
    LUCK_AUTH_OK("Lucky auth OK"),
    NOT_SENDING_NACK("Not sending NACK"),
    TAG_CHANGED("Tag changed")
}

enum class KeyCheckMark {
    NONE,
    CHECKING,
    FOUND,
    FAILED,
    DISABLED
}

data class NTDistance(val uid: Long, val distance: Long)

data class NestedNonce(val nt: Long, val ntEnc: Long, val parity: Int)

data class DarksideData(
    val uid: Long,
    val nt1: Long,
    val par: Long,
    val ks1: Long,
    val nr: Long,
    val ar: Long
)

data class DetectionResult(
    val block: Int,
    val keyType: Int, // 0x60 or 0x61
    val isNested: Boolean,
    val uid: Long,
    val nt: Long,
    val nr: Long,
    val ar: Long
)

enum class ValueBlockOperator(val value: Int, val label: String) {
    DECREMENT(0xC0, "Decrement"),
    INCREMENT(0xC1, "Increment"),
    RESTORE(0xC2, "Restore")
}

object MifareClassicHelper {
    val defaultKeyValues: List<Long> = listOf(
        0xFFFFFFFFFFFFL,
        0xA0A1A2A3A4A5L,
        0xD3F7D3F7D3F7L,
        0x4B791BEA7BCCL,
        0x5C8FF9990DA2L,
        0xD01AFEEB890AL,
        0x75CCB59C9BEDL,
        0x6471A5EF2D1AL,
        0x4E3552426B32L,
        0xEF1232AB18A0L,
        0xB7BF0C13066EL,
        0x135B88A94B8BL,
        0x2A2C13CC242AL,
        0x5A7A52D5E20DL,
        0x314B49474956L,
        0x564C505F4D41L,
        0x021209197591L,
        0x484558414354L,
        0xEC0A9B1A9E06L,
        0x66B31E64CA4BL,
        0xE00000000000L,
        0x199404281970L,
        0x199404281998L,
        0x6A1987C40A21L,
        0x7F33625BC129L,
        0x484944204953L,
        0x204752454154L,
        0x3B7E4FD575ADL,
        0x11496F97752AL,
        0x000000000000L,
        0xB0B1B2B3B4B5L,
        0xAABBCCDDEEFFL,
        0x1A2B3C4D5E6FL,
        0x123456789ABCL,
        0x010203040506L,
        0x123456ABCDEFL,
        0xABCDEF123456L,
        0x4D3A99C351DDL,
        0x1A982C7E459AL,
        0x714C5C886E97L,
        0x587EE5F9350FL,
        0xA0478CC39091L,
        0x533CB6C723F6L,
        0x8FD0A4F256E9L,
        0x0000014B5C31L,
        0xB578F38A5C61L,
        0x96A301BCE267L
    )

    val backdoorKeyValues: List<Long> = listOf(
        0xA396EFA4E24FL,
        0xA31667A8CEC1L,
        0x518B3354E760L,
        0x73B9836CF168L
    )

    val defaultKeys: List<ByteArray> = defaultKeyValues.map { ByteUtils.u48ToBytes(it) }
    val backdoorKeys: List<ByteArray> = backdoorKeyValues.map { ByteUtils.u48ToBytes(it) }

    fun sectorTrailerBlock(sector: Int): Int =
        if (sector < 32) sector * 4 + 3 else 32 * 4 + (sector - 32) * 16 + 15

    fun blockCountInSector(sector: Int): Int = if (sector < 32) 4 else 16

    fun firstBlockOfSector(sector: Int): Int =
        if (sector < 32) sector * 4 else 32 * 4 + (sector - 32) * 16

    fun sectorOfBlock(block: Int): Int =
        if (block < 128) block / 4 else 32 + (block - 128) / 16

    fun isEv1(card: CardSave): Boolean {
        if (card.tag != TagType.MIFARE_1K || card.data.size <= 64) return false
        for (block in 64 until minOf(72, card.data.size)) {
            if (card.data[block].isNotEmpty()) return true
        }
        return false
    }
}

object MifareUltralightHelper {
    fun pageCount(type: TagType): Int = when (type) {
        TagType.ULTRALIGHT -> 16
        TagType.ULTRALIGHT_C -> 48
        TagType.ULTRALIGHT_11, TagType.NTAG_210 -> 20
        TagType.ULTRALIGHT_21, TagType.NTAG_212 -> 41
        TagType.NTAG_213 -> 45
        TagType.NTAG_215 -> 135
        TagType.NTAG_216 -> 231
        else -> 0
    }

    fun passwordPage(type: TagType): Int = when (type) {
        TagType.ULTRALIGHT_11, TagType.NTAG_210 -> 18
        TagType.ULTRALIGHT_21, TagType.NTAG_212 -> 39
        TagType.NTAG_213 -> 43
        TagType.NTAG_215 -> 133
        TagType.NTAG_216 -> 229
        else -> 0
    }

    fun hasCounters(type: TagType): Boolean = type in setOf(
        TagType.ULTRALIGHT_11, TagType.ULTRALIGHT_21,
        TagType.NTAG_210, TagType.NTAG_212,
        TagType.NTAG_213, TagType.NTAG_215, TagType.NTAG_216
    )

    fun counterCount(type: TagType): Int = when (type) {
        TagType.ULTRALIGHT_11, TagType.ULTRALIGHT_21 -> 3
        TagType.NTAG_210, TagType.NTAG_212, TagType.NTAG_213, TagType.NTAG_215, TagType.NTAG_216 -> 1
        else -> 0
    }

    fun typeFromVersion(version: ByteArray): TagType {
        if (version.size < 7) return TagType.ULTRALIGHT
        return when (version[6].toInt() and 0xFF) {
            0x0B, 0x00 -> TagType.ULTRALIGHT_11
            0x0E -> TagType.ULTRALIGHT_21
            0x0F -> TagType.NTAG_213
            0x11 -> TagType.NTAG_215
            0x13 -> TagType.NTAG_216
            else -> TagType.ULTRALIGHT
        }
    }

    fun swapUlcKeyOrder(key: ByteArray): ByteArray {
        if (key.size != 16) return key.copyOf()
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i] = key[7 - i]
            out[8 + i] = key[15 - i]
        }
        return out
    }
}
