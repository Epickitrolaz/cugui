package com.cugui.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.protocol.ConnectionManager
import com.cugui.app.core.protocol.ConnectionUiState
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.write.SlotOperations
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.SectionTitle
import kotlinx.coroutines.launch

@Composable
fun SlotsScreen(
    connectionManager: ConnectionManager,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val connState by connectionManager.state.collectAsState()
    val savedCards by repository.cards.collectAsState()
    val scope = rememberCoroutineScope()

    val connected = connState as? ConnectionUiState.Connected
    if (connected == null) {
        Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Widgets, null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Connect a Chameleon first", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Connect via Bluetooth or USB OTG on the Device tab to inspect and manage the 8 emulator slots.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    val slots by connectionManager.slots.collectAsState()
    val activeSlot by connectionManager.activeSlot.collectAsState()
    var isLoading by remember { mutableStateOf(slots.isEmpty()) }
    var uploadProgress by remember { mutableStateOf<Float?>(null) }
    var selectedSlot by remember { mutableStateOf<SlotInfo?>(null) }
    var showCardAssignForSlot by remember { mutableStateOf<Int?>(null) }

    suspend fun reload() {
        isLoading = slots.isEmpty()
        runCatching {
            connectionManager.refreshSlots()
        }.onFailure {
            onShowMessage("Failed to load slots: ${it.message}")
        }
        isLoading = false
    }

    LaunchedEffect(connected.device.id) {
        reload()
    }
    LaunchedEffect(slots.size) {
        if (slots.isNotEmpty()) isLoading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (uploadProgress != null) {
            LinearProgressIndicator(progress = { uploadProgress!! }, modifier = Modifier.fillMaxWidth())
        }

        if (isLoading && slots.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "Hardware Slots (1–8)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { scope.launch { reload() } }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh slots")
                        }
                    }
                }

                items(slots, key = { it.index }) { slot ->
                    SlotCard(
                        slot = slot.copy(isActive = slot.index == activeSlot),
                        onActivate = {
                            scope.launch {
                                runCatching {
                                    connectionManager.activateSlot(slot.index)
                                }.onFailure { onShowMessage("Failed: ${it.message}") }
                            }
                        },
                        onToggleFreq = { freq, enabled ->
                            scope.launch {
                                runCatching {
                                    connected.protocol.enableSlot(slot.index, freq, enabled)
                                    reload()
                                }.onFailure { onShowMessage("Failed: ${it.message}") }
                            }
                        },
                        onAssignCard = { showCardAssignForSlot = slot.index },
                        onOpenDetails = { selectedSlot = slot }
                    )
                }
            }
        }
    }

    selectedSlot?.let { slot ->
        SlotDetailSheet(
            slot = slot,
            protocol = connected.protocol,
            onDismiss = { selectedSlot = null },
            onExportCard = { card ->
                repository.upsertCard(card)
                onShowMessage("Saved '${card.name}' to Cards")
            },
            onRefresh = { scope.launch { reload() } },
            onShowMessage = onShowMessage
        )
    }

    showCardAssignForSlot?.let { slotIdx ->
        AssignSavedCardSheet(
            slotIndex = slotIdx,
            cards = savedCards,
            onDismiss = { showCardAssignForSlot = null },
            onAssign = { card ->
                showCardAssignForSlot = null
                scope.launch {
                    uploadProgress = 0f
                    runCatching {
                        SlotOperations.loadCardToSlot(connected.protocol, slotIdx, card) { p ->
                            uploadProgress = p
                        }
                        connectionManager.updateActiveSlotLocal(slotIdx)
                        connectionManager.updateReaderModeLocal(false)
                        onShowMessage("Loaded '${card.name}' into Slot ${slotIdx + 1}")
                        reload()
                    }.onFailure {
                        onShowMessage("Upload failed: ${it.message}")
                    }
                    uploadProgress = null
                }
            }
        )
    }
}

@Composable
private fun SlotCard(
    slot: SlotInfo,
    onActivate: () -> Unit,
    onToggleFreq: (TagFrequency, Boolean) -> Unit,
    onAssignCard: () -> Unit,
    onOpenDetails: () -> Unit
) {
    val containerColor = if (slot.isActive) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surface
    }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth().clickable { onOpenDetails() },
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(containerColor = containerColor)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = if (slot.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (slot.isActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        "Slot ${slot.index + 1}",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (slot.isActive) {
                    InfoBadge("Active", icon = Icons.Rounded.CheckCircle)
                }
                Spacer(Modifier.weight(1f))
                if (!slot.isActive) {
                    TextButton(onClick = onActivate, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                        Text("Activate")
                    }
                }
                IconButton(onClick = onAssignCard) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = "Load saved card to slot")
                }
                IconButton(onClick = onOpenDetails) {
                    Icon(Icons.Rounded.Tune, contentDescription = "Slot settings")
                }
            }

            SlotFrequencyRow(
                badge = "HF",
                typeName = slot.hfType.displayName,
                nickName = slot.hfName,
                enabled = slot.hfEnabled,
                hasTag = slot.hfType != TagType.UNKNOWN,
                onToggle = { onToggleFreq(TagFrequency.HF, it) }
            )

            SlotFrequencyRow(
                badge = "LF",
                typeName = slot.lfType.displayName,
                nickName = slot.lfName,
                enabled = slot.lfEnabled,
                hasTag = slot.lfType != TagType.UNKNOWN,
                onToggle = { onToggleFreq(TagFrequency.LF, it) }
            )
        }
    }
}

@Composable
private fun SlotFrequencyRow(
    badge: String,
    typeName: String,
    nickName: String,
    enabled: Boolean,
    hasTag: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(6.dp)
        ) {
            Text(
                badge,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (hasTag) nickName.ifBlank { typeName } else "Empty",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (hasTag) FontWeight.Medium else FontWeight.Normal,
                color = if (hasTag) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (hasTag && nickName.isNotBlank()) {
                Text(typeName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = enabled, onCheckedChange = onToggle)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SlotDetailSheet(
    slot: SlotInfo,
    protocol: ChameleonProtocol,
    onDismiss: () -> Unit,
    onExportCard: (CardSave) -> Unit,
    onRefresh: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var hfName by remember(slot) { mutableStateOf(slot.hfName) }
    var lfName by remember(slot) { mutableStateOf(slot.lfName) }
    var emuSettings by remember { mutableStateOf<EmulatorSettings?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(slot.index) {
        runCatching {
            protocol.activateSlot(slot.index)
            if (slot.hfType.isMifareClassic) {
                emuSettings = protocol.getMf1EmulatorSettings()
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Slot ${slot.index + 1} Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

            SectionTitle("HF (${slot.hfType.displayName})")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = hfName,
                    onValueChange = { hfName = it },
                    label = { Text("HF Nickname") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                FilledTonalButton(onClick = {
                    scope.launch {
                        protocol.setSlotTagName(slot.index, hfName, TagFrequency.HF)
                        protocol.saveSlotData()
                        onRefresh()
                        onShowMessage("HF name saved")
                    }
                }) { Text("Save") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (slot.hfType.isMifareClassic || slot.hfType.isMifareUltralight) {
                    FilledTonalButton(
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                runCatching {
                                    val dump = SlotOperations.readHfDumpFromSlot(protocol, slot.index, hfName, slot.hfType)
                                    onExportCard(dump)
                                }.onFailure { onShowMessage("Export failed: ${it.message}") }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save HF to Cards")
                    }
                }
                OutlinedButton(
                    enabled = !busy && slot.hfType != TagType.UNKNOWN,
                    onClick = {
                        scope.launch {
                            protocol.deleteSlotInfo(slot.index, TagFrequency.HF)
                            protocol.deleteSlotTagNick(slot.index, TagFrequency.HF)
                            protocol.saveSlotData()
                            onRefresh()
                            onDismiss()
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Clear HF") }
            }

            SectionTitle("LF (${slot.lfType.displayName})")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = lfName,
                    onValueChange = { lfName = it },
                    label = { Text("LF Nickname") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                FilledTonalButton(onClick = {
                    scope.launch {
                        protocol.setSlotTagName(slot.index, lfName, TagFrequency.LF)
                        protocol.saveSlotData()
                        onRefresh()
                        onShowMessage("LF name saved")
                    }
                }) { Text("Save") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (slot.lfType != TagType.UNKNOWN) {
                    FilledTonalButton(
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                runCatching {
                                    protocol.activateSlot(slot.index)
                                    val uid = protocol.getLfEmulatorId(slot.lfType)
                                    val hex = com.cugui.app.core.protocol.ByteUtils.bytesToHex(uid, spaced = true)
                                    onExportCard(CardSave(uid = hex, name = lfName.ifBlank { hex }, tag = slot.lfType))
                                }.onFailure { onShowMessage("Export failed: ${it.message}") }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save LF to Cards")
                    }
                }
                OutlinedButton(
                    enabled = !busy && slot.lfType != TagType.UNKNOWN,
                    onClick = {
                        scope.launch {
                            protocol.deleteSlotInfo(slot.index, TagFrequency.LF)
                            protocol.deleteSlotTagNick(slot.index, TagFrequency.LF)
                            protocol.saveSlotData()
                            onRefresh()
                            onDismiss()
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Clear LF") }
            }

            emuSettings?.let { emu ->
                SectionTitle("MIFARE Classic Emulator Options")
                ToggleOptionRow("MFKey32 Detection", emu.isDetectionEnabled) { v ->
                    scope.launch {
                        protocol.setMf1DetectionStatus(v)
                        emuSettings = emu.copy(isDetectionEnabled = v)
                    }
                }
                ToggleOptionRow("Gen1a Magic Mode", emu.isGen1a) { v ->
                    scope.launch {
                        protocol.setMf1Gen1aMode(v)
                        emuSettings = emu.copy(isGen1a = v)
                    }
                }
                ToggleOptionRow("Gen2 Magic Mode", emu.isGen2) { v ->
                    scope.launch {
                        protocol.setMf1Gen2Mode(v)
                        emuSettings = emu.copy(isGen2 = v)
                    }
                }
                ToggleOptionRow("Use Block 0 Anti-Coll", emu.isAntiColl) { v ->
                    scope.launch {
                        protocol.setMf1UseFirstBlockColl(v)
                        emuSettings = emu.copy(isAntiColl = v)
                    }
                }
                Text("Write Mode", style = MaterialTheme.typography.labelLarge)
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    MifareWriteMode.entries.forEachIndexed { idx, mode ->
                        SegmentedButton(
                            selected = emu.writeMode == mode,
                            onClick = {
                                scope.launch {
                                    protocol.setMf1WriteMode(mode)
                                    emuSettings = emu.copy(writeMode = mode)
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(idx, MifareWriteMode.entries.size)
                        ) {
                            Text(mode.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleOptionRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AssignSavedCardSheet(
    slotIndex: Int,
    cards: List<CardSave>,
    onDismiss: () -> Unit,
    onAssign: (CardSave) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(cards, query) {
        if (query.isBlank()) cards
        else cards.filter {
            it.name.contains(query, ignoreCase = true) ||
                it.uid.contains(query, ignoreCase = true) ||
                it.tag.displayName.contains(query, ignoreCase = true)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Load Card into Slot ${slotIndex + 1}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search saved cards...") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                shape = RoundedCornerShape(14.dp)
            )
            if (filtered.isEmpty()) {
                Text("No saved cards match.", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filtered, key = { it.id }) { card ->
                        Card(
                            modifier = Modifier.fillMaxWidth().clickable { onAssign(card) },
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(card.name, fontWeight = FontWeight.SemiBold)
                                    Text("${card.tag.displayName} • ${card.uid}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Icon(Icons.Rounded.ChevronRight, null)
                            }
                        }
                    }
                }
            }
        }
    }
}
