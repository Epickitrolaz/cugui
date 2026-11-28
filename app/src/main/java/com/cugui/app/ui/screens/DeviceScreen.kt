package com.cugui.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.*
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.KeyValueRow
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.ui.components.hasBlePermissions
import com.cugui.app.ui.components.rememberBlePermissionRequester
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.launch

@Composable
fun DeviceScreen(
    connectionManager: ConnectionManager,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val state by connectionManager.state.collectAsState()
    val discovered by connectionManager.discovered.collectAsState()
    val isScanning by connectionManager.isScanning.collectAsState()
    val lastError by connectionManager.lastError.collectAsState()
    val dfuFlash by connectionManager.dfuFlashProgress.collectAsState()
    val appSettings by repository.settings.collectAsState()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bleAllowed by remember { mutableStateOf(hasBlePermissions(context)) }
    val requestBle = rememberBlePermissionRequester { granted ->
        bleAllowed = granted
        if (granted) {
            scope.launch {
                connectionManager.scanDevices(includeBle = true, autoConnectIfSingle = appSettings.autoConnect)
            }
        }
    }

    LaunchedEffect(Unit) {
        bleAllowed = hasBlePermissions(context)
        if (state is ConnectionUiState.Disconnected && appSettings.autoScan && !dfuFlash.active) {
            connectionManager.scanDevices(includeBle = bleAllowed, autoConnectIfSingle = appSettings.autoConnect)
        }
    }

    if (dfuFlash.active || dfuFlash.error != null || dfuFlash.completed) {
        Box(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(
                            imageVector = when {
                                dfuFlash.error != null -> Icons.Rounded.ErrorOutline
                                dfuFlash.completed -> Icons.Rounded.CheckCircle
                                else -> Icons.Rounded.SystemUpdate
                            },
                            contentDescription = null,
                            tint = when {
                                dfuFlash.error != null -> MaterialTheme.colorScheme.error
                                dfuFlash.completed -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.primary
                            }
                        )
                        Text(
                            text = when {
                                dfuFlash.error != null -> "Firmware Update Failed"
                                dfuFlash.completed -> "Firmware Updated"
                                else -> "Updating Firmware..."
                            },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = dfuFlash.error ?: dfuFlash.status,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (dfuFlash.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (dfuFlash.active) {
                        val p = dfuFlash.progress
                        if (p != null) {
                            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                            Text("${(p * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    } else {
                        Button(
                            onClick = {
                                connectionManager.dismissDfuOverlay()
                                scope.launch {
                                    connectionManager.scanDevices(includeBle = bleAllowed, autoConnectIfSingle = false)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(if (dfuFlash.completed) "Done & Scan for Device" else "Close")
                        }
                    }
                }
            }
        }
        return
    }

    when (val s = state) {
        is ConnectionUiState.Disconnected -> DisconnectedConnectView(
            discovered = discovered,
            isScanning = isScanning,
            bleAllowed = bleAllowed,
            lastError = lastError,
            onRequestBle = requestBle,
            onScan = {
                scope.launch {
                    connectionManager.scanDevices(includeBle = bleAllowed, autoConnectIfSingle = false)
                }
            },
            onConnect = { dev ->
                scope.launch {
                    connectionManager.connect(dev)
                }
            },
            onDismissError = { connectionManager.clearError() }
        )

        is ConnectionUiState.Connecting -> Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text("Connecting to ${s.device.name}...", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { scope.launch { connectionManager.disconnect(manual = true) } }) {
                    Text("Cancel")
                }
            }
        }

        is ConnectionUiState.Connected -> ConnectedDashboardView(
            connected = s,
            connectionManager = connectionManager,
            bleAllowed = bleAllowed,
            onShowMessage = onShowMessage
        )

        is ConnectionUiState.DfuMode -> DfuFlashView(
            dfuState = s,
            connectionManager = connectionManager,
            bleAllowed = bleAllowed,
            onShowMessage = onShowMessage
        )

        is ConnectionUiState.Scanning -> Unit
    }
}

@Composable
private fun DisconnectedConnectView(
    discovered: List<DiscoveredChameleon>,
    isScanning: Boolean,
    bleAllowed: Boolean,
    lastError: String?,
    onRequestBle: () -> Unit,
    onScan: () -> Unit,
    onConnect: (DiscoveredChameleon) -> Unit,
    onDismissError: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.BluetoothSearching,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Connect Chameleon", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text(
                                "USB OTG or Bluetooth Low Energy",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Button(
                        onClick = { if (bleAllowed) onScan() else onRequestBle() },
                        enabled = !isScanning,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        if (isScanning) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("Scanning...")
                        } else {
                            Icon(Icons.Rounded.Refresh, null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (bleAllowed) "Scan for Devices" else "Enable Bluetooth & Scan")
                        }
                    }

                    if (!bleAllowed) {
                        OutlinedButton(
                            onClick = onScan,
                            enabled = !isScanning,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Usb, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Scan USB OTG Only")
                        }
                    }
                }
            }
        }

        if (lastError != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            lastError,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onDismissError) {
                            Icon(Icons.Rounded.Close, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }
                }
            }
        }

        if (discovered.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Nfc,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            if (isScanning) "Searching nearby devices..." else "No Chameleon found yet",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Press a button on your Chameleon Ultra/Lite to wake BLE advertising, or plug it in via USB-C OTG.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            item { SectionTitle("Available Devices (${discovered.size})") }
            items(discovered, key = { "${it.id}_${it.type}" }) { dev ->
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth().clickable { onConnect(dev) },
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Surface(
                            color = if (dev.isDfu) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (dev.type == ConnectionType.BLE) Icons.Rounded.Bluetooth else Icons.Rounded.Usb,
                                    contentDescription = null,
                                    tint = if (dev.isDfu) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(dev.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(dev.device.displayName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (dev.isDfu) {
                                    InfoBadge("DFU Mode", containerColor = MaterialTheme.colorScheme.tertiaryContainer, contentColor = MaterialTheme.colorScheme.onTertiaryContainer)
                                }
                                if (dev.rssi != null) {
                                    Text("• ${dev.rssi} dBm", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        FilledTonalButton(onClick = { onConnect(dev) }) {
                            Text(if (dev.isDfu) "Flash" else "Connect")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectedDashboardView(
    connected: ConnectionUiState.Connected,
    connectionManager: ConnectionManager,
    bleAllowed: Boolean,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Shared with the connection manager so hardware button slot changes show up here too.
    val slots by connectionManager.slots.collectAsState()
    val activeSlot by connectionManager.activeSlot.collectAsState()
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showFirmwareSheet by remember { mutableStateOf(false) }
    var latestCommit by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(connected.device.id) {
        connectionManager.refreshSlots()
        runCatching {
            latestCommit = FirmwareRepository.fetchLatestCommitSha(connected.device.device)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Hero Device Card
        item {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.size(50.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(28.dp))
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(connected.device.device.displayName, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text(connected.device.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = {
                            scope.launch {
                                connectionManager.refreshDashboardInfo()
                                onShowMessage("Device info refreshed")
                            }
                        }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        InfoBadge(
                            text = connected.device.type.label,
                            icon = if (connected.device.type == ConnectionType.BLE) Icons.Rounded.BluetoothConnected else Icons.Rounded.Usb
                        )
                        connected.battery?.let { bat ->
                            InfoBadge(
                                text = "${bat.percent}% (${"%.2f".format(bat.voltageMv / 1000f)}V)",
                                icon = Icons.Rounded.BatteryStd
                            )
                        }
                        connected.firmware?.let { fw ->
                            InfoBadge(text = "FW v${fw.formatted}", icon = Icons.Rounded.SystemUpdateAlt)
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Text("Operating Mode", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = !connected.readerMode,
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        connected.protocol.setReaderDeviceMode(false)
                                        connectionManager.updateReaderModeLocal(false)
                                    }.onFailure { onShowMessage("Failed: ${it.message}") }
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            icon = { Icon(Icons.Rounded.WifiTethering, null, modifier = Modifier.size(18.dp)) }
                        ) {
                            Text("Emulator")
                        }
                        SegmentedButton(
                            selected = connected.readerMode,
                            onClick = {
                                scope.launch {
                                    runCatching {
                                        connected.protocol.setReaderDeviceMode(true)
                                        connectionManager.updateReaderModeLocal(true)
                                    }.onFailure { onShowMessage("Failed: ${it.message}") }
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            icon = { Icon(Icons.Rounded.Sensors, null, modifier = Modifier.size(18.dp)) }
                        ) {
                            Text("Reader")
                        }
                    }
                }
            }
        }

        // Quick Slot Switcher
        item {
            ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Active Slot", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text("Slot ${activeSlot + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    for (row in 0..1) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (col in 0..3) {
                                val sIdx = row * 4 + col
                                val selected = activeSlot == sIdx
                                val slotInfo = slots.getOrNull(sIdx)
                                val hasTag = slotInfo?.hasAnyTag == true
                                if (selected) {
                                    Button(
                                        onClick = {},
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(vertical = 8.dp)
                                    ) {
                                        Text("${sIdx + 1}", fontWeight = FontWeight.Bold)
                                    }
                                } else {
                                    FilledTonalButton(
                                        onClick = {
                                            scope.launch {
                                                runCatching {
                                                    connectionManager.activateSlot(sIdx)
                                                }.onFailure { onShowMessage("Failed switching slot: ${it.message}") }
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                        shape = RoundedCornerShape(12.dp),
                                        contentPadding = PaddingValues(vertical = 8.dp),
                                        colors = if (hasTag) ButtonDefaults.filledTonalButtonColors()
                                        else ButtonDefaults.filledTonalButtonColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                        )
                                    ) {
                                        Text("${sIdx + 1}")
                                    }
                                }
                            }
                        }
                    }
                    slots.getOrNull(activeSlot)?.let { info ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (info.hfType != TagType.UNKNOWN) {
                                InfoBadge("HF: ${info.hfName.ifBlank { info.hfType.displayName }}")
                            }
                            if (info.lfType != TagType.UNKNOWN) {
                                InfoBadge("LF: ${info.lfName.ifBlank { info.lfType.displayName }}")
                            }
                            if (!info.hasAnyTag) {
                                Text("Slot ${activeSlot + 1} is empty", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        // Hardware Info & Actions
        item {
            ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionTitle("Device Details")
                    KeyValueRow("Firmware", "v${connected.firmware?.formatted ?: "?"} (${connected.gitHash.ifBlank { "unknown" }})")
                    if (!latestCommit.isNullOrBlank()) {
                        KeyValueRow("Upstream", latestCommit!!.take(12), mono = true)
                    }
                    KeyValueRow("Chip ID", connected.chipId, mono = true, copyable = true) { onShowMessage("Chip ID copied") }
                    KeyValueRow("BLE MAC", connected.bleAddress, mono = true, copyable = true) { onShowMessage("BLE MAC copied") }

                    Spacer(Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(
                            onClick = { showSettingsSheet = true },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Tune, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Settings")
                        }
                        FilledTonalButton(
                            onClick = { showFirmwareSheet = true },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.SystemUpdate, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Firmware")
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { scope.launch { connectionManager.disconnect(manual = true) } },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Rounded.LinkOff, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Disconnect")
                    }
                }
            }
        }
    }

    if (showSettingsSheet) {
        DeviceSettingsBottomSheet(
            protocol = connected.protocol,
            onDismiss = { showSettingsSheet = false },
            onDisconnect = { scope.launch { connectionManager.disconnect(manual = true) } },
            onShowMessage = onShowMessage
        )
    }

    if (showFirmwareSheet) {
        FirmwareUpdateSheet(
            deviceType = connected.device.device,
            connectionManager = connectionManager,
            bleAllowed = bleAllowed,
            onDismiss = { showFirmwareSheet = false },
            onShowMessage = onShowMessage
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceSettingsBottomSheet(
    protocol: ChameleonProtocol,
    onDismiss: () -> Unit,
    onDisconnect: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf<DeviceSettings?>(null) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var showFactoryConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        runCatching { protocol.getDeviceSettings() }
            .onSuccess { settings = it }
            .onFailure { loadError = it.message ?: "Failed to read settings" }
        loading = false
    }

    fun applySetting(label: String, updateLocal: (DeviceSettings) -> DeviceSettings, action: suspend () -> Unit) {
        if (saving) return
        scope.launch {
            saving = true
            saveFeedback = null
            runCatching {
                action()
                protocol.saveSettings()
                settings = settings?.let(updateLocal)
                // Re-read from device so UI always reflects persisted device state
                runCatching { protocol.getDeviceSettings() }.getOrNull()?.let { settings = it }
                saveFeedback = "$label saved to device"
                onShowMessage("$label saved")
            }.onFailure { err ->
                val msg = "Failed to save $label: ${err.message}"
                saveFeedback = msg
                onShowMessage(msg)
            }
            saving = false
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Chameleon Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (saving) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }

            if (saveFeedback != null) {
                val isErr = saveFeedback!!.startsWith("Failed")
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isErr) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        saveFeedback!!,
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isErr) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            if (loading) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (settings == null) {
                Text(loadError ?: "Could not load device settings (older firmware?).", color = MaterialTheme.colorScheme.error)
            } else {
                val s = settings!!
                var bleKey by remember(s.pairingKey) { mutableStateOf(s.pairingKey) }
                var wakeSec by remember(s.wakeTimeSeconds) { mutableStateOf(s.wakeTimeSeconds?.toString() ?: "") }
                var longPressMs by remember(s.longPressThresholdMs) { mutableStateOf(s.longPressThresholdMs?.toString() ?: "") }

                SectionTitle("LED Animation")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    AnimationSetting.entries.forEachIndexed { idx, anim ->
                        val shortLabel = when (anim) {
                            AnimationSetting.FULL -> "Full"
                            AnimationSetting.MINIMAL -> "Minimal"
                            AnimationSetting.NONE -> "None"
                            AnimationSetting.SYMMETRIC -> "Symm"
                        }
                        SegmentedButton(
                            selected = s.animation == anim,
                            enabled = !saving,
                            onClick = {
                                applySetting("LED animation (${anim.label})", { it.copy(animation = anim) }) {
                                    protocol.setAnimationMode(anim)
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(idx, AnimationSetting.entries.size)
                        ) {
                            Text(shortLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                SectionTitle("Button Actions")
                ButtonActionDropdown("Button A Short", s.aPress) { cfg ->
                    applySetting("Button A short", { it.copy(aPress = cfg) }) {
                        protocol.setButtonConfig(ButtonType.A, cfg, longPress = false)
                    }
                }
                ButtonActionDropdown("Button B Short", s.bPress) { cfg ->
                    applySetting("Button B short", { it.copy(bPress = cfg) }) {
                        protocol.setButtonConfig(ButtonType.B, cfg, longPress = false)
                    }
                }
                ButtonActionDropdown("Button A Long", s.aLongPress) { cfg ->
                    applySetting("Button A long", { it.copy(aLongPress = cfg) }) {
                        protocol.setButtonConfig(ButtonType.A, cfg, longPress = true)
                    }
                }
                ButtonActionDropdown("Button B Long", s.bLongPress) { cfg ->
                    applySetting("Button B long", { it.copy(bLongPress = cfg) }) {
                        protocol.setButtonConfig(ButtonType.B, cfg, longPress = true)
                    }
                }

                if (s.wakeTimeSeconds != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = wakeSec,
                            onValueChange = { wakeSec = it.filter(Char::isDigit) },
                            label = { Text("Sleep Timeout (5-60s)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        FilledTonalButton(
                            enabled = !saving,
                            onClick = {
                                val v = wakeSec.toIntOrNull()?.coerceIn(5, 60) ?: return@FilledTonalButton
                                wakeSec = v.toString()
                                applySetting("Sleep timeout (${v}s)", { it.copy(wakeTimeSeconds = v) }) {
                                    protocol.setSleepTimeout(v)
                                }
                            }
                        ) { Text("Save") }
                    }
                }

                if (s.longPressThresholdMs != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = longPressMs,
                            onValueChange = { longPressMs = it.filter(Char::isDigit) },
                            label = { Text("Long Press (200-5000ms)") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        FilledTonalButton(
                            enabled = !saving,
                            onClick = {
                                val v = longPressMs.toIntOrNull()?.coerceIn(200, 5000) ?: return@FilledTonalButton
                                longPressMs = v.toString()
                                applySetting("Long press (${v}ms)", { it.copy(longPressThresholdMs = v) }) {
                                    protocol.setLongPressThreshold(v)
                                }
                            }
                        ) { Text("Save") }
                    }
                }

                SectionTitle("Bluetooth Pairing")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Require BLE Pairing PIN", modifier = Modifier.weight(1f))
                    Switch(
                        checked = s.pairingEnabled,
                        enabled = !saving,
                        onCheckedChange = { enabled ->
                            applySetting("BLE pairing", { it.copy(pairingEnabled = enabled) }) {
                                protocol.setBlePairEnabled(enabled)
                            }
                        }
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = bleKey,
                        onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) bleKey = it },
                        label = { Text("6-digit BLE PIN") },
                        textStyle = MonoStyle,
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    FilledTonalButton(
                        enabled = !saving && bleKey.length == 6,
                        onClick = {
                            applySetting("BLE PIN", { it.copy(pairingKey = bleKey) }) {
                                protocol.setBleConnectKey(bleKey)
                            }
                        }
                    ) { Text("Save") }
                }
                OutlinedButton(
                    enabled = !saving,
                    onClick = {
                        scope.launch {
                            runCatching {
                                protocol.clearBleBondedDevices()
                                onShowMessage("Cleared bonded BLE devices")
                                onDismiss()
                                onDisconnect()
                            }.onFailure { onShowMessage("Failed: ${it.message}") }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Clear Bonded BLE Devices")
                }

                HorizontalDivider()
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        enabled = !saving,
                        onClick = {
                            scope.launch {
                                saving = true
                                runCatching {
                                    protocol.resetSettings()
                                    settings = protocol.getDeviceSettings()
                                    saveFeedback = "Settings reset to defaults"
                                    onShowMessage("Settings reset to defaults")
                                }.onFailure { onShowMessage("Reset failed: ${it.message}") }
                                saving = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Reset Settings") }

                    OutlinedButton(
                        enabled = !saving,
                        onClick = { showFactoryConfirm = true },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) { Text("Factory Reset") }
                }
            }
        }
    }

    if (showFactoryConfirm) {
        AlertDialog(
            onDismissRequest = { showFactoryConfirm = false },
            title = { Text("Factory Reset Device?") },
            text = { Text("This erases all 8 slots, keys, and settings stored on the Chameleon.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showFactoryConfirm = false
                        scope.launch {
                            protocol.factoryReset()
                            onDismiss()
                            onDisconnect()
                        }
                    }
                ) { Text("Erase All") }
            },
            dismissButton = { TextButton(onClick = { showFactoryConfirm = false }) { Text("Cancel") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ButtonActionDropdown(
    label: String,
    current: ButtonConfig,
    onSelect: (ButtonConfig) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = current.label,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ButtonConfig.entries.forEach { cfg ->
                DropdownMenuItem(
                    text = { Text(cfg.label) },
                    onClick = {
                        expanded = false
                        onSelect(cfg)
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FirmwareUpdateSheet(
    deviceType: ChameleonDevice,
    connectionManager: ConnectionManager,
    bleAllowed: Boolean,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var errorText by remember { mutableStateOf<String?>(null) }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Could not read selected file")
            onDismiss()
            connectionManager.startFirmwareFlash(deviceType, bleAllowed, localZipBytes = bytes)
        }.onFailure {
            errorText = "Error: ${it.message}"
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Firmware Management", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                errorText ?: "Choose an official online firmware release or a local DFU .zip package.",
                style = MaterialTheme.typography.bodyMedium,
                color = if (errorText != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )

            Button(
                onClick = {
                    onDismiss()
                    connectionManager.startFirmwareFlash(deviceType, bleAllowed, localZipBytes = null)
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.CloudDownload, null)
                Spacer(Modifier.width(8.dp))
                Text("Download & Flash Latest")
            }

            FilledTonalButton(
                onClick = { zipPicker.launch("application/zip") },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.FolderOpen, null)
                Spacer(Modifier.width(8.dp))
                Text("Flash Local Firmware (.zip)")
            }

            OutlinedButton(
                onClick = {
                    scope.launch {
                        val s = connectionManager.state.value as? ConnectionUiState.Connected ?: return@launch
                        s.protocol.enterDfuMode()
                        connectionManager.disconnect(manual = false)
                        onShowMessage("Entered DFU bootloader mode")
                        onDismiss()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Reboot to DFU Mode Only")
            }
        }
    }
}

@Composable
private fun DfuFlashView(
    dfuState: ConnectionUiState.DfuMode,
    connectionManager: ConnectionManager,
    bleAllowed: Boolean,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var errorText by remember { mutableStateOf<String?>(null) }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Could not read file")
            connectionManager.startFirmwareFlash(dfuState.device.device, bleAllowed, localZipBytes = bytes)
        }.onFailure {
            errorText = "DFU Error: ${it.message}"
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ElevatedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("DFU Bootloader Mode", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("${dfuState.device.device.displayName} • ${dfuState.device.type.label}", color = MaterialTheme.colorScheme.primary)
                Text(errorText ?: dfuState.statusMessage, style = MaterialTheme.typography.bodyMedium)
                Button(
                    onClick = {
                        connectionManager.startFirmwareFlash(dfuState.device.device, bleAllowed, localZipBytes = null)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Flash Latest Online Firmware") }

                FilledTonalButton(
                    onClick = { zipPicker.launch("application/zip") },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Pick Local .zip") }

                OutlinedButton(
                    onClick = { scope.launch { connectionManager.disconnect(manual = true) } },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Disconnect") }
            }
        }
    }
}
