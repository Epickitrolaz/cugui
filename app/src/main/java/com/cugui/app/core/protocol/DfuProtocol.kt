package com.cugui.app.core.protocol

import com.cugui.app.core.model.ChameleonDevice
import com.cugui.app.core.model.ConnectionType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

object SlipCodec {
    private const val END = 0xC0
    private const val ESC = 0xDB
    private const val ESC_END = 0xDC
    private const val ESC_ESC = 0xDD

    fun encode(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>(data.size + 8)
        for (b in data) {
            when (b.toInt() and 0xFF) {
                END -> {
                    out.add(ESC.toByte())
                    out.add(ESC_END.toByte())
                }
                ESC -> {
                    out.add(ESC.toByte())
                    out.add(ESC_ESC.toByte())
                }
                else -> out.add(b)
            }
        }
        out.add(END.toByte())
        return out.toByteArray()
    }

    class Decoder {
        private val current = ArrayList<Byte>(64)
        private var escaping = false
        private var invalid = false

        fun feed(chunk: ByteArray): List<ByteArray> {
            val packets = mutableListOf<ByteArray>()
            for (raw in chunk) {
                val b = raw.toInt() and 0xFF
                if (invalid) {
                    if (b == END) {
                        invalid = false
                        current.clear()
                    }
                    continue
                }
                if (escaping) {
                    escaping = false
                    when (b) {
                        ESC_END -> current.add(END.toByte())
                        ESC_ESC -> current.add(ESC.toByte())
                        else -> {
                            invalid = true
                            current.clear()
                        }
                    }
                } else {
                    when (b) {
                        END -> {
                            if (current.isNotEmpty()) {
                                packets.add(current.toByteArray())
                                current.clear()
                            }
                        }
                        ESC -> escaping = true
                        else -> current.add(raw)
                    }
                }
            }
            return packets
        }
    }
}

/**
 * Lightweight protobuf wire-format parser for Nordic DFU init packet (dfu-cc.proto).
 * Validates that application.bin matches the hash inside SignedCommand.command.init.hash.
 */
object DfuManifestValidator {
    fun unpackAndValidate(zipBytes: ByteArray): Pair<ByteArray, ByteArray> {
        var dat: ByteArray? = null
        var bin: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val name = entry.name.substringAfterLast('/')
                    when (name) {
                        "application.dat" -> dat = zis.readBytes()
                        "application.bin" -> bin = zis.readBytes()
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        val datBytes = dat ?: throw IllegalArgumentException("Firmware zip missing application.dat")
        val binBytes = bin ?: throw IllegalArgumentException("Firmware zip missing application.bin")
        validate(datBytes, binBytes)
        return datBytes to binBytes
    }

    fun validate(dat: ByteArray, bin: ByteArray) {
        if (dat.isEmpty() || bin.isEmpty()) throw IllegalArgumentException("Empty firmware image")
        val packetFields = parseWireFields(dat)
        val signedCmd = packetFields[2]?.firstOrNull()
            ?: throw IllegalArgumentException("Firmware init packet is not signed")
        val signedFields = parseWireFields(signedCmd)
        val cmdBytes = signedFields[1]?.firstOrNull()
            ?: throw IllegalArgumentException("Missing command in signed DFU packet")
        val cmdFields = parseWireFields(cmdBytes)
        val initBytes = cmdFields[2]?.firstOrNull()
            ?: throw IllegalArgumentException("Missing init command in DFU packet")
        val initFields = parseWireFields(initBytes)
        val hashBytes = initFields[8]?.firstOrNull()
            ?: throw IllegalArgumentException("Missing hash in DFU init command")
        val hashFields = parseWireFields(hashBytes)
        val hashType = hashFields[1]?.firstOrNull()?.let { readVarint(it).toInt() } ?: 0
        val expectedReversed = hashFields[2]?.firstOrNull()
            ?: throw IllegalArgumentException("Missing hash digest")
        val expected = expectedReversed.reversedArray()

        val algo = when (hashType) {
            2 -> "SHA-1"
            3 -> "SHA-256"
            4 -> "SHA-512"
            else -> throw IllegalArgumentException("Unsupported DFU hash type: $hashType")
        }
        val actual = MessageDigest.getInstance(algo).digest(bin)
        if (!expected.contentEquals(actual)) {
            throw IllegalStateException("Firmware hash mismatch ($algo)")
        }
    }

    private fun parseWireFields(data: ByteArray): Map<Int, List<ByteArray>> {
        val map = mutableMapOf<Int, MutableList<ByteArray>>()
        var pos = 0
        while (pos < data.size) {
            val (tag, nextPos) = readVarintWithPos(data, pos)
            pos = nextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val start = pos
                    val (_, after) = readVarintWithPos(data, pos)
                    map.getOrPut(fieldNum) { mutableListOf() }.add(data.copyOfRange(start, after))
                    pos = after
                }
                2 -> {
                    val (len, afterLen) = readVarintWithPos(data, pos)
                    val end = (afterLen + len.toInt()).coerceAtMost(data.size)
                    map.getOrPut(fieldNum) { mutableListOf() }.add(data.copyOfRange(afterLen, end))
                    pos = end
                }
                1 -> pos += 8
                5 -> pos += 4
                else -> break
            }
        }
        return map
    }

    private fun readVarint(bytes: ByteArray): Long = readVarintWithPos(bytes, 0).first

    private fun readVarintWithPos(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < data.size) {
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return result to pos
    }
}

class DfuClient(private val transport: ChameleonTransport) {
    companion object {
        private const val TAG = "DFU"
        private const val CMD_CREATE_OBJECT = 0x01
        private const val CMD_SET_PRN = 0x02
        private const val CMD_CALC_CHECKSUM = 0x03
        private const val CMD_EXECUTE = 0x04
        private const val CMD_READ_OBJECT = 0x06
        private const val CMD_GET_SERIAL_MTU = 0x07
        private const val CMD_WRITE_OBJECT = 0x08
        private const val CMD_RESPONSE = 0x60
    }

    private val isBle = transport.connectionType == ConnectionType.BLE
    private val slipDecoder = SlipCodec.Decoder()
    @Volatile private var pendingResponse: CompletableDeferred<ByteArray>? = null
    private var mtu: Int = if (isBle) 256 else 2051

    init {
        transport.setDataListener { chunk ->
            if (isBle) {
                pendingResponse?.takeIf { !it.isCompleted }?.complete(chunk)
            } else {
                for (pkt in slipDecoder.feed(chunk)) {
                    pendingResponse?.takeIf { !it.isCompleted }?.complete(pkt)
                }
            }
        }
    }

    private suspend fun sendCmd(cmd: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 10000L): ByteArray {
        val raw = byteArrayOf(cmd.toByte(), *payload)
        val wire = if (isBle) raw else SlipCodec.encode(raw)
        val def = CompletableDeferred<ByteArray>()
        pendingResponse = def
        if (!transport.write(wire, firmwarePacket = false)) {
            throw IllegalStateException("Failed writing DFU command 0x${cmd.toString(16)}")
        }
        val resp = try {
            withTimeout(timeoutMs) { def.await() }
        } catch (_: TimeoutCancellationException) {
            throw IllegalStateException("DFU command 0x${cmd.toString(16)} timed out")
        }
        if (resp.size < 3 || (resp[0].toInt() and 0xFF) != CMD_RESPONSE) {
            throw IllegalStateException("Invalid DFU response")
        }
        if ((resp[1].toInt() and 0xFF) != cmd) {
            throw IllegalStateException("Unexpected DFU response opcode ${resp[1].toInt() and 0xFF}")
        }
        val status = resp[2].toInt() and 0xFF
        if (status != 0x01) {
            val ext = if (status == 0x0B && resp.size >= 4) " ext=0x${(resp[3].toInt() and 0xFF).toString(16)}" else ""
            throw IllegalStateException("DFU error code 0x${status.toString(16)}$ext")
        }
        return resp.copyOfRange(3, resp.size)
    }

    private data class ObjectInfo(val maxSize: Int, val offset: Long, val crc: Long)

    private suspend fun selectObject(type: Int): ObjectInfo {
        val d = sendCmd(CMD_READ_OBJECT, byteArrayOf(type.toByte(), 0, 0, 0))
        return ObjectInfo(
            maxSize = ByteUtils.bytesToU32LE(d, 0).toInt(),
            offset = ByteUtils.bytesToU32LE(d, 4),
            crc = ByteUtils.bytesToU32LE(d, 8)
        )
    }

    private suspend fun createObject(type: Int, size: Int) {
        sendCmd(CMD_CREATE_OBJECT, byteArrayOf(type.toByte(), *ByteUtils.u32ToBytesLE(size.toLong())))
    }

    private suspend fun calculateChecksum(): Pair<Long, Long> {
        val d = sendCmd(CMD_CALC_CHECKSUM)
        return ByteUtils.bytesToU32LE(d, 0) to ByteUtils.bytesToU32LE(d, 4)
    }

    private suspend fun execute() {
        sendCmd(CMD_EXECUTE)
    }

    suspend fun flashAll(dat: ByteArray, bin: ByteArray, onProgress: (Float) -> Unit) {
        sendCmd(CMD_SET_PRN, byteArrayOf(0x00))
        if (!isBle) {
            mtu = runCatching {
                val d = sendCmd(CMD_GET_SERIAL_MTU)
                ByteUtils.bytesToU16LE(d, 0).takeIf { it > 0 } ?: 2051
            }.getOrDefault(2051)
        }
        AppLogger.i(TAG, "DFU starting (isBle=$isBle, mtu=$mtu, dat=${dat.size}, bin=${bin.size})")
        onProgress(0.02f)
        flashObject(0x01, dat) { p -> onProgress(0.02f + p * 0.08f) }
        flashObject(0x02, bin) { p -> onProgress(0.10f + p * 0.90f) }
        AppLogger.i(TAG, "DFU completed successfully")
        onProgress(1f)
    }

    private suspend fun flashObject(objectType: Int, data: ByteArray, onProgress: (Float) -> Unit) {
        var obj = selectObject(objectType)
        val maxSize = obj.maxSize.coerceAtLeast(256)
        var crc = 0L
        var offset = 0
        while (offset < data.size) {
            val chunkLen = minOf(data.size - offset, maxSize)
            val slice = data.copyOfRange(offset, offset + chunkLen)
            val crcBackup = crc
            var succeeded = false
            for (attempt in 1..10) {
                try {
                    createObject(objectType, chunkLen)
                    crc = streamChunk(slice, crcBackup, offset.toLong())
                    delay(5)
                    execute()
                    delay(5)
                    succeeded = true
                    break
                } catch (t: Throwable) {
                    AppLogger.w(TAG, "DFU chunk retry $attempt: ${t.message}")
                    obj = selectObject(objectType)
                    crc = crcBackup
                    delay(100)
                }
            }
            if (!succeeded) throw IllegalStateException("DFU failed at offset $offset")
            offset += chunkLen
            onProgress(offset.toFloat() / data.size.toFloat())
        }
    }

    private suspend fun streamChunk(slice: ByteArray, initialCrc: Long, initialOffset: Long): Long {
        var crc = initialCrc
        var offset = initialOffset
        val packetMax = if (isBle) 20 else ((mtu - 1) / 2 - 1).coerceIn(64, 512)
        var pos = 0
        while (pos < slice.size) {
            val end = minOf(pos + packetMax, slice.size)
            val part = slice.copyOfRange(pos, end)
            val wire = if (isBle) part else SlipCodec.encode(byteArrayOf(CMD_WRITE_OBJECT.toByte(), *part))
            if (!transport.write(wire, firmwarePacket = isBle)) {
                throw IllegalStateException("DFU data packet write failed")
            }
            offset += part.size
            crc = ByteUtils.crc32(part, crc)
            pos = end
        }
        delay(5)
        val (devOffset, devCrc) = calculateChecksum()
        if (devOffset != offset || devCrc != crc) {
            throw IllegalStateException("DFU CRC/offset mismatch: expected ($offset,$crc), got ($devOffset,$devCrc)")
        }
        return crc
    }
}

object FirmwareRepository {
    private fun appArtifactName(device: ChameleonDevice): String =
        if (device == ChameleonDevice.LITE) "lite-dfu-app" else "ultra-dfu-app"

    suspend fun fetchLatestFirmwareZip(device: ChameleonDevice): ByteArray = withContext(Dispatchers.IO) {
        val artifactName = appArtifactName(device)
        // Try GitHub Releases first (stable + prerelease assets)
        val releasesJson = httpGetString("https://api.github.com/repos/RfidResearchGroup/ChameleonUltra/releases")
        val releases = JSONArray(releasesJson)
        for (i in 0 until releases.length()) {
            val rel = releases.getJSONObject(i)
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val asset = assets.getJSONObject(j)
                if (asset.optString("name") == "$artifactName.zip") {
                    val dlUrl = asset.getString("browser_download_url")
                    return@withContext httpGetBytes(dlUrl)
                }
            }
        }
        throw IllegalStateException("No firmware zip found for ${device.displayName}")
    }

    suspend fun fetchLatestCommitSha(device: ChameleonDevice): String = withContext(Dispatchers.IO) {
        val artifactName = appArtifactName(device)
        runCatching {
            val json = JSONObject(
                httpGetString("https://api.github.com/repos/RfidResearchGroup/ChameleonUltra/actions/artifacts?per_page=30&name=$artifactName")
            )
            val artifacts = json.optJSONArray("artifacts") ?: JSONArray()
            var latestRunId = -1L
            var latestSha = ""
            for (i in 0 until artifacts.length()) {
                val art = artifacts.getJSONObject(i)
                if (art.optBoolean("expired")) continue
                val run = art.optJSONObject("workflow_run") ?: continue
                if (run.optString("head_branch") != "main") continue
                val runId = run.optLong("id", -1L)
                if (runId > latestRunId) {
                    latestRunId = runId
                    latestSha = run.optString("head_sha", "")
                }
            }
            if (latestSha.isNotEmpty()) return@withContext latestSha
        }
        val releases = JSONArray(httpGetString("https://api.github.com/repos/RfidResearchGroup/ChameleonUltra/releases"))
        if (releases.length() > 0) {
            return@withContext releases.getJSONObject(0).optString("tag_name", "")
        }
        ""
    }

    private fun httpGetString(urlStr: String): String = httpGetBytes(urlStr).decodeToString()

    fun httpGetBytes(urlStr: String): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("User-Agent", "CUGUIPlus-Android")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} from $urlStr")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
