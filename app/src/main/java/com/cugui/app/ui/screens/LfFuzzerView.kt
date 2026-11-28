package com.cugui.app.ui.screens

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
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Built-in starter list of common 125 kHz EM4100 codes (5 bytes each). */
object LfFuzzCodes {
    val defaults: List<ByteArray> by lazy { build() }

    private fun build(): List<ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()

        fun add(bytes: ByteArray) {
            map[ByteUtils.bytesToHex(bytes)] = bytes
        }

        fun add(vararg values: Int) {
            add(ByteArray(values.size) { values[it].toByte() })
        }

        // 1) Factory / default / widely used repeated patterns.
        listOf(
            intArrayOf(0xFF, 0xFF, 0xFF, 0xFF, 0xFF),
            intArrayOf(0x00, 0x00, 0x00, 0x00, 0x00),
            intArrayOf(0x11, 0x11, 0x11, 0x11, 0x11),
            intArrayOf(0x22, 0x22, 0x22, 0x22, 0x22),
            intArrayOf(0x33, 0x33, 0x33, 0x33, 0x33),
            intArrayOf(0x44, 0x44, 0x44, 0x44, 0x44),
            intArrayOf(0x55, 0x55, 0x55, 0x55, 0x55),
            intArrayOf(0x66, 0x66, 0x66, 0x66, 0x66),
            intArrayOf(0x77, 0x77, 0x77, 0x77, 0x77),
            intArrayOf(0x88, 0x88, 0x88, 0x88, 0x88),
            intArrayOf(0x99, 0x99, 0x99, 0x99, 0x99),
            intArrayOf(0xAA, 0xAA, 0xAA, 0xAA, 0xAA),
            intArrayOf(0xBB, 0xBB, 0xBB, 0xBB, 0xBB),
            intArrayOf(0xCC, 0xCC, 0xCC, 0xCC, 0xCC),
            intArrayOf(0xDD, 0xDD, 0xDD, 0xDD, 0xDD),
            intArrayOf(0xEE, 0xEE, 0xEE, 0xEE, 0xEE),
            intArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A),
            intArrayOf(0x9A, 0x78, 0x56, 0x34, 0x12),
            intArrayOf(0x01, 0x23, 0x45, 0x67, 0x89),
            intArrayOf(0xDE, 0xAD, 0xBE, 0xEF, 0x00),
            intArrayOf(0xCA, 0xFE, 0xBA, 0xBE, 0x00),
            intArrayOf(0x01, 0x02, 0x03, 0x04, 0x05),
            intArrayOf(0x0A, 0x0B, 0x0C, 0x0D, 0x0E),
            intArrayOf(0x55, 0xAA, 0x55, 0xAA, 0x55),
            intArrayOf(0xAA, 0x55, 0xAA, 0x55, 0xAA),
            intArrayOf(0x00, 0x00, 0x00, 0x00, 0x01),
            intArrayOf(0x00, 0x00, 0x00, 0x00, 0x02),
            intArrayOf(0x00, 0x00, 0x00, 0x01, 0x00)
        ).forEach { add(*it) }

        // 2) Repeated-byte sweep: 00 00 00 00 00 .. FF FF FF FF FF (256 codes).
        for (v in 0..0xFF) add(v, v, v, v, v)

        // 3) Low counter codes 00 00 00 0X YY (typical badge defaults).
        for (n in 0..0x3FF) {
            if (map.size >= 500) break
            add(0, 0, (n shr 16) and 0xFF, (n shr 8) and 0xFF, n and 0xFF)
        }

        // 4) Fill up to 500 with simple sequential patterns.
        var i = 0
        while (map.size < 500 && i < 0xFFFF) {
            add(0, (i shr 16) and 0xFF, (i shr 8) and 0xFF, i and 0xFF, (i xor 0x5A) and 0xFF)
            i++
        }

        return map.values.take(500)
    }
}

/** Hardware Slot 1 (zero-based index 0) is used by the fuzzer. */
private const val FUZZ_SLOT = 0

private data class SlotBackup(
    val slot: Int,
    val originalType: TagType,
    val lfEnabled: Boolean,
    val originalEm410xId: ByteArray?,
    val originalActiveSlot: Int
)

private object LfFuzzerSlotBackupStore {
    @Volatile var backup: SlotBackup? = null
    @Volatile var restoring: Boolean = false
}

private data class FuzzLogEntry(
    val time: String,
    val position: Int,
    val hex: String,
    val note: String? = null
)

@Composable
fun LfFuzzerView(
    protocol: ChameleonProtocol,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current

    var codes by remember { mutableStateOf(LfFuzzCodes.defaults) }
    var sourceLabel by remember { mutableStateOf("Built-in list (${LfFuzzCodes.defaults.size} codes)") }
    var index by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var intervalMs by remember { mutableLongStateOf(1500L) }
    var stepBackCount by remember { mutableIntStateOf(3) }
    var log by remember { mutableStateOf<List<FuzzLogEntry>>(emptyList()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var slot by remember { mutableIntStateOf(0) }
    var preparing by remember { mutableStateOf(true) }
    var currentHex by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }
    var backup by remember { mutableStateOf<SlotBackup?>(null) }
    // Not tied to composition: the restore must survive the screen leaving.
    val restoreScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    fun addLog(position: Int, hex: String, note: String? = null) {
        val entry = FuzzLogEntry(
            time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()),
            position = position,
            hex = hex,
            note = note
        )
        log = (listOf(entry) + log).take(200)
    }

    suspend fun prepareSlot() {
        // Wait for an in-flight restore from a previous exit to finish.
        while (LfFuzzerSlotBackupStore.restoring) delay(20)
        // If the tool was recreated (screen change, reconnect) before a restore ran,
        // keep the original backup instead of capturing the already-fuzzed slot.
        LfFuzzerSlotBackupStore.backup?.let { pending ->
            backup = pending
            slot = FUZZ_SLOT
            if (protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(false)
            protocol.setSlotType(FUZZ_SLOT, TagType.EM410X)
            protocol.enableSlot(FUZZ_SLOT, TagFrequency.LF, true)
            protocol.activateSlot(FUZZ_SLOT)
            return
        }

        val originalActive = runCatching { protocol.getActiveSlot() }.getOrDefault(FUZZ_SLOT)
        val slots = runCatching { protocol.getAllSlots() }.getOrNull()
        val target = slots?.getOrNull(FUZZ_SLOT)
        val originalType = target?.lfType ?: TagType.UNKNOWN
        val originalEnabled = target?.lfEnabled ?: false

        if (protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(false)
        // Activate Slot 1 so the emulator-ID read targets it, not the previous active slot.
        runCatching { protocol.activateSlot(FUZZ_SLOT) }
        val originalId = if (originalType.isEm410x) {
            runCatching { protocol.getLfEmulatorId(originalType) }.getOrNull()
        } else null
        backup = SlotBackup(
            slot = FUZZ_SLOT,
            originalType = originalType,
            lfEnabled = originalEnabled,
            originalEm410xId = originalId,
            originalActiveSlot = originalActive
        )
        LfFuzzerSlotBackupStore.backup = backup

        slot = FUZZ_SLOT
        protocol.setSlotType(FUZZ_SLOT, TagType.EM410X)
        protocol.enableSlot(FUZZ_SLOT, TagFrequency.LF, true)
        protocol.activateSlot(FUZZ_SLOT)
    }

    suspend fun restoreSlot(b: SlotBackup) {
        val ok = runCatching {
            if (protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(false)
            protocol.activateSlot(b.slot)
            if (b.originalType == TagType.UNKNOWN) {
                runCatching { protocol.deleteSlotInfo(b.slot, TagFrequency.LF) }
                runCatching { protocol.enableSlot(b.slot, TagFrequency.LF, false) }
            } else {
                runCatching { protocol.setSlotType(b.slot, b.originalType) }
                b.originalEm410xId?.takeIf { it.isNotEmpty() }?.let { id ->
                    runCatching { protocol.setLfEmulatorId(b.originalType, id) }
                }
                runCatching { protocol.enableSlot(b.slot, TagFrequency.LF, b.lfEnabled) }
            }
            protocol.activateSlot(b.originalActiveSlot)
        }.isSuccess
        if (ok) LfFuzzerSlotBackupStore.backup = null
    }

    suspend fun emulate(position: Int) {
        val code = codes.getOrNull(position) ?: return
        currentHex = ByteUtils.bytesToHex(code, spaced = true)
        if (protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(false)
        protocol.setLfEmulatorId(TagType.EM410X, code)
    }

    LaunchedEffect(Unit) {
        preparing = true
        errorText = null
        runCatching { prepareSlot() }.onFailure {
            errorText = "Could not prepare LF emulation: ${it.message}"
        }
        preparing = false
    }

    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            // Leaving the tool restores Slot 1 (type, enabled state and previous key).
            backup?.let { b ->
                LfFuzzerSlotBackupStore.restoring = true
                restoreScope.launch {
                    try {
                        restoreSlot(b)
                    } finally {
                        LfFuzzerSlotBackupStore.restoring = false
                    }
                }
            }
        }
    }

    fun startFuzz(from: Int) {
        if (running) return
        job?.cancel()
        job = scope.launch {
            running = true
            errorText = null
            try {
                if (codes.isEmpty()) {
                    errorText = "No codes loaded."
                    running = false
                    return@launch
                }
                if (from == 0) log = emptyList()
                var i = from.coerceIn(0, codes.size - 1)
                while (isActive && i < codes.size) {
                    index = i
                    addLog(i, ByteUtils.bytesToHex(codes[i], spaced = true))
                    runCatching { emulate(i) }.onFailure { err ->
                        errorText = "Emulation failed at #${i + 1}: ${err.message}"
                    }
                    delay(intervalMs.coerceAtLeast(200L))
                    i++
                }
                index = (codes.size - 1).coerceAtLeast(0)
            } finally {
                running = false
            }
        }
    }

    fun stopFuzz() {
        job?.cancel()
        job = null
        running = false
    }

    fun stepBack() {
        stopFuzz()
        val target = (index - stepBackCount).coerceAtLeast(0)
        index = target
        scope.launch {
            runCatching { emulate(target) }
                .onSuccess { addLog(target, ByteUtils.bytesToHex(codes[target], spaced = true), note = "Stepped back") }
                .onFailure { errorText = "Emulation failed: ${it.message}" }
        }
    }

    fun retestCurrent() {
        stopFuzz()
        if (codes.isEmpty()) return
        scope.launch {
            runCatching { emulate(index) }
                .onSuccess { addLog(index, ByteUtils.bytesToHex(codes[index], spaced = true), note = "Manual retest") }
                .onFailure { errorText = "Emulation failed: ${it.message}" }
        }
    }

    val filePicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                ?: error("Could not read file")
            val parsed = parseLfCodeList(text)
            if (parsed.isEmpty()) error("No valid LF codes found in file")
            codes = parsed
            sourceLabel = "Imported file (${parsed.size} codes)"
            index = 0
            log = emptyList()
            onShowMessage("Loaded ${parsed.size} codes from file")
        }.onFailure {
            errorText = "Import failed: ${it.message}"
        }
    }

    val progress = if (codes.isEmpty()) 0f else (index + 1).toFloat() / codes.size
    val remainingMs = ((codes.size - index - 1).coerceAtLeast(0)) * intervalMs
    val etaText = formatEta(remainingMs)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "The fuzzer emulates LF (125 kHz) codes one by one with the Chameleon. It uses hardware Slot 1 and temporarily overwrites that slot's type, enabled state and emulated key. Slot 1 is restored automatically when you leave this tool. Hold the Chameleon against the reader; when the lock/reader beeps, stop and save that code.",
                    style = MaterialTheme.typography.bodySmall
                )
                backup?.let { b ->
                    Text(
                        "Slot 1 backup: " + if (b.originalType == TagType.UNKNOWN) {
                            "empty slot"
                        } else {
                            b.originalType.displayName +
                                (b.originalEm410xId?.takeIf { it.isNotEmpty() }?.let { " • key ${ByteUtils.bytesToHex(it, spaced = true)}" } ?: "")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (preparing) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("Preparing emulator slot ${slot + 1}...", style = MaterialTheme.typography.bodySmall)
            }
        }
        errorText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        ElevatedCard(shape = RoundedCornerShape(20.dp)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    InfoBadge(sourceLabel)
                    InfoBadge("Slot ${slot + 1}")
                    if (running) InfoBadge("Running", containerColor = MaterialTheme.colorScheme.primaryContainer)
                }

                Text(
                    "Code ${(index + 1).coerceAtMost(codes.size)} of ${codes.size}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    if (currentHex.isBlank()) "—" else currentHex,
                    style = MonoStyle.copy(fontWeight = FontWeight.Bold, fontSize = MaterialTheme.typography.titleMedium.fontSize),
                    color = MaterialTheme.colorScheme.primary
                )
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${(progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("ETA ${etaText}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !running && !preparing,
                        onClick = { startFuzz(if (index >= codes.size - 1) 0 else index) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (index == 0) "Start Fuzzing" else "Continue", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        enabled = running,
                        onClick = { stopFuzz() },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Stop")
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        enabled = !running && codes.isNotEmpty(),
                        onClick = { stepBack() },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.Replay, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Back $stepBackCount", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        enabled = !running && codes.isNotEmpty(),
                        onClick = { retestCurrent() },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Retest", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }

                Button(
                    enabled = codes.isNotEmpty(),
                    onClick = {
                        saveName = currentHex.ifBlank { ByteUtils.bytesToHex(codes.getOrElse(index) { codes[0] }, spaced = true) }
                        showSaveDialog = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.BookmarkAdd, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Save This Working Code")
                }
            }
        }

        ElevatedCard(shape = RoundedCornerShape(20.dp)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionTitle("Timing & Steps")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Interval between codes", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text("${(intervalMs / 1000.0).let { if (it == it.toLong().toDouble()) it.toLong().toString() else "%.1f".format(it) }}s", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = intervalMs.toFloat(),
                    onValueChange = { intervalMs = it.toLong() },
                    valueRange = 500f..5000f,
                    steps = 8,
                    enabled = !running
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Step back amount", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text("$stepBackCount", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = stepBackCount.toFloat(),
                    onValueChange = { stepBackCount = it.toInt().coerceIn(1, 10) },
                    valueRange = 1f..10f,
                    steps = 8,
                    enabled = !running
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        enabled = !running,
                        onClick = { filePicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Load Codes", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        enabled = !running,
                        onClick = {
                            codes = LfFuzzCodes.defaults
                            sourceLabel = "Built-in list (${LfFuzzCodes.defaults.size} codes)"
                            index = 0
                            log = emptyList()
                            currentHex = ""
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Restore, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Defaults", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        ElevatedCard(shape = RoundedCornerShape(20.dp)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("Log (${log.size})")
                if (log.isEmpty()) {
                    Text("No codes emulated yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    log.forEach { entry ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(entry.time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                "#${entry.position + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(entry.hex, style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize))
                            if (entry.note != null) {
                                InfoBadge(entry.note)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Save LF Code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Saves the code as an EM410X card so you can load it to a slot or write it to a T55xx tag.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = saveName,
                        onValueChange = { saveName = it },
                        label = { Text("Card Name") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val code = codes.getOrNull(index) ?: codes.firstOrNull()
                    if (code != null) {
                        val uidHex = ByteUtils.bytesToHex(code, spaced = true)
                        repository.upsertCard(
                            CardSave(
                                uid = uidHex,
                                name = saveName.ifBlank { uidHex },
                                tag = TagType.EM410X
                            )
                        )
                        onShowMessage("Saved working code to Cards")
                    }
                    showSaveDialog = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSaveDialog = false }) { Text("Cancel") } }
        )
    }
}

private fun formatEta(ms: Long): String {
    if (ms <= 0) return "0s"
    val totalSeconds = (ms / 1000).toInt()
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return if (minutes > 0) "${minutes}m ${seconds}s" else "${seconds}s"
}

/** Parses codes from text files: one per line, hex separated by spaces/colons/dashes. */
fun parseLfCodeList(text: String): List<ByteArray> {
    val out = LinkedHashMap<String, ByteArray>()
    for (rawLine in text.lines()) {
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty()) continue
        val tokens = line.split(Regex("[^0-9A-Fa-f]+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) continue
        // Accept "FF FF FF FF FF" and "FFFFFFFFFF" style lines.
        val bytes = if (tokens.size == 1 && tokens[0].length == 10) {
            ByteUtils.hexToBytes(tokens[0])
        } else if (tokens.all { it.length <= 2 }) {
            runCatching { ByteArray(tokens.size) { tokens[it].toInt(16).toByte() } }.getOrNull()
        } else {
            null
        } ?: continue
        if (bytes.size != 5) continue
        out[ByteUtils.bytesToHex(bytes)] = bytes
    }
    return out.values.toList()
}
