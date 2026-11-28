package com.cugui.app.core.storage

import com.cugui.app.core.model.CardSave
import com.cugui.app.core.protocol.ByteUtils

data class DecodedNdefRecord(
    val kind: String,
    val type: String,
    val content: String
)

object NdefParser {
    private val URI_PREFIXES = listOf(
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:",
        "ftp://anonymous:anonymous@", "ftp://ftp.", "ftps://", "sftp://", "smb://",
        "nfs://", "ftp://", "dav://", "news:", "telnet://", "imap:", "rtsp://",
        "urn:", "pop:", "sip:", "sips:", "tftp:", "btspp://", "btl2cap://",
        "btgoep://", "tcpobex://", "irdaobex://", "file://", "urn:epc:id:",
        "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:", "urn:nfc:"
    )

    fun parseFromCard(card: CardSave): List<DecodedNdefRecord> {
        if (card.data.isEmpty()) return emptyList()
        val rawBytes = if (card.tag.isMifareUltralight) {
            // User memory starts at page 4
            if (card.data.size <= 4) return emptyList()
            card.data.drop(4).flatMap { it.toList() }.toByteArray()
        } else if (card.tag.isMifareClassic) {
            // Skip block 0 and sector trailers; simple TLV scan over sector 1+
            val out = ArrayList<Byte>()
            for (idx in 4 until card.data.size) {
                val isTrailer = if (idx < 128) idx % 4 == 3 else (idx - 128) % 16 == 15
                if (!isTrailer && card.data[idx].size == 16) {
                    card.data[idx].forEach { out.add(it) }
                }
            }
            out.toByteArray()
        } else {
            return emptyList()
        }

        val ndefPayload = extractNdefTlv(rawBytes) ?: return emptyList()
        return decodeMessage(ndefPayload)
    }

    fun extractNdefTlv(memory: ByteArray): ByteArray? {
        var i = 0
        while (i < memory.size) {
            val tag = memory[i++].toInt() and 0xFF
            when (tag) {
                0x00 -> continue // NULL TLV
                0xFE -> return null // Terminator TLV
                else -> {
                    if (i >= memory.size) return null
                    var len = memory[i++].toInt() and 0xFF
                    if (len == 0xFF) {
                        if (i + 1 >= memory.size) return null
                        len = ((memory[i].toInt() and 0xFF) shl 8) or (memory[i + 1].toInt() and 0xFF)
                        i += 2
                    }
                    if (i + len > memory.size) return null
                    if (tag == 0x03) {
                        return memory.copyOfRange(i, i + len)
                    }
                    i += len
                }
            }
        }
        return null
    }

    fun decodeMessage(message: ByteArray): List<DecodedNdefRecord> {
        if (message.isEmpty()) return emptyList()
        val records = mutableListOf<DecodedNdefRecord>()
        var offset = 0
        while (offset < message.size) {
            val header = message[offset++].toInt() and 0xFF
            val messageEnd = (header and 0x40) != 0
            val shortRecord = (header and 0x10) != 0
            val hasId = (header and 0x08) != 0
            val tnf = header and 0x07

            if (offset >= message.size) break
            val typeLen = message[offset++].toInt() and 0xFF
            val payloadLen = if (shortRecord) {
                if (offset >= message.size) break
                message[offset++].toInt() and 0xFF
            } else {
                if (offset + 4 > message.size) break
                val v = ByteUtils.bytesToU32BE(message, offset).toInt()
                offset += 4
                v
            }
            val idLen = if (hasId) {
                if (offset >= message.size) break
                message[offset++].toInt() and 0xFF
            } else 0

            if (offset + typeLen + idLen + payloadLen > message.size) break
            val typeBytes = message.copyOfRange(offset, offset + typeLen)
            offset += typeLen + idLen
            val payload = message.copyOfRange(offset, offset + payloadLen)
            offset += payloadLen

            val typeStr = typeBytes.decodeToString()
            records.add(decodeRecord(tnf, typeStr, payload))
            if (messageEnd) break
        }
        return records
    }

    private fun decodeRecord(tnf: Int, typeStr: String, payload: ByteArray): DecodedNdefRecord {
        return when {
            tnf == 1 && typeStr == "T" && payload.isNotEmpty() -> {
                val langLen = (payload[0].toInt() and 0x3F).coerceAtMost(payload.size - 1)
                val text = payload.copyOfRange(1 + langLen, payload.size).decodeToString()
                DecodedNdefRecord("Text", "T", text)
            }
            tnf == 1 && typeStr == "U" && payload.isNotEmpty() -> {
                val prefixIdx = payload[0].toInt() and 0xFF
                val prefix = URI_PREFIXES.getOrElse(prefixIdx) { "" }
                val uri = prefix + payload.copyOfRange(1, payload.size).decodeToString()
                DecodedNdefRecord("URI", "U", uri)
            }
            tnf == 2 -> DecodedNdefRecord("MIME", typeStr, payload.decodeToString())
            tnf == 4 -> DecodedNdefRecord("External", typeStr, payload.decodeToString())
            else -> DecodedNdefRecord("Raw (TNF $tnf)", typeStr, ByteUtils.bytesToHex(payload, spaced = true))
        }
    }
}
