package com.cugui.app.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cugui.app.core.model.*
import com.cugui.app.core.nfc.PhoneMifareRecovery
import com.cugui.app.core.nfc.PhoneNfcController
import com.cugui.app.core.nfc.PhoneTagWriter
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.recovery.MifareRecoveryProgress
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.storage.CardConverters
import com.cugui.app.core.storage.NdefParser
import com.cugui.app.core.util.Haptics
import com.cugui.app.core.write.WriteResult
import com.cugui.app.ui.components.*
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.launch

internal fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
internal fun PhoneNfcStatusCard(controller: PhoneNfcController) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var enabled by remember { mutableStateOf(controller.isEnabled) }
    val status by controller.status.collectAsState()
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) enabled = controller.isEnabled
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!controller.hasNfc) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("No Chameleon and no phone NFC", fontWeight = FontWeight.Bold)
                Text(
                    "This phone does not have an NFC reader. Connect a Chameleon Ultra over BLE/USB to read, write or dump tags.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        return
    }

    if (!enabled) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Phone NFC is turned off", fontWeight = FontWeight.Bold)
                Text(
                    "Enable NFC in Android settings to scan, dump or write tags with this phone. A connected Chameleon is still preferred.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(onClick = { controller.openNfcSettings() }) { Text("Open NFC settings") }
            }
        }
        return
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("No Chameleon connected — using phone NFC", fontWeight = FontWeight.Bold)
            Text(
                "Supported: HF scan, MIFARE Classic/Ultralight read & dump, known-key checks, and MIFARE Classic/Ultralight writes. LF, nested/hardnested attacks, emulation/slots and CU-only tools are disabled.",
                style = MaterialTheme.typography.bodySmall
            )
            if (status.isNotBlank()) {
                Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
internal fun PhoneReadHfTab(
    controller: PhoneNfcController,
    dictionaries: List<KeyDictionary>,
    repository: AppRepository,
    state: ReadWriteStateHolder,
    hapticsEnabled: Boolean,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = state.recoveryEngine
    val progress by (engine?.progress?.collectAsState() ?: remember { mutableStateOf(MifareRecoveryProgress()) })
    val mfcDicts = remember(dictionaries) { dictionaries.filter { it.keyLengthHex == 12 } }
    var showSaveDialog by remember { mutableStateOf(false) }
    var saveWithData by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }

    fun cardSave(tag: ScannedHfTag, includeData: Boolean, name: String): CardSave {
        val uidHex = ByteUtils.bytesToHex(tag.cardData.uid, spaced = true)
        val data = when {
            !includeData -> emptyList()
            tag.tagType.isMifareClassic -> progress.dumpedBlocks
            else -> tag.ulPages
        }
        return CardSave(
            uid = uidHex,
            name = name.ifBlank { uidHex },
            tag = tag.tagType,
            sak = tag.cardData.sak,
            atqa = tag.cardData.atqa,
            ats = tag.cardData.ats,
            data = data,
            extraData = CardSaveExtra(
                ultralightVersion = tag.ulVersion,
                ultralightSignature = tag.ulSignature,
                ultralightCounters = tag.ulCounters
            )
        )
    }

    fun saveScanned(includeData: Boolean, name: String) {
        val tag = state.scannedTag ?: return
        val built = cardSave(tag, includeData, name)
        val existing = repository.cards.value.firstOrNull {
            it.tag == tag.tagType && it.uid.equals(built.uid, ignoreCase = true)
        }
        repository.upsertCard(built.copy(id = existing?.id ?: built.id, folderId = existing?.folderId))
        state.lastSavedDumpCardId = built.id
        state.lastSavedDumpUid = built.uid
        onShowMessage(if (includeData) "Full dump saved to Cards" else "UID card saved to Cards")
    }

    fun scanPhoneTag() {
        if (state.hfScanning) return
        state.hfScanning = true
        state.noCardFound = false
        state.scope.launch {
            try {
                val tag = controller.awaitTag()
                if (tag == null) {
                    state.noCardFound = true
                    return@launch
                }
                val card = controller.toCardData(tag)
                val type = controller.detectTagType(tag)
                val same = state.scannedTag?.cardData?.uid?.contentEquals(card.uid) == true
                if (!same) {
                    state.recoveryEngine?.cancelNative()
                    state.recoveryEngine = null
                    state.scannedTag = null
                    state.lastSavedDumpCardId = null
                    state.lastSavedDumpUid = null
                }
                when {
                    type.isMifareClassic -> {
                        val recovery = PhoneMifareRecovery(controller, tag)
                        recovery.initialize()
                        state.recoveryEngine = recovery
                        state.scannedTag = ScannedHfTag(cardData = card, tagType = type)
                    }
                    type.isMifareUltralight -> {
                        val pageCount = MifareUltralightHelper.pageCount(type).takeIf { it > 0 } ?: 45
                        val pages = controller.readUltralightPages(tag, pageCount)
                        val version = controller.readUltralightVersion(tag)
                        state.recoveryEngine = null
                        state.scannedTag = ScannedHfTag(
                            cardData = card,
                            tagType = type,
                            ulPages = pages,
                            ulVersion = version
                        )
                    }
                    else -> {
                        state.recoveryEngine = null
                        state.scannedTag = ScannedHfTag(cardData = card, tagType = type)
                    }
                }
                state.noCardFound = false
                if (hapticsEnabled) Haptics.success(context)
            } catch (t: Throwable) {
                onShowMessage("Phone NFC scan failed: ${t.message}")
            } finally {
                state.hfScanning = false
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { scanPhoneTag() },
                            enabled = !state.hfScanning && !progress.isBusy,
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            if (state.hfScanning) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.Nfc, null, modifier = Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(if (state.hfScanning) "Scanning…" else "Scan HF Tag")
                        }
                        Text(
                            "Hold the tag on the phone's NFC area",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (state.noCardFound) {
                        Text("No tag detected. Keep it flat on the phone's NFC antenna and try again.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        "Phone NFC supports ISO14443-A tags only. Reading a tag does not require the Chameleon.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        state.scannedTag?.let { tag ->
            val uidHex = ByteUtils.bytesToHex(tag.cardData.uid, spaced = true)
            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tag.tagType.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            val caps = controller.tag.value?.let { controller.capabilities(it) }
                            if (caps?.mifareClassic == true) InfoBadge("Classic")
                            if (caps?.ultralight == true) InfoBadge("UL/NTAG")
                            if (caps?.isoDep == true) InfoBadge("ISO-DEP")
                        }
                        Text(uidHex, style = MonoStyle, color = MaterialTheme.colorScheme.primary)
                        KeyValueRow("SAK", "%02X".format(tag.cardData.sak), mono = true)
                        KeyValueRow("ATQA", ByteUtils.bytesToHex(tag.cardData.atqa, spaced = true), mono = true)
                        if (tag.cardData.ats.isNotEmpty()) {
                            KeyValueRow("ATS", ByteUtils.bytesToHex(tag.cardData.ats, spaced = true), mono = true)
                        }
                    }
                }
            }

            if (tag.tagType.isMifareClassic) {
                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionTitle("Sector Keys (${progress.foundKeyCount}/${progress.sectorCount * 2})")
                            KeyMatrixGrid(
                                sectorCount = progress.sectorCount,
                                checkMarks = progress.checkMarks,
                                validKeys = progress.validKeys
                            )
                            if (progress.statusText.isNotBlank()) {
                                Text(progress.statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            progress.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                            progress.error?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }

                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            DictionaryChecklist(
                                dictionaries = mfcDicts,
                                selectedIds = state.selectedDictIds,
                                includeDefaults = state.includeDefaultKeys,
                                onToggleDict = { id ->
                                    state.selectedDictIds = if (id in state.selectedDictIds) state.selectedDictIds - id else state.selectedDictIds + id
                                },
                                onToggleDefaults = { state.includeDefaultKeys = !state.includeDefaultKeys }
                            )
                            val selectedKeyCount = mfcDicts.filter { it.id in state.selectedDictIds }.sumOf { it.keys.size } +
                                if (state.includeDefaultKeys) MifareClassicHelper.defaultKeys.size else 0
                            Text(
                                "$selectedKeyCount known keys selected • dictionary/key recovery only on phone NFC",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !progress.isBusy && selectedKeyCount > 0 && !progress.allKeysFound,
                                    onClick = {
                                        val keys = mfcDicts.filter { it.id in state.selectedDictIds }.flatMap { it.keys }
                                        state.activeJob = state.scope.launch {
                                            state.recoveryEngine?.checkDictionary(keys, includeDefaults = state.includeDefaultKeys)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.Key, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Check Keys", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                FilledTonalButton(
                                    enabled = !progress.isBusy && !progress.allKeysFound,
                                    onClick = {
                                        state.activeJob = state.scope.launch {
                                            state.recoveryEngine?.recoverKeys()
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.AutoFixHigh, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Try Known", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Button(
                                enabled = false,
                                onClick = {},
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Nested / Hardnested Recovery — requires Chameleon")
                            }
                            Text(
                                "Phone NFC can only authenticate with known keys. Nested, static-nested, hardnested and darkside attacks need a connected CU.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionTitle("Read Card Data")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !progress.isBusy && progress.foundKeyCount > 0,
                                    onClick = {
                                        state.activeJob = state.scope.launch {
                                            state.recoveryEngine?.dumpCard()
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (progress.dumpedBlocks.isNotEmpty()) "Re-read Dump" else "Read Full Dump", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Button(
                                    enabled = progress.dumpedBlocks.isNotEmpty(),
                                    onClick = { saveWithData = true; saveName = uidHex; showSaveDialog = true },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.Save, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Save Dump", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { saveWithData = false; saveName = uidHex; showSaveDialog = true },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) { Text("Save UID Only", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                OutlinedButton(
                                    enabled = false,
                                    onClick = {},
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) { Text("Load to Slot (CU only)", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            if (progress.dumpedBlocks.isNotEmpty()) {
                                HexDumpViewer(card = cardSave(tag, includeData = true, name = ""))
                            }
                        }
                    }
                }
            }

            if (tag.tagType.isMifareUltralight) {
                val preview = cardSave(tag, includeData = true, name = "")
                val ndef = NdefParser.parseFromCard(preview)
                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionTitle("Ultralight / NTAG Memory")
                            Button(
                                enabled = !state.ulBusy,
                                onClick = {
                                    state.ulBusy = true
                                    state.scope.launch {
                                        try {
                                            val physical = controller.tag.value
                                            if (physical == null) {
                                                onShowMessage("Hold the tag on the phone again")
                                            } else {
                                                val pageCount = MifareUltralightHelper.pageCount(tag.tagType).takeIf { it > 0 } ?: 45
                                                val pages = controller.readUltralightPages(physical, pageCount)
                                                val version = controller.readUltralightVersion(physical)
                                                state.scannedTag = tag.copy(ulPages = pages, ulVersion = version)
                                                onShowMessage("Read ${pages.size} pages")
                                            }
                                        } catch (t: Throwable) {
                                            onShowMessage("Read failed: ${t.message}")
                                        } finally {
                                            state.ulBusy = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Rounded.Memory, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (state.ulBusy) "Reading…" else "Read All Pages & NDEF")
                            }
                            if (ndef.isNotEmpty()) {
                                SectionTitle("NDEF Records")
                                ndef.forEach { rec ->
                                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f))) {
                                        Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                            Text("${rec.kind} (${rec.type})", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                            Text(rec.content, style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                }
                            }
                            if (tag.ulPages.isNotEmpty()) {
                                HexDumpViewer(card = preview)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = tag.ulPages.isNotEmpty(),
                                    onClick = { saveWithData = true; saveName = uidHex; showSaveDialog = true },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) { Text("Save Dump") }
                                OutlinedButton(
                                    onClick = { saveWithData = false; saveName = uidHex; showSaveDialog = true },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) { Text("Save UID") }
                            }
                        }
                    }
                }
            }

            if (tag.tagType == TagType.HF_14A_4) {
                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionTitle("ISO-DEP / ISO7816")
                            Text(
                                "This phone can detect the ISO-DEP tag, but EMV/DESFire/Type 4 APDU reading is not enabled in this build. Connect a Chameleon for the ISO7816, EMV and DESFire tools.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(enabled = false, onClick = {}, modifier = Modifier.fillMaxWidth()) {
                                Text("Open ISO7816 / EMV (requires Chameleon)")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog && state.scannedTag != null) {
        val tag = state.scannedTag!!
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text(if (saveWithData) "Save Full Dump" else "Save UID Card") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = saveName,
                        onValueChange = { saveName = it },
                        label = { Text("Card Name") },
                        singleLine = true
                    )
                    if (!saveWithData) {
                        Text("Saves only UID/SAK/ATQA. Use Save Dump after reading the card to include blocks/pages.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    saveScanned(saveWithData, saveName)
                    showSaveDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") } }
        )
    }
}

@Composable
internal fun PhoneLfUnsupportedTab() {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        ElevatedCard(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("LF (125 kHz) needs a Chameleon", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    "Phones have no 125 kHz reader. Connect a Chameleon Ultra over BLE/USB to scan or write EM410X, HID Prox, Viking, PAC, ioProx, Jablotron, Indala and T5577 tags.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(enabled = false, onClick = {}) { Text("LF Read / Write — connect a CU") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneWriteTagTab(
    controller: PhoneNfcController,
    savedCards: List<CardSave>,
    dictionaries: List<KeyDictionary>,
    state: ReadWriteStateHolder,
    hapticsEnabled: Boolean,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showCardPicker by remember { mutableStateOf(false) }
    var fileNameError by remember { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: "imported"
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Could not read selected file")
            val card = CardConverters.importBytesAuto(bytes, name)
            state.importedFileCard = card
            state.importedFileName = name
            fileNameError = null
            onShowMessage("Loaded '${card.name}' (${card.tag.displayName})")
        }.onFailure {
            fileNameError = "Import failed: ${it.message}"
        }
    }

    val card = when (state.writeSource) {
        WriteSourceMode.FILE -> state.importedFileCard
        else -> state.selectedCard
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("1. What do you want to write?")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = state.writeSource != WriteSourceMode.FILE,
                            onClick = { state.writeSource = WriteSourceMode.SAVED_CARD },
                            label = { Text("Saved Card") }
                        )
                        FilterChip(
                            selected = state.writeSource == WriteSourceMode.FILE,
                            onClick = { state.writeSource = WriteSourceMode.FILE },
                            label = { Text("Import File") }
                        )
                    }
                    if (state.writeSource == WriteSourceMode.FILE) {
                        Button(onClick = { filePicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Rounded.FolderOpen, null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (state.importedFileCard == null) "Choose Card File" else "Choose Another File")
                        }
                        Text(
                            "Supports .json (Proxmark3 / CUGUI+), .nfc (Flipper), .rfid, .mct and raw .bin dumps.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        fileNameError?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                        state.importedFileCard?.let { SourceCardSummary(it, null) }
                    } else {
                        if (state.selectedCard == null) {
                            Button(onClick = { showCardPicker = true }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Rounded.CreditCard, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Choose Saved Card")
                            }
                        } else {
                            SourceCardSummary(state.selectedCard!!) { showCardPicker = true }
                        }
                    }
                }
            }
        }

        card?.let { target ->
            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionTitle("2. Phone NFC Write Options")
                        when {
                            target.tag.isMifareClassic -> {
                                Text(
                                    "Phone NFC performs Gen2/direct block writes using known keys. Gen1a and Gen3 magic-card commands are not exposed by Android.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                    RadioButton(selected = true, onClick = {})
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text("Gen2 / Direct Write (phone NFC)", fontWeight = FontWeight.Medium)
                                        Text("Writes data blocks and trailers with dictionary/default keys", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                    RadioButton(selected = false, onClick = {}, enabled = false)
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text("Gen1a / Gen3 magic write", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text("Requires a connected Chameleon", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Button(enabled = false, onClick = {}, modifier = Modifier.fillMaxWidth()) {
                                    Text("Auto-Detect Magic Card (requires CU)")
                                }
                            }
                            target.tag.isMifareUltralight -> {
                                OutlinedTextField(
                                    value = state.ulPasswordHex,
                                    onValueChange = { state.ulPasswordHex = it.uppercase() },
                                    label = { Text("Optional 4-byte Password (Hex)") },
                                    textStyle = MonoStyle,
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                Text("Leave blank for unprotected tags. Ultralight C 3DES unlocking needs a CU.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            target.tag.isLf -> {
                                Text("125 kHz tags cannot be written by a phone. Connect a Chameleon for T55xx/EM410X writes.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            else -> {
                                Text("Writing ${target.tag.displayName} requires a Chameleon.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionTitle("3. Write to Physical Tag")
                        Text("Hold the target tag on the phone's NFC area and keep it still.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (state.statusText.isNotBlank()) {
                            Text(state.statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        state.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                        Button(
                            enabled = !state.writeBusy && (target.tag.isMifareClassic || target.tag.isMifareUltralight),
                            onClick = {
                                state.scope.launch {
                                    state.writeBusy = true
                                    state.lastResult = null
                                    state.progress = 0f
                                    state.statusText = "Waiting for tag…"
                                    val result = runCatching {
                                        val tag = controller.awaitTag()
                                            ?: return@runCatching WriteResult(false, message = "No tag detected")
                                        val written = when {
                                            target.tag.isMifareClassic -> {
                                                val keys = dictionaries.filter { it.keyLengthHex == 12 }.flatMap { it.keys }
                                                PhoneTagWriter.writeMifareClassic(controller, tag, target, keys) { msg, p ->
                                                    state.statusText = msg
                                                    state.progress = p
                                                }
                                            }
                                            target.tag.isMifareUltralight -> PhoneTagWriter.writeUltralight(
                                                controller, tag, target, state.ulPasswordHex
                                            ) { msg, p ->
                                                state.statusText = msg
                                                state.progress = p
                                            }
                                            else -> WriteResult(false, message = "Unsupported tag type for phone NFC")
                                        }
                                        controller.clearTag()
                                        written
                                    }.getOrElse { WriteResult(false, message = it.message ?: "Write error") }
                                    state.lastResult = result
                                    state.progress = null
                                    state.writeBusy = false
                                    state.statusText = ""
                                    if (hapticsEnabled) {
                                        if (result.success) Haptics.success(context) else Haptics.error(context)
                                    }
                                    onShowMessage(result.message)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            if (state.writeBusy) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Writing…")
                            } else {
                                Icon(Icons.Rounded.SystemUpdateAlt, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Write Tag Now")
                            }
                        }
                        state.lastResult?.let { res ->
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = if (res.success) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
                                ),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(if (res.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline, null)
                                    Text(res.message)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCardPicker) {
        ModalBottomSheet(onDismissRequest = { showCardPicker = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Select Saved Card", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (savedCards.isEmpty()) {
                    Text("No saved cards yet. Scan a card or import one in the Cards tab.", modifier = Modifier.padding(12.dp))
                } else {
                    LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(savedCards, key = { it.id }) { c ->
                            Card(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    state.selectedCard = c
                                    showCardPicker = false
                                },
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(c.name, fontWeight = FontWeight.SemiBold)
                                    Text("${c.tag.displayName} • ${c.uid}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(
                                        if (c.data.isEmpty()) "UID only • no blocks" else "${c.data.size} ${if (c.tag.isMifareUltralight) "pages" else "blocks"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
