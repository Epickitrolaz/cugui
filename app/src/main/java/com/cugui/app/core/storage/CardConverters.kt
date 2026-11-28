package com.cugui.app.core.storage

import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import org.json.JSONArray
import org.json.JSONObject

object CardConverters {

    fun cardToJson(card: CardSave): JSONObject = JSONObject().apply {
        put("id", card.id)
        put("uid", card.uid)
        put("sak", card.sak)
        put("atqa", JSONArray(card.atqa.map { it.toInt() and 0xFF }))
        put("ats", JSONArray(card.ats.map { it.toInt() and 0xFF }))
        put("name", card.name)
        put("tag", card.tag.value)
        put("color", card.colorHex)
        put("data", JSONArray(card.data.map { block -> JSONArray(block.map { it.toInt() and 0xFF }) }))
        put("extra", JSONObject().apply {
            if (card.extraData.ultralightSignature.isNotEmpty()) {
                put("ultralightSignature", JSONArray(card.extraData.ultralightSignature.map { it.toInt() and 0xFF }))
            }
            if (card.extraData.ultralightVersion.isNotEmpty()) {
                put("ultralightVersion", JSONArray(card.extraData.ultralightVersion.map { it.toInt() and 0xFF }))
            }
            if (card.extraData.ultralightCounters.isNotEmpty()) {
                put("ultralightCounters", JSONArray(card.extraData.ultralightCounters))
            }
            if (card.extraData.iso7816Entries.isNotEmpty()) {
                put("iso7816", JSONArray().apply {
                    card.extraData.iso7816Entries.forEach { e ->
                        put(JSONObject().apply {
                            put("title", e.title)
                            put("apdu", e.apduHex)
                            put("response", e.responseHex)
                            e.sw?.let { put("sw", it) }
                            e.dataText?.let { put("text", it) }
                        })
                    }
                })
            }
        })
        card.folderId?.let { put("folderId", it) }
    }

    fun jsonToCard(obj: JSONObject): CardSave {
        val atqaArr = obj.optJSONArray("atqa") ?: JSONArray()
        val atsArr = obj.optJSONArray("ats") ?: JSONArray()
        val dataArr = obj.optJSONArray("data") ?: JSONArray()
        val extraObj = obj.optJSONObject("extra") ?: JSONObject()

        val atqa = ByteArray(atqaArr.length()) { atqaArr.getInt(it).toByte() }
        val ats = ByteArray(atsArr.length()) { atsArr.getInt(it).toByte() }
        val blocks = List(dataArr.length()) { b ->
            val arr = dataArr.getJSONArray(b)
            ByteArray(arr.length()) { i -> arr.getInt(i).toByte() }
        }
        val sigArr = extraObj.optJSONArray("ultralightSignature") ?: JSONArray()
        val verArr = extraObj.optJSONArray("ultralightVersion") ?: JSONArray()
        val cntArr = extraObj.optJSONArray("ultralightCounters") ?: JSONArray()
        val isoArr = extraObj.optJSONArray("iso7816") ?: JSONArray()
        val isoEntries = List(isoArr.length()) { i ->
            val o = isoArr.getJSONObject(i)
            Iso7816Entry(
                title = o.optString("title", "APDU"),
                apduHex = o.optString("apdu", ""),
                responseHex = o.optString("response", ""),
                sw = if (o.has("sw")) o.optString("sw") else null,
                dataText = if (o.has("text")) o.optString("text") else null
            )
        }

        return CardSave(
            id = obj.optString("id").ifEmpty { java.util.UUID.randomUUID().toString() },
            uid = obj.getString("uid"),
            sak = obj.optInt("sak", 0),
            atqa = atqa,
            ats = ats,
            name = obj.optString("name", obj.getString("uid")),
            tag = TagType.fromValue(obj.optInt("tag", 0)),
            data = blocks,
            colorHex = obj.optString("color", "#059669"),
            folderId = if (obj.has("folderId") && !obj.isNull("folderId")) obj.getString("folderId") else null,
            extraData = CardSaveExtra(
                ultralightSignature = ByteArray(sigArr.length()) { sigArr.getInt(it).toByte() },
                ultralightVersion = ByteArray(verArr.length()) { verArr.getInt(it).toByte() },
                ultralightCounters = List(cntArr.length()) { cntArr.getInt(it) },
                iso7816Entries = isoEntries
            )
        )
    }

    fun exportFlipperNfc(card: CardSave): String = buildString {
        appendLine("Filetype: Flipper NFC device")
        appendLine("Version: 4")
        val devType = when {
            card.tag.isMifareClassic -> "Mifare Classic"
            card.tag.isMifareUltralight -> "NTAG/Ultralight"
            else -> "ISO14443-3A"
        }
        appendLine("Device type: $devType")
        appendLine("UID: ${card.uid}")
        val atqaHex = if (card.atqa.size >= 2) {
            ByteUtils.bytesToHex(byteArrayOf(card.atqa[1], card.atqa[0]), spaced = true)
        } else "04 00"
        appendLine("ATQA: $atqaHex")
        appendLine("SAK: %02X".format(card.sak and 0xFF))
        if (card.tag.isMifareClassic) {
            val mfType = MifareClassicType.fromTagType(card.tag)
            appendLine("Mifare Classic type: ${mfType.label}")
            appendLine("Data format version: 2")
            card.data.forEachIndexed { idx, block ->
                val hex = if (block.isNotEmpty()) ByteUtils.bytesToHex(block, spaced = true) else "00 ".repeat(16).trim()
                appendLine("Block $idx: $hex")
            }
        } else if (card.tag.isMifareUltralight) {
            appendLine("Pages total: ${card.data.size}")
            card.data.forEachIndexed { idx, page ->
                val hex = if (page.isNotEmpty()) ByteUtils.bytesToHex(page, spaced = true) else "00 00 00 00"
                appendLine("Page $idx: $hex")
            }
        }
    }

    fun exportBinaryDump(card: CardSave): ByteArray {
        val total = card.data.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (b in card.data) {
            System.arraycopy(b, 0, out, pos, b.size)
            pos += b.size
        }
        return out
    }

    fun importBytesAuto(bytes: ByteArray, fileName: String = ""): CardSave {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val looksBinary = ext == "bin" || ext == "dump" || bytes.any { b ->
            val v = b.toInt() and 0xFF
            v < 0x09 || (v in 0x0E..0x1F)
        }
        if (looksBinary) {
            return importBinaryDump(bytes, fileName)
        }
        return importAuto(bytes.decodeToString(), fileName)
    }

    fun importBinaryDump(bytes: ByteArray, fileName: String = ""): CardSave {
        val classicTag = when (bytes.size) {
            320 -> TagType.MIFARE_MINI
            1024 -> TagType.MIFARE_1K
            2048 -> TagType.MIFARE_2K
            4096 -> TagType.MIFARE_4K
            else -> null
        }
        if (classicTag != null) {
            val blocks = List(bytes.size / 16) { idx -> bytes.copyOfRange(idx * 16, (idx + 1) * 16) }
            val b0 = blocks[0]
            val uid = ByteUtils.bytesToHex(b0.copyOfRange(0, 4), spaced = true)
            val sak = b0[5].toInt() and 0xFF
            val atqa = byteArrayOf(b0[7], b0[6])
            return CardSave(
                uid = uid,
                sak = sak,
                atqa = atqa,
                name = fileName.substringBeforeLast('.').ifEmpty { uid },
                tag = classicTag,
                data = blocks
            )
        }
        val ulTag = when (bytes.size) {
            64 -> TagType.ULTRALIGHT
            80 -> TagType.NTAG_210
            164 -> TagType.NTAG_212
            180 -> TagType.NTAG_213
            192 -> TagType.ULTRALIGHT_C
            540 -> TagType.NTAG_215
            924 -> TagType.NTAG_216
            else -> null
        }
        if (ulTag != null && bytes.size >= 16) {
            val pages = List(bytes.size / 4) { idx -> bytes.copyOfRange(idx * 4, (idx + 1) * 4) }
            val uid = ByteUtils.bytesToHex(
                byteArrayOf(bytes[0], bytes[1], bytes[2], bytes[4], bytes[5], bytes[6], bytes[7]),
                spaced = true
            )
            return CardSave(
                uid = uid,
                sak = 0x00,
                atqa = byteArrayOf(0x00, 0x44),
                name = fileName.substringBeforeLast('.').ifEmpty { uid },
                tag = ulTag,
                data = pages
            )
        }
        throw IllegalArgumentException("Unsupported binary dump size (${bytes.size} bytes)")
    }

    fun importAuto(text: String, fileName: String = ""): CardSave {
        val trimmed = text.trim()
        return when {
            trimmed.startsWith("{") -> {
                val obj = JSONObject(trimmed)
                if (obj.has("Card") && obj.has("blocks")) pm3JsonToCard(obj, fileName)
                else jsonToCard(obj)
            }
            trimmed.contains("Filetype: Flipper RFID") -> flipperRfidToCard(trimmed, fileName)
            trimmed.contains("Filetype: Flipper NFC") -> flipperNfcToCard(trimmed, fileName)
            trimmed.contains("+Sector:") -> mctToCard(trimmed, fileName)
            else -> throw IllegalArgumentException("Unrecognized card file format")
        }
    }

    fun pm3JsonToCard(obj: JSONObject, fileName: String = ""): CardSave {
        val cardObj = obj.getJSONObject("Card")
        val uid = cardObj.getString("UID")
        val sak = ByteUtils.hexToBytes(cardObj.getString("SAK"))[0].toInt() and 0xFF
        val atqaStr = cardObj.getString("ATQA").replace(" ", "")
        val atqa = byteArrayOf(
            atqaStr.substring(2, 4).toInt(16).toByte(),
            atqaStr.substring(0, 2).toInt(16).toByte()
        )
        val blocksObj = obj.getJSONObject("blocks")
        val blocks = mutableListOf<ByteArray>()
        var i = 0
        while (blocksObj.has(i.toString())) {
            blocks.add(ByteUtils.hexToBytes(blocksObj.getString(i.toString())))
            i++
        }
        val tag = if (blocks.isNotEmpty() && blocks[0].size == 16) {
            MifareClassicType.fromBlockCount(blocks.size).toTagType()
        } else TagType.UNKNOWN
        return CardSave(
            uid = ByteUtils.bytesToHex(ByteUtils.hexToBytes(uid), spaced = true),
            sak = sak,
            atqa = atqa,
            name = fileName.substringBeforeLast('.').ifEmpty { uid },
            tag = tag,
            data = blocks
        )
    }

    fun flipperNfcToCard(text: String, fileName: String = ""): CardSave {
        val uidMatch = Regex("""UID:\s+([\dA-Fa-f ]+)""").find(text)?.groupValues?.get(1)?.trim()
            ?: throw IllegalArgumentException("Missing UID in Flipper NFC file")
        val sakHex = Regex("""SAK:\s+([\dA-Fa-f ]+)""").find(text)?.groupValues?.get(1)?.trim() ?: "00"
        val atqaHex = Regex("""ATQA:\s+([\dA-Fa-f ]+)""").find(text)?.groupValues?.get(1)?.replace(" ", "") ?: "0400"
        val sak = ByteUtils.hexToBytes(sakHex)[0].toInt() and 0xFF
        val atqa = if (atqaHex.length >= 4) {
            byteArrayOf(atqaHex.substring(0, 2).toInt(16).toByte(), atqaHex.substring(2, 4).toInt(16).toByte())
        } else byteArrayOf(0x04, 0x00)

        val blocks = mutableListOf<ByteArray>()
        val pages = mutableListOf<ByteArray>()
        for (line in text.lines()) {
            when {
                line.startsWith("Block ") -> {
                    val hex = line.substringAfter(":").trim().replace('?', '0')
                    blocks.add(ByteUtils.hexToBytes(hex))
                }
                line.startsWith("Page ") -> {
                    val hex = line.substringAfter(":").trim().replace('?', '0')
                    pages.add(ByteUtils.hexToBytes(hex))
                }
            }
        }
        val data = if (blocks.isNotEmpty()) blocks else pages
        val tag = when {
            blocks.isNotEmpty() -> MifareClassicType.fromBlockCount(blocks.size).toTagType()
            pages.isNotEmpty() -> when (pages.size) {
                16 -> TagType.ULTRALIGHT
                20 -> TagType.NTAG_210
                41 -> TagType.NTAG_212
                45 -> TagType.NTAG_213
                48 -> TagType.ULTRALIGHT_C
                135 -> TagType.NTAG_215
                231 -> TagType.NTAG_216
                else -> TagType.ULTRALIGHT
            }
            else -> TagType.HF_14A_4
        }
        return CardSave(
            uid = uidMatch.uppercase(),
            sak = sak,
            atqa = atqa,
            name = fileName.substringBeforeLast('.').ifEmpty { uidMatch },
            tag = tag,
            data = data
        )
    }

    fun flipperRfidToCard(text: String, fileName: String = ""): CardSave {
        val typeStr = Regex("""Key type:\s+(.*)""").find(text)?.groupValues?.get(1)?.trim() ?: ""
        var uid = Regex("""Data:\s+([\dA-Fa-f ]+)""").find(text)?.groupValues?.get(1)?.trim() ?: ""
        val tag = when (typeStr) {
            "EM4100" -> TagType.EM410X_64
            "EM4100/32" -> TagType.EM410X_32
            "EM4100/16" -> TagType.EM410X_16
            "H10301" -> {
                val raw = ByteUtils.hexToBytes(uid)
                val full = ByteArray(13)
                full[0] = 1
                if (raw.isNotEmpty()) full[4] = raw[0]
                if (raw.size >= 3) {
                    full[8] = raw[1]
                    full[9] = raw[2]
                }
                uid = ByteUtils.bytesToHex(full, spaced = true)
                TagType.HID_PROX
            }
            else -> TagType.UNKNOWN
        }
        return CardSave(
            uid = uid.uppercase(),
            name = fileName.substringBeforeLast('.').ifEmpty { uid },
            tag = tag
        )
    }

    fun mctToCard(text: String, fileName: String = ""): CardSave {
        val blocks = text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("+Sector") }
            .map { ByteUtils.hexToBytes(it) }
        if (blocks.isEmpty() || blocks[0].size < 8) {
            throw IllegalArgumentException("Invalid MCT dump")
        }
        val b0 = blocks[0]
        val uid = ByteUtils.bytesToHex(b0.copyOfRange(0, 4), spaced = true)
        val sak = b0[5].toInt() and 0xFF
        val atqa = byteArrayOf(b0[7], b0[6])
        val tag = MifareClassicType.fromBlockCount(blocks.size).toTagType()
        return CardSave(
            uid = uid,
            sak = sak,
            atqa = atqa,
            name = fileName.substringBeforeLast('.').ifEmpty { uid },
            tag = tag,
            data = blocks
        )
    }
}
