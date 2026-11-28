package com.cugui.app.core.verify

import com.cugui.app.core.model.CardSave
import com.cugui.app.core.protocol.ByteUtils

data class FieldDiff(val label: String, val left: String, val right: String)

data class BlockDiff(val index: Int, val left: ByteArray, val right: ByteArray) {
    val leftHex: String get() = if (left.isEmpty()) "— (missing)" else ByteUtils.bytesToHex(left, spaced = true)
    val rightHex: String get() = if (right.isEmpty()) "— (missing)" else ByteUtils.bytesToHex(right, spaced = true)
}

data class CardDiffResult(
    val left: CardSave,
    val right: CardSave,
    val fields: List<FieldDiff>,
    val blocks: List<BlockDiff>,
    val leftOnlyBlocks: Int,
    val rightOnlyBlocks: Int
) {
    val identical: Boolean
        get() = fields.isEmpty() && blocks.isEmpty() && leftOnlyBlocks == 0 && rightOnlyBlocks == 0

    val summary: String
        get() = if (identical) {
            "Identical: UID, header and all ${maxOf(left.data.size, right.data.size)} blocks/pages match."
        } else {
            buildString {
                append("${fields.size} header difference(s), ${blocks.size} block/page difference(s)")
                if (leftOnlyBlocks > 0) append(", $leftOnlyBlocks only on the left")
                if (rightOnlyBlocks > 0) append(", $rightOnlyBlocks only on the right")
            }
        }
}

object CardDiff {

    fun compare(left: CardSave, right: CardSave): CardDiffResult {
        val fields = mutableListOf<FieldDiff>()

        fun field(label: String, a: String, b: String) {
            if (a.trim().uppercase() != b.trim().uppercase()) {
                fields.add(FieldDiff(label, a.ifBlank { "—" }, b.ifBlank { "—" }))
            }
        }

        // Names are user metadata, not card data, so they are not part of clone verification.
        field("UID", left.uid, right.uid)
        field("Tag type", left.tag.displayName, right.tag.displayName)
        field("SAK", "%02X".format(left.sak), "%02X".format(right.sak))
        field("ATQA", ByteUtils.bytesToHex(left.atqa, spaced = true), ByteUtils.bytesToHex(right.atqa, spaced = true))
        field("ATS", ByteUtils.bytesToHex(left.ats, spaced = true), ByteUtils.bytesToHex(right.ats, spaced = true))
        field("Blocks / pages", "${left.data.size}", "${right.data.size}")
        field(
            "UL version",
            ByteUtils.bytesToHex(left.extraData.ultralightVersion, spaced = true),
            ByteUtils.bytesToHex(right.extraData.ultralightVersion, spaced = true)
        )
        field(
            "UL signature",
            ByteUtils.bytesToHex(left.extraData.ultralightSignature, spaced = true),
            ByteUtils.bytesToHex(right.extraData.ultralightSignature, spaced = true)
        )
        field(
            "UL counters",
            left.extraData.ultralightCounters.joinToString(","),
            right.extraData.ultralightCounters.joinToString(",")
        )
        field(
            "ISO7816 entries",
            "${left.extraData.iso7816Entries.size}",
            "${right.extraData.iso7816Entries.size}"
        )

        val max = maxOf(left.data.size, right.data.size)
        val blocks = mutableListOf<BlockDiff>()
        for (i in 0 until max) {
            val a = left.data.getOrNull(i) ?: ByteArray(0)
            val b = right.data.getOrNull(i) ?: ByteArray(0)
            if (!a.contentEquals(b)) {
                blocks.add(BlockDiff(i, a, b))
            }
        }
        val leftOnly = (0 until max).count { left.data.getOrNull(it)?.isNotEmpty() == true && right.data.getOrNull(it)?.isNotEmpty() != true }
        val rightOnly = (0 until max).count { right.data.getOrNull(it)?.isNotEmpty() == true && left.data.getOrNull(it)?.isNotEmpty() != true }

        return CardDiffResult(
            left = left,
            right = right,
            fields = fields,
            blocks = blocks,
            leftOnlyBlocks = leftOnly,
            rightOnlyBlocks = rightOnly
        )
    }
}
