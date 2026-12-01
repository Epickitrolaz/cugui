package com.cugui.app.core.recovery

import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.AppLogger
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.protocol.DeviceActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MifareRecoveryProgress(
    val type: MifareClassicType = MifareClassicType.NONE,
    val isEv1: Boolean = false,
    val ntLevel: NTLevel = NTLevel.UNKNOWN,
    val hasBackdoor: Boolean = false,
    val checkMarks: List<KeyCheckMark> = List(80) { KeyCheckMark.NONE },
    val validKeys: List<ByteArray> = List(80) { ByteArray(0) },
    val dumpedBlocks: List<ByteArray> = emptyList(),
    val statusText: String = "",
    val progress: Float? = null,
    val error: String? = null,
    val isBusy: Boolean = false
) {
    val sectorCount: Int get() = type.sectorCount(isEv1)
    val allKeysFound: Boolean
        get() {
            if (sectorCount == 0) return false
            for (s in 0 until sectorCount) {
                if (checkMarks[s] != KeyCheckMark.FOUND && checkMarks[s] != KeyCheckMark.DISABLED) return false
                if (checkMarks[40 + s] != KeyCheckMark.FOUND && checkMarks[40 + s] != KeyCheckMark.DISABLED) return false
            }
            return true
        }
    val foundKeyCount: Int
        get() {
            var c = 0
            for (s in 0 until sectorCount) {
                if (checkMarks[s] == KeyCheckMark.FOUND) c++
                if (checkMarks[40 + s] == KeyCheckMark.FOUND) c++
            }
            return c
        }
}

class MifareClassicRecoveryEngine(
    private val protocol: ChameleonProtocol,
    private val isBle: Boolean
) : MifareRecoverySession {
    companion object {
        private const val TAG = "MFRecovery"
        private val VALID_HARDNESTED_SUMS = setOf(
            0, 32, 56, 64, 80, 96, 104, 112, 120, 128, 136, 144, 152, 160, 176, 192, 200, 224, 256
        )
    }

    private val _progress = MutableStateFlow(MifareRecoveryProgress())
    override val progress: StateFlow<MifareRecoveryProgress> = _progress.asStateFlow()

    private val checkMarks = MutableList(80) { KeyCheckMark.NONE }
    private val validKeys = MutableList(80) { ByteArray(0) }
    private var batchSupported: Boolean? = null

    private fun emitUpdate(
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
        NativeRecovery.setCancelled(true)
    }

    override suspend fun initialize(): MifareRecoveryProgress {
        checkMarks.fill(KeyCheckMark.NONE)
        validKeys.fill(ByteArray(0))
        if (!protocol.isReaderDeviceMode()) {
            protocol.setReaderDeviceMode(true)
        }
        val mf1 = protocol.detectMf1Support()
        val type = if (mf1) detectClassicType() else MifareClassicType.NONE
        val isEv1 = if (mf1) runCatching {
            protocol.mf1Auth(0x45, 0x61, MifareClassicHelper.defaultKeys[3])
        }.getOrDefault(false) else false

        if (isEv1) {
            setKeyFound(16, 0, MifareClassicHelper.defaultKeys[4])
            setKeyFound(16, 1, MifareClassicHelper.defaultKeys[5])
            setKeyFound(17, 0, MifareClassicHelper.defaultKeys[6])
            setKeyFound(17, 1, MifareClassicHelper.defaultKeys[3])
        }

        val ntLevel = if (mf1) runCatching { protocol.getMf1NtLevel() }.getOrDefault(NTLevel.UNKNOWN) else NTLevel.UNKNOWN
        val hasBackdoor = if (mf1) runCatching { checkHasBackdoor() }.getOrDefault(false) else false

        _progress.value = MifareRecoveryProgress(
            type = type,
            isEv1 = isEv1,
            ntLevel = ntLevel,
            hasBackdoor = hasBackdoor,
            checkMarks = checkMarks.toList(),
            validKeys = validKeys.map { it.copyOf() }
        )
        return _progress.value
    }

    private suspend fun detectClassicType(): MifareClassicType {
        if (protocol.send14ARaw(byteArrayOf(0x60, 255.toByte()), checkResponseCrc = false).size == 4) return MifareClassicType.M4K
        if (protocol.send14ARaw(byteArrayOf(0x60, 80), checkResponseCrc = false).size == 4) return MifareClassicType.M2K
        if (protocol.send14ARaw(byteArrayOf(0x60, 63), checkResponseCrc = false).size == 4) return MifareClassicType.M1K
        return MifareClassicType.MINI
    }

    private suspend fun checkHasBackdoor(): Boolean {
        val raw = protocol.send14ARaw(byteArrayOf(0x64, 0x00), autoSelect = true, checkResponseCrc = false)
        if (raw.size != 4) return false
        return protocol.getMf1StaticEncryptedNestedAcquire(sectorCount = 1) != null
    }

    private suspend fun supportsBatch(): Boolean {
        batchSupported?.let { return it }
        val caps = runCatching { protocol.getDeviceCapabilities() }.getOrDefault(emptyList())
        return caps.contains(ChameleonCommand.MF1_CHECK_KEYS_OF_SECTORS.value).also { batchSupported = it }
    }

    override suspend fun checkDictionary(dictionaryKeys: List<ByteArray>, includeDefaults: Boolean) {
        val keys = buildList {
            if (includeDefaults) addAll(MifareClassicHelper.defaultKeys)
            addAll(dictionaryKeys)
        }.distinctBy { ByteUtils.bytesToHex(it) }

        if (keys.isEmpty()) {
            emitUpdate(statusText = "Select at least one dictionary or default keys.", progress = null, isBusy = false)
            return
        }
        if (_progress.value.allKeysFound) {
            emitUpdate(statusText = "All keys already found!", progress = null, isBusy = false)
            return
        }

        val sectors = _progress.value.sectorCount
        val previousMarks = checkMarks.toList()
        emitUpdate(statusText = "Checking ${keys.size} keys...", progress = 0f, isBusy = true, error = null)
        DeviceActivity.heavyOperation = true
        try {
            if (supportsBatch()) {
                checkKeysInBatch(keys, 0, emitProgress = true)
            } else {
                val targets = buildList {
                    for (sector in 0 until sectors) {
                        for (kt in 0..1) {
                            val m = getMark(sector, kt)
                            if (m != KeyCheckMark.FOUND && m != KeyCheckMark.DISABLED) {
                                add(sector to kt)
                            }
                        }
                    }
                }
                val totalOps = (targets.size * keys.size).coerceAtLeast(1)
                var completedOps = 0
                for ((sector, kt) in targets) {
                    currentCoroutineContext().ensureActive()
                    if (getMark(sector, kt) == KeyCheckMark.FOUND || getMark(sector, kt) == KeyCheckMark.DISABLED) {
                        completedOps += keys.size
                        continue
                    }
                    val ok = checkKeysOnSector(keys, kt, sector) { checkedInSector ->
                        val frac = (completedOps + checkedInSector).toFloat() / totalOps
                        emitUpdate(
                            statusText = "Sector $sector Key ${if (kt == 0) "A" else "B"} (${(frac * 100).toInt()}%)...",
                            progress = frac
                        )
                    }
                    completedOps += keys.size
                    if (!ok && getMark(sector, kt) != KeyCheckMark.FOUND) {
                        setFailed(sector, kt)
                    }
                    emitUpdate(progress = completedOps.toFloat() / totalOps)
                }
            }
            markRemainingUnfoundAsFailed(sectors)
            emitUpdate(
                statusText = if (_progress.value.allKeysFound) "All keys found!" else "Key check finished (${_progress.value.foundKeyCount}/${sectors * 2})",
                progress = null,
                isBusy = false
            )
        } catch (ce: CancellationException) {
            restoreCheckingMarks(previousMarks)
            emitUpdate(statusText = "Key check stopped (${_progress.value.foundKeyCount}/${sectors * 2} found)", progress = null, isBusy = false)
            throw ce
        } catch (t: Throwable) {
            restoreCheckingMarks(previousMarks)
            emitUpdate(statusText = "", progress = null, error = t.message, isBusy = false)
        } finally {
            DeviceActivity.heavyOperation = false
        }
    }

    private suspend fun checkKeysInBatch(
        keys: List<ByteArray>,
        startingSector: Int,
        emitProgress: Boolean = false
    ) {
        val sectors = _progress.value.sectorCount
        val beforeMarks = checkMarks.toList()
        var pos = 0
        try {
            while (pos < keys.size) {
                currentCoroutineContext().ensureActive()
                val mask = ByteArray(10) { 0xFF.toByte() }
                var remainingCount = 0
                for (s in startingSector until sectors) {
                    for (kt in 0..1) {
                        val m = getMark(s, kt)
                        if (m == KeyCheckMark.FOUND || m == KeyCheckMark.DISABLED) continue
                        val bitIdx = s * 2 + kt
                        mask[bitIdx / 8] = (mask[bitIdx / 8].toInt() and (0x80 shr (bitIdx % 8)).inv()).toByte()
                        setChecking(s, kt)
                        remainingCount++
                    }
                }
                if (remainingCount == 0) break

                // The sector response is a fixed 490-byte frame, so tiny batches flood BLE.
                // ~160/240 auths per batch gives ~1s updates without overloading the link.
                val authBudget = if (isBle) 160 else 240
                val batchSize = (authBudget / remainingCount).coerceIn(1, 24)
                val end = minOf(pos + batchSize, keys.size)
                val chunk = keys.subList(pos, end)

                if (emitProgress) {
                    emitUpdate(
                        statusText = "Checking keys ${pos + 1}–$end of ${keys.size} (${_progress.value.foundKeyCount}/${sectors * 2} found)...",
                        progress = pos.toFloat() / keys.size.coerceAtLeast(1)
                    )
                }

                val startedAt = System.currentTimeMillis()
                val found = protocol.mf1CheckKeysOfSectors(mask, chunk)
                for ((bitIdx, keyBytes) in found) {
                    setKeyFound(bitIdx / 2, bitIdx % 2, keyBytes)
                }
                // Never hammer the link faster than ~4 commands/second.
                val elapsed = System.currentTimeMillis() - startedAt
                if (pos + batchSize < keys.size && elapsed < 250) {
                    delay(250 - elapsed)
                }
                pos = end
                if (emitProgress) {
                    emitUpdate(
                        statusText = "Checked $pos / ${keys.size} keys (${_progress.value.foundKeyCount}/${sectors * 2} found)",
                        progress = pos.toFloat() / keys.size.coerceAtLeast(1)
                    )
                }
            }
        } finally {
            restoreCheckingMarks(beforeMarks)
        }
    }

    private suspend fun checkKeysOnSector(
        keys: List<ByteArray>,
        keyType: Int,
        sector: Int,
        onChunkProgress: ((Int) -> Unit)? = null
    ): Boolean {
        if (getMark(sector, keyType) == KeyCheckMark.FOUND || getMark(sector, keyType) == KeyCheckMark.DISABLED) {
            return true
        }
        val chunkSize = if (isBle) 12 else 24
        setChecking(sector, keyType)
        emitUpdate()
        val trailer = MifareClassicHelper.sectorTrailerBlock(sector)
        var foundKey: ByteArray? = null
        var checked = 0
        for (chunk in keys.chunked(chunkSize)) {
            currentCoroutineContext().ensureActive()
            val hit = protocol.mf1AuthMultipleKeys(trailer, 0x60 + keyType, chunk)
            checked += chunk.size
            if (hit != null) {
                foundKey = hit
                setKeyFound(sector, keyType, hit)
                recheckKey(hit, sector)
                onChunkProgress?.invoke(checked)
                break
            }
            onChunkProgress?.invoke(checked)
        }
        if (foundKey == null) {
            clearChecking(sector, keyType)
            return false
        }
        // Try reading Key B from sector trailer if we found Key A
        if (keyType == 0 && getMark(sector, 1) != KeyCheckMark.FOUND && getMark(sector, 1) != KeyCheckMark.DISABLED) {
            val block = runCatching { protocol.mf1ReadBlock(trailer, 0x60, foundKey) }.getOrNull()
            if (block != null && block.size == 16) {
                val bKey = block.copyOfRange(10, 16)
                if (bKey.any { it.toInt() != 0 }) {
                    recheckKey(bKey, sector)
                }
            }
        }
        return true
    }

    private suspend fun recheckKey(key: ByteArray, startingSector: Int) {
        if (supportsBatch()) {
            checkKeysInBatch(listOf(key), startingSector, emitProgress = false)
            return
        }
        val sectors = _progress.value.sectorCount
        for (s in startingSector until sectors) {
            for (kt in 0..1) {
                val m = getMark(s, kt)
                if (m != KeyCheckMark.FOUND && m != KeyCheckMark.DISABLED) {
                    setChecking(s, kt)
                    val ok = protocol.mf1Auth(MifareClassicHelper.sectorTrailerBlock(s), 0x60 + kt, key)
                    if (ok) setKeyFound(s, kt, key) else clearChecking(s, kt)
                }
            }
        }
    }

    override suspend fun recoverKeys() {
        emitUpdate(statusText = "Analyzing card security...", progress = null, isBusy = true, error = null)
        DeviceActivity.heavyOperation = true
        try {
            val sectors = _progress.value.sectorCount
            val hasBackdoor = checkHasBackdoor()
            val backdoorInfo = if (hasBackdoor) {
                protocol.getMf1StaticEncryptedNestedAcquire(sectorCount = sectors)
            } else null

            var hasKey = findAnyValidKey() != null
            var isStaticEncrypted = false
            if (hasBackdoor && backdoorInfo != null) {
                isStaticEncrypted = isStaticEncryptedTag(0, 4, backdoorInfo.backdoorKey)
            }
            var prng = protocol.getMf1NtLevel()

            // Step 1: Darkside if no key yet
            if (!hasKey && !isStaticEncrypted && prng != NTLevel.STATIC) {
                emitUpdate(statusText = "Testing Darkside vulnerability...")
                setChecking(0, 1)
                val darkRes = runCatching { protocol.checkMf1Darkside() }.getOrDefault(DarksideResult.FIXED)
                if (darkRes == DarksideResult.VULNERABLE) {
                    emitUpdate(statusText = "Running Darkside attack...")
                    var data = protocol.getMf1Darkside(0x03, 0x61, true, 15)
                    val attempts = mutableListOf<DarksideData>()
                    for (tries in 0 until 5) {
                        currentCoroutineContext().ensureActive()
                        attempts.add(data)
                        val candidates = NativeRecovery.darkside(data.uid, attempts)
                        if (candidates.isNotEmpty()) {
                            val keyBytes = candidates.map { ByteUtils.u48ToBytes(it) }
                            if (checkKeysOnSector(keyBytes, 1, 0)) {
                                hasKey = true
                                break
                            }
                        }
                        data = protocol.getMf1Darkside(0x03, 0x61, false, 15)
                    }
                }
                clearChecking(0, 1)
            }

            // Step 2: Backdoor recovery for non-static-encrypted weak cards without a known key
            if (!hasKey && hasBackdoor && backdoorInfo != null && prng == NTLevel.WEAK && !isStaticEncrypted) {
                emitUpdate(statusText = "Running backdoor nested recovery...")
                setChecking(0, 0)
                for (attempt in 0 until 3) {
                    currentCoroutineContext().ensureActive()
                    val dist = protocol.getMf1NtDistance(0, 0x64, backdoorInfo.backdoorKey)
                    val nonces = protocol.getMf1NestedNonces(0, 0x64, backdoorInfo.backdoorKey, 0, 0x60, level = NTLevel.WEAK)
                    if (nonces.size >= 2) {
                        val keys = NativeRecovery.nested(dist.uid, dist.distance, nonces[0], nonces[1])
                        if (keys.isNotEmpty() && checkKeysOnSector(keys.map { ByteUtils.u48ToBytes(it) }, 0, 0)) {
                            hasKey = true
                            break
                        }
                    }
                }
                clearChecking(0, 0)
            }

            var validKey = findAnyValidKey()
            if (validKey != null && hasBackdoor && !isStaticEncrypted) {
                isStaticEncrypted = isStaticEncryptedTag(validKey.block, validKey.keyType, validKey.key)
            }
            if ((isStaticEncrypted || (validKey == null && hasBackdoor)) && backdoorInfo != null) {
                prng = NTLevel.BACKDOOR
            }
            if (validKey == null && prng != NTLevel.BACKDOOR) {
                emitUpdate(statusText = "", error = "No keys found and tag is not vulnerable to Darkside.", isBusy = false)
                return
            }

            // Step 3: Recover remaining missing keys sector by sector
            val missingTotal = (0 until sectors).sumOf { s ->
                (0..1).count { kt -> getMark(s, kt) != KeyCheckMark.FOUND && getMark(s, kt) != KeyCheckMark.DISABLED }
            }.coerceAtLeast(1)
            var processedCount = 0
            val maxTries = if (prng == NTLevel.BACKDOOR || prng == NTLevel.STATIC) 1 else 5
            for (sector in 0 until sectors) {
                for (kt in 0..1) {
                    val currentMark = getMark(sector, kt)
                    if (currentMark == KeyCheckMark.FOUND || currentMark == KeyCheckMark.DISABLED) continue
                    currentCoroutineContext().ensureActive()

                    validKey = findAnyValidKey()
                    if (prng == NTLevel.BACKDOOR && backdoorInfo != null && sector < backdoorInfo.aNonces.size) {
                        recoverBackdoorSector(sector, backdoorInfo)
                        processedCount++
                        emitUpdate(progress = processedCount.toFloat() / missingTotal)
                        continue
                    }
                    if (validKey == null) continue

                    val attacks = buildList {
                        repeat(maxTries) { add(prng) }
                        if (prng == NTLevel.WEAK) add(NTLevel.HARD)
                    }

                    setChecking(sector, kt)
                    emitUpdate(
                        statusText = "Recovering Sector $sector Key ${if (kt == 0) "A" else "B"}...",
                        progress = processedCount.toFloat() / missingTotal
                    )
                    var recovered = false
                    var lastDist: NTDistance? = null
                    val targetTrailer = MifareClassicHelper.sectorTrailerBlock(sector)

                    for (attack in attacks) {
                        if (recovered) break
                        currentCoroutineContext().ensureActive()
                        emitUpdate(statusText = "Sector $sector Key ${if (kt == 0) "A" else "B"} (${attack.label})...")
                        if (lastDist == null || attack == NTLevel.WEAK) {
                            lastDist = protocol.getMf1NtDistance(validKey.block, 0x60 + validKey.keyType, validKey.key)
                        }
                        val keys: List<Long> = when (attack) {
                            NTLevel.WEAK -> {
                                val nonces = protocol.getMf1NestedNonces(validKey.block, 0x60 + validKey.keyType, validKey.key, targetTrailer, 0x60 + kt, level = NTLevel.WEAK)
                                if (nonces.size >= 2) NativeRecovery.nested(lastDist.uid, lastDist.distance, nonces[0], nonces[1]) else emptyList()
                            }
                            NTLevel.STATIC -> {
                                val nonces = protocol.getMf1NestedNonces(validKey.block, 0x60 + validKey.keyType, validKey.key, targetTrailer, 0x60 + kt, level = NTLevel.STATIC)
                                if (nonces.size >= 2) NativeRecovery.staticNested(lastDist.uid, 0x60 + kt, nonces[0], nonces[1]) else emptyList()
                            }
                            NTLevel.HARD -> {
                                val nonces = collectHardnestedNonces(validKey.block, 0x60 + validKey.keyType, validKey.key, targetTrailer, 0x60 + kt)
                                emitUpdate(statusText = "Solving Hardnested for sector $sector...")
                                NativeRecovery.hardnested(lastDist.uid, nonces)
                            }
                            else -> emptyList()
                        }

                        if (keys.isNotEmpty()) {
                            val candidateBytes = keys.map { ByteUtils.u48ToBytes(it) }
                            if (checkKeysOnSector(candidateBytes, kt, sector)) {
                                recovered = true
                            }
                        }
                    }
                    if (!recovered && getMark(sector, kt) != KeyCheckMark.FOUND) {
                        setFailed(sector, kt)
                    }
                    processedCount++
                    emitUpdate(progress = processedCount.toFloat() / missingTotal)
                }
            }

            markRemainingUnfoundAsFailed(sectors)
            emitUpdate(
                statusText = if (_progress.value.allKeysFound) "All keys recovered!" else "Recovery complete (${_progress.value.foundKeyCount}/${sectors * 2} found)",
                progress = null,
                isBusy = false
            )        } catch (ce: CancellationException) {
            cancelNative()
            clearCheckingMarks()
            emitUpdate(statusText = "Recovery cancelled", progress = null, isBusy = false)
            throw ce
        } catch (t: Throwable) {
            AppLogger.e(TAG, "Recovery error: ${t.message}")
            clearCheckingMarks()
            emitUpdate(statusText = "", progress = null, error = t.message ?: "Recovery failed", isBusy = false)
        } finally {
            DeviceActivity.heavyOperation = false
        }
    }

    private suspend fun recoverBackdoorSector(sector: Int, info: ChameleonProtocol.BackdoorNonces) {
        setChecking(sector, 0)
        setChecking(sector, 1)
        emitUpdate(statusText = "Recovering sector $sector via backdoor...")
        val aNonce = info.aNonces[sector]
        val bNonce = info.bNonces[sector]
        val possibleA = NativeRecovery.staticEncryptedNested(info.uid, aNonce)
        val possibleB = NativeRecovery.staticEncryptedNested(info.uid, bNonce)

        val (filteredA, filteredB) = filterStaticEncryptedKeys(possibleA, possibleB, aNonce.nt, bNonce.nt)
        if (getMark(sector, 1) == KeyCheckMark.CHECKING || getMark(sector, 1) == KeyCheckMark.NONE) {
            checkKeysOnSector(filteredB.reversed().map { ByteUtils.u48ToBytes(it) }, 1, sector)
        }
        if (getMark(sector, 0) != KeyCheckMark.FOUND && getMark(sector, 1) == KeyCheckMark.FOUND) {
            val bKeyLong = ByteUtils.bytesToU64BE(byteArrayOf(0, 0, *validKeys[40 + sector]))
            val matchedA = findMatchingStaticEncryptedKeys(bNonce.nt, bKeyLong, aNonce.nt, possibleA)
            if (!checkKeysOnSector(matchedA.map { ByteUtils.u48ToBytes(it) }, 0, sector)) {
                checkKeysOnSector(filteredA.reversed().map { ByteUtils.u48ToBytes(it) }, 0, sector)
            }
        } else if (getMark(sector, 0) != KeyCheckMark.FOUND) {
            checkKeysOnSector(filteredA.reversed().map { ByteUtils.u48ToBytes(it) }, 0, sector)
        }
        clearChecking(sector, 0)
        clearChecking(sector, 1)
    }

    private fun filterStaticEncryptedKeys(
        aKeys: List<Long>,
        bKeys: List<Long>,
        ntA: Long,
        ntB: Long
    ): Pair<List<Long>, List<Long>> {
        val bUpperMap = HashMap<Long, MutableList<Long>>()
        for (bk in bKeys) {
            val upper = (ByteUtils.prngSuccessor(ntB, 64) xor bk) and 0xFFFF0000L
            bUpperMap.getOrPut(upper) { mutableListOf() }.add(bk)
        }
        val outA = mutableListOf<Long>()
        val outB = mutableListOf<Long>()
        for (ak in aKeys) {
            val upper = (ByteUtils.prngSuccessor(ntA, 64) xor ak) and 0xFFFF0000L
            val matches = bUpperMap[upper]
            if (matches != null) {
                outA.add(ak)
                outB.addAll(matches)
            }
        }
        return outA.ifEmpty { aKeys } to outB.distinct().ifEmpty { bKeys }
    }

    private fun findMatchingStaticEncryptedKeys(
        ntKnown: Long,
        knownKey: Long,
        ntTarget: Long,
        candidates: List<Long>
    ): List<Long> {
        val targetUpper = (ByteUtils.prngSuccessor(ntKnown, 64) xor knownKey) and 0xFFFF0000L
        return candidates.filter { ((ByteUtils.prngSuccessor(ntTarget, 64) xor it) and 0xFFFF0000L) == targetUpper }
    }

    private suspend fun isStaticEncryptedTag(block: Int, keyType: Int, knownKey: ByteArray): Boolean {
        val nonces = protocol.getMf1NestedNonces(block, 0x60 + keyType, knownKey, 3, 0x61, level = NTLevel.HARD)
        val (_, num) = analyzeHardnestedNonces(nonces)
        return num == 1
    }

    private suspend fun collectHardnestedNonces(
        block: Int,
        keyType: Int,
        knownKey: ByteArray,
        targetBlock: Int,
        targetKeyType: Int
    ): List<NestedNonce> {
        val collected = mutableListOf<NestedNonce>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = protocol.getMf1NestedNonces(block, keyType, knownKey, targetBlock, targetKeyType, level = NTLevel.HARD)
            if (batch.isEmpty()) throw IllegalStateException("Firmware returned no hardnested nonces")
            collected.addAll(batch)
            val (sum, num) = analyzeHardnestedNonces(collected)
            emitUpdate(statusText = "Collecting hardnested nonces ($num / 256)...", progress = num / 256f)
            if (num >= 256) {
                if (sum in VALID_HARDNESTED_SUMS) break
                AppLogger.w(TAG, "Hardnested nonce sum $sum invalid; retrying collection")
                collected.clear()
            }
        }
        return collected
    }

    private fun analyzeHardnestedNonces(nonces: List<NestedNonce>): Pair<Int, Int> {
        val seen = BooleanArray(256)
        var sum = 0
        var count = 0
        fun record(value: Long, par: Int) {
            val idx = ((value ushr 24) and 0xFF).toInt()
            if (!seen[idx]) {
                seen[idx] = true
                sum += ByteUtils.evenParity32((value and 0xFF000000L) or (par and 0x08).toLong())
                count++
            }
        }
        for (n in nonces) {
            record(n.nt, n.parity ushr 4)
            record(n.ntEnc, n.parity and 0x0F)
        }
        return sum to count
    }

    override suspend fun dumpCard(): List<ByteArray> {
        val type = _progress.value.type
        val isEv1 = _progress.value.isEv1
        val sectors = type.sectorCount(isEv1)
        val totalBlocks = type.blockCount(isEv1)
        val blocks = MutableList(totalBlocks) { ByteArray(0) }

        emitUpdate(statusText = "Reading $totalBlocks blocks...", progress = 0f, isBusy = true, error = null)
        DeviceActivity.heavyOperation = true
        try {
            var readCount = 0
            for (sector in 0 until sectors) {
                val first = MifareClassicHelper.firstBlockOfSector(sector)
                val count = MifareClassicHelper.blockCountInSector(sector)
                val trailer = MifareClassicHelper.sectorTrailerBlock(sector)
                for (offset in 0 until count) {
                    currentCoroutineContext().ensureActive()
                    val absBlock = first + offset
                    var blockData = ByteArray(16)
                    for (kt in 0..1) {
                        val key = getKey(sector, kt)
                        if (key.isEmpty()) continue
                        val raw = runCatching { protocol.mf1ReadBlock(absBlock, 0x60 + kt, key) }.getOrNull()
                        if (raw != null && raw.size == 16) {
                            blockData = raw
                            break
                        }
                    }
                    if (absBlock == trailer) {
                        val keyA = getKey(sector, 0)
                        val keyB = getKey(sector, 1)
                        if (keyA.size == 6) System.arraycopy(keyA, 0, blockData, 0, 6)
                        if (keyB.size == 6) System.arraycopy(keyB, 0, blockData, 10, 6)
                    }
                    blocks[absBlock] = blockData
                    readCount++
                    emitUpdate(
                        statusText = "Reading block $readCount / $totalBlocks...",
                        progress = readCount.toFloat() / totalBlocks.coerceAtLeast(1)
                    )
                }
            }
            emitUpdate(statusText = "Dump complete ($totalBlocks blocks)", progress = null, isBusy = false, dumpedBlocks = blocks)
            return blocks
        } catch (ce: CancellationException) {
            emitUpdate(statusText = "Dump cancelled", progress = null, isBusy = false)
            throw ce
        } catch (t: Throwable) {
            emitUpdate(statusText = "", progress = null, error = t.message, isBusy = false)
            return blocks
        } finally {
            DeviceActivity.heavyOperation = false
        }
    }

    private data class ValidKeyRef(val block: Int, val keyType: Int, val key: ByteArray)

    private fun findAnyValidKey(): ValidKeyRef? {
        for (s in 0 until _progress.value.sectorCount) {
            for (kt in 0..1) {
                if (getMark(s, kt) == KeyCheckMark.FOUND && getKey(s, kt).size == 6) {
                    return ValidKeyRef(MifareClassicHelper.sectorTrailerBlock(s), kt, getKey(s, kt))
                }
            }
        }
        return null
    }

    private fun getMark(sector: Int, keyType: Int) = checkMarks[sector + keyType * 40]
    private fun getKey(sector: Int, keyType: Int) = validKeys[sector + keyType * 40]
    private fun setKeyFound(sector: Int, keyType: Int, key: ByteArray) {
        checkMarks[sector + keyType * 40] = KeyCheckMark.FOUND
        validKeys[sector + keyType * 40] = key.copyOf()
    }
    private fun setChecking(sector: Int, keyType: Int) {
        val m = checkMarks[sector + keyType * 40]
        if (m == KeyCheckMark.NONE || m == KeyCheckMark.FAILED) {
            checkMarks[sector + keyType * 40] = KeyCheckMark.CHECKING
        }
    }
    private fun setFailed(sector: Int, keyType: Int) {
        val m = checkMarks[sector + keyType * 40]
        if (m != KeyCheckMark.FOUND && m != KeyCheckMark.DISABLED) {
            checkMarks[sector + keyType * 40] = KeyCheckMark.FAILED
        }
    }
    private fun clearChecking(sector: Int, keyType: Int) {
        if (checkMarks[sector + keyType * 40] == KeyCheckMark.CHECKING) {
            checkMarks[sector + keyType * 40] = KeyCheckMark.NONE
        }
    }
    private fun clearCheckingMarks() {
        for (i in checkMarks.indices) {
            if (checkMarks[i] == KeyCheckMark.CHECKING) checkMarks[i] = KeyCheckMark.NONE
        }
    }
    private fun restoreCheckingMarks(previous: List<KeyCheckMark>) {
        for (i in checkMarks.indices) {
            if (checkMarks[i] == KeyCheckMark.CHECKING) {
                val prev = previous.getOrElse(i) { KeyCheckMark.NONE }
                checkMarks[i] = if (prev == KeyCheckMark.FAILED) KeyCheckMark.FAILED else KeyCheckMark.NONE
            }
        }
    }
    private fun markRemainingUnfoundAsFailed(sectorCount: Int) {
        for (s in 0 until sectorCount) {
            for (kt in 0..1) {
                val idx = s + kt * 40
                if (checkMarks[idx] == KeyCheckMark.NONE || checkMarks[idx] == KeyCheckMark.CHECKING) {
                    checkMarks[idx] = KeyCheckMark.FAILED
                }
            }
        }
    }
}
