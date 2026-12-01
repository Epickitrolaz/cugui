package com.cugui.app.core.nfc

import android.nfc.Tag
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import com.cugui.app.core.model.CardSave
import com.cugui.app.core.model.MifareClassicHelper
import com.cugui.app.core.model.MifareClassicType
import com.cugui.app.core.model.MifareUltralightHelper
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.write.WriteResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Writes saved card data to a physical tag using only the phone NFC API.
 *
 * MIFARE Classic: direct (Gen2-style) block writes with known sector keys.
 * Gen1a/Gen3 magic commands and Crypto1 are not exposed by Android.
 * Ultralight/NTAG: page writes via MifareUltralight, optional PWD_AUTH.
 */
object PhoneTagWriter {

    suspend fun writeMifareClassic(
        controller: PhoneNfcController,
        tag: Tag,
        card: CardSave,
        dictionaryKeys: List<ByteArray> = emptyList(),
        onStatus: (String, Float) -> Unit
    ): WriteResult {
        val mfc = MifareClassic.get(tag)
            ?: return WriteResult(false, message = "MIFARE Classic is not supported by this phone/NFC chip")
        val mfType = MifareClassicType.fromTagType(card.tag)
        val sectorCount = mfType.sectorCount()
        val totalBlocks = mfType.blockCount()
        if (sectorCount == 0 || totalBlocks == 0) {
            return WriteResult(false, message = "Unsupported MIFARE Classic size")
        }
        val blocks = prepareClassicBlocks(card, totalBlocks)
        val keys = buildList {
            addAll(MifareClassicHelper.defaultKeys)
            addAll(dictionaryKeys)
        }.distinctBy { ByteUtils.bytesToHex(it) }.filter { it.size == 6 }
        val failed = mutableListOf<Int>()

        return try {
            controller.withTag(tag) {
                mfc.connect()
                try {
                    onStatus("Finding sector keys…", 0.03f)
                    val keyA = MutableList(40) { ByteArray(0) }
                    val keyB = MutableList(40) { ByteArray(0) }
                    for (sector in 0 until sectorCount) {
                        currentCoroutineContext().ensureActive()
                        for (key in keys) {
                            if (keyA[sector].isEmpty() &&
                                runCatching { mfc.authenticateSectorWithKeyA(sector, key) }.getOrDefault(false)
                            ) {
                                keyA[sector] = key
                                break
                            }
                        }
                        for (key in keys) {
                            if (keyB[sector].isEmpty() &&
                                runCatching { mfc.authenticateSectorWithKeyB(sector, key) }.getOrDefault(false)
                            ) {
                                keyB[sector] = key
                                break
                            }
                        }
                    }

                    // Data blocks first, then sector trailers.
                    for (sector in 0 until sectorCount) {
                        val first = MifareClassicHelper.firstBlockOfSector(sector)
                        val count = MifareClassicHelper.blockCountInSector(sector)
                        val trailer = MifareClassicHelper.sectorTrailerBlock(sector)
                        var authenticated = false
                        for (offset in 0 until count) {
                            currentCoroutineContext().ensureActive()
                            val block = first + offset
                            if (block == trailer) continue
                            if (!authenticated) {
                                authenticated = authSector(mfc, sector, keyA[sector], keyB[sector])
                            }
                            if (!authenticated) {
                                failed.add(block)
                                continue
                            }
                            onStatus("Writing block $block / $totalBlocks…", block.toFloat() / totalBlocks)
                            val ok = runCatching { mfc.writeBlock(block, blocks[block]) }.isSuccess
                            if (!ok) failed.add(block)
                        }
                        onStatus("Writing sector $sector trailer…", 0.96f)
                        if (authSector(mfc, sector, keyA[sector], keyB[sector])) {
                            val ok = runCatching { mfc.writeBlock(trailer, blocks[trailer]) }.isSuccess
                            if (!ok) failed.add(trailer)
                        } else {
                            failed.add(trailer)
                        }
                    }
                    onStatus("Done", 1f)
                    WriteResult(
                        success = failed.isEmpty(),
                        failedBlocks = failed,
                        message = if (failed.isEmpty()) {
                            "Wrote $totalBlocks blocks via phone NFC"
                        } else {
                            "Write finished with ${failed.size} failed block(s): ${failed.take(8).joinToString()}"
                        }
                    )
                } finally {
                    runCatching { mfc.close() }
                }
            }
        } catch (t: Throwable) {
            WriteResult(false, message = "Phone NFC write failed: ${t.message}")
        }
    }

    suspend fun writeUltralight(
        controller: PhoneNfcController,
        tag: Tag,
        card: CardSave,
        passwordHex: String,
        onStatus: (String, Float) -> Unit
    ): WriteResult {
        val mfu = MifareUltralight.get(tag)
            ?: return WriteResult(false, message = "Ultralight/NTAG is not supported by this phone/NFC chip")
        val pageCount = MifareUltralightHelper.pageCount(card.tag).coerceAtMost(card.data.size)
        if (pageCount <= 4) return WriteResult(false, message = "No user pages to write")
        val failed = mutableListOf<Int>()
        val clean = passwordHex.replace(" ", "").trim()
        return try {
            controller.withTag(tag) {
                mfu.connect()
                try {
                    if (clean.isNotEmpty()) {
                        val pwd = ByteUtils.hexToBytes(clean)
                        if (pwd.size == 4) {
                            onStatus("Authenticating with password…", 0.02f)
                            mfu.transceive(byteArrayOf(0x1B, *pwd))
                        }
                    }
                    for (page in 4 until pageCount) {
                        currentCoroutineContext().ensureActive()
                        val data = card.data.getOrNull(page)?.takeIf { it.size == 4 } ?: continue
                        onStatus("Writing page $page / $pageCount…", page.toFloat() / pageCount)
                        val ok = runCatching { mfu.writePage(page, data) }.isSuccess
                        if (!ok) failed.add(page)
                    }
                    onStatus("Done", 1f)
                    WriteResult(
                        success = failed.isEmpty(),
                        failedBlocks = failed,
                        message = if (failed.isEmpty()) {
                            "Wrote ${pageCount - 4} pages via phone NFC"
                        } else {
                            "Write finished with ${failed.size} failed page(s): ${failed.take(10).joinToString()}"
                        }
                    )
                } finally {
                    runCatching { mfu.close() }
                }
            }
        } catch (t: Throwable) {
            WriteResult(false, message = "Phone NFC write failed: ${t.message}")
        }
    }

    private fun authSector(mfc: MifareClassic, sector: Int, keyA: ByteArray, keyB: ByteArray): Boolean {
        if (keyA.size == 6 && runCatching { mfc.authenticateSectorWithKeyA(sector, keyA) }.getOrDefault(false)) return true
        if (keyB.size == 6 && runCatching { mfc.authenticateSectorWithKeyB(sector, keyB) }.getOrDefault(false)) return true
        return false
    }

    private fun prepareClassicBlocks(card: CardSave, totalBlocks: Int): List<ByteArray> {
        val blocks = MutableList(totalBlocks) { idx ->
            card.data.getOrNull(idx)?.takeIf { it.size == 16 } ?: ByteArray(16)
        }
        if (card.data.isEmpty() || card.data[0].size != 16) {
            val uid = ByteUtils.hexToBytes(card.uid)
            val b0 = ByteArray(16)
            System.arraycopy(uid, 0, b0, 0, minOf(uid.size, 4))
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
}
