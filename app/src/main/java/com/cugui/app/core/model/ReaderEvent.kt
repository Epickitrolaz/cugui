package com.cugui.app.core.model

/** One reader authentication attempt captured by the emulator's MF1 detection log. */
data class ReaderEvent(
    val timestamp: Long,
    val uid: Long,
    val block: Int,
    val keyType: Int, // 0x60 = Key A, 0x61 = Key B
    val isNested: Boolean,
    val nt: Long,
    val nr: Long,
    val ar: Long
) {
    /** Stable identity used to de-duplicate repeated polls of the firmware log. */
    val dedupeKey: String
        get() = "$uid|$block|$keyType|$nt|$nr|$ar"

    val sector: Int
        get() = if (block < 128) block / 4 else 32 + (block - 128) / 16

    val keyLetter: String
        get() = if (keyType == 0x61) "B" else "A"
}
