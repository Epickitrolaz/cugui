package com.cugui.app.core.iso7816

import com.cugui.app.core.model.Iso7816Entry
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Keeps one ISO14443-4 T=CL session alive using the raw 14A command with
 * keepRfField=true. This is required for cards like MIFARE DESFire where the
 * selected application (and "additional frame" state) must survive between APDUs.
 *
 * Frames are I-blocks with PCB 0x02|PN, CRC appended by firmware. Responses are
 * returned without CRC, including the PCB byte; chaining (0x20) and S(WTX) are
 * handled here.
 */
class Iso14443a4Session(private val protocol: ChameleonProtocol) {

    private var blockNumber = 0
    private var started = false

    suspend fun apdu(apdu: ByteArray, timeoutMs: Int = 900): ByteArray {
        require(apdu.isNotEmpty()) { "Empty APDU" }
        val first = !started
        if (first) {
            // The one-shot APDU command leaves the RF field on with the card in
            // T=CL ACTIVE state, which does not answer REQA/WUPA. Power-cycle it.
            if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
            protocol.hf14aSetFieldOff()
            delay(30)
        }
        val pcb = 0x02 or (blockNumber and 0x01)
        val frame = byteArrayOf(pcb.toByte()) + apdu
        val resp = protocol.send14ARaw(
            data = frame,
            respTimeoutMs = timeoutMs,
            activateRfField = true,
            waitResponse = true,
            appendCrc = true,
            autoSelect = first,
            keepRfField = true,
            checkResponseCrc = true
        )
        if (resp.isEmpty()) throw IllegalStateException("No response from the card")
        started = true
        // Block numbering is advanced inside receive() once the card's reply has
        // been validated (a chained reply advances it once per I-block, not just
        // once per APDU).
        return receive(resp, timeoutMs)
    }

    private suspend fun raw(frame: ByteArray, timeoutMs: Int): ByteArray {
        val resp = protocol.send14ARaw(
            data = frame,
            respTimeoutMs = timeoutMs,
            activateRfField = true,
            waitResponse = true,
            appendCrc = true,
            autoSelect = false,
            keepRfField = true,
            checkResponseCrc = true
        )
        if (resp.isEmpty()) throw IllegalStateException("No response from the card")
        return resp
    }

    private suspend fun receive(firstResp: ByteArray, timeoutMs: Int): ByteArray {
        var data = firstResp
        var pcb = data[0].toInt() and 0xFF
        var inf = data.copyOfRange(1, data.size)
        val out = ByteArrayOutputStream()

        var guard = 0
        while ((pcb and 0xF0) == 0xF0) {
            if (guard++ > 10) throw IllegalStateException("Too many WTX frames")
            val wtx = byteArrayOf(pcb.toByte()) + inf
            data = raw(wtx, timeoutMs)
            pcb = data[0].toInt() and 0xFF
            inf = data.copyOfRange(1, data.size)
        }

        if ((pcb and 0xC0) == 0x80) throw IllegalStateException("Card replied with R-block NAK")
        if ((pcb and 0xC0) != 0x00) throw IllegalStateException("Unexpected S-block 0x%02X".format(pcb))
        // ISO14443-4 block numbering is shared across both directions: the next
        // block number is the received block number toggled. The R(ACK) for a
        // chained reply must use that new number, not an echo of the received one.
        blockNumber = (pcb and 0x01) xor 0x01
        out.write(inf)

        // ISO14443-4 Table 3: chaining is PCB bit b5 = 0x10 (not 0x20).
        // Bound the loop: the RC522 can return the previous frame again when the
        // R(ACK) continuation races the reader state. In that case return the
        // partial response instead of spinning forever.
        var blocks = 0
        var previousFrame: ByteArray? = firstResp
        while ((pcb and 0x10) != 0) {
            if (blocks++ >= 8) break
            val rack = byteArrayOf((0xA2 or (blockNumber and 0x01)).toByte())
            val next = try {
                raw(rack, timeoutMs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                break
            }
            if (next.isEmpty()) break
            if (previousFrame != null && next.contentEquals(previousFrame)) break
            previousFrame = next
            data = next
            pcb = data[0].toInt() and 0xFF
            inf = data.copyOfRange(1, data.size)
            var wtxGuard = 0
            while ((pcb and 0xF0) == 0xF0) {
                if (wtxGuard++ > 10) break
                val wtx = byteArrayOf(pcb.toByte()) + inf
                val wtxResp = try {
                    raw(wtx, timeoutMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    break
                }
                if (wtxResp.isEmpty()) break
                data = wtxResp
                pcb = data[0].toInt() and 0xFF
                inf = data.copyOfRange(1, data.size)
            }
            if ((pcb and 0xC0) == 0x80) break
            if ((pcb and 0xC0) != 0x00) break
            blockNumber = (pcb and 0x01) xor 0x01
            out.write(inf)
        }
        return out.toByteArray()
    }

    /** HALT and drop the RF field. */
    suspend fun close() {
        if (!started) return
        runCatching {
            protocol.send14ARaw(
                data = byteArrayOf(0x50),
                respTimeoutMs = 50,
                activateRfField = true,
                waitResponse = false,
                appendCrc = false,
                autoSelect = false,
                keepRfField = false,
                checkResponseCrc = false,
                bitLen = 7
            )
        }
        started = false
        blockNumber = 0
    }
}

enum class DesfireKeyType(val label: String) {
    AES("AES"),
    DES3("3DES / ISO")
}

data class DesfireUnlock(
    val keyNo: Int,
    val key: ByteArray,
    val types: List<DesfireKeyType> = listOf(DesfireKeyType.AES, DesfireKeyType.DES3)
)

/**
 * MIFARE DESFire explorer built on [Iso14443a4Session].
 * Reads the version, applications, file settings and plain files. When a file is
 * protected, [DesfireUnlock] can authenticate with the application key first.
 */
object DesfireReader {

    private const val SW_OK = 0x9100
    private const val SW_MORE = 0x91AF

    private fun status(resp: ByteArray): Int =
        if (resp.size < 2) -1 else ((resp[resp.size - 2].toInt() and 0xFF) shl 8) or (resp[resp.size - 1].toInt() and 0xFF)

    private fun payload(resp: ByteArray): ByteArray =
        if (resp.size >= 2) resp.copyOfRange(0, resp.size - 2) else ByteArray(0)

    private fun cmd(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }
    private fun cmd(bytes: ByteArray): ByteArray = bytes
    private fun le3(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte()
    )

    private fun hex(data: ByteArray): String = ByteUtils.bytesToHex(data)

    private fun textOf(data: ByteArray): String? {
        if (data.isEmpty()) return null
        val printable = data.count {
            val c = it.toInt() and 0xFF
            c in 32..126 || c == 9 || c == 10 || c == 13
        }
        if (printable < data.size * 0.85) return null
        return data.decodeToString().trim().take(600).takeIf { it.isNotEmpty() }
    }

    private fun addEntry(
        onEntry: (Iso7816Entry) -> Unit,
        title: String,
        apdu: ByteArray,
        response: ByteArray,
        sw: Int,
        text: String? = null,
        showResponse: Boolean = true
    ) {
        onEntry(
            Iso7816Entry(
                title = title,
                apduHex = if (apdu.isEmpty()) "" else ByteUtils.bytesToHex(apdu, spaced = true),
                responseHex = if (showResponse) ByteUtils.bytesToHex(response, spaced = true) else "",
                sw = if (sw >= 0) "%04X".format(sw) else null,
                dataText = text
            )
        )
    }

    private suspend fun transceive(
        session: Iso14443a4Session,
        apdu: ByteArray,
        onEntry: (Iso7816Entry) -> Unit,
        title: String,
        timeoutMs: Int = 1500
    ): Pair<ByteArray, Int> {
        var resp = session.apdu(apdu, timeoutMs)
        var sw = status(resp)
        val out = ByteArrayOutputStream()
        out.write(payload(resp))
        addEntry(onEntry, title, apdu, resp, sw)
        var guard = 0
        while (sw == SW_MORE && guard++ < 32) {
            val af = cmd(0x90, 0xAF, 0x00, 0x00, 0x00)
            resp = session.apdu(af, timeoutMs)
            sw = status(resp)
            out.write(payload(resp))
            addEntry(onEntry, "$title — additional frame", af, resp, sw)
        }
        return out.toByteArray() to sw
    }

    data class VersionInfo(
        val vendorId: Int,
        val type: Int,
        val subtype: Int,
        val major: Int,
        val minor: Int,
        val storageCode: Int,
        val protocol: Int
    ) {
        fun summary(): String = buildString {
            append("NXP DESFire")
            val typeName = when {
                type == 0x01 && subtype == 0x01 -> "EV1/EV2 (standard)"
                type == 0x01 && subtype == 0x02 -> "EV2"
                type == 0x01 -> "classic/D41"
                type == 0x08 -> "Light"
                else -> "type 0x%02X".format(type)
            }
            append(" ").append(typeName)
            append(" • HW ").append(major).append(".").append(minor)
            append(" • storage code 0x%02X".format(storageCode))
            append(" • protocol 0x%02X".format(protocol))
        }
    }

    private fun parseVersion(data: ByteArray): VersionInfo? {
        if (data.size < 7) return null
        return VersionInfo(
            vendorId = data[0].toInt() and 0xFF,
            type = data[1].toInt() and 0xFF,
            subtype = data[2].toInt() and 0xFF,
            major = data[3].toInt() and 0xFF,
            minor = data[4].toInt() and 0xFF,
            storageCode = data[5].toInt() and 0xFF,
            protocol = data[6].toInt() and 0xFF
        )
    }

    /** Quick one-shot check using the firmware reader (no session). */
    suspend fun identify(protocol: ChameleonProtocol): VersionInfo? {
        return runCatching {
            val r = protocol.hf14a4ReaderApdu(cmd(0x90, 0x60, 0x00, 0x00, 0x00))
            if (r.data.size >= 7) parseVersion(r.data) else null
        }.getOrNull()
    }

    // ---- Authentication ----

    /**
     * DESFire AES authentication (AuthenticateAES, 0xAA).
     * Returns true when the card confirms our rotated RndA.
     */
    private suspend fun authenticateAes(
        session: Iso14443a4Session,
        keyNo: Int,
        key: ByteArray,
        verbose: Boolean,
        onEntry: (Iso7816Entry) -> Unit
    ): Boolean {
        if (key.size != 16) return false
        return try {
            val challenge = cmd(0x90, 0xAA, 0x00, 0x00, 0x01, keyNo, 0x00)
            val r1 = session.apdu(challenge)
            val sw1 = status(r1)
            if (verbose) addEntry(onEntry, "Authenticate AES key $keyNo — challenge", challenge, r1, sw1)
            if (sw1 != SW_MORE) return false
            val encRndB = payload(r1)
            if (encRndB.size != 16) return false
            val rndB = DesfireCrypto.aesDecrypt(key, encRndB)
            val rndA = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val enc = DesfireCrypto.aesEncrypt(key, rndA + DesfireCrypto.rotateLeft(rndB, 1))
            val verifyCmd = cmd(0x90, 0xAF, 0x00, 0x00, 0x20) + enc + byteArrayOf(0x00)
            val r2 = session.apdu(verifyCmd)
            val sw2 = status(r2)
            if (verbose) addEntry(onEntry, "Authenticate AES key $keyNo — verify", verifyCmd, r2, sw2)
            if (sw2 != SW_OK) return false
            val rndAResp = DesfireCrypto.aesDecrypt(key, payload(r2))
            rndAResp.contentEquals(DesfireCrypto.rotateLeft(rndA, 1))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    /** DESFire ISO 3DES authentication (AuthenticateISO, 0x1A). */
    private suspend fun authenticateDes3(
        session: Iso14443a4Session,
        keyNo: Int,
        key: ByteArray,
        verbose: Boolean,
        onEntry: (Iso7816Entry) -> Unit
    ): Boolean {
        if (key.size != 16) return false
        return try {
            val challenge = cmd(0x90, 0x1A, 0x00, 0x00, 0x01, keyNo, 0x00)
            val r1 = session.apdu(challenge)
            val sw1 = status(r1)
            if (verbose) addEntry(onEntry, "Authenticate 3DES key $keyNo — challenge", challenge, r1, sw1)
            if (sw1 != SW_MORE) return false
            val encRndB = payload(r1)
            if (encRndB.size != 8) return false
            val rndB = DesfireCrypto.des3Decrypt(key, encRndB)
            val rndA = ByteArray(8).also { SecureRandom().nextBytes(it) }
            val enc = DesfireCrypto.des3Encrypt(key, rndA + DesfireCrypto.rotateLeft(rndB, 1))
            val verifyCmd = cmd(0x90, 0xAF, 0x00, 0x00, 0x10) + enc + byteArrayOf(0x00)
            val r2 = session.apdu(verifyCmd)
            val sw2 = status(r2)
            if (verbose) addEntry(onEntry, "Authenticate 3DES key $keyNo — verify", verifyCmd, r2, sw2)
            if (sw2 != SW_OK) return false
            val rndAResp = DesfireCrypto.des3Decrypt(key, payload(r2))
            rndAResp.contentEquals(DesfireCrypto.rotateLeft(rndA, 1))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun authenticate(
        session: Iso14443a4Session,
        unlock: DesfireUnlock,
        aid: ByteArray,
        verbose: Boolean,
        onEntry: (Iso7816Entry) -> Unit
    ): Boolean {
        for (type in unlock.types) {
            val ok = when (type) {
                DesfireKeyType.AES -> authenticateAes(session, unlock.keyNo, unlock.key, verbose, onEntry)
                DesfireKeyType.DES3 -> authenticateDes3(session, unlock.keyNo, unlock.key, verbose, onEntry)
            }
            if (ok) {
                addEntry(
                    onEntry,
                    "Authenticated ${type.label} key ${unlock.keyNo} on ${hex(aid)}",
                    ByteArray(0), ByteArray(0), SW_OK,
                    "Access granted — protected files can now be read."
                )
                return true
            }
        }
        addEntry(
            onEntry,
            "Authentication failed on ${hex(aid)}",
            ByteArray(0), ByteArray(0), -1,
            "Key ${unlock.keyNo} (${unlock.types.joinToString("/") { it.label }}) was rejected by the card."
        )
        return false
    }

    // ---- Reading ----

    /**
     * Full DESFire exploration. If [unlock] is provided it is tried on every
     * application after selecting it, so protected files can be read.
     */
    suspend fun read(
        protocol: ChameleonProtocol,
        unlock: DesfireUnlock? = null,
        onEntry: (Iso7816Entry) -> Unit,
        onStatus: (String) -> Unit = {}
    ): List<Iso7816Entry> {
        val collected = mutableListOf<Iso7816Entry>()
        fun emit(entry: Iso7816Entry) {
            collected.add(entry)
            onEntry(entry)
        }

        val session = Iso14443a4Session(protocol)
        try {
            onStatus("DESFire: reading version...")
            val (v1, sw1) = transceive(session, cmd(0x90, 0x60, 0x00, 0x00, 0x00), ::emit, "DESFire GET VERSION (frame 1)")
            if (sw1 != SW_OK) throw IllegalStateException("DESFire GET VERSION failed (SW %04X)".format(sw1))
            val version = parseVersion(v1) ?: throw IllegalStateException("Unexpected DESFire version data")
            emit(
                Iso7816Entry(
                    title = "Card identification",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = version.summary()
                )
            )

            onStatus("DESFire: reading applications...")
            val (appData, appSw) = transceive(session, cmd(0x90, 0x6A, 0x00, 0x00, 0x00), ::emit, "DESFire GET APPLICATION IDS")
            val appIds = mutableListOf<ByteArray>()
            if (appSw == SW_OK) {
                var p = 0
                while (p + 3 <= appData.size) {
                    appIds.add(appData.copyOfRange(p, p + 3))
                    p += 3
                }
            }
            val allApps = (listOf(byteArrayOf(0, 0, 0)) + appIds).distinctBy { hex(it) }
            emit(
                Iso7816Entry(
                    title = "Applications found: ${allApps.size}",
                    apduHex = "",
                    responseHex = "",
                    sw = null,
                    dataText = allApps.joinToString("\n") { "AID ${hex(it)}" }
                )
            )

            var filesRead = 0
            for ((appIndex, aid) in allApps.withIndex()) {
                onStatus("DESFire: application ${appIndex + 1}/${allApps.size} (${hex(aid)})...")
                val selApdu = cmd(0x90, 0x5A, 0x00, 0x00, 0x03) + aid + byteArrayOf(0x00)
                val (_, selSw) = transceive(session, selApdu, ::emit, "Select application ${hex(aid)}")
                if (selSw != SW_OK) continue

                transceive(session, cmd(0x90, 0x45, 0x00, 0x00, 0x01, 0x00, 0x00), ::emit, "Get key settings (${hex(aid)})")
                transceive(session, cmd(0x90, 0x6E, 0x00, 0x00, 0x00), ::emit, "Get free memory (${hex(aid)})")

                if (unlock != null) {
                    onStatus("DESFire: authenticating to ${hex(aid)}...")
                    authenticate(session, unlock, aid, verbose = true, onEntry = ::emit)
                }

                val (fidData, fidSw) = transceive(session, cmd(0x90, 0x6F, 0x00, 0x00, 0x00), ::emit, "Get file IDs (${hex(aid)})")
                if (fidSw != SW_OK) continue
                val fileIds = fidData.map { it.toInt() and 0xFF }

                for (fid in fileIds) {
                    onStatus("DESFire: application ${hex(aid)}, file $fid...")
                    val settingsApdu = cmd(0x90, 0xF5, 0x00, 0x00, 0x01, fid, 0x00)
                    val (settings, setSw) = transceive(session, settingsApdu, ::emit, "Get file settings (file $fid)")
                    if (setSw != SW_OK || settings.size < 2) continue

                    val fileType = settings[0].toInt() and 0xFF
                    val commMode = settings[1].toInt() and 0xFF
                    val typeName = when (fileType) {
                        0 -> "standard data"
                        1 -> "backup data"
                        2 -> "value"
                        3 -> "linear record"
                        4 -> "cyclic record"
                        else -> "type $fileType"
                    }
                    val commName = when (commMode) {
                        0 -> "plain"
                        1 -> "MACed"
                        3 -> "encrypted"
                        else -> "comm $commMode"
                    }
                    emit(
                        Iso7816Entry(
                            title = "File $fid: $typeName, $commName",
                            apduHex = "",
                            responseHex = "",
                            sw = null,
                            dataText = describeSettings(settings)
                        )
                    )

                    if (commMode != 0) {
                        emit(
                            Iso7816Entry(
                                title = "File $fid skipped",
                                apduHex = "",
                                responseHex = "",
                                sw = null,
                                dataText = "This file requires $commName communication. Reading it needs the application key and MAC/encryption support."
                            )
                        )
                        continue
                    }

                    when (fileType) {
                        0, 1 -> {
                            val (data, truncated) = readStandardFile(session, fid, ::emit)
                            if (data.isNotEmpty()) {
                                filesRead++
                                emit(fileEntry(fid, typeName, data, truncated))
                            }
                        }
                        2 -> {
                            val getValue = cmd(0x90, 0x6C, 0x00, 0x00, 0x01, fid, 0x00)
                            val (value, vSw) = transceive(session, getValue, ::emit, "Get value (file $fid)")
                            if (vSw == SW_OK && value.size >= 4) {
                                val v = (value[0].toInt() and 0xFF) or
                                    ((value[1].toInt() and 0xFF) shl 8) or
                                    ((value[2].toInt() and 0xFF) shl 16) or
                                    ((value[3].toInt() and 0xFF) shl 24)
                                emit(
                                    Iso7816Entry(
                                        title = "Value of file $fid",
                                        apduHex = "",
                                        responseHex = ByteUtils.bytesToHex(value, spaced = true),
                                        sw = null,
                                        dataText = "$v"
                                    )
                                )
                                filesRead++
                            }
                        }
                        3, 4 -> {
                            if (settings.size >= 10) {
                                val recordSize = (settings[4].toInt() and 0xFF) or
                                    ((settings[5].toInt() and 0xFF) shl 8) or
                                    ((settings[6].toInt() and 0xFF) shl 16)
                                val maxRecords = (settings[7].toInt() and 0xFF) or
                                    ((settings[8].toInt() and 0xFF) shl 8) or
                                    ((settings[9].toInt() and 0xFF) shl 16)
                                val want = (recordSize * maxRecords).coerceAtMost(512)
                                if (want > 0) {
                                    val readApdu = cmd(0x90, 0xBB, 0x00, 0x00, 0x07, fid) + le3(0) + le3(want) + byteArrayOf(0x00)
                                    val (recData, recSw) = transceive(session, readApdu, ::emit, "Read records (file $fid)")
                                    if (recSw == SW_OK && recData.isNotEmpty()) {
                                        filesRead++
                                        emit(
                                            Iso7816Entry(
                                                title = "Records of file $fid",
                                                apduHex = ByteUtils.bytesToHex(readApdu, spaced = true),
                                                responseHex = ByteUtils.bytesToHex(recData, spaced = true),
                                                sw = "9100",
                                                dataText = textOf(recData) ?: "${recData.size} bytes ($recordSize × $maxRecords records)"
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (filesRead == 0) {
                emit(
                    Iso7816Entry(
                        title = "No readable files",
                        apduHex = "",
                        responseHex = "",
                        sw = null,
                        dataText = if (unlock == null) {
                            "The card exposes no plain files, or the files' read access requires authentication. Use the Unlock section with the application key."
                        } else {
                            "No file could be read with this key. Check the key number, key value, or key type."
                        }
                    )
                )
            }
        } finally {
            session.close()
        }
        return collected
    }

    /** Reads the application list without touching file data. */
    private suspend fun discoverApps(
        protocol: ChameleonProtocol,
        onEntry: (Iso7816Entry) -> Unit
    ): List<ByteArray> {
        val session = Iso14443a4Session(protocol)
        return try {
            val (appData, appSw) = transceive(session, cmd(0x90, 0x6A, 0x00, 0x00, 0x00), onEntry, "DESFire GET APPLICATION IDS")
            val apps = mutableListOf<ByteArray>()
            if (appSw == SW_OK) {
                var p = 0
                while (p + 3 <= appData.size) {
                    apps.add(appData.copyOfRange(p, p + 3))
                    p += 3
                }
            }
            (listOf(byteArrayOf(0, 0, 0)) + apps).distinctBy { hex(it) }
        } finally {
            session.close()
        }
    }

    /**
     * Tries a small list of common factory keys against each application.
     * Never exceeds the DESFire failed-auth counter because every attempt runs
     * in a fresh powered session.
     */
    suspend fun tryDefaultUnlock(
        protocol: ChameleonProtocol,
        keyNo: Int,
        onEntry: (Iso7816Entry) -> Unit,
        onStatus: (String) -> Unit = {}
    ): DesfireUnlock? {
        val apps = discoverApps(protocol, onEntry)
            .sortedBy { if (hex(it) == "000000") 1 else 0 }
        val candidates = listOf(
            DesfireKeyType.AES to ByteArray(16),
            DesfireKeyType.AES to ByteArray(16) { 0xFF.toByte() },
            DesfireKeyType.AES to ByteArray(16) { 0xAA.toByte() },
            DesfireKeyType.AES to ByteArray(16) { 0x55.toByte() },
            DesfireKeyType.DES3 to ByteArray(16),
            DesfireKeyType.DES3 to ByteArray(16) { 0xFF.toByte() }
        )
        for (aid in apps) {
            for ((type, key) in candidates) {
                onStatus("Trying ${type.label} key $keyNo on ${hex(aid)}...")
                val session = Iso14443a4Session(protocol)
                try {
                    val selResp = session.apdu(cmd(0x90, 0x5A, 0x00, 0x00, 0x03) + aid + byteArrayOf(0x00))
                    if (status(selResp) != SW_OK) continue
                    val unlock = DesfireUnlock(keyNo, key, listOf(type))
                    if (authenticate(session, unlock, aid, verbose = false, onEntry = onEntry)) {
                        return unlock
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // try the next candidate
                } finally {
                    session.close()
                }
            }
        }
        return null
    }

    private suspend fun readStandardFile(
        session: Iso14443a4Session,
        fid: Int,
        onEntry: (Iso7816Entry) -> Unit
    ): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val limit = 1024
        var offset = 0
        var truncated = false
        var guard = 0
        var lastSw = -1
        var lastApdu: ByteArray? = null
        while (offset < limit && guard++ < 64) {
            var advanced = false
            for (len in intArrayOf(32, 16, 8, 4, 2, 1)) {
                val apdu = cmd(0x90, 0xBD, 0x00, 0x00, 0x07, fid) + le3(offset) + le3(len) + byteArrayOf(0x00)
                lastApdu = apdu
                val resp = session.apdu(apdu, 1200)
                val sw = status(resp)
                lastSw = sw
                val data = payload(resp)
                if (sw == SW_OK && data.isNotEmpty()) {
                    out.write(data)
                    offset += data.size
                    advanced = true
                    break
                }
                if (sw == SW_OK && data.isEmpty()) {
                    return out.toByteArray() to false
                }
            }
            if (!advanced) {
                if (out.size() == 0 && lastApdu != null) {
                    addEntry(
                        onEntry,
                        "Read file $fid failed",
                        lastApdu,
                        ByteArray(0),
                        lastSw,
                        "The card rejected ReadData (SW ${"%04X".format(lastSw)}). The file's read access likely requires authentication."
                    )
                }
                break
            }
            if (offset >= limit) truncated = true
        }
        return out.toByteArray() to (truncated || offset >= limit)
    }

    private fun fileEntry(fid: Int, typeName: String, data: ByteArray, truncated: Boolean): Iso7816Entry {
        val text = textOf(data)
        val hex = ByteUtils.bytesToHex(data, spaced = data.size <= 256)
        return Iso7816Entry(
            title = "Content of file $fid ($typeName, ${data.size} bytes${if (truncated) ", truncated" else ""})",
            apduHex = "",
            responseHex = if (hex.length <= 4000) hex else hex.take(4000) + "…",
            sw = "9100",
            dataText = text
        )
    }

    private fun describeSettings(settings: ByteArray): String = buildString {
        val fileType = settings[0].toInt() and 0xFF
        val comm = settings[1].toInt() and 0xFF
        append("Type $fileType, communication ")
        append(
            when (comm) {
                0 -> "plain"
                1 -> "MACed"
                3 -> "encrypted"
                else -> comm.toString()
            }
        )
        if (settings.size >= 4) {
            val access = ((settings[2].toInt() and 0xFF) shl 8) or (settings[3].toInt() and 0xFF)
            fun right(nibble: Int): String = when (nibble) {
                0x0 -> "master key"
                0xE -> "free"
                0xF -> "never"
                else -> "key $nibble"
            }
            append(" • access %04X (read: %s, write: %s)".format(
                access,
                right((access shr 12) and 0x0F),
                right((access shr 8) and 0x0F)
            ))
        }
        if (fileType in 3..4 && settings.size >= 10) {
            val recordSize = (settings[4].toInt() and 0xFF) or
                ((settings[5].toInt() and 0xFF) shl 8) or
                ((settings[6].toInt() and 0xFF) shl 16)
            val maxRecords = (settings[7].toInt() and 0xFF) or
                ((settings[8].toInt() and 0xFF) shl 8) or
                ((settings[9].toInt() and 0xFF) shl 16)
            append(" • record size $recordSize, records $maxRecords")
        }
    }
}
