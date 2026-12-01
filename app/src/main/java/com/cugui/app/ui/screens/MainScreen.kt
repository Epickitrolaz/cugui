package com.cugui.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cugui.app.core.model.CardSave
import com.cugui.app.core.protocol.ConnectionManager
import com.cugui.app.core.protocol.ConnectionUiState
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.ui.components.InfoBadge
import kotlinx.coroutines.launch

enum class MainDestination(val label: String, val icon: ImageVector) {
    DEVICE("Device", Icons.Rounded.DeveloperBoard),
    SLOTS("Slots", Icons.Rounded.Widgets),
    READ_WRITE("Read/Write", Icons.Rounded.Nfc),
    CARDS("Cards", Icons.Rounded.CreditCard),
    TOOLS("Tools", Icons.Rounded.Handyman)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    connectionManager: ConnectionManager,
    repository: AppRepository
) {
    var currentDestination by remember { mutableStateOf(MainDestination.DEVICE) }
    var preselectedWriteCard by remember { mutableStateOf<CardSave?>(null) }
    // Kept here so bottom-navigation switches never wipe scans, keys or dumps.
    val readWriteState = remember { ReadWriteStateHolder() }

    val connState by connectionManager.state.collectAsState()
    val unexpectedDisconnect by connectionManager.unexpectedDisconnect.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun showMessage(msg: String) {
        // While disconnected, drop the command-error noise that comes from stale screens.
        if (connState !is ConnectionUiState.Connected) {
            val lower = msg.lowercase()
            if (lower.contains("not connected") || lower.contains("timed out") || lower.contains("no response")) return
        }
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
        }
    }

    // Stop long-running read/write work only when a previously connected CU goes away.
    var wasConnected by remember { mutableStateOf(connState is ConnectionUiState.Connected) }
    LaunchedEffect(connState) {
        val isConnected = connState is ConnectionUiState.Connected
        if (wasConnected && !isConnected) readWriteState.onDisconnected()
        wasConnected = isConnected
    }

    val chameleonConnected = connState is ConnectionUiState.Connected
    LaunchedEffect(chameleonConnected) {
        if (!chameleonConnected && currentDestination in setOf(MainDestination.SLOTS, MainDestination.TOOLS)) {
            currentDestination = MainDestination.READ_WRITE
        }
    }

    // Unexpected link loss: tell the user and return to the connect page.
    LaunchedEffect(unexpectedDisconnect) {
        if (unexpectedDisconnect) {
            currentDestination = MainDestination.DEVICE
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = "Chameleon disconnected — reconnect to continue",
                duration = SnackbarDuration.Long
            )
            connectionManager.acknowledgeUnexpectedDisconnect()
        }
    }

    // System back: from any other tab go to the first tab; tools/menus handle their own level.
    BackHandler(enabled = currentDestination != MainDestination.DEVICE) {
        currentDestination = MainDestination.DEVICE
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = if (currentDestination == MainDestination.DEVICE) "CUGUI+" else currentDestination.label,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                actions = {
                    when (val s = connState) {
                        is ConnectionUiState.Connected -> {
                            InfoBadge(
                                text = s.battery?.let { "${it.percent}%" } ?: s.device.device.displayName.removePrefix("Chameleon "),
                                icon = if (s.device.type.name == "BLE") Icons.Rounded.BluetoothConnected else Icons.Rounded.Usb
                            )
                            Spacer(Modifier.width(12.dp))
                        }
                        is ConnectionUiState.DfuMode -> {
                            InfoBadge("DFU")
                            Spacer(Modifier.width(12.dp))
                        }
                        else -> Unit
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            Column {
                if (!chameleonConnected) {
                    Text(
                        "Phone NFC mode — Slots & Tools need a connected Chameleon",
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f))
                            .padding(vertical = 5.dp, horizontal = 12.dp),
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
                NavigationBar {
                    MainDestination.entries.forEach { dest ->
                    // Slots and Tools are CU-only. Device/Cards/Read-Write work
                    // without a Chameleon (Read-Write falls back to phone NFC).
                    val enabled = chameleonConnected ||
                        dest == MainDestination.DEVICE ||
                        dest == MainDestination.READ_WRITE ||
                        dest == MainDestination.CARDS
                    NavigationBarItem(
                        selected = currentDestination == dest,
                        enabled = enabled,
                        onClick = {
                            if (enabled) {
                                currentDestination = dest
                            } else {
                                showMessage("Connect a Chameleon to use ${dest.label}")
                            }
                        },
                        icon = { Icon(dest.icon, contentDescription = dest.label) },
                            label = { Text(dest.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            alwaysShowLabel = true
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentDestination) {
                MainDestination.DEVICE -> DeviceScreen(
                    connectionManager = connectionManager,
                    repository = repository,
                    onShowMessage = ::showMessage
                )
                MainDestination.SLOTS -> SlotsScreen(
                    connectionManager = connectionManager,
                    repository = repository,
                    onShowMessage = ::showMessage
                )
                MainDestination.READ_WRITE -> ReadWriteScreen(
                    connectionManager = connectionManager,
                    repository = repository,
                    state = readWriteState,
                    preselectedWriteCard = preselectedWriteCard,
                    onClearPreselectedWriteCard = { preselectedWriteCard = null },
                    onShowMessage = ::showMessage
                )
                MainDestination.CARDS -> CardsScreen(
                    connectionManager = connectionManager,
                    repository = repository,
                    onNavigateToWriteCard = { card ->
                        preselectedWriteCard = card
                        currentDestination = MainDestination.READ_WRITE
                    },
                    onShowMessage = ::showMessage
                )
                MainDestination.TOOLS -> ToolsScreen(
                    connectionManager = connectionManager,
                    repository = repository,
                    onShowMessage = ::showMessage
                )
            }
        }
    }
}
