package com.cugui.app.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.cugui.app.core.model.CardData
import com.cugui.app.core.model.CardSave
import com.cugui.app.core.model.TagType
import com.cugui.app.core.recovery.MifareClassicRecoveryEngine
import com.cugui.app.core.write.ClassicWriteMethod
import com.cugui.app.core.write.WriteResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren

enum class ReadWriteTab(val label: String) {
    READ_HF("Read HF"),
    READ_LF("Read LF"),
    WRITE("Write Tag")
}

data class ScannedHfTag(
    val cardData: CardData,
    val tagType: TagType,
    val ulPages: List<ByteArray> = emptyList(),
    val ulVersion: ByteArray = ByteArray(0),
    val ulSignature: ByteArray = ByteArray(0),
    val ulCounters: List<Int> = emptyList(),
    val iso7816Entries: List<com.cugui.app.core.model.Iso7816Entry> = emptyList()
)

data class ScannedLfTag(
    val tagType: TagType,
    val rawBytes: ByteArray,
    val uidHex: String,
    val summary: String
)

enum class WriteSourceMode(val label: String) {
    SAVED_CARD("Saved Card"),
    MANUAL_LF("Manual LF Code"),
    FILE("Import File")
}

/**
 * Survives bottom-navigation tab switches so scans, recovered keys and dumps are never lost.
 * Owned by [MainScreen] and passed down to [ReadWriteScreen].
 */
class ReadWriteStateHolder {
    /** Outlives tab switches so checks/dumps keep running while the user browses other tabs. */
    val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate
    )

    var activeTab by mutableStateOf(ReadWriteTab.READ_HF)

    // ---- HF read / recovery ----
    var scannedTag by mutableStateOf<ScannedHfTag?>(null)
    var noCardFound by mutableStateOf(false)
    var hfScanning by mutableStateOf(false)
    var hfAutoScan by mutableStateOf(false)
    var recoveryEngine by mutableStateOf<MifareClassicRecoveryEngine?>(null)
    var activeJob by mutableStateOf<Job?>(null)
    var selectedDictIds by mutableStateOf<Set<String>>(emptySet())
    var includeDefaultKeys by mutableStateOf(true)
    /** Card id produced by the last explicit "Save Full Dump" action, used to show saved state. */
    var lastSavedDumpCardId by mutableStateOf<String?>(null)
    var lastSavedDumpUid by mutableStateOf<String?>(null)
    var ulBusy by mutableStateOf(false)

    // ---- LF read ----
    var scannedLf by mutableStateOf<ScannedLfTag?>(null)
    var noLfCard by mutableStateOf(false)
    var lfScanning by mutableStateOf(false)
    var lfAutoScan by mutableStateOf(false)

    // ---- Write ----
    var writeSource by mutableStateOf(WriteSourceMode.SAVED_CARD)
    var selectedCard by mutableStateOf<CardSave?>(null)
    var manualLfType by mutableStateOf(TagType.EM410X)
    var manualLfHex by mutableStateOf("")
    var importedFileCard by mutableStateOf<CardSave?>(null)
    var importedFileName by mutableStateOf("")

    var classicMethod by mutableStateOf(ClassicWriteMethod.GEN2)
    var ulPasswordHex by mutableStateOf("")
    var t55UsePassword by mutableStateOf(false)
    var t55CurrentKey by mutableStateOf("")
    var t55NewKey by mutableStateOf("")

    var statusText by mutableStateOf("")
    var progress by mutableStateOf<Float?>(null)
    var lastResult by mutableStateOf<WriteResult?>(null)
    var writeBusy by mutableStateOf(false)

    /** Called when the device disconnects: stop background work but keep user data. */
    fun onDisconnected() {
        activeJob = null
        scope.coroutineContext.cancelChildren()
        recoveryEngine?.cancelNative()
        recoveryEngine = null
        hfScanning = false
        lfScanning = false
        ulBusy = false
        writeBusy = false
        progress = null
    }

    fun resetHfSession() {
        activeJob?.cancel()
        activeJob = null
        recoveryEngine?.cancelNative()
        recoveryEngine = null
        scannedTag = null
        lastSavedDumpCardId = null
        lastSavedDumpUid = null
        progress = null
        statusText = ""
    }
}
