package com.cugui.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.cugui.app.core.gen4.Gen4Client
import com.cugui.app.core.gen4.Gen4Config
import com.cugui.app.core.logging.EmulationLogService
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.*
import com.cugui.app.core.recovery.NativeRecovery
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.storage.ThemePreference
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.KeyValueRow
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.ui.components.copyToClipboard
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.launch

private enum class ToolRoute(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val requiresDevice: Boolean
) {
    MFKEY32("MFKey32 Reader Attack", "Recover keys from reader authentication nonces", Icons.Rounded.Key, true),
    LF_FUZZER("RFID LF Fuzzer", "Emulate common 125 kHz codes until the reader accepts one", Icons.Rounded.Waves, true),
    ISO7816("ISO14443-4 / APDU", "Read CPU smart cards over ISO7816 APDUs", Icons.Rounded.Fingerprint, true),
    SNIFFER("LF & HF Sniffer", "Capture 125 kHz / 13.56 MHz frames and auth traces", Icons.Rounded.GraphicEq, true),
    T55XX_EDITOR("T55xx Block Editor", "Write raw 4-byte blocks to Page 0 / Page 1", Icons.Rounded.EditNote, true),
    T55XX_CLEANER("T55xx Password Cleaner", "Test a password dictionary and reset a T55xx password", Icons.Rounded.CleaningServices, true),
    GEN4("MIFARE Classic Gen4 Config", "Read Gen4 Ultimate / GTU configuration & version", Icons.Rounded.AutoAwesome, true),
    VALUE_BLOCKS("Live MIFARE Value Blocks", "Increment, decrement or restore value blocks", Icons.Rounded.Exposure, true),
    RAW_CONSOLE("Command Terminal", "Send device commands, raw HF frames and APDUs from a terminal", Icons.Rounded.Terminal, true),
    COMPARE("Compare & Verify", "Diff saved cards, a physical tag or a device slot", Icons.Rounded.CompareArrows, true),
    RECON("Reader Recon", "Analyse reader auth attempts, nonces and recover keys", Icons.Rounded.BarChart, true),
    LF_SCOPE("LF ADC Scope", "Capture the 125 kHz waveform and decode unknown LF tags", Icons.Rounded.ShowChart, true),
    APP_SETTINGS("App Settings", "Theme, colors, auto-scan and auto-connect", Icons.Rounded.Settings, false),
    DEBUG_LOGS("Debug Logs", "Inspect BLE, USB OTG, framing and DFU logs", Icons.Rounded.BugReport, false)
}

@Composable
fun ToolsScreen(
    connectionManager: ConnectionManager,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val connState by connectionManager.state.collectAsState()
    val connected = connState as? ConnectionUiState.Connected
    var route by remember { mutableStateOf<ToolRoute?>(null) }

    // System back from inside a tool returns to the tool list instead of exiting the app.
    BackHandler(enabled = route != null) { route = null }

    AnimatedContent(
        targetState = route,
        transitionSpec = {
            if (targetState != null) {
                (slideInHorizontally(animationSpec = tween(220)) { it / 5 } + fadeIn(tween(180))) togetherWith
                    (fadeOut(tween(120)) + slideOutHorizontally(animationSpec = tween(220)) { -it / 8 })
            } else {
                (slideInHorizontally(animationSpec = tween(220)) { -it / 8 } + fadeIn(tween(180))) togetherWith
                    (fadeOut(tween(120)) + slideOutHorizontally(animationSpec = tween(220)) { it / 5 })
            }
        },
        label = "toolNavigation"
    ) { current ->
        if (current == null) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item { SectionTitle("RFID & Card Utilities") }
                items(ToolRoute.entries.filter { it.requiresDevice }) { tool ->
                    ToolRowCard(
                        title = tool.title,
                        subtitle = tool.subtitle,
                        icon = tool.icon,
                        enabled = connected != null,
                        onClick = { route = tool }
                    )
                }
                item { Spacer(Modifier.height(6.dp)); SectionTitle("App & Diagnostics") }
                items(ToolRoute.entries.filterNot { it.requiresDevice }) { tool ->
                    ToolRowCard(
                        title = tool.title,
                        subtitle = tool.subtitle,
                        icon = tool.icon,
                        enabled = true,
                        onClick = { route = tool }
                    )
                }
            }
        } else {
            ToolDetailScaffold(route = current, onBack = { route = null }) {
                when (current) {
                    ToolRoute.MFKEY32 -> connected?.let { Mfkey32View(it.protocol, repository, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.LF_FUZZER -> connected?.let { LfFuzzerView(it.protocol, repository, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.ISO7816 -> connected?.let {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp)
                        ) {
                            Iso7816Panel(
                                protocol = it.protocol,
                                initialCard = null,
                                initialName = "",
                                repository = repository,
                                onShowMessage = onShowMessage
                            )
                        }
                    } ?: ConnectPrompt()
                    ToolRoute.SNIFFER -> connected?.let { SnifferView(it.protocol, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.T55XX_EDITOR -> connected?.let { T55xxBlockEditorView(it.protocol, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.T55XX_CLEANER -> connected?.let { T55xxPasswordCleanerView(it.protocol, repository, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.GEN4 -> connected?.let { Gen4View(it.protocol, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.VALUE_BLOCKS -> connected?.let { ValueBlockView(it.protocol, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.RAW_CONSOLE -> connected?.let { CommandTerminalView(it.protocol, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.COMPARE -> connected?.let { CompareVerifyView(it.protocol, repository, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.RECON -> connected?.let { ReaderReconView(it.protocol, repository, onShowMessage) }
                        ?: ConnectPrompt()
                    ToolRoute.LF_SCOPE -> connected?.let {
                        val appSettings by repository.settings.collectAsState()
                        LfScopeView(it.protocol, appSettings.hapticsEnabled, onShowMessage)
                    } ?: ConnectPrompt()
                    ToolRoute.APP_SETTINGS -> AppSettingsView(repository)
                    ToolRoute.DEBUG_LOGS -> DebugLogsView(onShowMessage)
                }
            }
        }
    }
}

@Composable
private fun ToolDetailScaffold(
    route: ToolRoute,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 16.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to tools")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(route.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    route.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            content()
        }
    }
}

@Composable
private fun ConnectPrompt() {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.LinkOff, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Text("Connect a Chameleon first", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "Use the Device tab to connect over Bluetooth or USB OTG.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ToolRowCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth().then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (enabled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Surface(
                color = if (enabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.size(42.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = if (enabled) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!enabled) {
                InfoBadge("Connect")
            } else {
                Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ExplainCard(text: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Text(text, modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ScrollBody(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content
    )
}

// ---------------------------------------------------------------- MFKey32

@Composable
private fun Mfkey32View(
    protocol: ChameleonProtocol,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detectionEnabled by remember { mutableStateOf(false) }
    var count by remember { mutableIntStateOf(0) }
    var recoveredKeys by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }

    suspend fun refresh() {
        runCatching {
            detectionEnabled = protocol.isMf1DetectionMode()
            count = protocol.getMf1DetectionCount()
        }
    }

    LaunchedEffect(Unit) { refresh() }

    ScrollBody {
        ExplainCard(
            "Emulate a MIFARE Classic card (tag mode) and let a real reader authenticate to it. The Chameleon logs the reader's nonces; with at least two of them per key, MFKey32 can recover that reader's key without touching the card."
        )

        ElevatedCard(shape = RoundedCornerShape(18.dp)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Detection Logging", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Keep this on while readers scan the emulated card.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = detectionEnabled,
                        onCheckedChange = { en ->
                            scope.launch {
                                runCatching {
                                    protocol.setMf1DetectionStatus(en)
                                    detectionEnabled = en
                                }.onFailure { onShowMessage("Failed: ${it.message}") }
                            }
                        }
                    )
                }
                KeyValueRow("Captured nonces", "$count")
                FilledTonalButton(
                    enabled = !busy,
                    onClick = { scope.launch { refresh() } },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Refresh Count")
                }
            }
        }

        Button(
            enabled = !busy && count > 0,
            onClick = {
                scope.launch {
                    busy = true
                    runCatching {
                        val results = protocol.getMf1DetectionResults(count)
                        val grouped = results.groupBy { Triple(it.uid, it.block, it.keyType) }
                        val found = mutableListOf<Pair<String, String>>()
                        for ((group, items) in grouped) {
                            if (items.size < 2) continue
                            val a = items[0]
                            val b = items[1]
                            val keyLong = NativeRecovery.mfkey32(group.first, a.nt, b.nt, a.nr, a.ar, b.nr, b.ar)
                            if (keyLong != null) {
                                val keyHex = ByteUtils.bytesToHex(ByteUtils.u48ToBytes(keyLong))
                                val kt = if (group.third == 0x60) "A" else "B"
                                val sector = MifareClassicHelper.sectorOfBlock(group.second)
                                found.add("UID %08X • Sec $sector Key $kt".format(group.first) to keyHex)
                            }
                        }
                        recoveredKeys = found
                        if (found.isEmpty()) onShowMessage("Need at least 2 reader auth attempts per key")
                    }.onFailure { onShowMessage("Failed: ${it.message}") }
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text(if (busy) "Recovering..." else "Recover Keys from Log")
        }

        recoveredKeys.forEach { (desc, keyHex) ->
            Card(
                modifier = Modifier.fillMaxWidth().clickable {
                    copyToClipboard(context, "MFKey32 Key", keyHex)
                    onShowMessage("Copied $keyHex")
                },
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(keyHex, style = MonoStyle, fontWeight = FontWeight.Bold)
                    }
                    Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(18.dp))
                }
            }
        }

        if (recoveredKeys.isNotEmpty()) {
            FilledTonalButton(
                onClick = {
                    val keys = recoveredKeys.map { ByteUtils.hexToBytes(it.second) }.distinctBy { ByteUtils.bytesToHex(it) }
                    repository.upsertDictionary(KeyDictionary(name = "MFKey32 Recovered", keys = keys))
                    onShowMessage("Saved ${keys.size} key(s) to Dictionaries")
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Save Recovered Keys as Dictionary") }
        }
    }
}

// ---------------------------------------------------------------- Sniffer

@Composable
private fun SnifferView(protocol: ChameleonProtocol, onShowMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    ScrollBody {
        ExplainCard(
            "Sniffing listens to the RF field. Put the Chameleon next to the reader/tag pair and capture. LF works at 125 kHz, HF at 13.56 MHz. Captured bytes are shown as hex and can be copied."
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        output = runCatching {
                            val data = protocol.lfSniff(3000)
                            if (data.isEmpty()) "No LF traffic captured" else "LF (${data.size}B):\n${ByteUtils.bytesToHex(data, spaced = true)}"
                        }.getOrElse { "Error: ${it.message}" }
                        busy = false
                    }
                },
                modifier = Modifier.weight(1f)
            ) { Text("LF Sniff (3s)") }

            Button(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        output = runCatching {
                            val data = protocol.hf14aSniff(5000)
                            if (data.isEmpty()) "No HF 14A traffic captured" else "HF (${data.size}B):\n${ByteUtils.bytesToHex(data, spaced = true)}"
                        }.getOrElse { "Error: ${it.message}" }
                        busy = false
                    }
                },
                modifier = Modifier.weight(1f)
            ) { Text("HF Sniff (5s)") }
        }

        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        if (output.isNotBlank()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Text(output, style = MonoStyle, modifier = Modifier.padding(12.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        copyToClipboard(context, "Sniff output", output)
                        onShowMessage("Copied")
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Copy") }
                OutlinedButton(onClick = { output = "" }, modifier = Modifier.weight(1f)) { Text("Clear") }
            }
        }
    }
}

// ---------------------------------------------------------------- T55xx editor

@Composable
private fun T55xxBlockEditorView(protocol: ChameleonProtocol, onShowMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableIntStateOf(0) }
    var block by remember { mutableIntStateOf(0) }
    var wordHex by remember { mutableStateOf("00088040") }
    var usePwd by remember { mutableStateOf(false) }
    var pwdHex by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val validWord = ByteUtils.isValidHex(wordHex) && wordHex.replace(" ", "").length == 8

    ScrollBody {
        ExplainCard(
            "Writes a single 32-bit block to a T55xx (T5577) chip. Block 0 holds the configuration word, blocks 1-2 usually hold the ID. Leave the password off for blank/unlocked tags."
        )

        ElevatedCard(shape = RoundedCornerShape(18.dp)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    listOf(0, 1).forEachIndexed { idx, p ->
                        SegmentedButton(
                            selected = page == p,
                            onClick = { page = p; block = 0 },
                            shape = SegmentedButtonDefaults.itemShape(idx, 2)
                        ) { Text("Page $p") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    val maxBlocks = if (page == 0) 8 else 4
                    for (b in 0 until maxBlocks) {
                        FilterChip(
                            selected = block == b,
                            onClick = { block = b },
                            label = { Text("$b") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                OutlinedTextField(
                    value = wordHex,
                    onValueChange = { wordHex = it.uppercase() },
                    label = { Text("Block data (4 bytes hex)") },
                    textStyle = MonoStyle,
                    isError = !validWord,
                    supportingText = { if (!validWord) Text("Enter exactly 8 hex characters") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Tag is password protected", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Off by default for blank tags.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = usePwd, onCheckedChange = { usePwd = it })
                }
                if (usePwd) {
                    OutlinedTextField(
                        value = pwdHex,
                        onValueChange = { pwdHex = it.uppercase() },
                        label = { Text("Password (4 bytes hex)") },
                        textStyle = MonoStyle,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                }
                Button(
                    enabled = !busy && validWord && (!usePwd || pwdHex.replace(" ", "").length == 8),
                    onClick = {
                        scope.launch {
                            busy = true
                            message = runCatching {
                                if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                                protocol.writeT55xxBlock(
                                    block = block,
                                    word = ByteUtils.hexToBytes(wordHex),
                                    password = if (usePwd) ByteUtils.hexToBytes(pwdHex) else null,
                                    page1 = page == 1
                                )
                                "Block $block (Page $page) written. Verify by reading the tag."
                            }.getOrElse { "Error: ${it.message}" }
                            busy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("Write Block")
                }
                if (message.isNotBlank()) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message.startsWith("Error")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- T55xx cleaner

@Composable
private fun T55xxPasswordCleanerView(
    protocol: ChameleonProtocol,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val dicts by repository.dictionaries.collectAsState()
    val t55Dicts = remember(dicts) { dicts.filter { it.keyLengthHex == 8 } }
    var selectedDictId by remember(t55Dicts) { mutableStateOf(t55Dicts.firstOrNull()?.id) }
    var newKey by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf<Float?>(null) }
    var busy by remember { mutableStateOf(false) }

    ScrollBody {
        ExplainCard(
            "Tries every password from a dictionary against the tag, then writes a new password. Leave the new password blank to remove password protection."
        )

        if (t55Dicts.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(
                    "No 4-byte T55xx password dictionaries found. Download 'Proxmark3 T55xx Passwords' in Cards → Dictionaries.",
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        } else {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newKey,
                        onValueChange = { newKey = it.uppercase() },
                        label = { Text("New password (8 hex, blank = none)") },
                        textStyle = MonoStyle,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    t55Dicts.forEach { d ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { selectedDictId = d.id },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selectedDictId == d.id, onClick = { selectedDictId = d.id })
                            Text("${d.name} (${d.keys.size} passwords)", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                    if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)

                    Button(
                        enabled = !busy && selectedDictId != null,
                        onClick = {
                            val dict = t55Dicts.firstOrNull { it.id == selectedDictId } ?: return@Button
                            scope.launch {
                                busy = true
                                val probeUid = ByteUtils.hexToBytes("DEADBEEFFF")
                                val newKeyBytes = if (newKey.isBlank()) ByteArray(4) else ByteUtils.hexToBytes(newKey)
                                var found: String? = null
                                for ((idx, pwd) in dict.keys.withIndex()) {
                                    progress = (idx + 1).toFloat() / dict.keys.size
                                    status = "Trying ${ByteUtils.bytesToHex(pwd)} (${idx + 1}/${dict.keys.size})..."
                                    runCatching {
                                        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                                        protocol.writeLfToT55xx(TagType.EM410X, probeUid, newKeyBytes, listOf(pwd))
                                        val read = protocol.readEm410x()
                                        if (read != null && read.second.contentEquals(probeUid)) {
                                            found = ByteUtils.bytesToHex(pwd, spaced = true)
                                        }
                                    }
                                    if (found != null) break
                                }
                                status = if (found != null) "Password cracked & reset! Old password: $found"
                                else "No password matched in dictionary."
                                progress = null
                                busy = false
                                onShowMessage(status)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (busy) "Testing..." else "Start Cleaning")
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Gen4

@Composable
private fun Gen4View(protocol: ChameleonProtocol, onShowMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var pwdHex by remember { mutableStateOf("00000000") }
    var config by remember { mutableStateOf<Gen4Config?>(null) }
    var version by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    ScrollBody {
        ExplainCard(
            "Reads the configuration of a MIFARE Classic Gen4 (Magic) card, including its version, UID length and shadow mode. Default password is usually 00000000."
        )
        OutlinedTextField(
            value = pwdHex,
            onValueChange = { pwdHex = it.uppercase() },
            label = { Text("Gen4 password (4 bytes hex)") },
            textStyle = MonoStyle,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Button(
            enabled = !busy,
            onClick = {
                scope.launch {
                    busy = true
                    error = ""
                    runCatching {
                        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                        val client = Gen4Client(protocol, ByteUtils.hexToBytes(pwdHex))
                        config = client.readConfiguration()
                        version = ByteUtils.bytesToHex(client.readVersion(), spaced = true)
                    }.onFailure { error = it.message ?: "Read failed" }
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text("Read Gen4 Configuration")
        }

        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)

        config?.let { c ->
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    KeyValueRow("Version", version, mono = true)
                    KeyValueRow("Protocol", "${c.protocol}")
                    KeyValueRow("UID length", "${c.uidLength} bytes")
                    KeyValueRow("SAK / ATQA", "%02X / %s".format(c.sak, ByteUtils.bytesToHex(c.atqa, spaced = true)), mono = true)
                    KeyValueRow("Shadow mode", "${c.shadowMode}")
                    KeyValueRow("Max block", "${c.maxBlock}")
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Value blocks

@Composable
private fun ValueBlockView(protocol: ChameleonProtocol, onShowMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var blockStr by remember { mutableStateOf("1") }
    var keyHex by remember { mutableStateOf("FFFFFFFFFFFF") }
    var keyTypeB by remember { mutableStateOf(false) }
    var amountStr by remember { mutableStateOf("1") }
    var op by remember { mutableStateOf(ValueBlockOperator.INCREMENT) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    ScrollBody {
        ExplainCard(
            "Value blocks store a signed counter (e.g. stored credit). An increment/decrement writes a new value and transfers it back into the same block. Use the key that can write that sector."
        )

        OutlinedTextField(
            value = blockStr,
            onValueChange = { blockStr = it.filter(Char::isDigit) },
            label = { Text("Block number") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = keyHex,
                onValueChange = { keyHex = it.uppercase() },
                label = { Text("6-byte key (hex)") },
                textStyle = MonoStyle,
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            FilterChip(
                selected = keyTypeB,
                onClick = { keyTypeB = !keyTypeB },
                label = { Text(if (keyTypeB) "Key B" else "Key A") }
            )
        }
        OutlinedTextField(
            value = amountStr,
            onValueChange = { amountStr = it.filter { ch -> ch.isDigit() || ch == '-' } },
            label = { Text("Value / amount") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            ValueBlockOperator.entries.forEachIndexed { idx, o ->
                SegmentedButton(
                    selected = op == o,
                    onClick = { op = o },
                    shape = SegmentedButtonDefaults.itemShape(idx, ValueBlockOperator.entries.size)
                ) { Text(o.label) }
            }
        }
        Button(
            enabled = !busy && ByteUtils.isValidHex(keyHex) && keyHex.replace(" ", "").length == 12,
            onClick = {
                scope.launch {
                    busy = true
                    status = runCatching {
                        if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                        val b = blockStr.toIntOrNull() ?: error("Invalid block")
                        val v = amountStr.toIntOrNull() ?: error("Invalid value")
                        val k = ByteUtils.hexToBytes(keyHex)
                        val kt = if (keyTypeB) 0x61 else 0x60
                        protocol.manipulateValueBlock(b, kt, k, op, v, b, kt, k)
                        "${op.label} applied to block $b."
                    }.getOrElse { "Error: ${it.message}" }
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text("Execute")
        }
        if (status.isNotBlank()) {
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = if (status.startsWith("Error")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

// ---------------------------------------------------------------- Raw console

private data class RawPreset(val label: String, val commandId: Int, val payloadHex: String)

private val rawCommandPresets = listOf(
    RawPreset("Get firmware version", 1000, ""),
    RawPreset("Get device mode", 1002, ""),
    RawPreset("Get active slot", 1018, ""),
    RawPreset("Get slot info", 1019, ""),
    RawPreset("Get device settings", 1034, ""),
    RawPreset("Get capabilities", 1035, ""),
    RawPreset("Get battery", 1025, ""),
    RawPreset("Scan HF tag", 2000, ""),
    RawPreset("Scan EM410X", 3000, "")
)

private data class HfPreset(val label: String, val payloadHex: String)

private val hfRawPresets = listOf(
    HfPreset("ISO14443-A REQA (26)", "26"),
    HfPreset("HLTA (50 00)", "50 00"),
    HfPreset("Ultralight GET_VERSION (60)", "60"),
    HfPreset("Ultralight READ page 0 (30 00)", "30 00"),
    HfPreset("NTAG READ page 4 (30 04)", "30 04")
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RawConsoleView(protocol: ChameleonProtocol, onShowMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rawHfMode by remember { mutableStateOf(true) }
    var cmdIdStr by remember { mutableStateOf("1000") }
    var payloadHex by remember { mutableStateOf("28") }
    var logs by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var presetExpanded by remember { mutableStateOf(false) }

    ScrollBody {
        ExplainCard(
            "Advanced: send raw frames. 'ISO14443-A RAW' sends bytes to the tag in the field. 'Device command' sends a Chameleon command ID with a hex payload. Pick a preset to see an example."
        )

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(selected = rawHfMode, onClick = { rawHfMode = true }, shape = SegmentedButtonDefaults.itemShape(0, 2)) {
                Text("ISO14443-A RAW")
            }
            SegmentedButton(selected = !rawHfMode, onClick = { rawHfMode = false }, shape = SegmentedButtonDefaults.itemShape(1, 2)) {
                Text("Device command")
            }
        }

        ExposedDropdownMenuBox(expanded = presetExpanded, onExpandedChange = { presetExpanded = it }) {
            OutlinedTextField(
                value = "Presets",
                onValueChange = {},
                readOnly = true,
                label = { Text("Load a preset") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = presetExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
            )
            ExposedDropdownMenu(expanded = presetExpanded, onDismissRequest = { presetExpanded = false }) {
                if (rawHfMode) {
                    hfRawPresets.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.label) },
                            onClick = {
                                presetExpanded = false
                                payloadHex = preset.payloadHex
                            }
                        )
                    }
                } else {
                    rawCommandPresets.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.label) },
                            onClick = {
                                presetExpanded = false
                                cmdIdStr = preset.commandId.toString()
                                payloadHex = preset.payloadHex
                            }
                        )
                    }
                }
            }
        }

        if (!rawHfMode) {
            OutlinedTextField(
                value = cmdIdStr,
                onValueChange = { cmdIdStr = it.filter(Char::isDigit) },
                label = { Text("Command ID (e.g. 1000)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
        }
        OutlinedTextField(
            value = payloadHex,
            onValueChange = { payloadHex = it.uppercase() },
            label = { Text("Hex payload") },
            textStyle = MonoStyle,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Button(
            enabled = !busy,
            onClick = {
                scope.launch {
                    busy = true
                    val line = runCatching {
                        val bytes = if (payloadHex.isBlank()) ByteArray(0) else ByteUtils.hexToBytes(payloadHex)
                        if (rawHfMode) {
                            if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                            val resp = protocol.send14ARaw(bytes)
                            "TX ${ByteUtils.bytesToHex(bytes, true)}\nRX ${ByteUtils.bytesToHex(resp, true)}"
                        } else {
                            val cmd = cmdIdStr.toInt()
                            val resp = protocol.sendRawCommand(cmd, bytes)
                            "CMD $cmd → status=0x${resp?.status?.toString(16)} data=${ByteUtils.bytesToHex(resp?.data ?: ByteArray(0), true)}"
                        }
                    }.getOrElse { "ERR: ${it.message}" }
                    logs = listOf(line) + logs
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            Text("Send")
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Log", modifier = Modifier.weight(1f))
            TextButton(onClick = {
                copyToClipboard(context, "Raw console", logs.joinToString("\n\n"))
                onShowMessage("Copied")
            }) { Text("Copy") }
            TextButton(onClick = { logs = emptyList() }) { Text("Clear") }
        }
        logs.forEach { item ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Text(item, style = MonoStyle, modifier = Modifier.fillMaxWidth().padding(10.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- App settings & logs

@Composable
private fun AppSettingsView(repository: AppRepository) {
    val context = LocalContext.current
    val settings by repository.settings.collectAsState()
    val serviceRunning by EmulationLogService.running.collectAsState()

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            EmulationLogService.start(context)
            repository.updateSettings { it.copy(backgroundLogging = true) }
        }
    }

    fun setBackgroundEnabled(enabled: Boolean) {
        if (!enabled) {
            EmulationLogService.stop(context)
            repository.updateSettings { it.copy(backgroundLogging = false) }
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            EmulationLogService.start(context)
            repository.updateSettings { it.copy(backgroundLogging = true) }
        }
    }

    ScrollBody {
        SectionTitle("Theme")
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            ThemePreference.entries.forEachIndexed { idx, pref ->
                SegmentedButton(
                    selected = settings.theme == pref,
                    onClick = { repository.updateSettings { it.copy(theme = pref) } },
                    shape = SegmentedButtonDefaults.itemShape(idx, ThemePreference.entries.size)
                ) { Text(pref.label) }
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Material You Dynamic Colors", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Use wallpaper-based colors on Android 12+.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.dynamicColor,
                    onCheckedChange = { v -> repository.updateSettings { it.copy(dynamicColor = v) } }
                )
            }
        }
        SectionTitle("Connection")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-scan on launch", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Search for nearby Chameleon devices when the app opens.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.autoScan,
                onCheckedChange = { v -> repository.updateSettings { it.copy(autoScan = v) } }
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-connect first device", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Connect automatically when exactly one device is found.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.autoConnect,
                onCheckedChange = { v -> repository.updateSettings { it.copy(autoConnect = v) } }
            )
        }

        SectionTitle("Feedback & background")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Vibration feedback", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Vibrate when a tag is detected, a key is found, or a read/write finishes.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.hapticsEnabled,
                onCheckedChange = { v -> repository.updateSettings { it.copy(hapticsEnabled = v) } }
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Background emulation logging", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Keep the Chameleon connected with a notification and log reader auth attempts.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = serviceRunning,
                onCheckedChange = { setBackgroundEnabled(it) }
            )
        }
    }
}

@Composable
private fun DebugLogsView(onShowMessage: (String) -> Unit) {
    val context = LocalContext.current
    val logs by AppLogger.logs.collectAsState()

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("${logs.size} entries", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val text = logs.joinToString("\n") { "${it.timestamp} ${it.level}/${it.tag}: ${it.message}" }
                copyToClipboard(context, "CUGUI+ Logs", text)
                onShowMessage("Logs copied")
            }) { Text("Copy") }
            TextButton(onClick = { AppLogger.clear() }) { Text("Clear") }
        }
        LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(logs.asReversed()) { e ->
                Text(
                    "${e.timestamp} [${e.level}/${e.tag}] ${e.message}",
                    style = MonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = when (e.level) {
                        "E" -> MaterialTheme.colorScheme.error
                        "W" -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}
