package com.cugui.app.core.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.cugui.app.core.model.ChameleonDevice
import com.cugui.app.core.model.ConnectionType
import com.cugui.app.core.model.DiscoveredChameleon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@SuppressLint("MissingPermission")
class BleTransport(private val context: Context) : ChameleonTransport {

    companion object {
        private const val TAG = "BLE"
        val NRF_UART_SERVICE: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NRF_UART_RX: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val NRF_UART_TX: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")

        val DFU_SERVICE: UUID = UUID.fromString("0000FE59-0000-1000-8000-00805F9B34FB")
        val DFU_CONTROL: UUID = UUID.fromString("8EC90001-F315-4F60-9FB8-838830DAEA50")
        val DFU_FIRMWARE: UUID = UUID.fromString("8EC90002-F315-4F60-9FB8-838830DAEA50")

        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val discoveredMap = ConcurrentHashMap<String, Pair<BluetoothDevice, DiscoveredChameleon>>()
    private val scanMutex = Mutex()
    private val writeMutex = Mutex()

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var firmwareChar: BluetoothGattCharacteristic? = null

    private var maxWriteChunkSize: Int = 20
    @Volatile private var dataListener: ((ByteArray) -> Unit)? = null
    @Volatile private var disconnectListener: (() -> Unit)? = null

    private var connectDeferred: CompletableDeferred<Boolean>? = null
    private var servicesDeferred: CompletableDeferred<Boolean>? = null
    private var mtuDeferred: CompletableDeferred<Int>? = null
    private var descriptorWriteDeferred: CompletableDeferred<Boolean>? = null
    private var charWriteDeferred: CompletableDeferred<Boolean>? = null

    override val connectionType: ConnectionType = ConnectionType.BLE
    @Volatile override var deviceType: ChameleonDevice = ChameleonDevice.NONE
        private set
    @Volatile override var isDfu: Boolean = false
        private set
    @Volatile override var isConnected: Boolean = false
        private set
    @Volatile override var deviceAddress: String = ""
        private set
    @Volatile override var deviceName: String = "None"
        private set

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    override fun setDataListener(listener: ((ByteArray) -> Unit)?) {
        dataListener = listener
    }

    override fun setDisconnectListener(listener: (() -> Unit)?) {
        disconnectListener = listener
    }

    override suspend fun scan(onlyDfu: Boolean, durationMs: Long): List<DiscoveredChameleon> = scanMutex.withLock {
        val btAdapter = adapter ?: return emptyList()
        if (!btAdapter.isEnabled) return emptyList()
        val scanner = btAdapter.bluetoothLeScanner ?: return emptyList()

        val found = ConcurrentHashMap<String, DiscoveredChameleon>()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            private fun handleResult(result: ScanResult) {
                val dev = result.device ?: return
                val name = result.scanRecord?.deviceName ?: dev.name ?: ""
                val uuids = result.scanRecord?.serviceUuids.orEmpty()
                val parsed = classifyDevice(dev.address, name, uuids, result.rssi) ?: return
                if (!onlyDfu || parsed.isDfu) {
                    found[dev.address] = parsed
                }
                discoveredMap[dev.address] = dev to parsed
            }

            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::handleResult)
            }

            override fun onScanFailed(errorCode: Int) {
                AppLogger.w(TAG, "BLE scan failed with code $errorCode")
            }
        }

        try {
            // Unfiltered low-latency scan + software filter avoids missing DFU bootloaders
            // whose 16-bit FE59 UUID or CU-/CL- name arrives in the scan response.
            scanner.startScan(null, settings, callback)
            delay(durationMs)
        } catch (t: Throwable) {
            AppLogger.e(TAG, "BLE scan error: ${t.message}")
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: Throwable) {
            }
        }

        return found.values.sortedByDescending { it.rssi ?: -100 }
    }

    private fun classifyDevice(
        address: String,
        rawName: String,
        uuids: List<ParcelUuid>,
        rssi: Int
    ): DiscoveredChameleon? {
        val name = rawName.trim()
        val hasDfuUuid = uuids.any {
            it.uuid == DFU_SERVICE || it.uuid.toString().startsWith("0000fe59", ignoreCase = true)
        }
        val (devType, dfuMode) = when {
            name.startsWith("CU-", ignoreCase = true) -> ChameleonDevice.ULTRA to true
            name.startsWith("CL-", ignoreCase = true) -> ChameleonDevice.LITE to true
            hasDfuUuid -> {
                val type = if (name.contains("Lite", ignoreCase = true)) ChameleonDevice.LITE else ChameleonDevice.ULTRA
                type to true
            }
            name.startsWith("ChameleonUltra", ignoreCase = true) -> ChameleonDevice.ULTRA to false
            name.startsWith("ChameleonLite", ignoreCase = true) -> ChameleonDevice.LITE to false
            else -> return null
        }
        return DiscoveredChameleon(
            id = address,
            name = name.ifEmpty { if (dfuMode) "Chameleon DFU ($address)" else "${devType.displayName} ($address)" },
            device = devType,
            type = ConnectionType.BLE,
            isDfu = dfuMode,
            rssi = rssi
        )
    }

    private fun refreshGattCache(g: BluetoothGatt) {
        runCatching {
            val refreshMethod = g.javaClass.getMethod("refresh")
            refreshMethod.invoke(g)
        }
    }

    override suspend fun connect(device: DiscoveredChameleon): Boolean {
        disconnect()
        val btAdapter = adapter ?: return false
        if (!btAdapter.isEnabled) return false

        val btDevice = discoveredMap[device.id]?.first ?: try {
            btAdapter.getRemoteDevice(device.id)
        } catch (_: IllegalArgumentException) {
            return false
        }

        for (attempt in 1..3) {
            AppLogger.i(TAG, "Connecting to ${device.name} (${device.id}), attempt $attempt/3")
            val ok = connectAttempt(btDevice, device)
            if (ok) return true
            disconnectInternal(notifyListener = false)
            delay(400)
        }
        return false
    }

    private suspend fun connectAttempt(btDevice: BluetoothDevice, target: DiscoveredChameleon): Boolean {
        val connDef = CompletableDeferred<Boolean>()
        val svcDef = CompletableDeferred<Boolean>()
        connectDeferred = connDef
        servicesDeferred = svcDef
        maxWriteChunkSize = 20

        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                AppLogger.d(TAG, "GATT state=$newState status=$status")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (!connDef.isCompleted) connDef.complete(false)
                    if (!svcDef.isCompleted) svcDef.complete(false)
                    if (isConnected) {
                        isConnected = false
                        disconnectListener?.invoke()
                    }
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    refreshGattCache(g)
                    if (!connDef.isCompleted) connDef.complete(true)
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!connDef.isCompleted) connDef.complete(false)
                    if (!svcDef.isCompleted) svcDef.complete(false)
                    if (isConnected) {
                        isConnected = false
                        disconnectListener?.invoke()
                    }
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (!svcDef.isCompleted) {
                    svcDef.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                AppLogger.d(TAG, "Negotiated BLE MTU=$mtu status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                    maxWriteChunkSize = (mtu - 3).coerceIn(20, 244)
                }
                mtuDeferred?.takeIf { !it.isCompleted }?.complete(mtu)
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                descriptorWriteDeferred?.takeIf { !it.isCompleted }?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                charWriteDeferred?.takeIf { !it.isCompleted }?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                dataListener?.invoke(value)
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                dataListener?.invoke(value)
            }
        }

        val createdGatt = btDevice.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            ?: return false
        gatt = createdGatt

        val connected = withTimeoutOrNull(8000L) { connDef.await() } ?: false
        if (!connected) return false

        delay(300)
        refreshGattCache(createdGatt)
        delay(100)
        if (!createdGatt.discoverServices()) return false
        val discovered = withTimeoutOrNull(8000L) { svcDef.await() } ?: false
        if (!discovered) return false

        val mtuDef = CompletableDeferred<Int>()
        mtuDeferred = mtuDef
        if (createdGatt.requestMtu(517)) {
            withTimeoutOrNull(2500L) { mtuDef.await() }
        }

        if (target.isDfu) {
            val service = createdGatt.getService(DFU_SERVICE) ?: return false
            val ctrl = service.getCharacteristic(DFU_CONTROL) ?: return false
            val fw = service.getCharacteristic(DFU_FIRMWARE) ?: return false
            txChar = ctrl
            rxChar = ctrl
            firmwareChar = fw
            if (!enableNotifications(createdGatt, ctrl)) return false
        } else {
            val service = createdGatt.getService(NRF_UART_SERVICE) ?: return false
            val rx = service.getCharacteristic(NRF_UART_RX) ?: return false
            val tx = service.getCharacteristic(NRF_UART_TX) ?: return false
            rxChar = rx
            txChar = tx
            firmwareChar = null
            if (!enableNotifications(createdGatt, tx)) return false
        }

        deviceType = target.device
        isDfu = target.isDfu
        deviceAddress = target.id
        deviceName = target.name
        isConnected = true
        AppLogger.i(TAG, "Connected to ${target.name} (MTU chunk=$maxWriteChunkSize, DFU=${target.isDfu})")
        return true
    }

    private suspend fun enableNotifications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        if (!g.setCharacteristicNotification(characteristic, true)) return false
        val cccd = characteristic.getDescriptor(CCCD_UUID) ?: return true
        val def = CompletableDeferred<Boolean>()
        descriptorWriteDeferred = def

        val cccdValue = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
            (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
        ) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, cccdValue) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = cccdValue
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        if (!started) return false
        return withTimeoutOrNull(4000L) { def.await() } ?: false
    }

    override suspend fun write(data: ByteArray, firmwarePacket: Boolean): Boolean = writeMutex.withLock {
        val g = gatt ?: return false
        if (!isConnected) return false
        val targetChar = if (firmwarePacket) firmwareChar else rxChar
        targetChar ?: return false
        val writeType = if (firmwarePacket) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + maxWriteChunkSize, data.size)
            val chunk = data.copyOfRange(offset, end)
            val ok = writeChunk(g, targetChar, chunk, writeType)
            if (!ok) return false
            offset = end
        }
        return true
    }

    private suspend fun writeChunk(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        chunk: ByteArray,
        writeType: Int
    ): Boolean {
        val def = CompletableDeferred<Boolean>()
        charWriteDeferred = def

        val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(characteristic, chunk, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = chunk
            @Suppress("DEPRECATION")
            g.writeCharacteristic(characteristic)
        }
        if (!initiated) return false
        return withTimeoutOrNull(4000L) { def.await() } ?: false
    }

    override suspend fun disconnect() {
        disconnectInternal(notifyListener = false)
    }

    private fun disconnectInternal(notifyListener: Boolean) {
        val wasConnected = isConnected
        isConnected = false
        isDfu = false
        deviceType = ChameleonDevice.NONE
        deviceAddress = ""
        deviceName = "None"
        rxChar = null
        txChar = null
        firmwareChar = null

        connectDeferred?.takeIf { !it.isCompleted }?.complete(false)
        servicesDeferred?.takeIf { !it.isCompleted }?.complete(false)
        mtuDeferred?.takeIf { !it.isCompleted }?.complete(23)
        descriptorWriteDeferred?.takeIf { !it.isCompleted }?.complete(false)
        charWriteDeferred?.takeIf { !it.isCompleted }?.complete(false)

        try {
            gatt?.disconnect()
        } catch (_: Throwable) {
        }
        try {
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null

        if (wasConnected && notifyListener) {
            disconnectListener?.invoke()
        }
    }
}
