package com.cugui.app.core.recovery

import kotlinx.coroutines.flow.StateFlow

/**
 * Common surface for a MIFARE Classic recovery session, backed either by a
 * connected Chameleon (nested/hardnested attacks) or by the phone's NFC chip
 * (dictionary/key checking + dump only).
 */
interface MifareRecoverySession {
    val progress: StateFlow<MifareRecoveryProgress>

    fun cancelNative()

    suspend fun initialize(): MifareRecoveryProgress

    suspend fun checkDictionary(dictionaryKeys: List<ByteArray>, includeDefaults: Boolean = true)

    /** Full key recovery. Chameleon: nested/hardnested. Phone: known-key sweep only. */
    suspend fun recoverKeys()

    suspend fun dumpCard(): List<ByteArray>
}
