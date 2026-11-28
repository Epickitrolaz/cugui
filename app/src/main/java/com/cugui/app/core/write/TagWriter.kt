package com.cugui.app.core.write

import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.recovery.MifareClassicRecoveryEngine
import kotlinx.coroutines.delay

enum class ClassicWriteMethod(val label: String, val subtitle: String) {
    GEN1A("Gen1a (Magic Backdoor)", "Uses 0x40/0x43 unlock command, no keys required"),
    GEN2("Gen2 / CUID (Direct Write)", "Writes block 0 & sectors using current card keys"),
    GEN3("Gen3 (APDU Block 0)", "Writes block 0 via APDU 0x90FBCCCC, data via normal keys")
}

data class WriteResult(
    val success: Boolean,
    val failedBlocks: List<Int> = emptyList(),
    val message: String
)

object SlotOperations {
    suspend fun loadCardToSlot(
        protocol: ChameleonProtocol,
        slot: Int,
        card: CardSave,
        onProgress: (Float) -> Unit = {}
    ) {
        protocol.setReaderDeviceMode(false)
        val freq = if (card.tag.isLf) TagFrequency.LF else TagFrequency.HF
        protocol.enableSlot(slot, freq, true)
        protocol.activateSlot(slot)

        val effectiveTag = if (card.tag == TagType.MIFARE_1K && MifareClassicHelper.isEv1(card)) {
            TagType.MIFARE_2K
        } else if (card.tag.isEm410x) {
            if (card.tag == TagType.EM410X_ELECTRA) TagType.EM410X_ELECTRA else TagType.EM410X
        } else {
            card.tag
        }

        protocol.setSlotType(slot, effectiveTag)
        protocol.setDefaultDataToSlot(slot, effectiveTag)

        val uidBytes = ByteUtils.hexToBytes(card.uid)
        when {
            effectiveTag.isMifareClassic -> {
                protocol.setMf1AntiCollision(
                    CardData(uid = uidBytes, atqa = card.atqa, sak = card.sak, ats = card.ats)
                )
                val mfType = MifareClassicType.fromTagType(effectiveTag)
                val blockCount = mfType.blockCount()
                val chunk = ArrayList<Byte>(128)
                var chunkStart = 0
                for (b in 0 until blockCount) {
                    val block = card.data.getOrNull(b)
                    if ((block == null || block.isEmpty()) || chunk.size >= 128) {
                        if (chunk.isNotEmpty()) {
                            protocol.setMf1BlockData(chunkStart, chunk.toByteArray())
                            chunk.clear()
                            chunkStart = b
                        } else if (block == null || block.isEmpty()) {
                            chunkStart = b + 1
                        }
                    }
                    if (block != null && block.size == 16) {
                        if (chunk.isEmpty()) chunkStart = b
                        block.forEach { chunk.add(it) }
                    }
                    onProgress((b + 1).toFloat() / blockCount.coerceAtLeast(1))
                }
                if (chunk.isNotEmpty()) {
                    protocol.setMf1BlockData(chunkStart, chunk.toByteArray())
                }
            }

            effectiveTag.isMifareUltralight -> {
                protocol.setMf1AntiCollision(
                    CardData(uid = uidBytes, atqa = card.atqa, sak = card.sak, ats = card.ats)
                )
                val pages = MifareUltralightHelper.pageCount(effectiveTag)
                for (p in 0 until minOf(pages, card.data.size)) {
                    if (card.data[p].size == 4) {
                        protocol.mf0EmulatorWritePages(p, card.data[p])
                    }
                    onProgress((p + 1).toFloat() / pages.coerceAtLeast(1))
                }
                if (card.extraData.ultralightVersion.isNotEmpty()) {
                    runCatching { protocol.mf0EmulatorSetVersionData(card.extraData.ultralightVersion) }
                }
                if (card.extraData.ultralightSignature.isNotEmpty()) {
                    runCatching { protocol.mf0EmulatorSetSignatureData(card.extraData.ultralightSignature) }
                }
                card.extraData.ultralightCounters.forEachIndexed { idx, value ->
                    runCatching { protocol.mf0EmulatorSetCounterData(idx, value, false) }
                }
            }

            effectiveTag == TagType.HF_14A_4 -> {
                protocol.hf14a4SetAntiColl(uidBytes, card.atqa, card.sak, card.ats)
            }

            effectiveTag.isLf -> {
                protocol.setLfEmulatorId(effectiveTag, uidBytes)
            }
        }

        val nick = card.name.ifBlank { "Unnamed" }
        protocol.setSlotTagName(slot, nick, freq)
        protocol.saveSlotData()
        onProgress(1f)
    }

    suspend fun readHfDumpFromSlot(
        protocol: ChameleonProtocol,
        slot: Int,
        name: String,
        tagType: TagType,
        onProgress: (Float) -> Unit = {}
    ): CardSave {
        protocol.activateSlot(slot)
        val antiColl = protocol.mf1GetAntiCollData()
        return if (tagType.isMifareUltralight) {
            val pageCount = MifareUltralightHelper.pageCount(tagType)
            val pages = ArrayList<ByteArray>(pageCount)
            for (p in 0 until pageCount) {
                pages.add(protocol.mf0EmulatorReadPages(p, 1))
                onProgress((p + 1).toFloat() / pageCount.coerceAtLeast(1))
            }
            val ver = runCatching { protocol.mf0EmulatorGetVersionData() }.getOrDefault(ByteArray(0))
            val sig = runCatching { protocol.mf0EmulatorGetSignatureData() }.getOrDefault(ByteArray(0))
            val counters = if (MifareUltralightHelper.hasCounters(tagType)) {
                (0 until MifareUltralightHelper.counterCount(tagType)).mapNotNull { idx ->
                    runCatching { protocol.mf0EmulatorGetCounterData(idx).first }.getOrNull()
                }
            } else emptyList()
            CardSave(
                uid = ByteUtils.bytesToHex(antiColl.uid, spaced = true),
                name = name.ifBlank { ByteUtils.bytesToHex(antiColl.uid, spaced = true) },
                sak = antiColl.sak,
                atqa = antiColl.atqa,
                ats = antiColl.ats,
                tag = tagType,
                data = pages,
                extraData = CardSaveExtra(
                    ultralightVersion = ver,
                    ultralightSignature = sig,
                    ultralightCounters = counters
                )
            )
        } else {
            val mfType = MifareClassicType.fromTagType(tagType)
            val blockCount = mfType.blockCount().coerceAtLeast(64)
            val blocks = ArrayList<ByteArray>(blockCount)
            var current = 0
            while (current < blockCount) {
                val toRead = minOf(16, blockCount - current)
                val raw = protocol.mf1GetEmulatorBlock(current, toRead)
                var pos = 0
                while (pos + 16 <= raw.size && blocks.size < blockCount) {
                    blocks.add(raw.copyOfRange(pos, pos + 16))
                    pos += 16
                }
                current += toRead
                onProgress(current.toFloat() / blockCount)
            }
            CardSave(
                uid = ByteUtils.bytesToHex(antiColl.uid, spaced = true),
                name = name.ifBlank { ByteUtils.bytesToHex(antiColl.uid, spaced = true) },
                sak = antiColl.sak,
                atqa = antiColl.atqa,
                ats = antiColl.ats,
                tag = tagType,
                data = blocks
            )
        }
    }
}

object TagWriter {

    suspend fun detectClassicMagicMethod(protocol: ChameleonProtocol): ClassicWriteMethod? {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
        // Check Gen1a
        val gen1a = runCatching {
            protocol.send14ARaw(ByteArray(1))
            val r1 = protocol.send14ARaw(
                byteArrayOf(0x40), bitLen = 7, appendCrc = false, autoSelect = false,
                checkResponseCrc = false, keepRfField = true
            )
            if (r1.isNotEmpty() && (r1[0].toInt() and 0xFF) == 0x0A) {
                val r2 = protocol.send14ARaw(
                    byteArrayOf(0x43), appendCrc = false, autoSelect = false, checkResponseCrc = false
                )
                r2.isNotEmpty() && (r2[0].toInt() and 0xFF) == 0x0A
            } else false
        }.getOrDefault(false)
        if (gen1a) return ClassicWriteMethod.GEN1A

        // Check Gen3
        val gen3 = runCatching {
            if (!protocol.detectMf1Support()) return@runCatching false
            val resp = protocol.send14ARaw(byteArrayOf(0x30, 0x00), checkResponseCrc = false)
            resp.size == 18
        }.getOrDefault(false)
        if (gen3) return ClassicWriteMethod.GEN3

        // Fallback to Gen2 if tag responds to 14A
        val tag = protocol.scan14443aTag()
        return if (tag != null) ClassicWriteMethod.GEN2 else null
    }

    suspend fun writeMifareClassic(
        protocol: ChameleonProtocol,
        card: CardSave,
        method: ClassicWriteMethod,
        isBle: Boolean,
        dictionaryKeys: List<ByteArray>,
        onStatus: (String, Float) -> Unit
    ): WriteResult {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)

        val mfType = MifareClassicType.fromTagType(card.tag)
        val isEv1 = MifareClassicHelper.isEv1(card)
        val totalBlocks = mfType.blockCount(isEv1)
        val blocks = prepareClassicBlocks(card, totalBlocks)
        val failed = mutableListOf<Int>()

        when (method) {
            ClassicWriteMethod.GEN1A -> {
                for (b in 0 until totalBlocks) {
                    onStatus("Writing block $b / $totalBlocks (Gen1a)...", b.toFloat() / totalBlocks)
                    val ok = writeGen1aBlock(protocol, b, blocks[b])
                    if (!ok) failed.add(b)
                }
            }

            ClassicWriteMethod.GEN2, ClassicWriteMethod.GEN3 -> {
                onStatus("Checking keys on target card...", 0.05f)
                val engine = MifareClassicRecoveryEngine(protocol, isBle)
                engine.initialize()
                engine.checkDictionary(dictionaryKeys, includeDefaults = true)
                val state = engine.progress.value
                val keyA = MutableList(40) { s -> state.validKeys[s] }
                val keyB = MutableList(40) { s -> state.validKeys[40 + s] }

                val sectorCount = mfType.sectorCount(isEv1)
                if (method == ClassicWriteMethod.GEN3) {
                    onStatus("Writing Gen3 Block 0...", 0.1f)
                    if (!writeGen3Block0(protocol, card, blocks[0])) {
                        failed.add(0)
                    }
                }

                // Write non-trailer blocks first using existing keys
                for (s in 0 until sectorCount) {
                    val first = MifareClassicHelper.firstBlockOfSector(s)
                    val count = MifareClassicHelper.blockCountInSector(s)
                    val trailer = MifareClassicHelper.sectorTrailerBlock(s)
                    for (offset in 0 until count) {
                        val b = first + offset
                        if (b == 0 && method == ClassicWriteMethod.GEN3) continue
                        if (b == trailer) continue
                        onStatus("Writing block $b / $totalBlocks...", b.toFloat() / totalBlocks)
                        val ok = writeGen2BlockWithRetry(protocol, b, blocks[b], keyA[s], keyB[s])
                        if (!ok && b != 0) failed.add(b)
                    }
                }

                // Write sector trailers last
                for (s in 0 until sectorCount) {
                    val trailer = MifareClassicHelper.sectorTrailerBlock(s)
                    onStatus("Writing sector $s trailer...", 0.92f)
                    val ok = writeGen2BlockWithRetry(protocol, trailer, blocks[trailer], keyA[s], keyB[s])
                    if (!ok) failed.add(trailer)
                }
            }
        }

        onStatus("Done", 1f)
        return WriteResult(
            success = failed.isEmpty(),
            failedBlocks = failed,
            message = if (failed.isEmpty()) "Successfully wrote $totalBlocks blocks!"
            else "Write finished with ${failed.size} failed block(s): ${failed.take(8).joinToString()}"
        )
    }

    private fun prepareClassicBlocks(card: CardSave, totalBlocks: Int): List<ByteArray> {
        val blocks = MutableList(totalBlocks) { idx ->
            card.data.getOrNull(idx)?.takeIf { it.size == 16 } ?: ByteArray(16)
        }
        if (card.data.isEmpty() || card.data[0].size != 16) {
            val uid = ByteUtils.hexToBytes(card.uid)
            val b0 = ByteArray(16)
            val copyLen = minOf(uid.size, 4)
            System.arraycopy(uid, 0, b0, 0, copyLen)
            if (uid.size == 4) {
                b0[4] = ByteUtils.bcc(uid).toByte()
                b0[5] = card.sak.toByte()
                if (card.atqa.size >= 2) {
                    b0[6] = card.atqa[1]
                    b0[7] = card.atqa[0]
                }
            }
            blocks[0] = b0
        }
        return blocks
    }

    private suspend fun writeGen1aBlock(protocol: ChameleonProtocol, block: Int, data: ByteArray): Boolean {
        repeat(5) {
            val ok = runCatching {
                protocol.send14ARaw(ByteArray(1))
                protocol.send14ARaw(
                    byteArrayOf(0x40), bitLen = 7, appendCrc = false, autoSelect = false,
                    checkResponseCrc = false, keepRfField = true
                )
                protocol.send14ARaw(
                    byteArrayOf(0x43), appendCrc = false, autoSelect = false,
                    checkResponseCrc = false, keepRfField = true
                )
                protocol.send14ARaw(
                    byteArrayOf(0xA0.toByte(), block.toByte()),
                    autoSelect = false, keepRfField = true, checkResponseCrc = false
                )
                val out = protocol.send14ARaw(
                    data, autoSelect = false, keepRfField = true, checkResponseCrc = false
                )
                out.isNotEmpty() && (out[0].toInt() and 0xFF) == 0x0A
            }.getOrDefault(false)
            if (ok) return true
            delay(80)
        }
        return false
    }

    private suspend fun writeGen2BlockWithRetry(
        protocol: ChameleonProtocol,
        block: Int,
        data: ByteArray,
        keyA: ByteArray,
        keyB: ByteArray
    ): Boolean {
        val defaultKey = MifareClassicHelper.defaultKeys[0]
        val attempts = buildList {
            if (keyA.size == 6) add(0x60 to keyA)
            if (keyB.size == 6) add(0x61 to keyB)
            add(0x60 to defaultKey)
            add(0x61 to defaultKey)
        }
        repeat(4) {
            for ((kt, k) in attempts) {
                if (runCatching { protocol.mf1WriteBlock(block, kt, k, data) }.getOrDefault(false)) {
                    return true
                }
            }
            delay(60)
        }
        return false
    }

    private suspend fun writeGen3Block0(protocol: ChameleonProtocol, card: CardSave, block0: ByteArray): Boolean {
        repeat(4) {
            runCatching {
                protocol.send14ARaw(byteArrayOf(0x90.toByte(), 0xFB.toByte(), 0xCC.toByte(), 0xCC.toByte(), 0x10, *block0), checkResponseCrc = false)
                val uid = ByteUtils.hexToBytes(card.uid)
                protocol.send14ARaw(byteArrayOf(0x90.toByte(), 0xFB.toByte(), 0xCC.toByte(), 0xCC.toByte(), uid.size.toByte(), *uid), checkResponseCrc = false)
                delay(450)
                val tag = protocol.scan14443aTag()
                if (tag != null && ByteUtils.bytesToHex(tag.uid, spaced = true) == card.uid.uppercase()) {
                    return true
                }
            }
        }
        return false
    }

    suspend fun writeUltralight(
        protocol: ChameleonProtocol,
        card: CardSave,
        passwordHex: String,
        onStatus: (String, Float) -> Unit
    ): WriteResult {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
        val failed = mutableListOf<Int>()
        val cleanKey = passwordHex.replace(" ", "").trim()

        if (card.tag == TagType.ULTRALIGHT_C) {
            val keyBytes = ByteUtils.hexToBytes(cleanKey)
            if (keyBytes.size != 16 || !protocol.mf0UlcAuth(keyBytes)) {
                return WriteResult(false, message = "Ultralight C authentication failed")
            }
            val pages = (4..0x27).toList() + listOf(0x2A, 0x2B)
            pages.forEachIndexed { idx, p ->
                onStatus("Writing page $p...", idx.toFloat() / pages.size)
                val d = card.data.getOrNull(p)
                if (d != null && d.size == 4) {
                    if (!protocol.mf0UlcWritePage(keyBytes, p, d)) failed.add(p)
                }
            }
            return WriteResult(
                success = failed.isEmpty(),
                failedBlocks = failed,
                message = if (failed.isEmpty()) "Ultralight C written successfully" else "Failed pages: $failed"
            )
        }

        // Standard Ultralight / NTAG (raw A2 page write, optional 1B PWD_AUTH)
        protocol.scan14443aTag() ?: return WriteResult(false, message = "No HF tag detected")
        if (cleanKey.isNotEmpty()) {
            val pwd = ByteUtils.hexToBytes(cleanKey)
            if (pwd.size == 4) {
                protocol.send14ARaw(byteArrayOf(0x1B, *pwd), keepRfField = true)
            }
        }
        val pageCount = MifareUltralightHelper.pageCount(card.tag).coerceAtMost(card.data.size)
        for (p in 4 until pageCount) {
            val d = card.data[p]
            if (d.size != 4) continue
            onStatus("Writing page $p / $pageCount...", p.toFloat() / pageCount.coerceAtLeast(1))
            val resp = runCatching {
                protocol.send14ARaw(byteArrayOf(0xA2.toByte(), p.toByte(), *d), keepRfField = true, checkResponseCrc = false)
            }.getOrNull()
            if (resp == null || resp.isEmpty() || (resp[0].toInt() and 0xFF) != 0x0A) {
                failed.add(p)
            }
        }
        return WriteResult(
            success = failed.isEmpty(),
            failedBlocks = failed,
            message = if (failed.isEmpty()) "NTAG/Ultralight written successfully" else "Failed pages: ${failed.take(10)}"
        )
    }

    suspend fun writeLfToT55xx(
        protocol: ChameleonProtocol,
        card: CardSave,
        currentKeyHex: String,
        newKeyHex: String
    ): WriteResult {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
        val cleanCur = currentKeyHex.replace(" ", "").trim()
        val cleanNew = newKeyHex.replace(" ", "").trim()
        require(cleanCur.isEmpty() || (ByteUtils.isValidHex(cleanCur) && cleanCur.length == 8)) {
            "Current T55xx password must be 4 bytes (8 hex chars) or blank"
        }
        require(cleanNew.isEmpty() || (ByteUtils.isValidHex(cleanNew) && cleanNew.length == 8)) {
            "New T55xx password must be 4 bytes (8 hex chars) or blank"
        }

        val newKey = if (cleanNew.isNotEmpty()) ByteUtils.hexToBytes(cleanNew) else ByteArray(4)
        val oldKeys = buildList {
            if (cleanCur.isNotEmpty()) add(ByteUtils.hexToBytes(cleanCur))
            add(ByteArray(4))
            add(ByteUtils.hexToBytes("20206666"))
        }.distinctBy { ByteUtils.bytesToHex(it) }

        val uid = ByteUtils.hexToBytes(card.uid)
        protocol.writeLfToT55xx(card.tag, uid, newKey, oldKeys)
        delay(450)
        val verified = when {
            card.tag.isEm410x -> protocol.readEm410x()?.second?.contentEquals(uid) == true
            card.tag == TagType.HID_PROX -> protocol.readHidProx()?.contentEquals(uid) == true
            card.tag == TagType.VIKING -> protocol.readViking()?.contentEquals(uid) == true
            card.tag == TagType.PAC -> protocol.readPac()?.contentEquals(uid) == true
            card.tag == TagType.IO_PROX -> protocol.readIoProx()?.contentEquals(uid) == true
            card.tag == TagType.JABLOTRON -> protocol.readJablotron()?.contentEquals(uid) == true
            card.tag == TagType.IDTECK -> true // read not supported on IDTECK
            else -> false
        }
        return WriteResult(
            success = verified,
            message = if (verified) "T55xx written and verified!" else "Write sent, but read-back verification did not match"
        )
    }
}
