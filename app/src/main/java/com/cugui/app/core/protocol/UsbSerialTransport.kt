package com.cugui.app.core.protocol

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.cugui.app.core.model.ChameleonDevice
import com.cugui.app.core.model.ConnectionType
import com.cugui.app.core.model.DiscoveredChameleon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

class UsbSerialTransport(private val context: Context) : ChameleonTransport {

    companion object {
        private const val TAG = "USB"
        private const val ACTION_USB_PERMISSION = "com.cugui.app.USB_PERMISSION"

        const val VID_PROXGRIND = 0x6868
        const val PID_CHAMELEON = 0x8686
        const val VID_NORDIC_DFU = 0x1915
        const val PID_NORDIC_DFU = 0x521F

        private const val USB_RECIP_INTERFACE = 0x01
        private const val USB_TYPE_CLASS = 0x20
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val deviceMap = ConcurrentHashMap<String, UsbDevice>()

    private var connection: UsbDeviceConnection? = null
    private var controlInterface: UsbInterface? = null
    private var dataInterface: UsbInterface? = null
    private var inEndpoint: UsbEndpoint? = null
    private var outEndpoint: UsbEndpoint? = null
    private var readJob: Job? = null
    private var currentUsbDevice: UsbDevice? = null

    @Volatile private var dataListener: ((ByteArray) -> Unit)? = null
    @Volatile private var disconnectListener: (() -> Unit)? = null
    @Volatile private var permissionDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var receiverRegistered = false

    override val connectionType: ConnectionType = ConnectionType.USB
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

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    permissionDeferred?.takeIf { !it.isCompleted }?.complete(granted)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val detached = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (detached != null && detached.deviceName == currentUsbDevice?.deviceName) {
                        AppLogger.w(TAG, "USB device detached")
                        disconnectSync(notify = true)
                    }
                }
            }
        }
    }

    private fun ensureReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    override fun setDataListener(listener: ((ByteArray) -> Unit)?) {
        dataListener = listener
    }

    override fun setDisconnectListener(listener: (() -> Unit)?) {
        disconnectListener = listener
    }

    override suspend fun scan(onlyDfu: Boolean, durationMs: Long): List<DiscoveredChameleon> = withContext(Dispatchers.IO) {
        val manager = usbManager ?: return@withContext emptyList()
        deviceMap.clear()
        val results = mutableListOf<DiscoveredChameleon>()
        for ((_, dev) in manager.deviceList) {
            val isChameleonApp = dev.vendorId == VID_PROXGRIND && dev.productId == PID_CHAMELEON
            val isChameleonDfu = dev.vendorId == VID_NORDIC_DFU
            val isProxgrind = dev.manufacturerName?.contains("Proxgrind", ignoreCase = true) == true
            if (!isChameleonApp && !isChameleonDfu && !isProxgrind) continue

            val dfuMode = isChameleonDfu
            if (onlyDfu && !dfuMode) continue

            val prod = dev.productName ?: ""
            val type = when {
                prod.contains("Ultra", ignoreCase = true) -> ChameleonDevice.ULTRA
                prod.contains("Lite", ignoreCase = true) -> ChameleonDevice.LITE
                else -> ChameleonDevice.ULTRA
            }

            deviceMap[dev.deviceName] = dev
            results.add(
                DiscoveredChameleon(
                    id = dev.deviceName,
                    name = prod.ifEmpty { "${type.displayName} USB" },
                    device = type,
                    type = ConnectionType.USB,
                    isDfu = dfuMode
                )
            )
        }
        return@withContext results
    }

    override suspend fun connect(device: DiscoveredChameleon): Boolean = withContext(Dispatchers.IO) {
        disconnect()
        ensureReceiver()
        val manager = usbManager ?: return@withContext false
        val usbDev = deviceMap[device.id] ?: manager.deviceList.values.firstOrNull { it.deviceName == device.id }
            ?: return@withContext false

        if (!manager.hasPermission(usbDev)) {
            val def = CompletableDeferred<Boolean>()
            permissionDeferred = def
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION), flags)
            manager.requestPermission(usbDev, pi)
            val granted = withTimeoutOrNull(20000L) { def.await() } ?: false
            if (!granted) {
                AppLogger.w(TAG, "USB permission denied")
                return@withContext false
            }
        }

        val conn = manager.openDevice(usbDev) ?: return@withContext false

        // Find CDC control + data interfaces
        var ctrlIf: UsbInterface? = null
        var dataIf: UsbInterface? = null
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null

        for (i in 0 until usbDev.interfaceCount) {
            val iface = usbDev.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM) {
                ctrlIf = iface
            }
            var candidateIn: UsbEndpoint? = null
            var candidateOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) candidateIn = ep
                    else candidateOut = ep
                }
            }
            if (candidateIn != null && candidateOut != null) {
                dataIf = iface
                epIn = candidateIn
                epOut = candidateOut
                break
            }
        }

        if (dataIf == null || epIn == null || epOut == null) {
            conn.close()
            AppLogger.e(TAG, "No bulk CDC data endpoints found")
            return@withContext false
        }

        if (ctrlIf != null) conn.claimInterface(ctrlIf, true)
        if (!conn.claimInterface(dataIf, true)) {
            ctrlIf?.let { conn.releaseInterface(it) }
            conn.close()
            return@withContext false
        }

        val ctrlIdx = ctrlIf?.id ?: dataIf.id
        // Set 115200 8N1
        val lineCoding = byteArrayOf(
            (115200 and 0xFF).toByte(),
            ((115200 shr 8) and 0xFF).toByte(),
            ((115200 shr 16) and 0xFF).toByte(),
            ((115200 shr 24) and 0xFF).toByte(),
            0x00, // 1 stop bit
            0x00, // no parity
            0x08  // 8 data bits
        )
        conn.controlTransfer(USB_TYPE_CLASS or USB_RECIP_INTERFACE, SET_LINE_CODING, 0, ctrlIdx, lineCoding, lineCoding.size, 1000)
        // Set DTR + RTS
        conn.controlTransfer(USB_TYPE_CLASS or USB_RECIP_INTERFACE, SET_CONTROL_LINE_STATE, 0x03, ctrlIdx, null, 0, 1000)

        connection = conn
        controlInterface = ctrlIf
        dataInterface = dataIf
        inEndpoint = epIn
        outEndpoint = epOut
        currentUsbDevice = usbDev
        deviceType = device.device
        isDfu = device.isDfu
        deviceAddress = device.id
        deviceName = device.name
        isConnected = true

        readJob = scope.launch {
            val buf = ByteArray(maxOf(epIn.maxPacketSize, 512))
            while (isActive && isConnected) {
                val len = conn.bulkTransfer(epIn, buf, buf.size, 250)
                if (len > 0) {
                    dataListener?.invoke(buf.copyOf(len))
                } else if (len < 0) {
                    // Timeout returns -1 on some devices; only break if connection is closed
                    if (!isConnected) break
                }
            }
        }

        AppLogger.i(TAG, "Connected via USB OTG to ${device.name}")
        return@withContext true
    }

    @Suppress("DEPRECATION")
    override suspend fun write(data: ByteArray, firmwarePacket: Boolean): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val conn = connection ?: return@withContext false
            val ep = outEndpoint ?: return@withContext false
            if (!isConnected) return@withContext false

            var offset = 0
            while (offset < data.size) {
                val chunkSize = minOf(data.size - offset, 4096)
                val slice = if (offset == 0 && chunkSize == data.size) data else data.copyOfRange(offset, offset + chunkSize)
                val sent = conn.bulkTransfer(ep, slice, slice.size, 2000)
                if (sent <= 0) {
                    AppLogger.e(TAG, "USB write failed ($sent)")
                    return@withContext false
                }
                offset += sent
            }
            return@withContext true
        }
    }

    override suspend fun disconnect() {
        disconnectSync(notify = false)
    }

    private fun disconnectSync(notify: Boolean) {
        val wasConnected = isConnected
        isConnected = false
        isDfu = false
        deviceType = ChameleonDevice.NONE
        deviceAddress = ""
        deviceName = "None"
        currentUsbDevice = null

        readJob?.cancel()
        readJob = null

        try {
            dataInterface?.let { connection?.releaseInterface(it) }
            controlInterface?.let { connection?.releaseInterface(it) }
        } catch (_: Throwable) {
        }
        try {
            connection?.close()
        } catch (_: Throwable) {
        }
        connection = null
        dataInterface = null
        controlInterface = null
        inEndpoint = null
        outEndpoint = null

        if (wasConnected && notify) {
            disconnectListener?.invoke()
        }
    }
}
