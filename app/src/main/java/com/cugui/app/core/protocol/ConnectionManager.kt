package com.cugui.app.core.protocol

import android.content.Context
import com.cugui.app.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface ConnectionUiState {
    data object Disconnected : ConnectionUiState
    data class Scanning(val found: List<DiscoveredChameleon>) : ConnectionUiState
    data class Connecting(val device: DiscoveredChameleon) : ConnectionUiState
    data class Connected(
        val device: DiscoveredChameleon,
        val protocol: ChameleonProtocol,
        val firmware: FirmwareVersion?,
        val gitHash: String,
        val battery: BatteryCharge?,
        val readerMode: Boolean,
        val chipId: String,
        val bleAddress: String
    ) : ConnectionUiState
    data class DfuMode(
        val device: DiscoveredChameleon,
        val dfuClient: DfuClient,
        val progress: Float? = null,
        val statusMessage: String = "Ready in DFU Bootloader"
    ) : ConnectionUiState
}

data class FirmwareFlashProgress(
    val active: Boolean = false,
    val status: String = "",
    val progress: Float? = null,
    val error: String? = null,
    val completed: Boolean = false
)

class ConnectionManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val bleTransport = BleTransport(context.applicationContext)
    val usbTransport = UsbSerialTransport(context.applicationContext)

    private var activeTransport: ChameleonTransport? = null
    private var activeProtocol: ChameleonProtocol? = null

    @Volatile private var intentionalDisconnect = false
    private var supportsBatteryEx = false

    private val _state = MutableStateFlow<ConnectionUiState>(ConnectionUiState.Disconnected)
    val state: StateFlow<ConnectionUiState> = _state.asStateFlow()

    private val _discovered = MutableStateFlow<List<DiscoveredChameleon>>(emptyList())
    val discovered: StateFlow<List<DiscoveredChameleon>> = _discovered.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _dfuFlashProgress = MutableStateFlow(FirmwareFlashProgress())
    val dfuFlashProgress: StateFlow<FirmwareFlashProgress> = _dfuFlashProgress.asStateFlow()

    /** Live hardware slot the Chameleon is emulating. Updated by the device sync loop. */
    private val _activeSlot = MutableStateFlow(0)
    val activeSlot: StateFlow<Int> = _activeSlot.asStateFlow()

    /** Cached slot table, refreshed after connect and on demand. */
    private val _slots = MutableStateFlow<List<SlotInfo>>(emptyList())
    val slots: StateFlow<List<SlotInfo>> = _slots.asStateFlow()

    /** Set when the link drops on its own, so the UI can return to the connect page. */
    private val _unexpectedDisconnect = MutableStateFlow(false)
    val unexpectedDisconnect: StateFlow<Boolean> = _unexpectedDisconnect.asStateFlow()

    private var dfuJob: Job? = null
    private var syncJob: Job? = null
    private var watchdogJob: Job? = null
    private var suppressedAutoConnectId: String? = null

    fun clearError() {
        _lastError.value = null
    }

    fun acknowledgeUnexpectedDisconnect() {
        _unexpectedDisconnect.value = false
    }

    fun dismissDfuOverlay() {
        if (!_dfuFlashProgress.value.active) {
            _dfuFlashProgress.value = FirmwareFlashProgress()
        }
    }

    suspend fun scanDevices(
        includeBle: Boolean,
        onlyDfu: Boolean = false,
        autoConnectIfSingle: Boolean = false
    ): List<DiscoveredChameleon> {
        if (_isScanning.value) return _discovered.value
        _isScanning.value = true
        _lastError.value = null
        return try {
            val usbList = usbTransport.scan(onlyDfu = onlyDfu)
            val bleList = if (includeBle && bleTransport.isBluetoothEnabled()) {
                bleTransport.scan(onlyDfu = onlyDfu, durationMs = 2400L)
            } else {
                emptyList()
            }
            val combined = (usbList + bleList).distinctBy { "${it.id}|${it.type}|${it.isDfu}" }
            _discovered.value = combined
            if (suppressedAutoConnectId != null && combined.none { it.id == suppressedAutoConnectId }) {
                suppressedAutoConnectId = null
            }
            if (autoConnectIfSingle && _state.value is ConnectionUiState.Disconnected) {
                val target = combined.firstOrNull { !it.isDfu && it.id != suppressedAutoConnectId }
                if (target != null) {
                    connect(target)
                }
            }
            combined
        } catch (t: Throwable) {
            _lastError.value = t.message ?: "Scan failed"
            emptyList()
        } finally {
            _isScanning.value = false
        }
    }

    suspend fun connect(device: DiscoveredChameleon): Boolean {
        disconnect(manual = false)
        _lastError.value = null
        _unexpectedDisconnect.value = false
        _state.value = ConnectionUiState.Connecting(device)

        val transport = if (device.type == ConnectionType.USB) usbTransport else bleTransport
        transport.setDisconnectListener {
            // Transport callbacks arrive on binder/IO threads.
            scope.launch { handleConnectionLost("Device link dropped", closeTransport = false) }
        }

        val ok = transport.connect(device)
        if (!ok) {
            _lastError.value = "Failed to connect to ${device.name}"
            _state.value = ConnectionUiState.Disconnected
            return false
        }

        activeTransport = transport

        if (device.isDfu) {
            val dfu = DfuClient(transport)
            _state.value = ConnectionUiState.DfuMode(device, dfu)
            startConnectionWatchdog()
            return true
        }

        val proto = ChameleonProtocol(transport)
        activeProtocol = proto

        return try {
            val fw = proto.getFirmwareVersion()
            val realType = runCatching { proto.getDeviceType() }.getOrDefault(device.device)
            val updatedDevice = device.copy(device = realType)
            val caps = runCatching { proto.getDeviceCapabilities() }.getOrDefault(emptyList())
            supportsBatteryEx = caps.contains(ChameleonCommand.GET_BATTERY_CHARGE_EX.value)
            val git = runCatching { proto.getGitCommitHash() }.getOrDefault("")
            val battery = readBattery(proto)
            val readerMode = runCatching { proto.isReaderDeviceMode() }.getOrDefault(false)
            val chipId = runCatching { proto.getDeviceChipId() }.getOrDefault("")
            val bleAddr = runCatching { proto.getDeviceBleAddress() }.getOrDefault("")

            _state.value = ConnectionUiState.Connected(
                device = updatedDevice,
                protocol = proto,
                firmware = fw,
                gitHash = git,
                battery = battery,
                readerMode = readerMode,
                chipId = chipId,
                bleAddress = bleAddr
            )
            _activeSlot.value = runCatching { proto.getActiveSlot() }.getOrDefault(0)
            _slots.value = runCatching { proto.getAllSlots() }.getOrDefault(emptyList())
            startDeviceSync()
            startConnectionWatchdog()
            true
        } catch (t: Throwable) {
            AppLogger.e("Conn", "Handshake failed: ${t.message}")
            _lastError.value = "Device handshake failed: ${t.message}"
            disconnect(manual = false)
            false
        }
    }

    // ---- Live device sync (slot changes made with hardware buttons, battery, mode) ----

    private suspend fun readBattery(proto: ChameleonProtocol): BatteryCharge? = runCatching {
        val cmd = if (supportsBatteryEx) ChameleonCommand.GET_BATTERY_CHARGE_EX else ChameleonCommand.GET_BATTERY_CHARGE
        val resp = proto.sendCommand(cmd) ?: return@runCatching null
        if (resp.data.size < 3) return@runCatching null
        val voltage = ByteUtils.bytesToU16BE(resp.data, 0)
        val percent = resp.data[2].toInt() and 0xFF
        val condition = if (supportsBatteryEx && resp.data.size >= 4) {
            when (resp.data[3].toInt() and 0xFF) {
                0 -> BatteryCondition.CRITICAL
                1 -> BatteryCondition.LOW
                2 -> BatteryCondition.FAIR
                3 -> BatteryCondition.GOOD
                4 -> BatteryCondition.EXCELLENT
                else -> BatteryCondition.UNKNOWN
            }
        } else null
        BatteryCharge(voltageMv = voltage, percent = percent, condition = condition)
    }.getOrNull()

    private fun startDeviceSync() {
        syncJob?.cancel()
        syncJob = scope.launch {
            var tick = 0
            var failures = 0
            while (isActive) {
                val current = _state.value as? ConnectionUiState.Connected ?: break
                val proto = current.protocol
                if (DeviceActivity.heavyOperation) {
                    // Do not compete with key checks/recovery/dumps for the link.
                    delay(750L)
                    continue
                }
                // Cheap query; this is how slot changes made with the device buttons arrive.
                val slotResult = runCatching { proto.getActiveSlot() }
                if (slotResult.isSuccess) {
                    failures = 0
                    slotResult.getOrNull()?.let { slot ->
                        if (slot in 0..7 && _activeSlot.value != slot) _activeSlot.value = slot
                    }
                } else {
                    failures++
                    if (failures >= 3 || activeTransport?.isConnected == false) {
                        // Device stopped answering: treat it as a lost connection instead of
                        // letting every screen spam command errors.
                        scope.launch { handleConnectionLost("Device stopped responding", closeTransport = true) }
                        break
                    }
                }
                // Battery + operating mode roughly every 16 s.
                if (tick % 8 == 0) {
                    readBattery(proto)?.let { battery ->
                        val st = _state.value as? ConnectionUiState.Connected
                        if (st != null && st.protocol === proto) _state.value = st.copy(battery = battery)
                    }
                    runCatching { proto.isReaderDeviceMode() }.getOrNull()?.let { reader ->
                        val st = _state.value as? ConnectionUiState.Connected
                        if (st != null && st.protocol === proto && st.readerMode != reader) {
                            _state.value = st.copy(readerMode = reader)
                        }
                    }
                }
                tick++
                delay(2000L)
            }
        }
    }

    private fun startConnectionWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(2500L)
                val st = _state.value
                if (st !is ConnectionUiState.Connected && st !is ConnectionUiState.DfuMode) break
                val transport = activeTransport ?: break
                if (!transport.isConnected) {
                    handleConnectionLost("Link is no longer active", closeTransport = true)
                    break
                }
            }
        }
    }

    private fun handleConnectionLost(reason: String, closeTransport: Boolean) {
        if (intentionalDisconnect) return
        val wasActive = _state.value is ConnectionUiState.Connected || _state.value is ConnectionUiState.DfuMode
        syncJob?.cancel()
        syncJob = null
        watchdogJob?.cancel()
        watchdogJob = null

        val proto = activeProtocol
        val transport = activeTransport
        activeProtocol = null
        activeTransport = null
        transport?.setDisconnectListener(null)
        transport?.setDataListener(null)
        proto?.resetState()

        _state.value = ConnectionUiState.Disconnected
        _activeSlot.value = 0
        _slots.value = emptyList()

        if (closeTransport) {
            scope.launch { runCatching { transport?.disconnect() } }
        }
        if (wasActive) {
            AppLogger.w("Conn", "Connection lost: $reason")
            _lastError.value = null
            _unexpectedDisconnect.value = true
        }
    }

    suspend fun activateSlot(slot: Int) {
        val current = _state.value as? ConnectionUiState.Connected ?: return
        current.protocol.activateSlot(slot)
        _activeSlot.value = slot
        _slots.value = _slots.value.map { it.copy(isActive = it.index == slot) }
    }

    fun updateActiveSlotLocal(slot: Int) {
        _activeSlot.value = slot
        _slots.value = _slots.value.map { it.copy(isActive = it.index == slot) }
    }

    suspend fun refreshSlots() {
        val current = _state.value as? ConnectionUiState.Connected ?: return
        _slots.value = runCatching { current.protocol.getAllSlots() }.getOrDefault(_slots.value)
        _activeSlot.value = runCatching { current.protocol.getActiveSlot() }.getOrDefault(_activeSlot.value)
    }

    suspend fun refreshDashboardInfo() {
        val current = _state.value as? ConnectionUiState.Connected ?: return
        val battery = readBattery(current.protocol) ?: current.battery
        val readerMode = runCatching { current.protocol.isReaderDeviceMode() }.getOrDefault(current.readerMode)
        _activeSlot.value = runCatching { current.protocol.getActiveSlot() }.getOrDefault(_activeSlot.value)
        _slots.value = runCatching { current.protocol.getAllSlots() }.getOrDefault(_slots.value)
        _state.value = current.copy(battery = battery, readerMode = readerMode)
    }

    fun updateReaderModeLocal(readerMode: Boolean) {
        val current = _state.value as? ConnectionUiState.Connected ?: return
        _state.value = current.copy(readerMode = readerMode)
    }

    suspend fun disconnect(manual: Boolean = true) {
        intentionalDisconnect = true
        try {
            val currentDevId = when (val s = _state.value) {
                is ConnectionUiState.Connected -> s.device.id
                is ConnectionUiState.DfuMode -> s.device.id
                is ConnectionUiState.Connecting -> s.device.id
                else -> null
            }
            if (manual && currentDevId != null) {
                suppressedAutoConnectId = currentDevId
            }
            syncJob?.cancel()
            syncJob = null
            watchdogJob?.cancel()
            watchdogJob = null
            activeProtocol?.resetState()
            activeProtocol = null
            activeTransport?.setDisconnectListener(null)
            activeTransport?.setDataListener(null)
            activeTransport?.disconnect()
            activeTransport = null
            _activeSlot.value = 0
            _slots.value = emptyList()
            _state.value = ConnectionUiState.Disconnected
        } finally {
            intentionalDisconnect = false
        }
    }

    /**
     * Runs inside ConnectionManager's own CoroutineScope so disconnecting the normal
     * session to enter DFU mode does not cancel any UI coroutine!
     */
    fun startFirmwareFlash(
        deviceType: ChameleonDevice,
        includeBle: Boolean,
        localZipBytes: ByteArray? = null
    ) {
        if (_dfuFlashProgress.value.active) return
        dfuJob?.cancel()
        dfuJob = scope.launch {
            _dfuFlashProgress.value = FirmwareFlashProgress(
                active = true,
                status = if (localZipBytes == null) "Downloading latest ${deviceType.displayName} firmware..." else "Validating firmware package...",
                progress = null
            )
            try {
                val zipBytes = localZipBytes ?: FirmwareRepository.fetchLatestFirmwareZip(deviceType)
                enterDfuAndFlash(zipBytes, includeBle) { msg, p ->
                    _dfuFlashProgress.value = FirmwareFlashProgress(
                        active = true,
                        status = msg,
                        progress = p
                    )
                }
                _dfuFlashProgress.value = FirmwareFlashProgress(
                    active = false,
                    status = "Firmware flashed successfully! Reconnecting is ready.",
                    progress = 1f,
                    completed = true
                )
            } catch (t: Throwable) {
                AppLogger.e("DFU", "Flash failed: ${t.message}")
                _dfuFlashProgress.value = FirmwareFlashProgress(
                    active = false,
                    status = "Firmware update failed",
                    error = t.message ?: "Unknown DFU error"
                )
            }
        }
    }

    private suspend fun enterDfuAndFlash(
        zipBytes: ByteArray,
        includeBle: Boolean,
        onStatus: (String, Float?) -> Unit
    ) {
        val (dat, bin) = DfuManifestValidator.unpackAndValidate(zipBytes)
        val currentState = _state.value
        val previousType = (currentState as? ConnectionUiState.Connected)?.device?.type

        if (currentState is ConnectionUiState.Connected) {
            onStatus("Rebooting Chameleon into DFU bootloader...", null)
            currentState.protocol.enterDfuMode()
            delay(300L)
            disconnect(manual = false)
            delay(2000L)
        }

        val dfuClient: DfuClient
        if (_state.value is ConnectionUiState.DfuMode) {
            dfuClient = (_state.value as ConnectionUiState.DfuMode).dfuClient
        } else {
            var dfuDevice: DiscoveredChameleon? = null
            for (attempt in 1..12) {
                onStatus("Searching for DFU bootloader (attempt $attempt/12)...", null)
                val found = scanDevices(includeBle = includeBle, onlyDfu = true, autoConnectIfSingle = false)
                dfuDevice = if (previousType == ConnectionType.USB) {
                    found.firstOrNull { it.type == ConnectionType.USB } ?: found.firstOrNull()
                } else {
                    found.firstOrNull { it.type == ConnectionType.BLE } ?: found.firstOrNull()
                }
                if (dfuDevice != null) break
                delay(700L)
            }
            if (dfuDevice == null) {
                throw IllegalStateException(
                    "Chameleon DFU device not found. Wait a moment, verify USB/BLE is active, or scan on the Device tab."
                )
            }
            onStatus("Connecting to ${dfuDevice.name} (${dfuDevice.type.label})...", null)
            if (!connect(dfuDevice)) {
                throw IllegalStateException("Failed to connect to DFU device ${dfuDevice.name}")
            }
            val dfuState = _state.value as? ConnectionUiState.DfuMode
                ?: throw IllegalStateException("Device did not enter DFU mode")
            dfuClient = dfuState.dfuClient
        }

        onStatus("Flashing firmware...", 0f)
        dfuClient.flashAll(dat, bin) { p ->
            val st = _state.value
            if (st is ConnectionUiState.DfuMode) {
                _state.value = st.copy(progress = p, statusMessage = "Flashing ${(p * 100).toInt()}%")
            }
            onStatus("Flashing firmware (${(p * 100).toInt()}%)...", p)
        }
        onStatus("Firmware flashed! Rebooting Chameleon...", 1f)
        delay(800L)
        disconnect(manual = false)
    }
}
