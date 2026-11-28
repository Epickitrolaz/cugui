package com.cugui.app.core.protocol

import com.cugui.app.core.model.ChameleonDevice
import com.cugui.app.core.model.ConnectionType
import com.cugui.app.core.model.DiscoveredChameleon
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val timestamp: String,
    val level: String,
    val tag: String,
    val message: String
)

object AppLogger {
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(level: String, tag: String, message: String) {
        val entry = LogEntry(
            timestamp = fmt.format(Date()),
            level = level,
            tag = tag,
            message = message
        )
        val current = _logs.value
        _logs.value = if (current.size >= 400) current.drop(current.size - 399) + entry else current + entry
    }

    fun d(tag: String, msg: String) = log("D", tag, msg)
    fun i(tag: String, msg: String) = log("I", tag, msg)
    fun w(tag: String, msg: String) = log("W", tag, msg)
    fun e(tag: String, msg: String) = log("E", tag, msg)

    @Synchronized
    fun clear() {
        _logs.value = emptyList()
    }
}

interface ChameleonTransport {
    val connectionType: ConnectionType
    val deviceType: ChameleonDevice
    val isDfu: Boolean
    val isConnected: Boolean
    val deviceAddress: String
    val deviceName: String

    suspend fun scan(onlyDfu: Boolean = false, durationMs: Long = 2200L): List<DiscoveredChameleon>
    suspend fun connect(device: DiscoveredChameleon): Boolean
    suspend fun disconnect()
    suspend fun write(data: ByteArray, firmwarePacket: Boolean = false): Boolean

    fun setDataListener(listener: ((ByteArray) -> Unit)?)
    fun setDisconnectListener(listener: (() -> Unit)?)
}
