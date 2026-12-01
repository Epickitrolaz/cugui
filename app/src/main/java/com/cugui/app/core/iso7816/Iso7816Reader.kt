package com.cugui.app.core.iso7816

import com.cugui.app.core.model.CardData
import com.cugui.app.core.model.Iso7816Entry
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol

/**
 * Best-effort reader for ISO14443-4 (T=CL) CPU cards.
 *
 * A CPU card cannot be memory-dumped: it only exposes what its ISO7816 file
 * system / applets allow. This reader probes the common applications
 * (NDEF, EMV, DESFire, Java Card CPLC) and records every APDU + response.
 */
object Iso7816Reader {

    private val NDEF_AID = ByteUtils.hexToBytes("D2760000850101")
    private val PPSE_NAME = ByteUtils.hexToBytes("325041592E5359532E4444463031")

    data class ApduResult(
        val ok: Boolean,
        val data: ByteArray,
        val sw: String?,
        val error: String?
    )

    data class ProbeResult(val card: CardData, val entries: List<Iso7816Entry>)

    suspend fun probe(
        protocol: ChameleonProtocol,
        onEntry: (Iso7816Entry) -> Unit = {},
        onStatus: (String) -> Unit = {}
    ): ProbeResult {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
        val card = protocol.scan14443aTag()
            ?: throw IllegalStateException("No ISO14443-A card in the field. Hold the card on the antenna and retry.")
        if (card.ats.isEmpty()) {
            throw IllegalStateException("This card did not return an ATS, so it is not ISO14443-4.")
        }
        val entries = mutableListOf<Iso7816Entry>()

        suspend fun send(title: String, apdu: ByteArray, acceptSw: Set<String> = setOf("9000")): ApduResult {
            onStatus(title)
            val result = try {
                val r = protocol.hf14a4ReaderApdu(apdu)
                val sw = r.statusWord
                ApduResult(sw == null || sw in acceptSw, r.data, sw, null)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ApduResult(false, ByteArray(0), null, t.message ?: "APDU error")
            }
            val entry = Iso7816Entry(
                title = title,
                apduHex = ByteUtils.bytesToHex(apdu, spaced = true),
                responseHex = if (result.data.isNotEmpty()) ByteUtils.bytesToHex(result.data, spaced = true)
                else result.error ?: "",
                sw = result.sw,
                dataText = decodePayloadText(result.data)
            )
            entries.add(entry)
            onEntry(entry)
            return result
        }

        // 1. Basic identity / Java Card probes.
        send("Get UID (00 CA 00 00 00)", ByteUtils.hexToBytes("00CA000000"), acceptSw = setOf("9000", "6A81", "6D00"))
        val mf = send("Select master file (3F00)", ByteUtils.hexToBytes("00A4000C023F00"))
        if (!mf.ok) {
            // Some cards only accept P2=00 (return FCI) for MF selection.
            send("Select master file (3F00, P2=00)", ByteUtils.hexToBytes("00A40000023F00"))
        }
        send("Get CPLC (80 CA 9F 7F 00)", ByteUtils.hexToBytes("80CA9F7F00"))

        // 2. NFC Forum NDEF application over T=CL.
        val ndefSelected = send("Select NDEF application", ByteUtils.hexToBytes("00A4040007D276000085010100"))
        if (ndefSelected.ok) {
            val ccSelected = send("Select NDEF capability container (E103)", ByteUtils.hexToBytes("00A4000C02E103"))
            val ccOk = ccSelected.ok ||
                send("Select NDEF capability container (E103, P2=00)", ByteUtils.hexToBytes("00A4000002E103")).ok
            if (ccOk) {
                val cc = send("Read capability container", readBinary(0, 0x0F))
                val parsed = parseNdefCapabilityContainer(cc.data)
                if (parsed != null) {
                    val (fileId, maxSize) = parsed
                    val fileSelected = send(
                        "Select NDEF file %04X".format(fileId),
                        ByteUtils.hexToBytes("00A4000C02%02X%02X".format((fileId shr 8) and 0xFF, fileId and 0xFF))
                    )
                    if (fileSelected.ok) {
                        val lenResp = send("Read NDEF length", readBinary(0, 2))
                        val nlen = if (lenResp.data.size >= 2) {
                            ((lenResp.data[0].toInt() and 0xFF) shl 8) or (lenResp.data[1].toInt() and 0xFF)
                        } else 0
                        if (nlen in 1..maxSize.coerceAtLeast(1).coerceAtMost(0x8000)) {
                            val message = readNdefMessage({ offset, len -> send("Read NDEF data @$offset", readBinary(offset, len)) }, nlen)
                            val decoded = decodeNdefMessage(message)
                            if (decoded != null) {
                                val e = Iso7816Entry(
                                    title = "Decoded NDEF message",
                                    apduHex = "",
                                    responseHex = ByteUtils.bytesToHex(message, spaced = true),
                                    sw = null,
                                    dataText = decoded
                                )
                                entries.add(e)
                                onEntry(e)
                            }
                        }
                    }
                }
            }
        }

        // 3. MIFARE DESFire wrapped GET VERSION.
        val desfire = send(
            "DESFire GET VERSION",
            ByteUtils.hexToBytes("9060000000"),
            acceptSw = setOf("9000", "91AF", "91AE")
        )
        val isDesfire = desfire.data.size >= 7 &&
            (desfire.data[0].toInt() and 0xFF) == 0x04 &&
            (desfire.data[1].toInt() and 0xFF) == 0x01

        if (isDesfire) {
            onStatus("DESFire card detected — reading applications and files...")
            try {
                DesfireReader.read(
                    protocol = protocol,
                    onEntry = { e ->
                        entries.add(e)
                        onEntry(e)
                    },
                    onStatus = onStatus
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val e = Iso7816Entry(
                    title = "DESFire read failed",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = t.message
                )
                entries.add(e)
                onEntry(e)
            }
        } else {
            // 4. EMV credit/debit card reader (PPSE -> AID -> GPO -> records).
            onStatus("Checking for an EMV payment application...")
            var emvInfo: EmvReader.EmvCardInfo? = null
            try {
                emvInfo = EmvReader.read(
                    protocol = protocol,
                    onEntry = { e ->
                        entries.add(e)
                        onEntry(e)
                    },
                    onStatus = onStatus
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val e = Iso7816Entry(
                    title = "EMV read failed",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = t.message
                )
                entries.add(e)
                onEntry(e)
            }
            // The in-app raw ISO-DEP session is deaf on firmware that does not
            // clear the RC522 RxIRq after RATS, and EmvReader treats that as an
            // empty result rather than an error. Retry through the firmware EMV
            // scan (6005), which runs the whole sequence on the device.
            if (emvInfo == null || emvInfo.pan == null) {
                onStatus("In-app EMV yielded no card number, trying firmware EMV scan...")
                try {
                    val (_, emvEntries) = emvScan(protocol)
                    for (e in emvEntries) {
                        entries.add(e)
                        onEntry(e)
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val e = Iso7816Entry(
                        title = "Firmware EMV scan failed",
                        apduHex = "",
                        responseHex = "",
                        sw = null,
                        dataText = t.message
                    )
                    entries.add(e)
                    onEntry(e)
                }
            }
        }

        protocol.hf14aSetFieldOff()
        return ProbeResult(card, entries)
    }

    /** Runs the firmware's internal EMV scan (PPSE -> AID -> GPO -> records). */
    suspend fun emvScan(protocol: ChameleonProtocol): Pair<CardData, List<Iso7816Entry>> {
        val result = protocol.hf14a4EmvScan()
        val entries = result.pairs.map { (cmd, resp) ->
            Iso7816Entry(
                title = titleForApdu(cmd),
                apduHex = ByteUtils.bytesToHex(cmd, spaced = true),
                responseHex = ByteUtils.bytesToHex(resp, spaced = true),
                sw = if (resp.size >= 2) ByteUtils.bytesToHex(resp.copyOfRange(resp.size - 2, resp.size)) else null,
                dataText = decodePayloadText(resp)
            )
        }
        return result.card to entries
    }

    // ---- helpers ----

    private fun readBinary(offset: Int, length: Int): ByteArray =
        byteArrayOf(
            0x00,
            0xB0.toByte(),
            ((offset shr 8) and 0xFF).toByte(),
            (offset and 0xFF).toByte(),
            (length and 0xFF).toByte()
        )

    private suspend fun readNdefMessage(
        send: suspend (Int, Int) -> ApduResult,
        total: Int
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var offset = 2
        var remaining = total
        while (remaining > 0) {
            val chunk = minOf(remaining, 0xF0)
            val r = send(offset, chunk)
            if (!r.ok && r.data.size < 2) break
            val take = minOf(chunk, r.data.size)
            if (take <= 0) break
            out.write(r.data, 0, take)
            offset += take
            remaining -= take
            if (take < chunk) break
        }
        return out.toByteArray()
    }

    /** CC file: CCLEN(2) ver(1) MLe(2) MLc(2) then TLVs; TLV 04 = file id + max NDEF size. */
    fun parseNdefCapabilityContainer(cc: ByteArray): Pair<Int, Int>? {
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
                return fileId to maxSize
            }
            pos += len
        }
        return null
    }

    /** Finds AIDs (tag 4F) inside an EMV PPSE/FCI response. */
    private fun extractAids(data: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i + 1 < data.size) {
            if ((data[i].toInt() and 0xFF) == 0x4F) {
                val len = data[i + 1].toInt() and 0xFF
                if (len in 5..16 && i + 2 + len <= data.size) {
                    out.add(data.copyOfRange(i + 2, i + 2 + len))
                }
            }
            i++
        }
        return out.distinctBy { ByteUtils.bytesToHex(it) }
    }

    private fun titleForApdu(apdu: ByteArray): String {
        if (apdu.size < 2) return "APDU"
        val ins = apdu[1].toInt() and 0xFF
        return when {
            apdu[0].toInt() == 0x00 && ins == 0xA4 -> "SELECT application / file"
            apdu[0].toInt() == 0x00 && ins == 0xB2 -> "READ RECORD"
            apdu[0].toInt() == 0x80.toByte().toInt() && ins == 0xA8 -> "GET PROCESSING OPTIONS"
            apdu[0].toInt() == 0x80.toByte().toInt() && ins == 0xCA -> "GET DATA"
            else -> "APDU %02X %02X".format(apdu[0], apdu[1])
        }
    }

    fun decodePayloadText(data: ByteArray): String? {
        if (data.size <= 2) return null
        val body = data.copyOfRange(0, data.size - 2)
        if (body.isEmpty()) return null
        val printable = body.count {
            val c = it.toInt() and 0xFF
            c in 32..126 || c == 9 || c == 10 || c == 13
        }
        if (printable < body.size * 0.85) return null
        return body.decodeToString().trim().take(600).takeIf { it.isNotEmpty() }
    }

    private val uriPrefixes = arrayOf(
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:",
        "ftp://anonymous:anonymous@", "ftp://ftp.", "ftps://", "sftp://", "smb://", "nfs://",
        "ftp://", "dav://", "news:", "telnet://", "imap:", "rtsp://", "urn:", "pop:",
        "sip:", "sips:", "tftp:", "btspp://", "btl2cap://", "btgoep://", "tcpobex://",
        "irdaobex://", "file://", "urn:epc:id:", "urn:epc:tag:", "urn:epc:pat:",
        "urn:epc:raw:", "urn:epc:", "urn:nfc:"
    )

    fun decodeNdefMessage(data: ByteArray): String? {
        if (data.isEmpty()) return null
        val out = StringBuilder()
        var pos = 0
        while (pos < data.size) {
            val header = data[pos].toInt() and 0xFF
            pos++
            val tnf = header and 0x07
            val sr = (header and 0x10) != 0
            val il = (header and 0x08) != 0
            if (pos >= data.size) break
            val typeLen = data[pos].toInt() and 0xFF
            pos++
            val payloadLen: Int
            if (sr) {
                if (pos >= data.size) break
                payloadLen = data[pos].toInt() and 0xFF
                pos++
            } else {
                if (pos + 4 > data.size) break
                payloadLen = ((data[pos].toInt() and 0xFF) shl 24) or
                    ((data[pos + 1].toInt() and 0xFF) shl 16) or
                    ((data[pos + 2].toInt() and 0xFF) shl 8) or
                    (data[pos + 3].toInt() and 0xFF)
                pos += 4
            }
            val idLen = if (il) {
                if (pos >= data.size) break
                val v = data[pos].toInt() and 0xFF
                pos++
                v
            } else 0
            if (payloadLen < 0 || pos + typeLen + idLen > data.size) break
            val type = data.copyOfRange(pos, pos + typeLen)
            pos += typeLen + idLen
            if (pos + payloadLen > data.size) break
            val payload = data.copyOfRange(pos, pos + payloadLen)
            pos += payloadLen

            val typeName = type.decodeToString()
            when {
                tnf == 1 && typeName == "T" && payload.isNotEmpty() -> {
                    val langLen = payload[0].toInt() and 0x3F
                    val text = if (payload.size > 1 + langLen) payload.copyOfRange(1 + langLen, payload.size).decodeToString() else ""
                    out.append("Text: ").append(text).append('\n')
                }
                tnf == 1 && typeName == "U" && payload.isNotEmpty() -> {
                    val prefixIdx = payload[0].toInt() and 0xFF
                    val prefix = uriPrefixes.getOrElse(prefixIdx) { "" }
                    out.append("URI: ").append(prefix).append(payload.copyOfRange(1, payload.size).decodeToString()).append('\n')
                }
                tnf == 1 && typeName == "Sp" -> out.append("Smart Poster record\n")
                tnf == 2 -> out.append("MIME ").append(typeName).append(": ")
                    .append(payload.decodeToString().take(300)).append('\n')
                tnf == 4 -> out.append("External ").append(typeName).append(": ")
                    .append(ByteUtils.bytesToHex(payload, spaced = true)).append('\n')
                else -> out.append("Record TNF=").append(tnf)
                    .append(" type='").append(typeName).append("' len=").append(payload.size).append('\n')
            }
        }
        return out.toString().trim().takeIf { it.isNotEmpty() }
    }
}
