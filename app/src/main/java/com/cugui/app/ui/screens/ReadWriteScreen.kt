package com.cugui.app.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cugui.app.core.nfc.PhoneNfcController
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.*
import com.cugui.app.core.recovery.MifareClassicRecoveryEngine
import com.cugui.app.core.recovery.MifareRecoveryProgress
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.storage.CardConverters
import com.cugui.app.core.storage.NdefParser
import com.cugui.app.core.write.ClassicWriteMethod
import com.cugui.app.core.write.SlotOperations
import com.cugui.app.core.write.TagWriter
import com.cugui.app.core.util.Haptics
import com.cugui.app.core.write.WriteResult
import com.cugui.app.ui.components.*
import com.cugui.app.ui.theme.MonoStyle
import com.cugui.app.ui.theme.MonoTitleStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun ReadWriteScreen(
    connectionManager: ConnectionManager,
    repository: AppRepository,
    state: ReadWriteStateHolder,
    preselectedWriteCard: CardSave? = null,
    onClearPreselectedWriteCard: () -> Unit = {},
    onShowMessage: (String) -> Unit
) {
    val connState by connectionManager.state.collectAsState()
    val dictionaries by repository.dictionaries.collectAsState()
    val savedCards by repository.cards.collectAsState()
    val appSettings by repository.settings.collectAsState()

    val connected = connState as? ConnectionUiState.Connected
    val context = LocalContext.current
    val activity = context.findActivity()
    val phoneNfc = remember { PhoneNfcController(context.applicationContext) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val phoneMode = connected == null

    // Phone reader mode is only active while this screen is resumed and no CU
    // is connected. A connected Chameleon is always preferred.
    DisposableEffect(lifecycleOwner, phoneMode, activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME ->
                    if (phoneMode && activity != null) phoneNfc.start(activity) else phoneNfc.stop()
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> phoneNfc.stop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (phoneMode && activity != null && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            phoneNfc.start(activity)
        } else {
            phoneNfc.stop()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            phoneNfc.stop()
        }
    }

    if (connected?.device?.device == ChameleonDevice.LITE) {
        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Reader Mode Not Supported on Lite", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Chameleon Lite is an emulator-only device and does not include tag reading/writing hardware. Use the Slots or Cards tab to load tags onto your Chameleon Lite.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        return
    }

    LaunchedEffect(preselectedWriteCard) {
        if (preselectedWriteCard != null) {
            state.writeSource = WriteSourceMode.SAVED_CARD
            state.selectedCard = preselectedWriteCard
            state.activeTab = ReadWriteTab.WRITE
            onClearPreselectedWriteCard()
        }
    }

    // Stop background work only when the device goes away, never on tab switches.
    Column(modifier = Modifier.fillMaxSize()) {
        if (phoneMode) {
            Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 10.dp)) {
                PhoneNfcStatusCard(phoneNfc)
            }
        }
        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ReadWriteTab.entries.forEachIndexed { idx, tab ->
                    SegmentedButton(
                        selected = state.activeTab == tab,
                        onClick = { state.activeTab = tab },
                        shape = SegmentedButtonDefaults.itemShape(idx, ReadWriteTab.entries.size)
                    ) {
                        Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        when (state.activeTab) {
            ReadWriteTab.READ_HF -> if (connected != null) {
                ReadHfTab(
                    connected = connected,
                    dictionaries = dictionaries,
                    repository = repository,
                    state = state,
                    hapticsEnabled = appSettings.hapticsEnabled,
                    onSlotActivated = { slot ->
                        connectionManager.updateActiveSlotLocal(slot)
                        connectionManager.updateReaderModeLocal(false)
                    },
                    onShowMessage = onShowMessage
                )
            } else {
                PhoneReadHfTab(
                    controller = phoneNfc,
                    dictionaries = dictionaries,
                    repository = repository,
                    state = state,
                    hapticsEnabled = appSettings.hapticsEnabled,
                    onShowMessage = onShowMessage
                )
            }
            ReadWriteTab.READ_LF -> if (connected != null) {
                ReadLfTab(
                    connected = connected,
                    repository = repository,
                    state = state,
                    hapticsEnabled = appSettings.hapticsEnabled,
                    onSlotActivated = { slot ->
                        connectionManager.updateActiveSlotLocal(slot)
                        connectionManager.updateReaderModeLocal(false)
                    },
                    onShowMessage = onShowMessage
                )
            } else {
                PhoneLfUnsupportedTab()
            }
            ReadWriteTab.WRITE -> if (connected != null) {
                WriteTagTab(
                    connected = connected,
                    savedCards = savedCards,
                    dictionaries = dictionaries,
                    state = state,
                    hapticsEnabled = appSettings.hapticsEnabled,
                    onShowMessage = onShowMessage
                )
            } else {
                PhoneWriteTagTab(
                    controller = phoneNfc,
                    savedCards = savedCards,
                    dictionaries = dictionaries,
                    state = state,
                    hapticsEnabled = appSettings.hapticsEnabled,
                    onShowMessage = onShowMessage
                )
            }
        }
    }
}

@Composable
private fun ReadHfTab(
    connected: ConnectionUiState.Connected,
    dictionaries: List<KeyDictionary>,
    repository: AppRepository,
    state: ReadWriteStateHolder,
    hapticsEnabled: Boolean,
    onSlotActivated: (Int) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val protocol = connected.protocol
    val isBle = connected.device.type == ConnectionType.BLE

    var showSaveDialog by remember { mutableStateOf(false) }
    var saveDialogWithData by remember { mutableStateOf(false) }
    var slotPickerCard by remember { mutableStateOf<CardSave?>(null) }

    val recoveryProgress by (state.recoveryEngine?.progress?.collectAsState() ?: remember { mutableStateOf(MifareRecoveryProgress()) })

    LaunchedEffect(recoveryProgress.foundKeyCount) {
        if (hapticsEnabled && recoveryProgress.foundKeyCount > 0) Haptics.tick(context)
    }

    val mfcDicts = remember(dictionaries) { dictionaries.filter { it.keyLengthHex == 12 } }

    suspend fun performSingleHfScan(): Boolean {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
        val card = protocol.scan14443aTag()
        if (card == null) {
            state.noCardFound = true
            return false
        }
        state.noCardFound = false
        val sameCard = state.scannedTag?.cardData?.uid?.contentEquals(card.uid) == true
        if (!sameCard) {
            state.activeJob?.cancel()
            state.activeJob = null
            state.recoveryEngine?.cancelNative()
            state.recoveryEngine = null
            state.lastSavedDumpCardId = null
            state.lastSavedDumpUid = null
        }
        val mf1 = runCatching { protocol.detectMf1Support() }.getOrDefault(false)
        if (mf1) {
            if (state.recoveryEngine == null || !sameCard) {
                val engine = MifareClassicRecoveryEngine(protocol, isBle)
                val init = engine.initialize()
                state.recoveryEngine = engine
                state.scannedTag = ScannedHfTag(cardData = card, tagType = init.type.toTagType())
            }
        } else {
            state.recoveryEngine = null
            val ulType = detectUltralightOrIso4(protocol, card)
            state.scannedTag = ScannedHfTag(cardData = card, tagType = ulType)
        }
        return true
    }

    LaunchedEffect(state.hfAutoScan, connected.device.id) {
        if (!state.hfAutoScan) return@LaunchedEffect
        while (isActive && state.hfAutoScan) {
            state.hfScanning = true
            val found = runCatching { performSingleHfScan() }.getOrDefault(false)
            state.hfScanning = false
            if (found) {
                state.hfAutoScan = false
                break
            }
            delay(1500)
        }
    }

    fun buildCurrentCardSave(includeData: Boolean, customName: String): CardSave {
        val tag = state.scannedTag!!
        val uidHex = ByteUtils.bytesToHex(tag.cardData.uid, spaced = true)
        val blocks = if (!includeData) {
            emptyList()
        } else if (tag.tagType.isMifareClassic) {
            recoveryProgress.dumpedBlocks
        } else {
            tag.ulPages
        }
        return CardSave(
            uid = uidHex,
            name = customName.ifBlank { uidHex },
            tag = tag.tagType,
            sak = tag.cardData.sak,
            atqa = tag.cardData.atqa,
            ats = tag.cardData.ats,
            data = blocks,
            extraData = CardSaveExtra(
                ultralightVersion = tag.ulVersion,
                ultralightSignature = tag.ulSignature,
                ultralightCounters = tag.ulCounters,
                iso7816Entries = tag.iso7816Entries
            )
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            enabled = !state.hfScanning && !recoveryProgress.isBusy,
                            onClick = {
                                state.scope.launch {
                                    state.hfScanning = true
                                    val found = runCatching { performSingleHfScan() }
                                        .onFailure { onShowMessage("Scan failed: ${it.message}") }
                                        .getOrDefault(false)
                                    state.hfScanning = false
                                    if (hapticsEnabled) {
                                        if (found) Haptics.success(context) else Haptics.error(context)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            if (state.hfScanning) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Scanning...")
                            } else {
                                Icon(Icons.Rounded.Nfc, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Scan HF Tag")
                            }
                        }
                        FilterChip(
                            selected = state.hfAutoScan,
                            onClick = { state.hfAutoScan = !state.hfAutoScan },
                            label = { Text("Auto") },
                            leadingIcon = { Icon(Icons.Rounded.Loop, null, modifier = Modifier.size(16.dp)) }
                        )
                    }

                    if (state.noCardFound) {
                        Text(
                            "No 13.56 MHz tag detected. Place tag flat against the Chameleon antenna and try again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        state.scannedTag?.let { tag ->
            val uidHex = ByteUtils.bytesToHex(tag.cardData.uid, spaced = true)
            val hasFullDump = (tag.tagType.isMifareClassic && recoveryProgress.dumpedBlocks.isNotEmpty()) ||
                (tag.tagType.isMifareUltralight && tag.ulPages.isNotEmpty())
            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tag.tagType.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            if (tag.tagType.isMifareClassic && recoveryProgress.isEv1) {
                                InfoBadge("EV1")
                            }
                            if (hasFullDump) {
                                Spacer(Modifier.width(6.dp))
                                InfoBadge("Dump loaded", containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                        Text(uidHex, style = MonoTitleStyle, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(4.dp))
                        KeyValueRow("SAK", "%02X".format(tag.cardData.sak), mono = true)
                        KeyValueRow("ATQA", ByteUtils.bytesToHex(tag.cardData.atqa, spaced = true), mono = true)
                        if (tag.cardData.ats.isNotEmpty()) {
                            KeyValueRow("ATS", ByteUtils.bytesToHex(tag.cardData.ats, spaced = true), mono = true)
                        }
                        if (tag.tagType.isMifareClassic) {
                            KeyValueRow("PRNG", recoveryProgress.ntLevel.label)
                            if (recoveryProgress.hasBackdoor) {
                                KeyValueRow("Backdoor", "Supported (Static Encrypted)")
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        if (hasFullDump) {
                            Button(
                                onClick = {
                                    saveDialogWithData = true
                                    showSaveDialog = true
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Rounded.SaveAlt, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Save Full Dump (${if (tag.tagType.isMifareClassic) recoveryProgress.dumpedBlocks.size else tag.ulPages.size} ${if (tag.tagType.isMifareUltralight) "pages" else "blocks"})")
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = {
                                        saveDialogWithData = false
                                        showSaveDialog = true
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("UID Card Only", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                FilledTonalButton(
                                    onClick = { slotPickerCard = buildCurrentCardSave(true, uidHex) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Widgets, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Load to Slot", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = {
                                        saveDialogWithData = false
                                        showSaveDialog = true
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.BookmarkAdd, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Save UID", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                FilledTonalButton(
                                    onClick = { slotPickerCard = buildCurrentCardSave(false, uidHex) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Widgets, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Load to Slot", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (tag.tagType.isMifareClassic && recoveryProgress.foundKeyCount > 0) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Only the UID is saved right now. Read a full dump below to capture every block.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            if (tag.tagType.isMifareClassic) {
                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SectionTitle(
                                "Sector Keys (${recoveryProgress.foundKeyCount}/${recoveryProgress.sectorCount * 2})",
                                trailing = {
                                    if (recoveryProgress.isBusy) {
                                        TextButton(onClick = {
                                            state.recoveryEngine?.cancelNative()
                                            state.activeJob?.cancel()
                                        }) {
                                            Text("Stop", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            )

                            KeyMatrixGrid(
                                sectorCount = recoveryProgress.sectorCount,
                                checkMarks = recoveryProgress.checkMarks,
                                validKeys = recoveryProgress.validKeys
                            )

                            if (recoveryProgress.statusText.isNotBlank()) {
                                Text(recoveryProgress.statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            val p = recoveryProgress.progress
                            if (p != null) {
                                // Glide between batch updates so the bar never looks frozen.
                                val animatedProgress by animateFloatAsState(
                                    targetValue = p,
                                    animationSpec = tween(durationMillis = 550),
                                    label = "keyProgress"
                                )
                                LinearProgressIndicator(progress = { animatedProgress }, modifier = Modifier.fillMaxWidth())
                            } else if (recoveryProgress.isBusy) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            recoveryProgress.error?.let { err ->
                                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }

                            DictionaryChecklist(
                                dictionaries = mfcDicts,
                                selectedIds = state.selectedDictIds,
                                includeDefaults = state.includeDefaultKeys,
                                onToggleDict = { id ->
                                    state.selectedDictIds = if (id in state.selectedDictIds) {
                                        state.selectedDictIds - id
                                    } else {
                                        state.selectedDictIds + id
                                    }
                                },
                                onToggleDefaults = { state.includeDefaultKeys = !state.includeDefaultKeys }
                            )

                            val selectedKeyCount = mfcDicts.filter { it.id in state.selectedDictIds }.sumOf { it.keys.size } +
                                (if (state.includeDefaultKeys) MifareClassicHelper.defaultKeys.size else 0)
                            val alreadyFound = recoveryProgress.foundKeyCount
                            Text(
                                if (alreadyFound > 0) {
                                    "$selectedKeyCount keys selected • $alreadyFound already recovered (kept when checking again)"
                                } else {
                                    "$selectedKeyCount keys selected"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !recoveryProgress.isBusy && selectedKeyCount > 0 && !recoveryProgress.allKeysFound,
                                    onClick = {
                                        val dictKeys = mfcDicts.filter { it.id in state.selectedDictIds }.flatMap { it.keys }
                                        state.activeJob = state.scope.launch {
                                            state.recoveryEngine?.checkDictionary(dictKeys, includeDefaults = state.includeDefaultKeys)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.Key, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (alreadyFound > 0) "Check Missing" else "Check Keys", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                FilledTonalButton(
                                    enabled = !recoveryProgress.isBusy && !recoveryProgress.allKeysFound,
                                    onClick = {
                                        state.activeJob = state.scope.launch {
                                            state.recoveryEngine?.recoverKeys()
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.LockOpen, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (alreadyFound > 0) "Resume Attack" else "Recover", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }

                            Button(
                                enabled = !recoveryProgress.isBusy && recoveryProgress.foundKeyCount > 0,
                                onClick = {
                                    state.activeJob = state.scope.launch {
                                        val blocks = state.recoveryEngine?.dumpCard() ?: emptyList()
                                        if (blocks.isNotEmpty()) {
                                            onShowMessage("Dumped ${blocks.size} blocks — use 'Save Full Dump' above to keep it")
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (recoveryProgress.dumpedBlocks.isNotEmpty()) "Re-Read Full Card Dump" else "Read Full Card Dump")
                            }

                            if (recoveryProgress.dumpedBlocks.isNotEmpty()) {
                                val savedThisDump = state.lastSavedDumpUid == uidHex
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (savedThisDump) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                        else MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.5f)
                                    ),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            if (savedThisDump) "Dump saved to Cards ✓" else "Dump in memory — not saved yet",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        if (!savedThisDump) {
                                            FilledTonalButton(
                                                onClick = {
                                                    saveDialogWithData = true
                                                    showSaveDialog = true
                                                },
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Icon(Icons.Rounded.SaveAlt, null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(8.dp))
                                                Text("Save Full Dump to Cards")
                                            }
                                        }
                                    }
                                }

                                val previewCard = buildCurrentCardSave(true, uidHex)
                                val ndef = NdefParser.parseFromCard(previewCard)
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
                                HexDumpViewer(card = previewCard)
                            }
                        }
                    }
                }
            }

            if (tag.tagType == TagType.HF_14A_4) {
                item {
                    Iso7816Panel(
                        protocol = protocol,
                        initialCard = tag.cardData,
                        initialName = uidHex,
                        repository = repository,
                        onEntriesChanged = { newEntries ->
                            state.scannedTag = state.scannedTag?.copy(iso7816Entries = newEntries)
                        },
                        onShowMessage = onShowMessage
                    )
                }
            }

            if (tag.tagType.isMifareUltralight) {
                item {
                    ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionTitle("Ultralight / NTAG Memory")
                            Button(
                                enabled = !state.ulBusy,
                                onClick = {
                                    state.scope.launch {
                                        state.ulBusy = true
                                        runCatching {
                                            val pageCount = MifareUltralightHelper.pageCount(tag.tagType)
                                            val pages = MutableList(pageCount) { ByteArray(4) }
                                            var p = 0
                                            while (p < pageCount) {
                                                val resp = protocol.send14ARaw(byteArrayOf(0x30, p.toByte()), keepRfField = true)
                                                for (k in 0 until 4) {
                                                    if (p + k < pageCount && (k * 4 + 4) <= resp.size) {
                                                        pages[p + k] = resp.copyOfRange(k * 4, k * 4 + 4)
                                                    }
                                                }
                                                p += 4
                                            }
                                            val ver = runCatching { protocol.send14ARaw(byteArrayOf(0x60), keepRfField = true) }.getOrDefault(ByteArray(0))
                                            val sig = runCatching { protocol.send14ARaw(byteArrayOf(0x3C, 0x00), keepRfField = true) }.getOrDefault(ByteArray(0))
                                            val counters = if (MifareUltralightHelper.hasCounters(tag.tagType)) {
                                                (0 until MifareUltralightHelper.counterCount(tag.tagType)).mapNotNull { idx ->
                                                    val r = runCatching { protocol.send14ARaw(byteArrayOf(0x39, idx.toByte()), keepRfField = true) }.getOrNull()
                                                    if (r != null && r.size >= 3) ((r[0].toInt() and 0xFF) or ((r[1].toInt() and 0xFF) shl 8) or ((r[2].toInt() and 0xFF) shl 16)) else null
                                                }
                                            } else emptyList()
                                            state.scannedTag = tag.copy(ulPages = pages, ulVersion = ver, ulSignature = sig, ulCounters = counters)
                                            onShowMessage("Read $pageCount pages")
                                        }.onFailure { onShowMessage("Read failed: ${it.message}") }
                                        state.ulBusy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (state.ulBusy) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Reading...")
                                } else {
                                    Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Read All Pages & NDEF")
                                }
                            }

                            if (tag.ulPages.isNotEmpty()) {
                                val previewCard = buildCurrentCardSave(true, uidHex)
                                val ndef = NdefParser.parseFromCard(previewCard)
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
                                if (tag.ulCounters.isNotEmpty()) {
                                    KeyValueRow("Counters", tag.ulCounters.joinToString(", "))
                                }
                                HexDumpViewer(card = previewCard)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog && state.scannedTag != null) {
        val tag = state.scannedTag!!
        val defaultName = ByteUtils.bytesToHex(tag.cardData.uid, spaced = true)
        var cardName by remember(defaultName) { mutableStateOf(defaultName) }
        val blockCount = if (tag.tagType.isMifareClassic) recoveryProgress.dumpedBlocks.size else tag.ulPages.size
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text(if (saveDialogWithData) "Save Full Dump" else "Save UID Card") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = cardName,
                        onValueChange = { cardName = it },
                        label = { Text("Card Name") },
                        singleLine = true
                    )
                    Text(
                        if (saveDialogWithData) {
                            "Saves the UID plus all $blockCount ${if (tag.tagType.isMifareUltralight) "pages" else "blocks"} so you can clone this card later."
                        } else {
                            "Saves only the UID, SAK and ATQA. Blocks are not included — use 'Save Full Dump' if you need a full clone."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val card = buildCurrentCardSave(saveDialogWithData, cardName)
                    repository.upsertCard(card)
                    if (saveDialogWithData) {
                        state.lastSavedDumpCardId = card.id
                        state.lastSavedDumpUid = ByteUtils.bytesToHex(tag.cardData.uid, spaced = true)
                    }
                    showSaveDialog = false
                    onShowMessage(if (saveDialogWithData) "Full dump saved to Cards" else "UID card saved to Cards")
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") } }
        )
    }

    slotPickerCard?.let { card ->
        SlotPickerSheet(
            onDismiss = { slotPickerCard = null },
            onSelectSlot = { slot ->
                slotPickerCard = null
                scope.launch {
                    runCatching {
                        SlotOperations.loadCardToSlot(protocol, slot, card)
                        onSlotActivated(slot)
                        onShowMessage("Loaded into Slot ${slot + 1}")
                    }.onFailure { onShowMessage("Failed: ${it.message}") }
                }
            }
        )
    }
}

@Composable
internal fun DictionaryChecklist(
    dictionaries: List<KeyDictionary>,
    selectedIds: Set<String>,
    includeDefaults: Boolean,
    onToggleDict: (String) -> Unit,
    onToggleDefaults: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Key dictionaries to check", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleDefaults() }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = includeDefaults, onCheckedChange = { onToggleDefaults() })
            Column(modifier = Modifier.weight(1f)) {
                Text("Built-in default keys", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${MifareClassicHelper.defaultKeys.size} common keys (FFFFFFFFFFFF, A0A1A2A3A4A5, …)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        dictionaries.forEach { dict ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleDict(dict.id) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = dict.id in selectedIds, onCheckedChange = { onToggleDict(dict.id) })
                Column(modifier = Modifier.weight(1f)) {
                    Text(dict.name, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${dict.keys.size} keys",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (dictionaries.isEmpty()) {
            Text(
                "No MIFARE Classic dictionaries downloaded yet. Add them in the Cards → Dictionaries tab, or just use the built-in keys.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private suspend fun detectUltralightOrIso4(protocol: ChameleonProtocol, card: CardData): TagType {
    if (card.ats.isNotEmpty()) return TagType.HF_14A_4
    val ver = runCatching { protocol.send14ARaw(byteArrayOf(0x60)) }.getOrNull()
    if (ver != null && ver.size >= 7) {
        return MifareUltralightHelper.typeFromVersion(ver)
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

@Composable
private fun ReadLfTab(
    connected: ConnectionUiState.Connected,
    repository: AppRepository,
    state: ReadWriteStateHolder,
    hapticsEnabled: Boolean,
    onSlotActivated: (Int) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val protocol = connected.protocol

    var showSaveDialog by remember { mutableStateOf(false) }
    var slotPickerCard by remember { mutableStateOf<CardSave?>(null) }

    suspend fun scanLfOnce(): Boolean {
        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
        var result: ScannedLfTag? = null
        protocol.readEm410x()?.let { (t, uid) ->
            val hex = ByteUtils.bytesToHex(uid, spaced = true)
            result = ScannedLfTag(t, uid, hex, hex)
        }
        if (result == null) protocol.readHidProx()?.let { b ->
            val hex = ByteUtils.bytesToHex(b, spaced = true)
            result = ScannedLfTag(TagType.HID_PROX, b, hex, ByteUtils.decodeHidProxSummary(b))
        }
        if (result == null) protocol.readViking()?.let { b ->
            val hex = ByteUtils.bytesToHex(b, spaced = true)
            result = ScannedLfTag(TagType.VIKING, b, hex, hex)
        }
        if (result == null) protocol.readPac()?.let { b ->
            val hex = ByteUtils.bytesToHex(b, spaced = true)
            result = ScannedLfTag(TagType.PAC, b, hex, hex)
        }
        if (result == null) protocol.readIoProx()?.let { b ->
            val hex = ByteUtils.bytesToHex(b, spaced = true)
            result = ScannedLfTag(TagType.IO_PROX, b, hex, ByteUtils.decodeIoProxSummary(b))
        }
        if (result == null) protocol.readJablotron()?.let { b ->
            val hex = ByteUtils.bytesToHex(b, spaced = true)
            result = ScannedLfTag(TagType.JABLOTRON, b, hex, hex)
        }
        if (result != null) {
            state.scannedLf = result
            state.noLfCard = false
            return true
        }
        state.noLfCard = true
        return false
    }

    LaunchedEffect(state.lfAutoScan, connected.device.id) {
        if (!state.lfAutoScan) return@LaunchedEffect
        while (isActive && state.lfAutoScan) {
            state.lfScanning = true
            val hit = runCatching { scanLfOnce() }.getOrDefault(false)
            state.lfScanning = false
            if (hit) {
                state.lfAutoScan = false
                break
            }
            delay(1500)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            enabled = !state.lfScanning,
                            onClick = {
                                state.scope.launch {
                                    state.lfScanning = true
                                    val found = runCatching { scanLfOnce() }
                                        .onFailure { onShowMessage("LF scan failed: ${it.message}") }
                                        .getOrDefault(false)
                                    state.lfScanning = false
                                    if (hapticsEnabled) {
                                        if (found) Haptics.success(context) else Haptics.error(context)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            if (state.lfScanning) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Scanning...")
                            } else {
                                Icon(Icons.Rounded.Sensors, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Scan LF (125 kHz)")
                            }
                        }
                        FilterChip(
                            selected = state.lfAutoScan,
                            onClick = { state.lfAutoScan = !state.lfAutoScan },
                            label = { Text("Auto") },
                            leadingIcon = { Icon(Icons.Rounded.Loop, null, modifier = Modifier.size(16.dp)) }
                        )
                    }
                    if (state.noLfCard) {
                        Text(
                            "No 125 kHz tag detected (supports EM410X, HID Prox, Viking, PAC, ioProx, Jablotron).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        state.scannedLf?.let { tag ->
            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tag.tagType.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(tag.summary, style = MonoTitleStyle, color = MaterialTheme.colorScheme.primary)
                        KeyValueRow("Raw Hex", tag.uidHex, mono = true, copyable = true) { onShowMessage("UID copied") }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = { showSaveDialog = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.BookmarkAdd, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Save Card", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                            FilledTonalButton(
                                onClick = {
                                    slotPickerCard = CardSave(uid = tag.uidHex, name = tag.uidHex, tag = tag.tagType)
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Widgets, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Load to Slot", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog && state.scannedLf != null) {
        var name by remember(state.scannedLf?.uidHex) { mutableStateOf(state.scannedLf!!.uidHex) }
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Save LF Card") },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Card Name") }, singleLine = true)
            },
            confirmButton = {
                Button(onClick = {
                    val t = state.scannedLf!!
                    repository.upsertCard(CardSave(uid = t.uidHex, name = name.ifBlank { t.uidHex }, tag = t.tagType))
                    showSaveDialog = false
                    onShowMessage("Saved to Cards")
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") } }
        )
    }

    slotPickerCard?.let { card ->
        SlotPickerSheet(
            onDismiss = { slotPickerCard = null },
            onSelectSlot = { slot ->
                slotPickerCard = null
                scope.launch {
                    runCatching {
                        SlotOperations.loadCardToSlot(protocol, slot, card)
                        onSlotActivated(slot)
                        onShowMessage("Loaded into Slot ${slot + 1}")
                    }.onFailure { onShowMessage("Failed: ${it.message}") }
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WriteTagTab(
    connected: ConnectionUiState.Connected,
    savedCards: List<CardSave>,
    dictionaries: List<KeyDictionary>,
    state: ReadWriteStateHolder,
    hapticsEnabled: Boolean,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val protocol = connected.protocol
    val isBle = connected.device.type == ConnectionType.BLE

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

    val manualCard = remember(state.manualLfHex, state.manualLfType) {
        buildManualLfCard(state.manualLfHex, state.manualLfType)
    }

    val writeCard: CardSave? = when (state.writeSource) {
        WriteSourceMode.SAVED_CARD -> state.selectedCard
        WriteSourceMode.MANUAL_LF -> manualCard
        WriteSourceMode.FILE -> state.importedFileCard
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("1. What do you want to write?")

                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        WriteSourceMode.entries.forEachIndexed { idx, mode ->
                            SegmentedButton(
                                selected = state.writeSource == mode,
                                onClick = { state.writeSource = mode },
                                shape = SegmentedButtonDefaults.itemShape(idx, WriteSourceMode.entries.size)
                            ) {
                                Text(
                                    when (mode) {
                                        WriteSourceMode.SAVED_CARD -> "Saved"
                                        WriteSourceMode.MANUAL_LF -> "LF Code"
                                        WriteSourceMode.FILE -> "File"
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    when (state.writeSource) {
                        WriteSourceMode.SAVED_CARD -> {
                            if (state.selectedCard == null) {
                                Button(
                                    onClick = { showCardPicker = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp)
                                ) {
                                    Icon(Icons.Rounded.CreditCard, null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Choose Saved Card")
                                }
                            } else {
                                val c = state.selectedCard!!
                                SourceCardSummary(card = c, onChange = { showCardPicker = true })
                            }
                        }

                        WriteSourceMode.MANUAL_LF -> {
                            LfTypeDropdown(
                                selected = state.manualLfType,
                                onSelect = { state.manualLfType = it }
                            )
                            OutlinedTextField(
                                value = state.manualLfHex,
                                onValueChange = { state.manualLfHex = it.uppercase() },
                                label = { Text("LF Code (hex)") },
                                placeholder = { Text("11 22 33 44 55") },
                                textStyle = MonoStyle,
                                isError = state.manualLfHex.isNotBlank() && manualCard == null,
                                supportingText = {
                                    val expected = ByteUtils.uidSizeForLfTag(state.manualLfType)
                                    Text(
                                        if (state.manualLfHex.isBlank()) {
                                            "Enter $expected bytes, e.g. FF FF FF FF FF"
                                        } else if (manualCard == null) {
                                            "Needs exactly $expected bytes (${expected * 2} hex characters)"
                                        } else {
                                            "Ready to write"
                                        }
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            manualCard?.let { SourceCardSummary(card = it, onChange = null) }
                        }

                        WriteSourceMode.FILE -> {
                            Button(
                                onClick = { filePicker.launch(arrayOf("*/*")) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp)
                            ) {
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
                            state.importedFileCard?.let { SourceCardSummary(card = it, onChange = null) }
                        }
                    }
                }
            }
        }

        writeCard?.let { card ->
            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionTitle("2. Target Tag Options")

                        when {
                            card.tag.isMifareClassic -> {
                                FilledTonalButton(
                                    enabled = !state.writeBusy,
                                    onClick = {
                                        state.scope.launch {
                                            state.writeBusy = true
                                            val detected = runCatching { TagWriter.detectClassicMagicMethod(protocol) }.getOrNull()
                                            if (detected != null) {
                                                state.classicMethod = detected
                                                onShowMessage("Detected: ${detected.label}")
                                            } else {
                                                onShowMessage("No card detected or magic type unknown")
                                            }
                                            state.writeBusy = false
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Rounded.AutoFixHigh, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Auto-Detect Magic Card Type")
                                }

                                ClassicWriteMethod.entries.forEach { m ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().clickable { state.classicMethod = m }.padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(selected = state.classicMethod == m, onClick = { state.classicMethod = m })
                                        Spacer(Modifier.width(8.dp))
                                        Column {
                                            Text(m.label, fontWeight = FontWeight.Medium)
                                            Text(m.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                                if (card.data.size < 64) {
                                    Text(
                                        "This card has no block data (UID only). Writing will only program the UID/block 0 for Gen1a/Gen2 clones.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }

                            card.tag.isMifareUltralight -> {
                                OutlinedTextField(
                                    value = state.ulPasswordHex,
                                    onValueChange = { state.ulPasswordHex = it.uppercase() },
                                    label = { Text(if (card.tag == TagType.ULTRALIGHT_C) "16-byte 3DES Key (Hex)" else "Optional 4-byte Password (Hex)") },
                                    textStyle = MonoStyle,
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                Text(
                                    "Leave blank for unprotected tags. Only fill this if the target tag requires a password.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            card.tag.isLf -> {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Tag is password protected", style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            "Off by default — most blank T55xx tags are unlocked.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = state.t55UsePassword,
                                        onCheckedChange = { state.t55UsePassword = it }
                                    )
                                }
                                if (state.t55UsePassword) {
                                    OutlinedTextField(
                                        value = state.t55CurrentKey,
                                        onValueChange = { state.t55CurrentKey = it.uppercase() },
                                        label = { Text("Current T55xx Password (8 hex chars)") },
                                        textStyle = MonoStyle,
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                    OutlinedTextField(
                                        value = state.t55NewKey,
                                        onValueChange = { state.t55NewKey = it.uppercase() },
                                        label = { Text("New T55xx Password (8 hex, blank = no password)") },
                                        textStyle = MonoStyle,
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                }
                            }

                            else -> {
                                Text("Writing ${card.tag.displayName} directly is not supported.", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            item {
                ElevatedCard(shape = RoundedCornerShape(20.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionTitle("3. Write to Physical Blank")
                        Text(
                            "Place the blank tag flat on the Chameleon antenna and keep it still while writing.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (state.statusText.isNotBlank()) {
                            Text(state.statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        state.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }

                        Button(
                            enabled = !state.writeBusy && (card.tag.isMifareClassic || card.tag.isMifareUltralight || card.tag.isLf),
                            onClick = {
                                state.scope.launch {
                                    state.writeBusy = true
                                    state.lastResult = null
                                    state.progress = 0f
                                    state.statusText = "Starting write..."
                                    val result = runCatching {
                                        when {
                                            card.tag.isMifareClassic -> {
                                                val dictKeys = dictionaries.filter { it.keyLengthHex == 12 }.flatMap { it.keys }
                                                TagWriter.writeMifareClassic(protocol, card, state.classicMethod, isBle, dictKeys) { msg, p ->
                                                    state.statusText = msg
                                                    state.progress = p
                                                }
                                            }
                                            card.tag.isMifareUltralight -> TagWriter.writeUltralight(protocol, card, state.ulPasswordHex) { msg, p ->
                                                state.statusText = msg
                                                state.progress = p
                                            }
                                            card.tag.isLf -> {
                                                state.statusText = "Writing T55xx tag..."
                                                TagWriter.writeLfToT55xx(
                                                    protocol = protocol,
                                                    card = card,
                                                    currentKeyHex = if (state.t55UsePassword) state.t55CurrentKey else "",
                                                    newKeyHex = if (state.t55UsePassword) state.t55NewKey else ""
                                                )
                                            }
                                            else -> WriteResult(false, message = "Unsupported tag type")
                                        }
                                    }.getOrElse { WriteResult(false, message = it.message ?: "Write error") }
                                    state.lastResult = result
                                    state.progress = null
                                    state.writeBusy = false
                                    // Clear the transient "Writing..." line so only the final result remains.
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
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Writing...")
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
                                    Icon(
                                        if (res.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = if (res.success) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Text(
                                        res.message,
                                        color = if (res.success) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer
                                    )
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
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Select Saved Card", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (savedCards.isEmpty()) {
                    Text("No saved cards yet. Scan a card or import one in the Cards tab.", modifier = Modifier.padding(12.dp))
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(savedCards, key = { it.id }) { c ->
                            Card(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    state.selectedCard = c
                                    showCardPicker = false
                                },
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(c.name, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${c.tag.displayName} • ${c.uid}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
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

@Composable
internal fun SourceCardSummary(card: CardSave, onChange: (() -> Unit)?) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))) {
        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(card.name, fontWeight = FontWeight.Bold)
                Text("${card.tag.displayName} • ${card.uid}", style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize))
                Text(
                    if (card.data.isEmpty()) "UID only (no block data)" else "${card.data.size} ${if (card.tag.isMifareUltralight) "pages" else "blocks"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (onChange != null) {
                TextButton(onClick = onChange) { Text("Change") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LfTypeDropdown(selected: TagType, onSelect: (TagType) -> Unit) {
    val options = remember {
        listOf(
            TagType.EM410X,
            TagType.EM410X_ELECTRA,
            TagType.HID_PROX,
            TagType.VIKING,
            TagType.PAC,
            TagType.IO_PROX,
            TagType.JABLOTRON,
            TagType.IDTECK
        )
    }
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected.displayName,
            onValueChange = {},
            readOnly = true,
            label = { Text("LF Protocol") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { type ->
                DropdownMenuItem(
                    text = { Text(type.displayName) },
                    onClick = {
                        expanded = false
                        onSelect(type)
                    }
                )
            }
        }
    }
}

private fun buildManualLfCard(rawHex: String, type: TagType): CardSave? {
    val clean = rawHex.replace(Regex("[^0-9A-Fa-f]"), "")
    if (clean.isEmpty() || clean.length % 2 != 0) return null
    val bytes = ByteUtils.hexToBytes(clean)
    val expected = ByteUtils.uidSizeForLfTag(type)
    if (expected <= 0 || bytes.size != expected) return null
    val uidHex = ByteUtils.bytesToHex(bytes, spaced = true)
    return CardSave(
        uid = uidHex,
        name = "${type.displayName} $uidHex",
        tag = type
    )
}
