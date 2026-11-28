package com.cugui.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.core.content.ContextCompat
import com.cugui.app.core.logging.EmulationLogService
import com.cugui.app.core.model.KeyDictionary
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.recon.DetectionCollector
import com.cugui.app.core.recovery.NativeRecovery
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.util.Haptics
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.KeyValueRow
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun ReaderReconView(
    protocol: ChameleonProtocol,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val events by repository.readerEvents.collectAsState()
    val settings by repository.settings.collectAsState()
    val serviceRunning by EmulationLogService.running.collectAsState()

    var detectionEnabled by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var recoveredKeys by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            EmulationLogService.start(context)
            repository.updateSettings { it.copy(backgroundLogging = true) }
        } else {
            onShowMessage("Notification permission is required for background logging")
        }
    }

    LaunchedEffect(Unit) {
        runCatching { detectionEnabled = protocol.isMf1DetectionMode() }
    }

    // On-screen live polling while this screen is visible.
    LaunchedEffect(detectionEnabled) {
        while (isActive && detectionEnabled) {
            runCatching { DetectionCollector.poll(protocol, repository) }
            delay(2000L)
        }
    }

    fun setDetection(enabled: Boolean) {
        scope.launch {
            busy = true
            runCatching {
                if (!enabled || !protocol.isReaderDeviceMode()) {
                    protocol.setMf1DetectionStatus(enabled)
                } else {
                    protocol.setReaderDeviceMode(false)
                    protocol.setMf1DetectionStatus(enabled)
                }
                detectionEnabled = enabled
                status = if (enabled) "Detection logging enabled" else "Detection logging disabled"
            }.onFailure { onShowMessage("Failed: ${it.message}") }
            busy = false
        }
    }

    fun enableBackground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            EmulationLogService.start(context)
            repository.updateSettings { it.copy(backgroundLogging = true) }
        }
    }

    fun disableBackground() {
        EmulationLogService.stop(context)
        repository.updateSettings { it.copy(backgroundLogging = false) }
    }

    fun recoverKeys() {
        if (events.isEmpty()) {
            onShowMessage("No reader events logged yet")
            return
        }
        scope.launch {
            busy = true
            status = "Recovering keys from ${events.size} events..."
            try {
                val grouped = events.groupBy { Triple(it.uid, it.block, it.keyType) }
                val found = mutableListOf<Pair<String, String>>()
                for ((group, items) in grouped) {
                    if (items.size < 2) continue
                    val a = items[0]
                    val b = items[1]
                    val key = NativeRecovery.mfkey32(group.first, a.nt, b.nt, a.nr, a.ar, b.nr, b.ar)
                    if (key != null) {
                        val keyHex = ByteUtils.bytesToHex(ByteUtils.u48ToBytes(key))
                        val kt = if (group.third == 0x61) "B" else "A"
                        val sector = if (group.second < 128) group.second / 4 else 32 + (group.second - 128) / 16
                        found.add("UID %08X • Sector $sector Key $kt".format(group.first) to keyHex)
                    }
                }
                recoveredKeys = found
                status = if (found.isEmpty()) {
                    "No key could be recovered (need 2 different reader attempts per key)"
                } else {
                    "Recovered ${found.size} key(s)"
                }
                if (settings.hapticsEnabled) {
                    if (found.isNotEmpty()) Haptics.success(context) else Haptics.error(context)
                }
                onShowMessage(status)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                onShowMessage("Recovery failed: ${t.message}")
            }
            busy = false
        }
    }

    val total = events.size
    val uniqueBlocks = events.map { it.block to it.keyType }.distinct().size
    val uniqueSectors = events.map { it.sector }.distinct().size
    val keyA = events.count { it.keyType == 0x60 }
    val keyB = events.count { it.keyType == 0x61 }
    val nested = events.count { it.isNested }
    val uniqueNonces = events.map { it.nt }.distinct().size

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    "Reader recon analyses the authentication attempts a reader makes while the Chameleon emulates a MIFARE Classic card. Put the device in Emulator mode and hold it on the reader. Background logging keeps the session alive with the screen off.",
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        item {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Detection logging", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Records reader auth attempts (nonces) for MFKey32 recovery.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(checked = detectionEnabled, onCheckedChange = { setDetection(it) }, enabled = !busy)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Background logging", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Keeps the connection alive with a notification; logs while the app is in the background.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = serviceRunning,
                            onCheckedChange = { if (it) enableBackground() else disableBackground() }
                        )
                    }
                    if (status.isNotBlank()) {
                        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        item {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionTitle("Statistics")
                    KeyValueRow("Attempts", "$total")
                    KeyValueRow("Unique blocks", "$uniqueBlocks")
                    KeyValueRow("Sectors touched", "$uniqueSectors")
                    KeyValueRow("Key A / Key B", "$keyA / $keyB")
                    KeyValueRow("Nested attempts", "$nested")
                    KeyValueRow("Unique nonces", "$uniqueNonces")
                    if (total > 10 && uniqueNonces < total / 2) {
                        InfoBadge("Possible weak/static PRNG", containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                    }
                }
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { recoverKeys() },
                    enabled = !busy && events.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Rounded.Key, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Recover Keys", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { repository.clearReaderEvents() },
                    enabled = !busy && events.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.DeleteOutline, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Clear Log", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        if (recoveredKeys.isNotEmpty()) {
            item {
                FilledTonalButton(
                    onClick = {
                        val keys = recoveredKeys.map { ByteUtils.hexToBytes(it.second) }
                            .distinctBy { ByteUtils.bytesToHex(it) }
                        repository.upsertDictionary(KeyDictionary(name = "Reader Recon Recovered", keys = keys))
                        onShowMessage("Saved ${keys.size} key(s) to Dictionaries")
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save Recovered Keys as Dictionary") }
            }
            items(recoveredKeys) { (desc, keyHex) ->
                Card(shape = RoundedCornerShape(12.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                        Text(desc, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(keyHex, style = MonoStyle, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (events.isNotEmpty()) {
            item { SectionTitle("Recent Reader Activity (${events.size})") }
            items(events.takeLast(80).reversed()) { e ->
                Card(shape = RoundedCornerShape(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(e.timestamp)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "S%02d block %03d key %s".format(e.sector, e.block, e.keyLetter),
                            style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize)
                        )
                        if (e.isNested) InfoBadge("nested")
                        Spacer(Modifier.weight(1f))
                        Text(
                            "nt %08X".format(e.nt),
                            style = MonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
