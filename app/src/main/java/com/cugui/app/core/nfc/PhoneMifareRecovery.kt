package com.cugui.app.core.nfc

import android.nfc.Tag
import android.nfc.tech.MifareClassic
import com.cugui.app.core.model.KeyCheckMark
import com.cugui.app.core.model.MifareClassicHelper
import com.cugui.app.core.model.MifareClassicType
import com.cugui.app.core.model.NTLevel
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.recovery.MifareRecoveryProgress
import com.cugui.app.core.recovery.MifareRecoverySession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * MIFARE Classic recovery through the phone's NFC controller.
 *
 * The platform exposes sector authentication and block reads/writes, but not
 * Crypto1/nonces, so this backend can:
 *  - try dictionary/default keys per sector (phone-side "key recovery")
 *  - dump every block once sector keys are known
 * It cannot run nested, static-nested, hardnested or darkside attacks.
 */
class PhoneMifareRecovery(
    private val controller: PhoneNfcController,
    private val tag: Tag
) : MifareRecoverySession {

    private val _progress = MutableStateFlow(MifareRecoveryProgress())
    override val progress: StateFlow<MifareRecoveryProgress> = _progress.asStateFlow()

    private val checkMarks = MutableList(80) { KeyCheckMark.NONE }
    private val validKeys = MutableList(80) { ByteArray(0) }
    @Volatile private var cancelled = false

    private fun emit(
        statusText: String = _progress.value.statusText,
        progress: Float? = _progress.value.progress,
        error: String? = null,
        isBusy: Boolean = _progress.value.isBusy,
        dumpedBlocks: List<ByteArray> = _progress.value.dumpedBlocks
    ) {
        _progress.value = _progress.value.copy(
            checkMarks = checkMarks.toList(),
            validKeys = validKeys.map { it.copyOf() },
            statusText = statusText,
            progress = progress,
            error = error,
            isBusy = isBusy,
            dumpedBlocks = dumpedBlocks
        )
    }

    override fun cancelNative() {
        cancelled = true
    }

    override suspend fun initialize(): MifareRecoveryProgress {
        cancelled = false
        checkMarks.fill(KeyCheckMark.NONE)
        validKeys.fill(ByteArray(0))
        val mfc = MifareClassic.get(tag)
            ?: return emitAndReturn("This tag is not MIFARE Classic", error = "MIFARE Classic not supported on this tag/phone")
        return try {
            controller.withTag(tag) {
                mfc.connect()
                try {
                    val type = MifareClassicType.fromBlockCount(mfc.blockCount)
                    _progress.value = MifareRecoveryProgress(
                        type = type,
                        isEv1 = false,
                        ntLevel = NTLevel.UNKNOWN,
                        hasBackdoor = false,
                        checkMarks = checkMarks.toList(),
                        validKeys = validKeys.map { it.copyOf() },
                        statusText = "Ready — ${type.label} (${mfc.blockCount} blocks)"
                    )
                    _progress.value
                } finally {
                    runCatching { mfc.close() }
                }
            }
        } catch (t: Throwable) {
            emitAndReturn("Could not open the card", error = t.message)
        }
    }

    override suspend fun checkDictionary(dictionaryKeys: List<ByteArray>, includeDefaults: Boolean) {
        val keys = buildList {
            if (includeDefaults) addAll(MifareClassicHelper.defaultKeys)
            addAll(dictionaryKeys)
        }.distinctBy { ByteUtils.bytesToHex(it) }.filter { it.size == 6 }
        if (keys.isEmpty()) {
            emit("Select at least one dictionary or default keys.", progress = null, isBusy = false)
            return
        }
        val type = _progress.value.type
        val sectors = type.sectorCount()
        if (sectors == 0) {
            emit("Scan the card before checking keys.", progress = null, isBusy = false)
            return
        }
        if (_progress.value.allKeysFound) {
            emit("All sector keys already found.", progress = null, isBusy = false)
            return
        }

        cancelled = false
        emit("Checking ${keys.size} known keys on $sectors sectors…", progress = 0f, isBusy = true, error = null)
        val mfc = MifareClassic.get(tag)
        if (mfc == null) {
            emit("MIFARE Classic not supported on this tag/phone", progress = null, isBusy = false)
            return
        }
        try {
            controller.withTag(tag) {
                mfc.connect()
                try {
                    var attempts = 0
                    val totalAttempts = sectors * 2 * keys.size
                    for (sector in 0 until sectors) {
                        for (keyType in 0..1) {
                            val idx = sector + keyType * 40
                            if (checkMarks[idx] == KeyCheckMark.FOUND || checkMarks[idx] == KeyCheckMark.DISABLED) continue
                            checkMarks[idx] = KeyCheckMark.CHECKING
                            var found: ByteArray? = null
                            for (key in keys) {
                                currentCoroutineContext().ensureActive()
                                if (cancelled) break
                                attempts++
                                if (attempts % 12 == 0) {
                                    emit(
                                        "Checking keys… ${(attempts * 100 / totalAttempts.coerceAtLeast(1))}%",
                                        progress = attempts.toFloat() / totalAttempts.coerceAtLeast(1),
                                        isBusy = true
                                    )
                                }
                                val ok = runCatching {
                                    if (keyType == 0) mfc.authenticateSectorWithKeyA(sector, key)
                                    else mfc.authenticateSectorWithKeyB(sector, key)
                                }.getOrDefault(false)
                                if (ok) {
                                    found = key
                                    break
                                }
                            }
                            if (found != null) {
                                checkMarks[idx] = KeyCheckMark.FOUND
                                validKeys[idx] = found.copyOf()
                            } else {
                                checkMarks[idx] = if (cancelled) KeyCheckMark.NONE else KeyCheckMark.FAILED
                            }
                        }
                    }
                    val text = when {
                        cancelled -> "Key check cancelled"
                        _progress.value.allKeysFound -> "All sector keys found"
                        else -> "Key check finished — ${_progress.value.foundKeyCount} key(s) found"
                    }
                    emit(text, progress = null, isBusy = false)
                } finally {
                    runCatching { mfc.close() }
                }
            }
        } catch (ce: CancellationException) {
            emit("Key check cancelled", progress = null, isBusy = false)
            throw ce
        } catch (t: Throwable) {
            emit("Key check stopped", progress = null, isBusy = false, error = t.message)
        }
    }

    override suspend fun recoverKeys() {
        // Phone NFC only has sector authentication, not Crypto1 nonces. A full
        // nested/hardnested attack is impossible here; run the known-key sweep.
        emit("Phone NFC: trying known keys (nested/hardnested needs a Chameleon)…", progress = 0f, isBusy = true)
        checkDictionary(emptyList(), includeDefaults = true)
    }

    override suspend fun dumpCard(): List<ByteArray> {
        val type = _progress.value.type
        val sectors = type.sectorCount()
        val totalBlocks = type.blockCount()
        if (sectors == 0 || totalBlocks == 0) {
            emit("Scan the card before dumping.", progress = null, isBusy = false)
            return emptyList()
        }
        val blocks = MutableList(totalBlocks) { ByteArray(0) }
        val mfc = MifareClassic.get(tag)
        if (mfc == null) {
            emit("MIFARE Classic not supported on this tag/phone", progress = null, isBusy = false)
            return blocks
        }
        cancelled = false
        emit("Reading $totalBlocks blocks…", progress = 0f, isBusy = true, error = null)
        try {
            controller.withTag(tag) {
                mfc.connect()
                try {
                    var read = 0
                    for (sector in 0 until sectors) {
                        currentCoroutineContext().ensureActive()
                        if (cancelled) break
                        val first = MifareClassicHelper.firstBlockOfSector(sector)
                        val count = MifareClassicHelper.blockCountInSector(sector)
                        val trailer = MifareClassicHelper.sectorTrailerBlock(sector)
                        val keyA = validKeys[sector]
                        val keyB = validKeys[40 + sector]

                        var authenticatedWith: Int? = null
                        for (offset in 0 until count) {
                            val block = first + offset
                            var data: ByteArray? = null
                            if (authenticatedWith == null || block == first) {
                                authenticatedWith = null
                                if (keyA.size == 6 && runCatching { mfc.authenticateSectorWithKeyA(sector, keyA) }.getOrDefault(false)) {
                                    authenticatedWith = 0
                                } else if (keyB.size == 6 && runCatching { mfc.authenticateSectorWithKeyB(sector, keyB) }.getOrDefault(false)) {
                                    authenticatedWith = 1
                                }
                            }
                            if (authenticatedWith != null) {
                                data = runCatching { mfc.readBlock(block) }.getOrNull()
                            }
                            val out = if (data != null && data.size == 16) data.copyOf() else ByteArray(16)
                            if (block == trailer) {
                                if (keyA.size == 6) System.arraycopy(keyA, 0, out, 0, 6)
                                if (keyB.size == 6) System.arraycopy(keyB, 0, out, 10, 6)
                            }
                            blocks[block] = out
                            read++
                            if (read % 8 == 0) {
                                emit(
                                    "Reading block $read / $totalBlocks…",
                                    progress = read.toFloat() / totalBlocks.coerceAtLeast(1),
                                    isBusy = true
                                )
                            }
                        }
                    }
                    emit(
                        if (cancelled) "Dump cancelled" else "Dump complete ($totalBlocks blocks)",
                        progress = null,
                        isBusy = false,
                        dumpedBlocks = blocks
                    )
                } finally {
                    runCatching { mfc.close() }
                }
            }
        } catch (ce: CancellationException) {
            emit("Dump cancelled", progress = null, isBusy = false)
            throw ce
        } catch (t: Throwable) {
            emit("Dump stopped", progress = null, isBusy = false, error = t.message, dumpedBlocks = blocks)
        }
        return blocks
    }

    private fun emitAndReturn(status: String, error: String? = null): MifareRecoveryProgress {
        emit(status, progress = null, error = error, isBusy = false)
        return _progress.value
    }
}
