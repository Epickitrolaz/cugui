package com.cugui.app.core.verify

import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.recovery.MifareClassicRecoveryEngine
import com.cugui.app.core.write.SlotOperations

/** Reads a physical tag or a device slot into a CardSave so it can be diffed. */
object TagVerifier {

    suspend fun readPhysical(
        protocol: ChameleonProtocol,
        reference: CardSave,
        onStatus: (String) -> Unit = {}
    ): CardSave {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)

        if (reference.tag.isLf) {
            onStatus("Reading LF tag...")
            return readLf(protocol, reference)
        }

        onStatus("Scanning HF tag...")
        val card = protocol.scan14443aTag()
            ?: throw IllegalStateException("No 13.56 MHz tag in the field")
        val uidHex = ByteUtils.bytesToHex(card.uid, spaced = true)

        val mf1 = runCatching { protocol.detectMf1Support() }.getOrDefault(false)
        if (mf1) {
            onStatus("MIFARE Classic detected — checking default keys...")
            val engine = MifareClassicRecoveryEngine(protocol, false)
            val init = engine.initialize()
            engine.checkDictionary(emptyList(), includeDefaults = true)
            onStatus("Reading blocks with the recovered default keys...")
            val blocks = engine.dumpCard()
            return CardSave(
                uid = uidHex,
                name = "Physical $uidHex",
                tag = init.type.toTagType(),
                sak = card.sak,
                atqa = card.atqa,
                ats = card.ats,
                data = blocks
            )
        }

        val ulType = detectUltralightOrIso4(protocol, card)
        if (ulType.isMifareUltralight) {
            onStatus("Reading Ultralight/NTAG pages...")
            val pageCount = MifareUltralightHelper.pageCount(ulType)
            val pages = MutableList(pageCount) { ByteArray(4) }
            var p = 0
            while (p < pageCount) {
                val resp = runCatching { protocol.send14ARaw(byteArrayOf(0x30, p.toByte()), keepRfField = true) }
                    .getOrDefault(ByteArray(0))
                for (k in 0 until 4) {
                    if (p + k < pageCount && (k * 4 + 4) <= resp.size) {
                        pages[p + k] = resp.copyOfRange(k * 4, k * 4 + 4)
                    }
                }
                p += 4
            }
            val ver = runCatching { protocol.send14ARaw(byteArrayOf(0x60), keepRfField = true) }.getOrDefault(ByteArray(0))
            val sig = runCatching { protocol.send14ARaw(byteArrayOf(0x3C, 0x00), keepRfField = true) }.getOrDefault(ByteArray(0))
            return CardSave(
                uid = uidHex,
                name = "Physical $uidHex",
                tag = ulType,
                sak = card.sak,
                atqa = card.atqa,
                ats = card.ats,
                data = pages,
                extraData = CardSaveExtra(ultralightVersion = ver, ultralightSignature = sig)
            )
        }

        return CardSave(
            uid = uidHex,
            name = "Physical $uidHex",
            tag = ulType,
            sak = card.sak,
            atqa = card.atqa,
            ats = card.ats
        )
    }

    suspend fun readSlot(
        protocol: ChameleonProtocol,
        slot: Int,
        reference: CardSave,
        onStatus: (String) -> Unit = {}
    ): CardSave {
        val slots = protocol.getAllSlots()
        val info = slots.getOrNull(slot) ?: throw IllegalStateException("Slot ${slot + 1} not available")
        onStatus("Reading Slot ${slot + 1}...")
        protocol.activateSlot(slot)

        if (info.lfType.isLf) {
            val id = protocol.getLfEmulatorId(info.lfType)
            return CardSave(
                uid = ByteUtils.bytesToHex(id, spaced = true),
                name = info.lfName.ifBlank { "Slot ${slot + 1}" },
                tag = info.lfType
            )
        }
        if (info.hfType.isMifareClassic || info.hfType.isMifareUltralight) {
            return SlotOperations.readHfDumpFromSlot(
                protocol,
                slot,
                info.hfName.ifBlank { "Slot ${slot + 1}" },
                info.hfType
            )
        }
        val antiColl = protocol.mf1GetAntiCollData()
        return CardSave(
            uid = ByteUtils.bytesToHex(antiColl.uid, spaced = true),
            name = info.hfName.ifBlank { "Slot ${slot + 1}" },
            tag = info.hfType,
            sak = antiColl.sak,
            atqa = antiColl.atqa,
            ats = antiColl.ats
        )
    }

    private suspend fun readLf(protocol: ChameleonProtocol, reference: CardSave): CardSave {
        val found: Pair<TagType, ByteArray>? = when {
            reference.tag.isEm410x -> protocol.readEm410x()
            reference.tag == TagType.HID_PROX -> protocol.readHidProx()?.let { TagType.HID_PROX to it }
            reference.tag == TagType.VIKING -> protocol.readViking()?.let { TagType.VIKING to it }
            reference.tag == TagType.PAC -> protocol.readPac()?.let { TagType.PAC to it }
            reference.tag == TagType.IO_PROX -> protocol.readIoProx()?.let { TagType.IO_PROX to it }
            reference.tag == TagType.JABLOTRON -> protocol.readJablotron()?.let { TagType.JABLOTRON to it }
            else -> null
        }
        val result = found ?: throw IllegalStateException("No matching 125 kHz tag in the field")

        return CardSave(
            uid = ByteUtils.bytesToHex(result.second, spaced = true),
            name = "Physical ${ByteUtils.bytesToHex(result.second, spaced = true)}",
            tag = result.first
        )
    }

    private suspend fun detectUltralightOrIso4(protocol: ChameleonProtocol, card: CardData): TagType {
        if (card.ats.isNotEmpty()) {
            val ver = runCatching { protocol.send14ARaw(byteArrayOf(0x60)) }.getOrNull()
            if (ver != null && ver.size >= 7) {
                return MifareUltralightHelper.typeFromVersion(ver)
            }
            return TagType.HF_14A_4
        }
        return runCatching {
            if (protocol.send14ARaw(byteArrayOf(0x30, 15), checkResponseCrc = false).isEmpty()) return@runCatching TagType.HF_14A_4
            if (protocol.send14ARaw(byteArrayOf(0x30, 230.toByte()), checkResponseCrc = false).size != 1) return@runCatching TagType.NTAG_216
            if (protocol.send14ARaw(byteArrayOf(0x30, 134.toByte()), checkResponseCrc = false).size != 1) return@runCatching TagType.NTAG_215
            if (protocol.send14ARaw(byteArrayOf(0x30, 44), checkResponseCrc = false).size != 1) return@runCatching TagType.NTAG_213
            if (protocol.send14ARaw(byteArrayOf(0x30, 40), checkResponseCrc = false).size != 1) return@runCatching TagType.NTAG_212
            if (protocol.send14ARaw(byteArrayOf(0x30, 19), checkResponseCrc = false).size != 1) return@runCatching TagType.NTAG_210
            TagType.ULTRALIGHT
        }.getOrDefault(TagType.ULTRALIGHT)
    }
}
