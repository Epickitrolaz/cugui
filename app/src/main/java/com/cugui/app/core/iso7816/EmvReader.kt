package com.cugui.app.core.iso7816

import com.cugui.app.core.model.Iso7816Entry
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Contactless EMV (credit/debit) reader.
 *
 * Flow: SELECT PPSE (or PSE) -> parse application list -> SELECT AID ->
 * GET PROCESSING OPTIONS (PDOL answered with safe defaults) -> READ RECORD
 * (AFL or best-effort SFI scan) -> parse EMV TLVs into readable fields.
 *
 * This reads the contactless interface only, which is what a bank card exposes
 * without a PIN. It cannot clone the card or perform transactions.
 */
object EmvReader {

    private const val SW_OK = 0x9000

    data class EmvApplication(val aid: ByteArray, val label: String? = null, val priority: Int? = null)

    data class EmvCardInfo(
        val applications: List<EmvApplication> = emptyList(),
        val selected: EmvApplication? = null,
        val brand: String? = null,
        val pan: String? = null,
        val expiry: String? = null,
        val holder: String? = null,
        val track2: String? = null,
        val country: String? = null,
        val currency: String? = null,
        val aipHex: String? = null
    ) {
        fun isUseful(): Boolean = pan != null || track2 != null || applications.isNotEmpty()

        fun summary(): String = buildString {
            appendLine("Brand: ${brand ?: "Unknown"}")
            selected?.let {
                appendLine("Application: ${it.label ?: "—"} (AID ${ByteUtils.bytesToHex(it.aid)})")
            }
            appendLine("Card number: ${pan ?: "not exposed"}")
            appendLine("Expiry: ${expiry ?: "not exposed"}")
            appendLine("Cardholder: ${holder ?: "not exposed"}")
            country?.let { appendLine("Country code: $it") }
            currency?.let { appendLine("Currency code: $it") }
            aipHex?.let { appendLine("AIP: $it") }
            if (applications.size > 1) {
                appendLine("All applications:")
                applications.forEach { a -> appendLine("  • ${a.label ?: "—"} (${ByteUtils.bytesToHex(a.aid)})") }
            }
        }.trim()
    }

    data class Tlv(val tag: Int, val value: ByteArray)

    suspend fun read(
        protocol: ChameleonProtocol,
        onEntry: (Iso7816Entry) -> Unit,
        onStatus: (String) -> Unit = {}
    ): EmvCardInfo {
        var session = Iso14443a4Session(protocol)
        try {
            onStatus("EMV: selecting PPSE...")
            var fci: ByteArray? = null
            var directoryName = "2PAY.SYS.DDF01"

            val ppse = selectByName(session, directoryName, onEntry, "SELECT PPSE (2PAY.SYS.DDF01)")
            val ppseApps = ppse?.first?.let { extractApplications(flatten(it)) } ?: emptyList()
            if (ppse != null && (ppse.second == SW_OK || ppseApps.isNotEmpty())) {
                fci = ppse.first
                if (ppse.second != SW_OK) {
                    onStatus("EMV: PPSE FCI was truncated; using the visible applications...")
                    // The FCI was chained and only partially retrieved. Restart so the
                    // card leaves ISO14443-4 chaining state before the next command.
                    session.close()
                    session = Iso14443a4Session(protocol)
                }
            } else {
                onStatus("EMV: PPSE missing, trying PSE...")
                directoryName = "1PAY.SYS.DDF01"
                val pse = selectByName(session, directoryName, onEntry, "SELECT PSE (1PAY.SYS.DDF01)")
                if (pse != null && (pse.second == SW_OK || extractApplications(flatten(pse.first)).isNotEmpty())) {
                    // PSE: read SFI 1 records to find the directory entries.
                    val directory = ByteArrayOutputStream()
                    for (rec in 1..4) {
                        val r = readRecord(session, 1, rec, onEntry)
                        if (r == null || r.first.isEmpty()) break
                        directory.write(r.first)
                    }
                    if (directory.size() > 0) fci = directory.toByteArray()
                }
            }

            if (fci == null) {
                onEntry(
                    Iso7816Entry(
                        title = "No EMV directory",
                        apduHex = "",
                        responseHex = "",
                        sw = null,
                        dataText = "This card did not answer PPSE or PSE, so it is not a contactless payment card (or the contactless interface is disabled)."
                    )
                )
                return EmvCardInfo()
            }

            var flat = flatten(fci)
            var apps = extractApplications(flat)
            if (apps.isEmpty()) {
                // Some cards return the directory split over PSE records; scan all collected data.
                apps = extractApplications(flat)
            }
            onStatus("EMV: ${apps.size} application(s) found")
            onEntry(
                Iso7816Entry(
                    title = "EMV applications found: ${apps.size}",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = if (apps.isEmpty()) "None" else apps.joinToString("\n") {
                        "${it.label ?: "Application"} — ${ByteUtils.bytesToHex(it.aid)}"
                    }
                )
            )

            var best = EmvCardInfo(applications = apps)
            for (app in apps.take(4)) {
                onStatus("EMV: selecting ${app.label ?: ByteUtils.bytesToHex(app.aid)}...")
                val selectApdu = cmd(0x00, 0xA4, 0x04, 0x00, app.aid.size) + app.aid + byteArrayOf(0x00)
                val selectResp = session.apdu(selectApdu)
                val selectSplit = splitResponse(selectResp)
                var appFci = selectSplit.first
                val selectSw = selectSplit.second
                addEntry(onEntry, "SELECT AID ${ByteUtils.bytesToHex(app.aid)}", selectApdu, selectResp, selectSw)
                var appFlat = flatten(appFci)
                // A PDOL found in the partial FCI is still usable after a restart.
                var pdolFallback = find(appFlat, 0x9F38)
                if (selectSw != SW_OK) {
                    onStatus("EMV: application FCI was truncated; retrying without FCI...")
                    // The full FCI may fit in a single one-shot reader APDU (which has its
                    // own select+RATS). Use it only to recover the PDOL, then restart.
                    if (pdolFallback == null) {
                        val oneShot = try {
                            protocol.hf14a4ReaderApdu(selectApdu)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        if (oneShot != null) {
                            val osSplit = splitResponse(oneShot.data)
                            if (osSplit.second == SW_OK) {
                                pdolFallback = find(flatten(osSplit.first), 0x9F38)
                            }
                        }
                    }
                    // Restart and select with P2=0x0C (no FCI returned).
                    session.close()
                    session = Iso14443a4Session(protocol)
                    val noFci = cmd(0x00, 0xA4, 0x04, 0x0C, app.aid.size) + app.aid + byteArrayOf(0x00)
                    val r2 = session.apdu(noFci)
                    val sw2 = status(r2)
                    addEntry(onEntry, "SELECT AID (no FCI) ${ByteUtils.bytesToHex(app.aid)}", noFci, r2, sw2)
                    if (sw2 != SW_OK) continue
                    appFci = ByteArray(0)
                    appFlat = emptyList()
                }
                val label = find(appFlat, 0x50)?.decodeToString()?.trim() ?: app.label
                val selected = app.copy(label = label)
                val pdol = pdolFallback ?: find(appFlat, 0x9F38)

                onStatus("EMV: GET PROCESSING OPTIONS...")
                val gpoData = buildPdolData(pdol)
                val gpoBody = byteArrayOf(0x83.toByte(), gpoData.size.toByte()) + gpoData
                val gpoApdu = cmd(0x80, 0xA8, 0x00, 0x00, gpoBody.size) + gpoBody + byteArrayOf(0x00)
                val gpoResp = session.apdu(gpoApdu, 2000)
                val gpoSplit = splitResponse(gpoResp)
                val gpoSw = gpoSplit.second
                addEntry(
                    onEntry,
                    "GET PROCESSING OPTIONS (PDOL ${pdol?.size ?: 0} bytes)",
                    gpoApdu, gpoResp, gpoSw,
                    if (gpoSw != SW_OK) "Card rejected GPO with SW %04X — records will still be attempted.".format(gpoSw) else null
                )
                val gpoFlat = flatten(gpoSplit.first)
                // GPO comes in two formats: format 1 (tag 80 = AIP || AFL, whose
                // contents are not TLV-encoded) or format 2 (tag 77 containing
                // 82 = AIP and 94 = AFL). flatten() only exposes 82/94 for
                // format 2, so decode format 1 explicitly or its AFL is lost and
                // the records are never read.
                val format1 = find(gpoFlat, 0x80)
                val aip = if (format1 != null) format1.take(2).toByteArray() else find(gpoFlat, 0x82)
                val afl = if (format1 != null) format1.drop(2).toByteArray() else find(gpoFlat, 0x94)

                val recordData = mutableListOf<ByteArray>()
                if (afl != null && afl.isNotEmpty()) {
                    var pos = 0
                    while (pos + 4 <= afl.size) {
                        val sfi = afl[pos].toInt() and 0xFF
                        val first = afl[pos + 1].toInt() and 0xFF
                        val last = afl[pos + 2].toInt() and 0xFF
                        if (sfi in 1..30 && first in 1..last && last <= 32) {
                            for (rec in first..last) {
                                val r = readRecord(session, sfi, rec, onEntry) ?: continue
                                if (r.first.isNotEmpty()) recordData.add(r.first)
                            }
                        }
                        pos += 4
                    }
                }
                if (recordData.isEmpty()) {
                    onStatus("EMV: reading records by SFI scan...")
                    var success = 0
                    outer@ for (sfi in 1..10) {
                        var misses = 0
                        for (rec in 1..8) {
                            val r = readRecord(session, sfi, rec, onEntry) ?: break
                            if (r.first.isNotEmpty()) {
                                recordData.add(r.first)
                                success++
                                misses = 0
                                if (success >= 24) break@outer
                            } else {
                                misses++
                                if (misses >= 2) break
                            }
                        }
                    }
                }

                val allFlat = appFlat + gpoFlat + recordData.flatMap { flatten(it) } + flat
                val pan = find(allFlat, 0x5A)?.let { bcdDigits(it) }
                    ?: find(allFlat, 0x57)?.let { track2Fields(it).first }
                val track2 = find(allFlat, 0x57)?.let { track2String(it) }
                val expiry = find(allFlat, 0x5F24)?.let { expiryFromBcd(it) }
                    ?: find(allFlat, 0x57)?.let { track2Fields(it).second }
                val holder = find(allFlat, 0x5F20)?.decodeToString()?.trim()?.takeIf { it.isNotEmpty() }
                val country = find(allFlat, 0x5F28)?.let { bcdDigits(it) }
                val currency = find(allFlat, 0x9F42)?.let { bcdDigits(it) }

                val info = EmvCardInfo(
                    applications = apps,
                    selected = selected,
                    brand = brandForAid(app.aid),
                    pan = pan,
                    expiry = expiry,
                    holder = holder,
                    track2 = track2,
                    country = country,
                    currency = currency,
                    aipHex = aip?.let { ByteUtils.bytesToHex(it) }
                )
                if (info.pan != null || info.track2 != null) {
                    best = info
                    onEntry(
                        Iso7816Entry(
                            title = "EMV card data",
                            apduHex = "",
                            responseHex = "",
                            sw = null,
                            dataText = info.summary()
                        )
                    )
                    return info
                }
                // Keep the best partial result (applications/label) even without a PAN.
                if (best.pan == null) best = info
                flat = flat + appFlat + gpoFlat
            }

            onEntry(
                Iso7816Entry(
                    title = "EMV read finished",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = if (best.applications.isEmpty()) {
                        "No payment application answered."
                    } else {
                        "Applications were found, but no card number was exposed. Some banks require a full terminal transaction before returning records. Application data found:\n" + best.summary()
                    }
                )
            )
            return best
        } finally {
            session.close()
        }
    }

    /** Reconstructs card fields from already-captured APDU responses (firmware EMV scan fallback). */
    fun parseEntries(entries: List<Iso7816Entry>): EmvCardInfo {
        val flat = mutableListOf<Tlv>()
        for (e in entries) {
            val clean = e.responseHex.replace(" ", "").trim()
            if (clean.length < 4 || clean.length % 2 != 0) continue
            if (!clean.all { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' }) continue
            val bytes = runCatching { ByteUtils.hexToBytes(clean) }.getOrNull() ?: continue
            val data = if (bytes.size >= 2) bytes.copyOfRange(0, bytes.size - 2) else bytes
            flat.addAll(flatten(data))
        }
        val aid = find(flat, 0x4F)
        val label = find(flat, 0x50)?.decodeToString()?.trim()?.takeIf { it.isNotEmpty() }
        val app = aid?.let { EmvApplication(it, label) }
        val pan = find(flat, 0x5A)?.let { bcdDigits(it) }
            ?: find(flat, 0x57)?.let { track2Fields(it).first }
        val expiry = find(flat, 0x5F24)?.let { expiryFromBcd(it) }
            ?: find(flat, 0x57)?.let { track2Fields(it).second }
        return EmvCardInfo(
            applications = app?.let { listOf(it) } ?: emptyList(),
            selected = app,
            brand = aid?.let { brandForAid(it) },
            pan = pan,
            expiry = expiry,
            holder = find(flat, 0x5F20)?.decodeToString()?.trim()?.takeIf { it.isNotEmpty() },
            track2 = find(flat, 0x57)?.let { track2String(it) },
            country = find(flat, 0x5F28)?.let { bcdDigits(it) },
            currency = find(flat, 0x9F42)?.let { bcdDigits(it) },
            aipHex = find(flat, 0x82)?.let { ByteUtils.bytesToHex(it) }
        )
    }

    // ---- APDU helpers ----

    private fun cmd(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun status(resp: ByteArray): Int =
        if (resp.size < 2) -1 else ((resp[resp.size - 2].toInt() and 0xFF) shl 8) or (resp[resp.size - 1].toInt() and 0xFF)

    private fun payload(resp: ByteArray): ByteArray =
        if (resp.size >= 2) resp.copyOfRange(0, resp.size - 2) else ByteArray(0)

    private fun plausibleSw(sw: Int): Boolean =
        sw == 0x9000 || sw in 0x6100..0x61FF || sw in 0x6200..0x63FF ||
            sw in 0x6400..0x69FF || sw in 0x6A00..0x6FFF || sw in 0x9100..0x91FF

    /**
     * Splits a response into payload + SW. If the trailing bytes are not a
     * plausible status word (e.g. a chained FCI truncated before SW1/SW2),
     * the whole response is returned as payload with SW = -1.
     */
    private fun splitResponse(resp: ByteArray): Pair<ByteArray, Int> {
        val sw = status(resp)
        return if (plausibleSw(sw)) payload(resp) to sw else resp to -1
    }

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

    private suspend fun selectByName(
        session: Iso14443a4Session,
        name: String,
        onEntry: (Iso7816Entry) -> Unit,
        title: String
    ): Pair<ByteArray, Int>? {
        val bytes = name.encodeToByteArray()
        val apdu = cmd(0x00, 0xA4, 0x04, 0x00, bytes.size) + bytes + byteArrayOf(0x00)
        return try {
            val resp = session.apdu(apdu)
            val split = splitResponse(resp)
            addEntry(onEntry, title, apdu, resp, split.second)
            split
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun readRecord(
        session: Iso14443a4Session,
        sfi: Int,
        record: Int,
        onEntry: (Iso7816Entry) -> Unit
    ): Pair<ByteArray, Int>? {
        val p2 = ((sfi and 0x1F) shl 3) or 0x04
        val apdu = cmd(0x00, 0xB2, record and 0xFF, p2 and 0xFF, 0x00)
        return try {
            val resp = session.apdu(apdu, 1200)
            val split = splitResponse(resp)
            addEntry(onEntry, "READ RECORD (SFI $sfi, record $record)", apdu, resp, split.second)
            split
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    // ---- TLV parsing ----

    private fun readTag(data: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos >= data.size) return null
        var tag = data[pos].toInt() and 0xFF
        var len = 1
        if ((tag and 0x1F) == 0x1F) {
            while (pos + len < data.size && len < 3) {
                val b = data[pos + len].toInt() and 0xFF
                tag = (tag shl 8) or b
                len++
                if ((b and 0x80) == 0) break
            }
        }
        return tag to len
    }

    private fun readLength(data: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos >= data.size) return null
        val b = data[pos].toInt() and 0xFF
        if (b < 0x80) return b to 1
        val n = b and 0x7F
        if (n == 0 || pos + n >= data.size) return null
        var len = 0
        for (i in 1..n) len = (len shl 8) or (data[pos + i].toInt() and 0xFF)
        return len to (n + 1)
    }

    fun flatten(data: ByteArray): List<Tlv> {
        val out = mutableListOf<Tlv>()
        flattenInto(data, out, 0)
        return out
    }

    private fun flattenInto(data: ByteArray, out: MutableList<Tlv>, depth: Int) {
        if (depth > 8 || data.isEmpty()) return
        var pos = 0
        while (pos < data.size) {
            val (tag, tagLen) = readTag(data, pos) ?: return
            pos += tagLen
            val (len, lenLen) = readLength(data, pos) ?: return
            pos += lenLen
            val available = data.size - pos
            if (available <= 0) return
            if (len > available) {
                // Truncated top-level element (chained FCI cut short): parse what we have.
                val value = data.copyOfRange(pos, data.size)
                out.add(Tlv(tag, value))
                val firstByte = (tag ushr (8 * (tagLen - 1))) and 0xFF
                if ((firstByte and 0x20) != 0 || tag == 0x80) flattenInto(value, out, depth + 1)
                return
            }
            val value = data.copyOfRange(pos, pos + len)
            out.add(Tlv(tag, value))
            val firstByte = (tag ushr (8 * (tagLen - 1))) and 0xFF
            val constructed = (firstByte and 0x20) != 0 || tag == 0x80
            if (constructed) flattenInto(value, out, depth + 1)
            pos += len
        }
    }

    private fun find(list: List<Tlv>, tag: Int): ByteArray? = list.firstOrNull { it.tag == tag }?.value

    private fun extractApplications(flat: List<Tlv>): List<EmvApplication> {
        val apps = mutableListOf<EmvApplication>()
        var current: EmvApplication? = null
        for (tlv in flat) {
            when (tlv.tag) {
                0x4F -> {
                    current?.let { apps.add(it) }
                    current = EmvApplication(tlv.value)
                }
                0x50 -> current?.let { current = it.copy(label = tlv.value.decodeToString().trim()) }
                0x87 -> current?.let { current = it.copy(priority = tlv.value.firstOrNull()?.toInt()?.and(0xFF)) }
            }
        }
        current?.let { apps.add(it) }
        return apps.filter { it.aid.size in 5..16 }.distinctBy { ByteUtils.bytesToHex(it.aid) }
    }

    // ---- GPO / PDOL ----

    private fun buildPdolData(pdol: ByteArray?): ByteArray {
        if (pdol == null || pdol.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < pdol.size) {
            val (tag, tagLen) = readTag(pdol, pos) ?: break
            pos += tagLen
            if (pos >= pdol.size) break
            val len = pdol[pos].toInt() and 0xFF
            pos++
            out.write(defaultValue(tag, len))
            if (out.size() > 48) break
        }
        return out.toByteArray()
    }

    private fun defaultValue(tag: Int, len: Int): ByteArray {
        val value = when (tag) {
            0x9F33 -> byteArrayOf(0xE0.toByte(), 0xF8.toByte(), 0xC8.toByte())
            0x9F35 -> byteArrayOf(0x22)
            0x9F40 -> ByteArray(5)
            0x9F66 -> byteArrayOf(0x36, 0x00, 0x00, 0x00)
            0x5F2A, 0x9F1A -> byteArrayOf(0x08, 0x40)
            0x9A -> bcdDate()
            0x9F21 -> bcdTime()
            0x9C -> byteArrayOf(0x00)
            0x9F02, 0x9F03 -> ByteArray(6)
            0x9F41 -> byteArrayOf(0x00, 0x01)
            0x9F09 -> ByteArray(2)
            0x95 -> ByteArray(5)
            0x9F37 -> ByteArray(4).also { java.security.SecureRandom().nextBytes(it) }
            0x9F4E, 0x9F16, 0x9F1E -> ByteArray(len) { 0x20 }
            0x9F15 -> ByteArray(2)
            0x9F34 -> byteArrayOf(0x00)
            0x9F6E -> ByteArray(4)
            else -> ByteArray(len)
        }
        return if (value.size == len) value
        else if (value.size < len) value + ByteArray(len - value.size)
        else value.copyOf(len)
    }

    private fun bcdDate(): ByteArray {
        val cal = Calendar.getInstance()
        val yy = (cal.get(Calendar.YEAR) % 100)
        val mm = cal.get(Calendar.MONTH) + 1
        val dd = cal.get(Calendar.DAY_OF_MONTH)
        return byteArrayOf(toBcd(yy), toBcd(mm), toBcd(dd))
    }

    private fun bcdTime(): ByteArray {
        val cal = Calendar.getInstance()
        return byteArrayOf(
            toBcd(cal.get(Calendar.HOUR_OF_DAY)),
            toBcd(cal.get(Calendar.MINUTE)),
            toBcd(cal.get(Calendar.SECOND))
        )
    }

    private fun toBcd(value: Int): Byte {
        val v = value.coerceIn(0, 99)
        return (((v / 10) shl 4) or (v % 10)).toByte()
    }

    // ---- field decoding ----

    private fun bcdDigits(data: ByteArray): String? {
        val sb = StringBuilder()
        for (b in data) {
            val hi = (b.toInt() shr 4) and 0x0F
            val lo = b.toInt() and 0x0F
            if (hi != 0x0F) sb.append(hi)
            if (lo != 0x0F) sb.append(lo)
        }
        val out = sb.toString()
        return out.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun track2String(data: ByteArray): String? {
        val ascii = data.decodeToString().trim('\u0000')
        if (ascii.isNotEmpty() && ascii.all { it.isDigit() || it == '=' || it == 'D' || it == 'd' }) {
            return ascii.replace('D', '=').replace('d', '=')
        }
        val sb = StringBuilder()
        for (b in data) {
            val hi = (b.toInt() shr 4) and 0x0F
            val lo = b.toInt() and 0x0F
            when {
                hi == 0x0D -> sb.append('=')
                hi != 0x0F -> sb.append(hi)
            }
            when {
                lo == 0x0D -> sb.append('=')
                lo != 0x0F -> sb.append(lo)
            }
        }
        return sb.toString().takeIf { it.isNotEmpty() }
    }

    private fun track2Fields(data: ByteArray): Pair<String?, String?> {
        val track = track2String(data) ?: return null to null
        val pan = track.substringBefore('=').takeIf { it.length >= 8 && it.all(Char::isDigit) }
        val after = track.substringAfter('=', "")
        val expiry = if (after.length >= 4 && after.take(4).all(Char::isDigit)) {
            val yy = after.substring(0, 2)
            val mm = after.substring(2, 4)
            val mmInt = mm.toIntOrNull() ?: 0
            if (mmInt in 1..12) "%s/%s".format(mm, yy) else null
        } else null
        return pan to expiry
    }

    private fun expiryFromBcd(data: ByteArray): String? {
        // 0x5F24: YYMMDD (BCD)
        val digits = bcdDigits(data) ?: return null
        if (digits.length < 4) return null
        val yy = digits.substring(0, 2)
        val mm = digits.substring(2, 4)
        val mmInt = mm.toIntOrNull() ?: return null
        if (mmInt !in 1..12) return null
        return "$mm/$yy"
    }

    fun brandForAid(aid: ByteArray): String? {
        val hex = ByteUtils.bytesToHex(aid).uppercase()
        return when {
            hex.startsWith("A000000003") -> "Visa"
            hex.startsWith("A000000004") -> "Mastercard"
            hex.startsWith("A000000005") -> "Maestro"
            hex.startsWith("A000000025") -> "American Express"
            hex.startsWith("A000000065") -> "JCB"
            hex.startsWith("A000000152") || hex.startsWith("A000000324") -> "Discover"
            hex.startsWith("A000000333") -> "UnionPay"
            hex.startsWith("A000000277") -> "Interac"
            hex.startsWith("A000000029") -> "eftpos"
            hex.startsWith("A000000454") -> "Mir"
            else -> null
        }
    }
}
