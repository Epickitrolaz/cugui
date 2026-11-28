package com.cugui.app.core.iso7816

import com.cugui.app.core.model.Iso7816Entry
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream

/**
 * NFC Forum Type 4 Tag (ISO7816 NDEF) reader/writer.
 * Uses the keep-field T=CL session so the selected NDEF application survives
 * between UPDATE BINARY chunks.
 */
object NdefT4T {

    private val NDEF_AID = ByteUtils.hexToBytes("D2760000850101")
    private const val SW_OK = 0x9000

    data class Info(
        val fileId: Int,
        val maxSize: Int,
        val readAccess: Int,
        val writeAccess: Int
    ) {
        val writable: Boolean get() = writeAccess == 0x00
    }

    data class ReadResult(
        val info: Info,
        val message: ByteArray,
        val decoded: String?
    )

    private fun cmd(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }
    private fun status(resp: ByteArray): Int =
        if (resp.size < 2) -1 else ((resp[resp.size - 2].toInt() and 0xFF) shl 8) or (resp[resp.size - 1].toInt() and 0xFF)
    private fun payload(resp: ByteArray): ByteArray =
        if (resp.size >= 2) resp.copyOfRange(0, resp.size - 2) else ByteArray(0)

    private fun addEntry(
        onEntry: (Iso7816Entry) -> Unit,
        title: String,
        apdu: ByteArray,
        response: ByteArray,
        sw: Int,
        text: String? = null
    ) {
        onEntry(
            Iso7816Entry(
                title = title,
                apduHex = ByteUtils.bytesToHex(apdu, spaced = true),
                responseHex = ByteUtils.bytesToHex(response, spaced = true),
                sw = if (sw >= 0) "%04X".format(sw) else null,
                dataText = text
            )
        )
    }

    private suspend fun transceive(
        session: Iso14443a4Session,
        apdu: ByteArray,
        title: String,
        onEntry: (Iso7816Entry) -> Unit,
        timeoutMs: Int = 1500
    ): Pair<ByteArray, Int> {
        val resp = session.apdu(apdu, timeoutMs)
        val sw = status(resp)
        addEntry(onEntry, title, apdu, resp, sw)
        return payload(resp) to sw
    }

    private suspend fun selectApp(session: Iso14443a4Session, onEntry: (Iso7816Entry) -> Unit): Int {
        val apdu = cmd(0x00, 0xA4, 0x04, 0x00, NDEF_AID.size) + NDEF_AID + byteArrayOf(0x00)
        val (_, sw) = transceive(session, apdu, "SELECT NDEF application", onEntry)
        if (sw != SW_OK) throw IllegalStateException("This tag has no NDEF application (SW %04X)".format(sw))
        return sw
    }

    private suspend fun selectFile(
        session: Iso14443a4Session,
        fileId: Int,
        onEntry: (Iso7816Entry) -> Unit
    ): Int {
        val apdu = cmd(0x00, 0xA4, 0x00, 0x0C, 0x02, (fileId shr 8) and 0xFF, fileId and 0xFF)
        val (_, sw) = transceive(session, apdu, "SELECT file %04X".format(fileId), onEntry)
        return sw
    }

    private fun readBinary(offset: Int, length: Int): ByteArray =
        cmd(0x00, 0xB0, (offset shr 8) and 0x7F, offset and 0xFF, length and 0xFF)

    private suspend fun readBinary(
        session: Iso14443a4Session,
        offset: Int,
        length: Int,
        onEntry: (Iso7816Entry) -> Unit
    ): Pair<ByteArray, Int> = transceive(
        session,
        readBinary(offset, length),
        "READ BINARY @$offset ($length bytes)",
        onEntry
    )

    private fun updateBinary(offset: Int, data: ByteArray): ByteArray =
        cmd(0x00, 0xD6, (offset shr 8) and 0x7F, offset and 0xFF, data.size) + data

    private fun parseCc(cc: ByteArray): Info? {
        if (cc.size < 7) return null
        var pos = 7
        while (pos + 1 < cc.size) {
            val tag = cc[pos].toInt() and 0xFF
            val len = cc[pos + 1].toInt() and 0xFF
            pos += 2
            if (pos + len > cc.size) return null
            if (tag == 0x04 && len >= 6) {
                val fileId = ((cc[pos].toInt() and 0xFF) shl 8) or (cc[pos + 1].toInt() and 0xFF)
                val maxSize = ((cc[pos + 2].toInt() and 0xFF) shl 8) or (cc[pos + 3].toInt() and 0xFF)
                return Info(
                    fileId = fileId,
                    maxSize = maxSize,
                    readAccess = cc[pos + 4].toInt() and 0xFF,
                    writeAccess = cc[pos + 5].toInt() and 0xFF
                )
            }
            pos += len
        }
        return null
    }

    private suspend fun open(
        session: Iso14443a4Session,
        onEntry: (Iso7816Entry) -> Unit
    ): Info {
        selectApp(session, onEntry)
        if (selectFile(session, 0xE103, onEntry) != SW_OK) {
            throw IllegalStateException("NDEF capability container (E103) not found")
        }
        val (cc, ccSw) = readBinary(session, 0, 0x0F, onEntry)
        if (ccSw != SW_OK) throw IllegalStateException("Could not read NDEF capability container (SW %04X)".format(ccSw))
        return parseCc(cc) ?: throw IllegalStateException("Invalid NDEF capability container")
    }

    suspend fun read(
        protocol: ChameleonProtocol,
        onEntry: (Iso7816Entry) -> Unit,
        onStatus: (String) -> Unit = {}
    ): ReadResult {
        val session = Iso14443a4Session(protocol)
        try {
            onStatus("NDEF: reading capability container...")
            val info = open(session, onEntry)
            if (selectFile(session, info.fileId, onEntry) != SW_OK) {
                throw IllegalStateException("NDEF file %04X not found".format(info.fileId))
            }
            val (lenBytes, lenSw) = readBinary(session, 0, 2, onEntry)
            if (lenSw != SW_OK || lenBytes.size < 2) throw IllegalStateException("Could not read NDEF length")
            val nlen = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
            onStatus("NDEF: reading $nlen bytes...")
            val out = ByteArrayOutputStream()
            var offset = 2
            var remaining = nlen
            while (remaining > 0) {
                // Keep responses inside the reader FSD (48 bytes) so the card does not chain.
                val chunk = minOf(remaining, 32)
                val (data, sw) = readBinary(session, offset, chunk, onEntry)
                if (sw != SW_OK) break
                val take = minOf(chunk, data.size)
                if (take <= 0) break
                out.write(data, 0, take)
                offset += take
                remaining -= take
                if (take < chunk) break
            }
            val message = out.toByteArray()
            val decoded = Iso7816Reader.decodeNdefMessage(message)
            onEntry(
                Iso7816Entry(
                    title = "NDEF message (${message.size} bytes)",
                    apduHex = "",
                    responseHex = ByteUtils.bytesToHex(message, spaced = true),
                    sw = null,
                    dataText = decoded ?: "No text/URI records recognised"
                )
            )
            return ReadResult(info, message, decoded)
        } finally {
            session.close()
        }
    }

    suspend fun write(
        protocol: ChameleonProtocol,
        message: ByteArray,
        onEntry: (Iso7816Entry) -> Unit,
        onStatus: (String) -> Unit = {}
    ): Info {
        if (message.isEmpty()) throw IllegalArgumentException("NDEF message is empty")
        val session = Iso14443a4Session(protocol)
        try {
            onStatus("NDEF: preparing tag...")
            val info = open(session, onEntry)
            if (!info.writable) {
                throw IllegalStateException("This NDEF tag is read-only (write access 0x%02X)".format(info.writeAccess))
            }
            if (message.size + 2 > info.maxSize) {
                throw IllegalStateException("Message is ${message.size + 2} bytes but the tag allows ${info.maxSize}")
            }
            if (selectFile(session, info.fileId, onEntry) != SW_OK) {
                throw IllegalStateException("NDEF file %04X not found".format(info.fileId))
            }

            onStatus("NDEF: clearing length...")
            val clear = transceive(session, updateBinary(0, byteArrayOf(0x00, 0x00)), "UPDATE BINARY NLEN=0", onEntry)
            if (clear.second != SW_OK) throw IllegalStateException("Tag rejected NDEF length reset (SW %04X)".format(clear.second))

            onStatus("NDEF: writing ${message.size} bytes...")
            var offset = 2
            var pos = 0
            while (pos < message.size) {
                // Reader frames are limited by the RC522 FIFO (~62 bytes incl. PCB/CRC).
                val chunk = minOf(message.size - pos, 32)
                val slice = message.copyOfRange(pos, pos + chunk)
                val (_, sw) = transceive(
                    session,
                    updateBinary(offset, slice),
                    "UPDATE BINARY @$offset (${slice.size} bytes)",
                    onEntry
                )
                if (sw != SW_OK) throw IllegalStateException("Write failed at offset $offset (SW %04X)".format(sw))
                offset += chunk
                pos += chunk
            }

            onStatus("NDEF: finalising...")
            val final = transceive(
                session,
                updateBinary(0, byteArrayOf(((message.size shr 8) and 0xFF).toByte(), (message.size and 0xFF).toByte())),
                "UPDATE BINARY NLEN=${message.size}",
                onEntry
            )
            if (final.second != SW_OK) throw IllegalStateException("Tag rejected final NDEF length (SW %04X)".format(final.second))
            onEntry(
                Iso7816Entry(
                    title = "NDEF written",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = "${message.size} bytes written successfully"
                )
            )
            return info
        } finally {
            session.close()
        }
    }
}

/** Builds common NDEF records without external dependencies. */
object NdefBuilder {

    fun text(text: String, language: String = "en"): ByteArray {
        val lang = language.encodeToByteArray()
        val status = (lang.size and 0x3F) or 0x80 // UTF-8
        val payload = byteArrayOf(status.toByte()) + lang + text.encodeToByteArray()
        return message(0x54, payload) // 'T'
    }

    fun uri(uri: String): ByteArray {
        val (prefix, rest) = abbreviateUri(uri)
        val payload = byteArrayOf(prefix.toByte()) + rest.encodeToByteArray()
        return message(0x55, payload) // 'U'
    }

    private fun message(type: Int, payload: ByteArray): ByteArray {
        val short = payload.size < 256
        val header = (if (short) 0xD1 else 0xC1).toByte() // MB|ME|SR?|TNF well-known
        return if (short) {
            byteArrayOf(header, 0x01, type.toByte(), payload.size.toByte()) + payload
        } else {
            byteArrayOf(
                header, 0x01, type.toByte(),
                ((payload.size shr 24) and 0xFF).toByte(),
                ((payload.size shr 16) and 0xFF).toByte(),
                ((payload.size shr 8) and 0xFF).toByte(),
                (payload.size and 0xFF).toByte()
            ) + payload
        }
    }

    private fun abbreviateUri(uri: String): Pair<Int, String> = when {
        uri.startsWith("https://www.") -> 0x02 to uri.removePrefix("https://www.")
        uri.startsWith("http://www.") -> 0x01 to uri.removePrefix("http://www.")
        uri.startsWith("https://") -> 0x04 to uri.removePrefix("https://")
        uri.startsWith("http://") -> 0x03 to uri.removePrefix("http://")
        uri.startsWith("tel:") -> 0x05 to uri.removePrefix("tel:")
        uri.startsWith("mailto:") -> 0x06 to uri.removePrefix("mailto:")
        else -> 0x00 to uri
    }
}
