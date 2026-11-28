package com.cugui.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ConnectionManager
import com.cugui.app.core.protocol.ConnectionUiState
import com.cugui.app.core.protocol.FirmwareRepository
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.storage.CardConverters
import com.cugui.app.core.storage.NdefParser
import com.cugui.app.core.write.SlotOperations
import com.cugui.app.ui.components.*
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class CardsSubTab(val label: String) {
    CARDS("Saved Cards"),
    DICTIONARIES("Dictionaries")
}

private enum class CardFreqFilter(val label: String) {
    ALL("All"),
    HF("HF"),
    LF("LF")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CardsScreen(
    connectionManager: ConnectionManager,
    repository: AppRepository,
    onNavigateToWriteCard: (CardSave) -> Unit,
    onShowMessage: (String) -> Unit
) {
    var activeTab by remember { mutableStateOf(CardsSubTab.CARDS) }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                CardsSubTab.entries.forEachIndexed { idx, tab ->
                    SegmentedButton(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        shape = SegmentedButtonDefaults.itemShape(idx, CardsSubTab.entries.size)
                    ) {
                        Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        when (activeTab) {
            CardsSubTab.CARDS -> SavedCardsTab(
                connectionManager = connectionManager,
                repository = repository,
                onNavigateToWriteCard = onNavigateToWriteCard,
                onShowMessage = onShowMessage
            )
            CardsSubTab.DICTIONARIES -> DictionariesTab(
                repository = repository,
                onShowMessage = onShowMessage
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SavedCardsTab(
    connectionManager: ConnectionManager,
    repository: AppRepository,
    onNavigateToWriteCard: (CardSave) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cards by repository.cards.collectAsState()
    val folders by repository.folders.collectAsState()
    val connState by connectionManager.state.collectAsState()

    var searchQuery by remember { mutableStateOf("") }
    var freqFilter by remember { mutableStateOf(CardFreqFilter.ALL) }
    var selectedFolderId by remember { mutableStateOf<String?>(null) }

    var activeCard by remember { mutableStateOf<CardSave?>(null) }
    var showCreateCard by remember { mutableStateOf(false) }
    var showCreateFolder by remember { mutableStateOf(false) }
    var slotPickerCard by remember { mutableStateOf<CardSave?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val fileName = getDisplayName(context, uri)
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Cannot open file")
            val imported = CardConverters.importBytesAuto(bytes, fileName).copy(folderId = selectedFolderId)
            repository.upsertCard(imported)
            onShowMessage("Imported '${imported.name}'")
        }.onFailure {
            onShowMessage("Import failed: ${it.message}")
        }
    }

    val filteredCards = remember(cards, searchQuery, freqFilter, selectedFolderId) {
        cards.filter { card ->
            val matchesQuery = searchQuery.isBlank() ||
                card.name.contains(searchQuery, ignoreCase = true) ||
                card.uid.contains(searchQuery, ignoreCase = true) ||
                card.tag.displayName.contains(searchQuery, ignoreCase = true)
            val matchesFreq = when (freqFilter) {
                CardFreqFilter.ALL -> true
                CardFreqFilter.HF -> !card.tag.isLf
                CardFreqFilter.LF -> card.tag.isLf
            }
            val matchesFolder = selectedFolderId == null || card.folderId == selectedFolderId
            matchesQuery && matchesFreq && matchesFolder
        }
    }

    Scaffold(
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreateCard = true }) {
                Icon(Icons.Rounded.Add, contentDescription = "New Card")
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 84.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search name, UID, or tag type...") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Rounded.Close, null)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp)
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CardFreqFilter.entries.forEach { f ->
                        FilterChip(
                            selected = freqFilter == f,
                            onClick = { freqFilter = f },
                            label = { Text(f.label) }
                        )
                    }
                    FilledTonalButton(
                        onClick = { importLauncher.launch(arrayOf("*/*")) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.FileOpen, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import")
                    }
                    FilledTonalButton(
                        onClick = { showCreateFolder = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.CreateNewFolder, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Folder")
                    }
                }
            }

            if (folders.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = selectedFolderId == null,
                            onClick = { selectedFolderId = null },
                            label = { Text("All Folders") }
                        )
                        folders.forEach { folder ->
                            FilterChip(
                                selected = selectedFolderId == folder.id,
                                onClick = { selectedFolderId = if (selectedFolderId == folder.id) null else folder.id },
                                leadingIcon = { Icon(Icons.Rounded.Folder, null, modifier = Modifier.size(16.dp)) },
                                label = { Text(folder.name) }
                            )
                        }
                    }
                }
            }

            if (filteredCards.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.CreditCard, null, modifier = Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                            Text("No saved cards yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Scan a card on Read & Write, create one manually, or import Flipper .nfc / .rfid, Proxmark3 .json, MCT .mct, or raw .bin dumps.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(filteredCards, key = { it.id }) { card ->
                    ElevatedCard(
                        modifier = Modifier.fillMaxWidth().clickable { activeCard = card },
                        shape = RoundedCornerShape(18.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Surface(
                                color = if (card.tag.isLf) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.size(44.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        if (card.tag.isLf) "LF" else "HF",
                                        fontWeight = FontWeight.Bold,
                                        color = if (card.tag.isLf) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(card.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(card.uid, style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize), color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(card.tag.displayName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (card.data.isNotEmpty()) {
                                        Text("• ${card.data.size} blocks", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            if (connState is ConnectionUiState.Connected) {
                                IconButton(onClick = { slotPickerCard = card }) {
                                    Icon(Icons.Rounded.FileUpload, contentDescription = "Load to slot")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    activeCard?.let { card ->
        CardDetailSheet(
            card = card,
            folders = folders,
            isConnected = connState is ConnectionUiState.Connected,
            onDismiss = { activeCard = null },
            onUpdateCard = { updated ->
                repository.upsertCard(updated)
                activeCard = updated
            },
            onDeleteCard = {
                repository.deleteCard(card.id)
                activeCard = null
                onShowMessage("Deleted '${card.name}'")
            },
            onLoadToSlot = {
                activeCard = null
                slotPickerCard = card
            },
            onWriteToBlank = {
                activeCard = null
                onNavigateToWriteCard(card)
            },
            onShare = { format ->
                shareCardFile(context, card, format)
            },
            onShowMessage = onShowMessage
        )
    }

    slotPickerCard?.let { card ->
        val connected = connState as? ConnectionUiState.Connected
        if (connected != null) {
            SlotPickerSheet(
                onDismiss = { slotPickerCard = null },
                onSelectSlot = { slot ->
                    slotPickerCard = null
                    scope.launch {
                        runCatching {
                            SlotOperations.loadCardToSlot(connected.protocol, slot, card)
                            connectionManager.updateActiveSlotLocal(slot)
                            connectionManager.updateReaderModeLocal(false)
                            onShowMessage("Loaded '${card.name}' into Slot ${slot + 1}")
                        }.onFailure { onShowMessage("Failed: ${it.message}") }
                    }
                }
            )
        }
    }

    if (showCreateCard) {
        CreateCardDialog(
            folderId = selectedFolderId,
            onDismiss = { showCreateCard = false },
            onSave = { newCard ->
                repository.upsertCard(newCard)
                showCreateCard = false
                onShowMessage("Created '${newCard.name}'")
            }
        )
    }

    if (showCreateFolder) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateFolder = false },
            title = { Text("Create Folder") },
            text = {
                OutlinedTextField(value = folderName, onValueChange = { folderName = it }, label = { Text("Folder Name") }, singleLine = true)
            },
            confirmButton = {
                Button(enabled = folderName.isNotBlank(), onClick = {
                    repository.upsertFolder(CardFolder(name = folderName.trim()))
                    showCreateFolder = false
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showCreateFolder = false }) { Text("Cancel") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardDetailSheet(
    card: CardSave,
    folders: List<CardFolder>,
    isConnected: Boolean,
    onDismiss: () -> Unit,
    onUpdateCard: (CardSave) -> Unit,
    onDeleteCard: () -> Unit,
    onLoadToSlot: () -> Unit,
    onWriteToBlank: () -> Unit,
    onShare: (String) -> Unit,
    onShowMessage: (String) -> Unit
) {
    var editingBlock by remember { mutableStateOf<Pair<Int, ByteArray>?>(null) }
    var editingName by remember { mutableStateOf(false) }
    var nameInput by remember(card.id) { mutableStateOf(card.name) }
    val ndefRecords = remember(card) { NdefParser.parseFromCard(card) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (editingName) {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    IconButton(onClick = {
                        onUpdateCard(card.copy(name = nameInput.ifBlank { card.uid }))
                        editingName = false
                    }) { Icon(Icons.Rounded.Check, null) }
                } else {
                    Text(card.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(onClick = { editingName = true }) { Icon(Icons.Rounded.Edit, null) }
                }
            }

            InfoBadge(card.tag.displayName)
            KeyValueRow("UID", card.uid, mono = true, copyable = true) { onShowMessage("UID copied") }
            if (!card.tag.isLf) {
                KeyValueRow("SAK", "%02X".format(card.sak), mono = true)
                if (card.atqa.isNotEmpty()) {
                    KeyValueRow("ATQA", ByteUtils.bytesToHex(card.atqa, spaced = true), mono = true)
                }
            }

            if (folders.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = card.folderId == null,
                        onClick = { onUpdateCard(card.copy(folderId = null)) },
                        label = { Text("No Folder") }
                    )
                    folders.forEach { f ->
                        FilterChip(
                            selected = card.folderId == f.id,
                            onClick = { onUpdateCard(card.copy(folderId = f.id)) },
                            label = { Text(f.name) }
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isConnected) {
                    Button(onClick = onLoadToSlot, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Widgets, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Load to Slot")
                    }
                    FilledTonalButton(onClick = onWriteToBlank, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.SystemUpdateAlt, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Write Tag")
                    }
                }
            }

            SectionTitle("Export / Share")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onShare("json") }, modifier = Modifier.weight(1f)) { Text(".json") }
                if (card.data.isNotEmpty()) {
                    OutlinedButton(onClick = { onShare("bin") }, modifier = Modifier.weight(1f)) { Text(".bin") }
                    OutlinedButton(onClick = { onShare("nfc") }, modifier = Modifier.weight(1f)) { Text(".nfc") }
                }
                if (card.extraData.iso7816Entries.isNotEmpty()) {
                    OutlinedButton(onClick = { onShare("txt") }, modifier = Modifier.weight(1f)) { Text(".txt") }
                }
            }

            if (card.extraData.iso7816Entries.isNotEmpty()) {
                SectionTitle("ISO7816 / APDU Data (${card.extraData.iso7816Entries.size})")
                card.extraData.iso7816Entries.forEach { entry -> Iso7816EntryCard(entry) }
            }

            if (ndefRecords.isNotEmpty()) {
                SectionTitle("Decoded NDEF")
                ndefRecords.forEach { rec ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f))) {
                        Column(Modifier.fillMaxWidth().padding(10.dp)) {
                            Text("${rec.kind} (${rec.type})", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Text(rec.content, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            if (card.data.isNotEmpty()) {
                SectionTitle("Memory Dump (tap block to edit)")
                HexDumpViewer(
                    card = card,
                    onEditBlock = { idx, bytes -> editingBlock = idx to bytes }
                )
            }

            OutlinedButton(
                onClick = onDeleteCard,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                Icon(Icons.Rounded.DeleteOutline, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Delete Card")
            }
        }
    }

    editingBlock?.let { (idx, bytes) ->
        EditHexBlockDialog(
            blockIndex = idx,
            initialBytes = bytes,
            onDismiss = { editingBlock = null },
            onSave = { updatedBytes ->
                val mutable = card.data.toMutableList()
                mutable[idx] = updatedBytes
                onUpdateCard(card.copy(data = mutable))
                editingBlock = null
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateCardDialog(
    folderId: String?,
    onDismiss: () -> Unit,
    onSave: (CardSave) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var uidHex by remember { mutableStateOf("") }
    var selectedType by remember { mutableStateOf(TagType.MIFARE_1K) }
    var expanded by remember { mutableStateOf(false) }

    val availableTypes = remember {
        TagType.entries.filter { it != TagType.UNKNOWN }
    }
    val validUid = ByteUtils.isValidHex(uidHex)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Card") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true)
                ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
                    OutlinedTextField(
                        value = selectedType.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Tag Type") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                        modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        availableTypes.forEach { t ->
                            DropdownMenuItem(
                                text = { Text("${t.displayName} (${t.frequency.label})") },
                                onClick = {
                                    selectedType = t
                                    expanded = false
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = uidHex,
                    onValueChange = { uidHex = it.uppercase() },
                    label = { Text("UID (Hex)") },
                    placeholder = { Text("DE AD BE EF") },
                    textStyle = MonoStyle,
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(
                enabled = validUid,
                onClick = {
                    val uidFormatted = ByteUtils.bytesToHex(ByteUtils.hexToBytes(uidHex), spaced = true)
                    val atqa = if (selectedType.isMifareClassic) byteArrayOf(0x00, 0x04) else if (selectedType.isMifareUltralight) byteArrayOf(0x00, 0x44) else ByteArray(0)
                    val sak = if (selectedType == TagType.MIFARE_1K) 0x08 else if (selectedType == TagType.MIFARE_4K) 0x18 else 0
                    onSave(
                        CardSave(
                            uid = uidFormatted,
                            name = name.ifBlank { uidFormatted },
                            tag = selectedType,
                            sak = sak,
                            atqa = atqa,
                            folderId = folderId
                        )
                    )
                }
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DictionariesTab(
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dictionaries by repository.dictionaries.collectAsState()
    var showDownloadSheet by remember { mutableStateOf(false) }
    var activeDict by remember { mutableStateOf<KeyDictionary?>(null) }

    val dicImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val fileName = getDisplayName(context, uri).substringBeforeLast('.')
            val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                ?: error("Cannot read file")
            val parsed = repository.parseDictionaryText(fileName.ifBlank { "Imported Dictionary" }, text)
            if (parsed.keys.isEmpty()) error("No valid keys found in file")
            repository.upsertDictionary(parsed)
            onShowMessage("Imported ${parsed.keys.size} keys into '${parsed.name}'")
        }.onFailure { onShowMessage("Import failed: ${it.message}") }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { showDownloadSheet = true }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Rounded.CloudDownload, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Download")
                }
                FilledTonalButton(onClick = { dicImportLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Rounded.FileOpen, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import .dic")
                }
            }
        }

        items(dictionaries, key = { it.id }) { dict ->
            val keyBitsLabel = when (dict.keyLengthHex) {
                12 -> "6B MIFARE Classic"
                8 -> "4B T55xx / UL"
                32 -> "16B ULC / AES"
                else -> "${dict.keyLengthHex / 2}B"
            }
            ElevatedCard(
                modifier = Modifier.fillMaxWidth().clickable { activeDict = dict },
                shape = RoundedCornerShape(18.dp)
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.Key, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(dict.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("${dict.keys.size} keys • $keyBitsLabel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Rounded.ChevronRight, null)
                }
            }
        }
    }

    if (showDownloadSheet) {
        DownloadDictionariesSheet(
            onDismiss = { showDownloadSheet = false },
            onDownload = { name, url ->
                scope.launch {
                    runCatching {
                        val text = withContext(Dispatchers.IO) { FirmwareRepository.httpGetBytes(url).decodeToString() }
                        val parsed = repository.parseDictionaryText(name, text)
                        if (parsed.keys.isEmpty()) error("Downloaded dictionary was empty")
                        repository.upsertDictionary(parsed)
                        onShowMessage("Downloaded ${parsed.keys.size} keys: $name")
                    }.onFailure { onShowMessage("Download failed: ${it.message}") }
                }
            }
        )
    }

    activeDict?.let { dict ->
        var newKeysText by remember { mutableStateOf("") }
        ModalBottomSheet(onDismissRequest = { activeDict = null }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(dict.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("${dict.keys.size} keys", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newKeysText,
                        onValueChange = { newKeysText = it.uppercase() },
                        label = { Text("Add hex key(s), 1 per line") },
                        textStyle = MonoStyle,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(onClick = {
                        val extra = repository.parseDictionaryText(dict.name, newKeysText)
                        if (extra.keys.isNotEmpty()) {
                            val merged = (dict.keys + extra.keys).distinctBy { ByteUtils.bytesToHex(it) }
                            val updated = dict.copy(keys = merged)
                            repository.upsertDictionary(updated)
                            activeDict = updated
                            newKeysText = ""
                            onShowMessage("Added ${extra.keys.size} key(s)")
                        }
                    }) { Text("Add") }
                }
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(dict.keys.take(250)) { k ->
                        Text(ByteUtils.bytesToHex(k, spaced = true), style = MonoStyle)
                    }
                }
                if (dict.id != "builtin-default-mfc") {
                    OutlinedButton(
                        onClick = {
                            repository.deleteDictionary(dict.id)
                            activeDict = null
                            onShowMessage("Deleted '${dict.name}'")
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Delete Dictionary") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadDictionariesSheet(
    onDismiss: () -> Unit,
    onDownload: (String, String) -> Unit
) {
    val sources = remember {
        listOf(
            "Proxmark3 MIFARE Classic" to "https://raw.githubusercontent.com/RfidResearchGroup/proxmark3/refs/heads/master/client/dictionaries/mfc_default_keys.dic",
            "Flipper Zero Unleashed (MFC)" to "https://raw.githubusercontent.com/DarkFlippers/unleashed-firmware/refs/heads/dev/applications/main/nfc/resources/nfc/assets/mf_classic_dict.nfc",
            "Proxmark3 T55xx Passwords" to "https://raw.githubusercontent.com/RfidResearchGroup/proxmark3/refs/heads/master/client/dictionaries/t55xx_default_pwds.dic",
            "Proxmark3 Ultralight C" to "https://raw.githubusercontent.com/RfidResearchGroup/proxmark3/refs/heads/master/client/dictionaries/mfulc_default_keys.dic",
            "Proxmark3 MIFARE Plus" to "https://raw.githubusercontent.com/RfidResearchGroup/proxmark3/refs/heads/master/client/dictionaries/mfp_default_keys.dic"
        )
    }
    var downloading by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Download Key Dictionaries", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            sources.forEach { (name, url) ->
                Card(shape = RoundedCornerShape(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(name, modifier = Modifier.weight(1f), fontWeight = FontWeight.Medium)
                        FilledTonalButton(
                            enabled = downloading == null,
                            onClick = {
                                downloading = url
                                onDownload(name, url)
                                downloading = null
                            }
                        ) {
                            Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}

private fun getDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return cursor.getString(idx) ?: "card"
        }
    }
    return uri.lastPathSegment ?: "card"
}

private fun shareCardFile(context: Context, card: CardSave, ext: String) {
    val safeName = card.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "card" }
    val outFile = File(context.cacheDir, "$safeName.$ext")
    when (ext) {
        "json" -> outFile.writeText(CardConverters.cardToJson(card).toString(2))
        "bin" -> outFile.writeBytes(CardConverters.exportBinaryDump(card))
        "nfc" -> outFile.writeText(CardConverters.exportFlipperNfc(card))
        "txt" -> outFile.writeText(formatTranscript(card.uid, card.name, card.extraData.iso7816Entries))
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "*/*"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share ${outFile.name}"))
}
