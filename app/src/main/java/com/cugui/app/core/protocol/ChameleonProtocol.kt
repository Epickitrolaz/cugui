package com.cugui.app.core.protocol

import com.cugui.app.core.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

class ChameleonCommandException(message: String, val status: Int? = null) : Exception(message)

class ChameleonProtocol(private val transport: ChameleonTransport) {
    companion object {
        private const val TAG = "Proto"
    }

    private val parser = ChameleonFrameParser { err ->
        AppLogger.w(TAG, "Frame resync: $err")
    }
    private val commandMutex = Mutex()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<ChameleonMessage>>()

    init {
        transport.setDataListener { bytes ->
            val frames = parser.feed(bytes)
            for (msg in frames) {
                AppLogger.d(TAG, "RX cmd=${msg.command} status=0x${msg.status.toString(16)} len=${msg.data.size}")
                val waiter = pending.remove(msg.command)
                if (waiter != null && !waiter.isCompleted) {
                    waiter.complete(msg)
                }
            }
        }
    }

    fun resetState() {
        parser.reset()
        pending.values.forEach { it.cancel() }
        pending.clear()
    }

    suspend fun sendCommand(
        cmd: ChameleonCommand,
        data: ByteArray? = null,
        timeoutMs: Long = 5000L,
        skipReceive: Boolean = false
    ): ChameleonMessage? = sendRawCommand(cmd.value, data, timeoutMs, skipReceive)

    suspend fun sendRawCommand(
        command: Int,
        data: ByteArray? = null,
        timeoutMs: Long = 5000L,
        skipReceive: Boolean = false
    ): ChameleonMessage? = commandMutex.withLock {
        if (!transport.isConnected) {
            throw ChameleonCommandException("Not connected to device")
        }
        val frame = ChameleonFrameParser.encodeFrame(command, 0, data)
        AppLogger.d(TAG, "TX cmd=$command len=${data?.size ?: 0}")

        if (skipReceive) {
            try {
                transport.write(frame)
            } catch (_: Throwable) {
            }
            return@withLock null
        }

        val deferred = CompletableDeferred<ChameleonMessage>()
        pending.remove(command)?.cancel()
        pending[command] = deferred

        val written = transport.write(frame)
        if (!written) {
            pending.remove(command)
            throw ChameleonCommandException("Failed to write command $command to transport")
        }

        return@withLock try {
            withTimeout(timeoutMs) {
                deferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            pending.remove(command)
            throw ChameleonCommandException("Command $command timed out after ${timeoutMs}ms")
        }
    }

    private fun requireMsg(msg: ChameleonMessage?, cmd: ChameleonCommand): ChameleonMessage {
        return msg ?: throw ChameleonCommandException("No response for ${cmd.name}")
    }

    private fun requireSuccess(msg: ChameleonMessage?, cmd: ChameleonCommand): ChameleonMessage {
        val resp = requireMsg(msg, cmd)
        if (resp.status !in setOf(0x00, 0x40, 0x68)) {
            throw ChameleonCommandException("${cmd.name} failed (status 0x${resp.status.toString(16)})", resp.status)
        }
        return resp
    }

    // ---- Device Info & Settings ----

    suspend fun getFirmwareVersion(): FirmwareVersion {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_APP_VERSION), ChameleonCommand.GET_APP_VERSION)
        if (resp.data.size < 2) throw ChameleonCommandException("Invalid firmware version payload")
        val legacy = resp.data[0].toInt() == 0 && resp.data[1].toInt() == 1
        return FirmwareVersion(
            legacyProtocol = legacy,
            version = if (legacy) 256 else ByteUtils.bytesToU16BE(resp.data, 0)
        )
    }

    suspend fun getDeviceType(): ChameleonDevice {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_DEVICE_TYPE), ChameleonCommand.GET_DEVICE_TYPE)
        return if (resp.data.isNotEmpty() && resp.data[0].toInt() == 0) ChameleonDevice.ULTRA else ChameleonDevice.LITE
    }

    suspend fun getDeviceChipId(): String {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_DEVICE_CHIP_ID), ChameleonCommand.GET_DEVICE_CHIP_ID)
        return ByteUtils.bytesToHex(resp.data)
    }

    suspend fun getDeviceBleAddress(): String {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_DEVICE_BLE_ADDRESS), ChameleonCommand.GET_DEVICE_BLE_ADDRESS)
        return ByteUtils.bytesToHex(resp.data, spaced = true).replace(' ', ':')
    }

    suspend fun getGitCommitHash(): String {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_GIT_VERSION), ChameleonCommand.GET_GIT_VERSION)
        return resp.data.decodeToString().trim('\u0000', ' ')
    }

    suspend fun getDeviceCapabilities(): List<Int> {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_DEVICE_CAPABILITIES), ChameleonCommand.GET_DEVICE_CAPABILITIES)
        val out = ArrayList<Int>(resp.data.size / 2)
        var i = 0
        while (i + 1 < resp.data.size) {
            out.add(ByteUtils.bytesToU16BE(resp.data, i))
            i += 2
        }
        return out
    }

    suspend fun getBatteryCharge(): BatteryCharge {
        val caps = runCatching { getDeviceCapabilities() }.getOrDefault(emptyList())
        val extended = caps.contains(ChameleonCommand.GET_BATTERY_CHARGE_EX.value)
        val cmd = if (extended) ChameleonCommand.GET_BATTERY_CHARGE_EX else ChameleonCommand.GET_BATTERY_CHARGE
        val resp = requireMsg(sendCommand(cmd), cmd)
        if (resp.data.size < 3) throw ChameleonCommandException("Invalid battery payload")
        val voltage = ByteUtils.bytesToU16BE(resp.data, 0)
        val percent = resp.data[2].toInt() and 0xFF
        val condition = if (extended && resp.data.size >= 4) {
            when (resp.data[3].toInt() and 0xFF) {
                0 -> BatteryCondition.CRITICAL
                1 -> BatteryCondition.LOW
                2 -> BatteryCondition.FAIR
                3 -> BatteryCondition.GOOD
                4 -> BatteryCondition.EXCELLENT
                else -> BatteryCondition.UNKNOWN
            }
        } else null
        return BatteryCharge(voltageMv = voltage, percent = percent, condition = condition)
    }

    suspend fun isReaderDeviceMode(): Boolean {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_DEVICE_MODE), ChameleonCommand.GET_DEVICE_MODE)
        return resp.data.isNotEmpty() && resp.data[0].toInt() == 1
    }

    suspend fun setReaderDeviceMode(readerMode: Boolean) {
        requireSuccess(
            sendCommand(ChameleonCommand.CHANGE_DEVICE_MODE, byteArrayOf(if (readerMode) 1 else 0)),
            ChameleonCommand.CHANGE_DEVICE_MODE
        )
    }

    suspend fun getAnimationMode(): AnimationSetting {
        val resp = requireSuccess(sendCommand(ChameleonCommand.GET_ANIMATION_MODE), ChameleonCommand.GET_ANIMATION_MODE)
        return AnimationSetting.fromValue(resp.data.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
    }

    suspend fun getButtonConfig(button: ButtonType, longPress: Boolean = false): ButtonConfig {
        val cmd = if (longPress) ChameleonCommand.GET_LONG_BUTTON_PRESS_CONFIG else ChameleonCommand.GET_BUTTON_PRESS_CONFIG
        val resp = requireSuccess(sendCommand(cmd, byteArrayOf(button.value.toByte())), cmd)
        return ButtonConfig.fromValue(resp.data.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
    }

    suspend fun getSleepTimeout(): Int {
        val resp = requireSuccess(sendCommand(ChameleonCommand.GET_SLEEP_TIMEOUT), ChameleonCommand.GET_SLEEP_TIMEOUT)
        return resp.data.firstOrNull()?.toInt()?.and(0xFF) ?: 8
    }

    suspend fun getBlePairEnabled(): Boolean {
        val resp = requireSuccess(sendCommand(ChameleonCommand.BLE_GET_PAIR_ENABLE), ChameleonCommand.BLE_GET_PAIR_ENABLE)
        return resp.data.firstOrNull()?.toInt() == 1
    }

    suspend fun getBleConnectKey(): String {
        val resp = requireSuccess(sendCommand(ChameleonCommand.BLE_GET_CONNECT_KEY), ChameleonCommand.BLE_GET_CONNECT_KEY)
        return resp.data.decodeToString().trim('\u0000')
    }

    suspend fun getDeviceSettings(): DeviceSettings {
        val caps = runCatching { getDeviceCapabilities() }.getOrDefault(emptyList())
        val longPress = runCatching {
            if (caps.isEmpty() || caps.contains(ChameleonCommand.GET_LONG_PRESS_THRESHOLD.value)) getLongPressThreshold() else null
        }.getOrNull()

        val bulkResp = runCatching {
            requireSuccess(sendCommand(ChameleonCommand.GET_DEVICE_SETTINGS), ChameleonCommand.GET_DEVICE_SETTINGS)
        }.getOrNull()

        if (bulkResp != null && bulkResp.data.size >= 13) {
            val wakeTime = if (bulkResp.data.size >= 14) {
                bulkResp.data[13].toInt() and 0xFF
            } else {
                runCatching {
                    if (caps.isEmpty() || caps.contains(ChameleonCommand.GET_SLEEP_TIMEOUT.value)) getSleepTimeout() else null
                }.getOrNull()
            }
            return DeviceSettings(
                animation = AnimationSetting.fromValue(bulkResp.data[1].toInt() and 0xFF),
                aPress = ButtonConfig.fromValue(bulkResp.data[2].toInt() and 0xFF),
                bPress = ButtonConfig.fromValue(bulkResp.data[3].toInt() and 0xFF),
                aLongPress = ButtonConfig.fromValue(bulkResp.data[4].toInt() and 0xFF),
                bLongPress = ButtonConfig.fromValue(bulkResp.data[5].toInt() and 0xFF),
                pairingEnabled = bulkResp.data[6].toInt() == 1,
                pairingKey = bulkResp.data.copyOfRange(7, 13).decodeToString().trim('\u0000'),
                wakeTimeSeconds = wakeTime,
                longPressThresholdMs = longPress
            )
        }

        // Fallback for older firmware without GET_DEVICE_SETTINGS
        val anim = getAnimationMode()
        val aPress = runCatching { getButtonConfig(ButtonType.A, false) }.getOrDefault(ButtonConfig.DISABLE)
        val bPress = runCatching { getButtonConfig(ButtonType.B, false) }.getOrDefault(ButtonConfig.DISABLE)
        val aLong = runCatching { getButtonConfig(ButtonType.A, true) }.getOrDefault(ButtonConfig.DISABLE)
        val bLong = runCatching { getButtonConfig(ButtonType.B, true) }.getOrDefault(ButtonConfig.DISABLE)
        val pairEn = runCatching { getBlePairEnabled() }.getOrDefault(false)
        val pairKey = runCatching { getBleConnectKey() }.getOrDefault("123456")
        val sleep = runCatching { getSleepTimeout() }.getOrNull()
        return DeviceSettings(
            animation = anim,
            aPress = aPress,
            bPress = bPress,
            aLongPress = aLong,
            bLongPress = bLong,
            pairingEnabled = pairEn,
            pairingKey = pairKey,
            wakeTimeSeconds = sleep,
            longPressThresholdMs = longPress
        )
    }

    suspend fun setAnimationMode(animation: AnimationSetting) {
        requireSuccess(
            sendCommand(ChameleonCommand.SET_ANIMATION_MODE, byteArrayOf(animation.value.toByte())),
            ChameleonCommand.SET_ANIMATION_MODE
        )
    }

    suspend fun setButtonConfig(button: ButtonType, config: ButtonConfig, longPress: Boolean = false) {
        val cmd = if (longPress) ChameleonCommand.SET_LONG_BUTTON_PRESS_CONFIG else ChameleonCommand.SET_BUTTON_PRESS_CONFIG
        requireSuccess(sendCommand(cmd, byteArrayOf(button.value.toByte(), config.value.toByte())), cmd)
    }

    suspend fun setSleepTimeout(seconds: Int) {
        requireSuccess(
            sendCommand(ChameleonCommand.SET_SLEEP_TIMEOUT, byteArrayOf((seconds and 0xFF).toByte())),
            ChameleonCommand.SET_SLEEP_TIMEOUT
        )
    }

    suspend fun getLongPressThreshold(): Int {
        val resp = requireSuccess(sendCommand(ChameleonCommand.GET_LONG_PRESS_THRESHOLD), ChameleonCommand.GET_LONG_PRESS_THRESHOLD)
        return ByteUtils.bytesToU16BE(resp.data, 0)
    }

    suspend fun setLongPressThreshold(ms: Int) {
        requireSuccess(
            sendCommand(ChameleonCommand.SET_LONG_PRESS_THRESHOLD, ByteUtils.u16ToBytesBE(ms)),
            ChameleonCommand.SET_LONG_PRESS_THRESHOLD
        )
    }

    suspend fun setBlePairEnabled(enabled: Boolean) {
        requireSuccess(
            sendCommand(ChameleonCommand.BLE_SET_PAIR_ENABLE, byteArrayOf(if (enabled) 1 else 0)),
            ChameleonCommand.BLE_SET_PAIR_ENABLE
        )
    }

    suspend fun setBleConnectKey(key: String) {
        requireSuccess(
            sendCommand(ChameleonCommand.BLE_SET_CONNECT_KEY, key.encodeToByteArray()),
            ChameleonCommand.BLE_SET_CONNECT_KEY
        )
    }

    suspend fun clearBleBondedDevices() {
        sendCommand(ChameleonCommand.BLE_CLEAR_BONDED_DEVICES, skipReceive = true)
    }

    suspend fun saveSettings() {
        requireSuccess(sendCommand(ChameleonCommand.SAVE_SETTINGS), ChameleonCommand.SAVE_SETTINGS)
    }

    suspend fun resetSettings() {
        requireSuccess(sendCommand(ChameleonCommand.RESET_SETTINGS), ChameleonCommand.RESET_SETTINGS)
    }

    suspend fun enterDfuMode() {
        sendCommand(ChameleonCommand.ENTER_BOOTLOADER, skipReceive = true)
    }

    suspend fun factoryReset() {
        sendCommand(ChameleonCommand.FACTORY_RESET, skipReceive = true)
    }

    // ---- Slots ----

    suspend fun getActiveSlot(): Int {
        val resp = requireMsg(sendCommand(ChameleonCommand.GET_ACTIVE_SLOT), ChameleonCommand.GET_ACTIVE_SLOT)
        return resp.data[0].toInt() and 0xFF
    }

    suspend fun activateSlot(slot: Int) {
        sendCommand(ChameleonCommand.SET_ACTIVE_SLOT, byteArrayOf(slot.toByte()))
    }

    suspend fun setSlotType(slot: Int, type: TagType) {
        sendCommand(ChameleonCommand.SET_SLOT_TAG_TYPE, byteArrayOf(slot.toByte(), *ByteUtils.u16ToBytesBE(type.value)))
    }

    suspend fun setDefaultDataToSlot(slot: Int, type: TagType) {
        sendCommand(ChameleonCommand.SET_SLOT_DATA_DEFAULT, byteArrayOf(slot.toByte(), *ByteUtils.u16ToBytesBE(type.value)))
    }

    suspend fun enableSlot(slot: Int, frequency: TagFrequency, enabled: Boolean) {
        sendCommand(ChameleonCommand.SET_SLOT_ENABLE, byteArrayOf(slot.toByte(), frequency.value.toByte(), if (enabled) 1 else 0))
    }

    suspend fun setSlotTagName(slot: Int, name: String, frequency: TagFrequency) {
        val truncated = name.encodeToByteArray().let { if (it.size > 32) it.copyOf(32) else it }
        sendCommand(ChameleonCommand.SET_SLOT_TAG_NICK, byteArrayOf(slot.toByte(), frequency.value.toByte(), *truncated))
    }

    suspend fun getSlotTagName(slot: Int, frequency: TagFrequency): String {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.GET_SLOT_TAG_NICK, byteArrayOf(slot.toByte(), frequency.value.toByte())),
            ChameleonCommand.GET_SLOT_TAG_NICK
        )
        return resp.data.decodeToString().trim('\u0000', ' ')
    }

    suspend fun deleteSlotInfo(slot: Int, frequency: TagFrequency) {
        sendCommand(ChameleonCommand.DELETE_SLOT_INFO, byteArrayOf(slot.toByte(), frequency.value.toByte()))
    }

    suspend fun deleteSlotTagNick(slot: Int, frequency: TagFrequency) {
        sendCommand(ChameleonCommand.DELETE_SLOT_TAG_NICK, byteArrayOf(slot.toByte(), frequency.value.toByte()))
    }

    suspend fun saveSlotData() {
        sendCommand(ChameleonCommand.SAVE_SLOT_NICKS)
    }

    suspend fun getAllSlots(): List<SlotInfo> {
        val activeSlot = getActiveSlot()
        val typesResp = requireMsg(sendCommand(ChameleonCommand.GET_SLOT_INFO), ChameleonCommand.GET_SLOT_INFO)
        val enabledResp = requireMsg(sendCommand(ChameleonCommand.GET_ENABLED_SLOTS), ChameleonCommand.GET_ENABLED_SLOTS)
        val nicksResp = runCatching {
            requireMsg(sendCommand(ChameleonCommand.GET_ALL_SLOT_NICKS), ChameleonCommand.GET_ALL_SLOT_NICKS)
        }.getOrNull()

        val hfNames = MutableList(8) { "" }
        val lfNames = MutableList(8) { "" }
        if (nicksResp != null) {
            var pos = 0
            var idx = 0
            val d = nicksResp.data
            while (pos < d.size && idx < 8) {
                val hfLen = d[pos++].toInt() and 0xFF
                if (hfLen > 0 && pos + hfLen <= d.size) {
                    hfNames[idx] = d.copyOfRange(pos, pos + hfLen).decodeToString()
                }
                pos += hfLen
                if (pos >= d.size) break
                val lfLen = d[pos++].toInt() and 0xFF
                if (lfLen > 0 && pos + lfLen <= d.size) {
                    lfNames[idx] = d.copyOfRange(pos, pos + lfLen).decodeToString()
                }
                pos += lfLen
                idx++
            }
        }

        return List(8) { s ->
            val hfType = if (s * 4 + 1 < typesResp.data.size) {
                TagType.fromValue(ByteUtils.bytesToU16BE(typesResp.data, s * 4))
            } else TagType.UNKNOWN
            val lfType = if (s * 4 + 3 < typesResp.data.size) {
                TagType.fromValue(ByteUtils.bytesToU16BE(typesResp.data, s * 4 + 2))
            } else TagType.UNKNOWN
            val hfEn = if (s * 2 < enabledResp.data.size) enabledResp.data[s * 2].toInt() != 0 else false
            val lfEn = if (s * 2 + 1 < enabledResp.data.size) enabledResp.data[s * 2 + 1].toInt() != 0 else false
            SlotInfo(
                index = s,
                hfType = hfType,
                lfType = lfType,
                hfEnabled = hfEn,
                lfEnabled = lfEn,
                hfName = hfNames[s],
                lfName = lfNames[s],
                isActive = s == activeSlot
            )
        }
    }

    // ---- HF Reader & Mifare Classic ----

    suspend fun scan14443aTag(): CardData? {
        val resp = requireMsg(sendCommand(ChameleonCommand.SCAN_14A_TAG), ChameleonCommand.SCAN_14A_TAG)
        if (resp.data.isEmpty()) return null
        val uidLen = resp.data[0].toInt() and 0xFF
        if (resp.data.size < uidLen + 5) return null
        val uid = resp.data.copyOfRange(1, 1 + uidLen)
        val atqa = resp.data.copyOfRange(1 + uidLen, 3 + uidLen).reversedArray()
        val sak = resp.data[3 + uidLen].toInt() and 0xFF
        val atsLen = resp.data[4 + uidLen].toInt() and 0xFF
        val atsEnd = minOf(5 + uidLen + atsLen, resp.data.size)
        val ats = resp.data.copyOfRange(5 + uidLen, atsEnd)
        return CardData(uid = uid, atqa = atqa, sak = sak, ats = ats)
    }

    suspend fun detectMf1Support(): Boolean {
        val resp = requireMsg(sendCommand(ChameleonCommand.MF1_SUPPORT_DETECT), ChameleonCommand.MF1_SUPPORT_DETECT)
        return resp.status == 0
    }

    suspend fun getMf1NtLevel(): NTLevel {
        val resp = requireMsg(sendCommand(ChameleonCommand.MF1_NT_LEVEL_DETECT), ChameleonCommand.MF1_NT_LEVEL_DETECT)
        if (resp.data.isEmpty()) return NTLevel.UNKNOWN
        return when (resp.data[0].toInt() and 0xFF) {
            0 -> NTLevel.STATIC
            1 -> NTLevel.WEAK
            2 -> NTLevel.HARD
            else -> NTLevel.UNKNOWN
        }
    }

    suspend fun checkMf1Darkside(): DarksideResult {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_DARKSIDE_ACQUIRE, byteArrayOf(0x61, 0x03, 1, 2), timeoutMs = 60000L),
            ChameleonCommand.MF1_DARKSIDE_ACQUIRE
        )
        val st = if (resp.data.isNotEmpty()) resp.data[0].toInt() and 0xFF else resp.status
        return when (st) {
            0 -> DarksideResult.VULNERABLE
            1 -> DarksideResult.CANT_FIX_NT
            2 -> DarksideResult.LUCK_AUTH_OK
            3 -> DarksideResult.NOT_SENDING_NACK
            4 -> DarksideResult.TAG_CHANGED
            else -> DarksideResult.FIXED
        }
    }

    suspend fun getMf1Darkside(targetBlock: Int, targetKeyType: Int, firstRecover: Boolean, syncMax: Int): DarksideData {
        val resp = requireMsg(
            sendCommand(
                ChameleonCommand.MF1_DARKSIDE_ACQUIRE,
                byteArrayOf(targetKeyType.toByte(), targetBlock.toByte(), if (firstRecover) 1 else 0, syncMax.toByte()),
                timeoutMs = 60000L
            ),
            ChameleonCommand.MF1_DARKSIDE_ACQUIRE
        )
        if (resp.data.isEmpty() || resp.data[0].toInt() != 0 || resp.data.size < 33) {
            throw ChameleonCommandException("Tag is not vulnerable to Darkside")
        }
        val d = resp.data.copyOfRange(1, resp.data.size)
        return DarksideData(
            uid = ByteUtils.bytesToU32BE(d, 0),
            nt1 = ByteUtils.bytesToU32BE(d, 4),
            par = ByteUtils.bytesToU64BE(d, 8),
            ks1 = ByteUtils.bytesToU64BE(d, 16),
            nr = ByteUtils.bytesToU32BE(d, 24),
            ar = ByteUtils.bytesToU32BE(d, 28)
        )
    }

    suspend fun getMf1NtDistance(block: Int, keyType: Int, keyKnown: ByteArray): NTDistance {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_NT_DISTANCE_DETECT, byteArrayOf(keyType.toByte(), block.toByte(), *keyKnown)),
            ChameleonCommand.MF1_NT_DISTANCE_DETECT
        )
        return NTDistance(
            uid = ByteUtils.bytesToU32BE(resp.data, 0),
            distance = ByteUtils.bytesToU32BE(resp.data, 4)
        )
    }

    suspend fun getMf1NestedNonces(
        block: Int,
        keyType: Int,
        knownKey: ByteArray,
        targetBlock: Int,
        targetKeyType: Int,
        level: NTLevel = NTLevel.WEAK,
        slow: Boolean = false
    ): List<NestedNonce> {
        val cmd = when (level) {
            NTLevel.STATIC -> ChameleonCommand.MF1_STATIC_NESTED_ACQUIRE
            NTLevel.HARD -> ChameleonCommand.MF1_HARD_NESTED_ACQUIRE
            else -> ChameleonCommand.MF1_NESTED_ACQUIRE
        }
        val payload = if (level == NTLevel.HARD) {
            byteArrayOf(if (slow) 1 else 0, keyType.toByte(), block.toByte(), *knownKey, targetKeyType.toByte(), targetBlock.toByte())
        } else {
            byteArrayOf(keyType.toByte(), block.toByte(), *knownKey, targetKeyType.toByte(), targetBlock.toByte())
        }
        val resp = requireMsg(sendCommand(cmd, payload, timeoutMs = 30000L), cmd)
        val out = mutableListOf<NestedNonce>()
        var i = if (level == NTLevel.STATIC) 4 else 0
        while (i < resp.data.size) {
            if (level == NTLevel.STATIC) {
                if (i + 8 > resp.data.size) break
                out.add(NestedNonce(ByteUtils.bytesToU32BE(resp.data, i), ByteUtils.bytesToU32BE(resp.data, i + 4), 0))
                i += 8
            } else {
                if (i + 9 > resp.data.size) break
                out.add(NestedNonce(ByteUtils.bytesToU32BE(resp.data, i), ByteUtils.bytesToU32BE(resp.data, i + 4), resp.data[i + 8].toInt() and 0xFF))
                i += 9
            }
        }
        return out
    }

    data class BackdoorNonces(
        val uid: Long,
        val aNonces: List<NestedNonce>,
        val bNonces: List<NestedNonce>,
        val backdoorKey: ByteArray
    )

    suspend fun getMf1StaticEncryptedNestedAcquire(sectorCount: Int = 16, startingSector: Int = 0): BackdoorNonces? {
        for (key in MifareClassicHelper.backdoorKeys) {
            val resp = sendCommand(
                ChameleonCommand.MF1_STATIC_ENCRYPTED_NESTED_ACQUIRE,
                byteArrayOf(*key, sectorCount.toByte(), startingSector.toByte()),
                timeoutMs = 10000L
            ) ?: continue
            if (resp.status == 0 && resp.data.size >= 4) {
                val uid = ByteUtils.bytesToU32BE(resp.data, 0)
                val aNonces = mutableListOf<NestedNonce>()
                val bNonces = mutableListOf<NestedNonce>()
                var i = 4
                while (i + 14 <= resp.data.size) {
                    aNonces.add(
                        NestedNonce(
                            nt = ByteUtils.reconstructFullNt(resp.data, i),
                            ntEnc = ByteUtils.bytesToU32BE(resp.data, i + 3),
                            parity = ByteUtils.parityToInt(resp.data[i + 2].toInt() and 0xFF)
                        )
                    )
                    bNonces.add(
                        NestedNonce(
                            nt = ByteUtils.reconstructFullNt(resp.data, i + 7),
                            ntEnc = ByteUtils.bytesToU32BE(resp.data, i + 10),
                            parity = ByteUtils.parityToInt(resp.data[i + 9].toInt() and 0xFF)
                        )
                    )
                    i += 14
                }
                return BackdoorNonces(uid, aNonces, bNonces, key)
            }
        }
        return null
    }

    suspend fun mf1Auth(block: Int, keyType: Int, key: ByteArray): Boolean {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_CHECK_KEY, byteArrayOf(keyType.toByte(), block.toByte(), *key)),
            ChameleonCommand.MF1_CHECK_KEY
        )
        return resp.status == 0
    }

    suspend fun mf1AuthMultipleKeys(block: Int, keyType: Int, keys: List<ByteArray>): ByteArray? {
        val payload = ByteArray(3 + keys.size * 6)
        payload[0] = block.toByte()
        payload[1] = keyType.toByte()
        payload[2] = keys.size.toByte()
        keys.forEachIndexed { idx, k -> System.arraycopy(k, 0, payload, 3 + idx * 6, 6) }
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_CHECK_KEYS_ON_BLOCK, payload, timeoutMs = 15000L),
            ChameleonCommand.MF1_CHECK_KEYS_ON_BLOCK
        )
        return if (resp.status == 0 && resp.data.size >= 7) resp.data.copyOfRange(1, 7) else null
    }

    suspend fun mf1CheckKeysOfSectors(mask: ByteArray, keys: List<ByteArray>): Map<Int, ByteArray> {
        var remaining = 0
        for (idx in 0 until 80) {
            if ((mask[idx / 8].toInt() and (0x80 shr (idx % 8))) == 0) remaining++
        }
        if (remaining == 0) return emptyMap()
        val payload = ByteArray(10 + keys.size * 6)
        System.arraycopy(mask, 0, payload, 0, 10)
        keys.forEachIndexed { idx, k -> System.arraycopy(k, 0, payload, 10 + idx * 6, 6) }
        val timeout = 1500L + (remaining + 1L) * keys.size * 100L
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_CHECK_KEYS_OF_SECTORS, payload, timeoutMs = timeout),
            ChameleonCommand.MF1_CHECK_KEYS_OF_SECTORS
        )
        if (resp.status != 0 && resp.status != 1) {
            throw ChameleonCommandException("Sector batch key check failed: ${resp.status}", resp.status)
        }
        if (resp.data.isEmpty() && resp.status == 1) return emptyMap()
        if (resp.data.size != 490) {
            throw ChameleonCommandException("Invalid sector key check response length: ${resp.data.size}")
        }
        val out = mutableMapOf<Int, ByteArray>()
        for (idx in 0 until 80) {
            if ((resp.data[idx / 8].toInt() and (0x80 shr (idx % 8))) != 0) {
                out[idx] = resp.data.copyOfRange(10 + idx * 6, 16 + idx * 6)
            }
        }
        return out
    }

    suspend fun mf1ReadBlock(block: Int, keyType: Int, key: ByteArray): ByteArray {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_READ_BLOCK, byteArrayOf(keyType.toByte(), block.toByte(), *key)),
            ChameleonCommand.MF1_READ_BLOCK
        )
        return resp.data
    }

    suspend fun mf1WriteBlock(block: Int, keyType: Int, key: ByteArray, data: ByteArray): Boolean {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.MF1_WRITE_BLOCK, byteArrayOf(keyType.toByte(), block.toByte(), *key, *data)),
            ChameleonCommand.MF1_WRITE_BLOCK
        )
        return resp.status == 0
    }

    suspend fun manipulateValueBlock(
        srcBlock: Int,
        srcKeyType: Int,
        srcKey: ByteArray,
        op: ValueBlockOperator,
        value: Int,
        dstBlock: Int,
        dstKeyType: Int,
        dstKey: ByteArray
    ) {
        val payload = byteArrayOf(
            srcKeyType.toByte(),
            srcBlock.toByte(),
            *srcKey,
            op.value.toByte(),
            ((value shr 24) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
            dstKeyType.toByte(),
            dstBlock.toByte(),
            *dstKey
        )
        val resp = requireMsg(sendCommand(ChameleonCommand.MF1_MANIPULATE_VALUE_BLOCK, payload), ChameleonCommand.MF1_MANIPULATE_VALUE_BLOCK)
        if (resp.status != 0) throw ChameleonCommandException("Value block op failed", resp.status)
    }

    suspend fun send14ARaw(
        data: ByteArray,
        respTimeoutMs: Int = 100,
        bitLen: Int = data.size * 8,
        activateRfField: Boolean = true,
        waitResponse: Boolean = true,
        appendCrc: Boolean = true,
        autoSelect: Boolean = true,
        keepRfField: Boolean = false,
        checkResponseCrc: Boolean = true
    ): ByteArray {
        var options = 0
        if (activateRfField) options = options or 128
        if (waitResponse) options = options or 64
        if (appendCrc) options = options or 32
        if (autoSelect) options = options or 16
        if (keepRfField) options = options or 8
        if (checkResponseCrc) options = options or 4
        val payload = byteArrayOf(
            options.toByte(),
            *ByteUtils.u16ToBytesBE(respTimeoutMs),
            *ByteUtils.u16ToBytesBE(bitLen),
            *data
        )
        val resp = requireMsg(sendCommand(ChameleonCommand.HF14A_RAW_COMMAND, payload), ChameleonCommand.HF14A_RAW_COMMAND)
        return resp.data
    }

    // ---- Ultralight / NTAG Reader & Emulator ----

    suspend fun mf0UlcAuth(key: ByteArray): Boolean =
        requireMsg(sendCommand(ChameleonCommand.MF0_ULC_AUTH, key), ChameleonCommand.MF0_ULC_AUTH).status == 0

    suspend fun mf0UlcReadPages(key: ByteArray, page: Int, count: Int): ByteArray =
        requireMsg(
            sendCommand(ChameleonCommand.MF0_ULC_READ, byteArrayOf(*key, page.toByte(), count.toByte())),
            ChameleonCommand.MF0_ULC_READ
        ).data

    suspend fun mf0UlcWritePage(key: ByteArray, page: Int, data: ByteArray): Boolean =
        requireMsg(
            sendCommand(ChameleonCommand.MF0_ULC_WRITE, byteArrayOf(*key, page.toByte(), *data)),
            ChameleonCommand.MF0_ULC_WRITE
        ).status == 0

    suspend fun mf0UlcSetKey(oldKey: ByteArray, newKey: ByteArray): Boolean =
        requireMsg(
            sendCommand(ChameleonCommand.MF0_ULC_SET_KEY, byteArrayOf(*oldKey, *newKey)),
            ChameleonCommand.MF0_ULC_SET_KEY
        ).status == 0

    suspend fun mf0EmulatorReadPages(fromPage: Int, count: Int): ByteArray =
        requireMsg(
            sendCommand(ChameleonCommand.MF0_NTAG_READ_EMU_PAGE_DATA, byteArrayOf(fromPage.toByte(), count.toByte())),
            ChameleonCommand.MF0_NTAG_READ_EMU_PAGE_DATA
        ).data

    suspend fun mf0EmulatorWritePages(fromPage: Int, data: ByteArray) {
        sendCommand(
            ChameleonCommand.MF0_NTAG_WRITE_EMU_PAGE_DATA,
            byteArrayOf(fromPage.toByte(), (data.size shr 2).toByte(), *data)
        )
    }

    suspend fun mf0EmulatorGetVersionData(): ByteArray =
        requireMsg(sendCommand(ChameleonCommand.MF0_NTAG_GET_VERSION_DATA), ChameleonCommand.MF0_NTAG_GET_VERSION_DATA).data

    suspend fun mf0EmulatorSetVersionData(data: ByteArray) {
        sendCommand(ChameleonCommand.MF0_NTAG_SET_VERSION_DATA, data)
    }

    suspend fun mf0EmulatorGetSignatureData(): ByteArray =
        requireMsg(sendCommand(ChameleonCommand.MF0_NTAG_GET_SIGNATURE_DATA), ChameleonCommand.MF0_NTAG_GET_SIGNATURE_DATA).data

    suspend fun mf0EmulatorSetSignatureData(data: ByteArray) {
        sendCommand(ChameleonCommand.MF0_NTAG_SET_SIGNATURE_DATA, data)
    }

    suspend fun mf0EmulatorGetCounterData(index: Int): Pair<Int, Boolean> {
        val d = requireMsg(
            sendCommand(ChameleonCommand.MF0_NTAG_GET_COUNTER_DATA, byteArrayOf(index.toByte())),
            ChameleonCommand.MF0_NTAG_GET_COUNTER_DATA
        ).data
        if (d.size < 4) return 0 to false
        val value = ((d[2].toInt() and 0xFF) shl 16) or ((d[1].toInt() and 0xFF) shl 8) or (d[0].toInt() and 0xFF)
        return value to ((d[3].toInt() and 0xFF) == 0xBD)
    }

    suspend fun mf0EmulatorSetCounterData(index: Int, value: Int, resetTearing: Boolean) {
        sendCommand(
            ChameleonCommand.MF0_NTAG_SET_COUNTER_DATA,
            byteArrayOf(
                (index or (if (resetTearing) 1 shl 7 else 0)).toByte(),
                (value and 0xFF).toByte(),
                ((value shr 8) and 0xFF).toByte(),
                ((value shr 16) and 0xFF).toByte()
            )
        )
    }

    // ---- MF1 Emulator & Detection (MFKey32) ----

    suspend fun setMf1AntiCollision(card: CardData) {
        sendCommand(
            ChameleonCommand.MF1_SET_ANTI_COLLISION,
            byteArrayOf(
                card.uid.size.toByte(),
                *card.uid,
                *card.atqa.reversedArray(),
                card.sak.toByte(),
                card.ats.size.toByte(),
                *card.ats
            )
        )
    }

    suspend fun mf1GetAntiCollData(): CardData {
        val resp = requireMsg(sendCommand(ChameleonCommand.MF1_GET_ANTI_COLL_DATA), ChameleonCommand.MF1_GET_ANTI_COLL_DATA)
        val uidLen = resp.data[0].toInt() and 0xFF
        val atsLen = resp.data[uidLen + 4].toInt() and 0xFF
        return CardData(
            uid = resp.data.copyOfRange(1, uidLen + 1),
            atqa = resp.data.copyOfRange(uidLen + 1, uidLen + 3).reversedArray(),
            sak = resp.data[uidLen + 3].toInt() and 0xFF,
            ats = resp.data.copyOfRange(uidLen + 5, minOf(uidLen + 5 + atsLen, resp.data.size))
        )
    }

    suspend fun setMf1BlockData(startBlock: Int, blocks: ByteArray) {
        sendCommand(ChameleonCommand.MF1_LOAD_BLOCK_DATA, byteArrayOf((startBlock and 0xFF).toByte(), *blocks))
    }

    suspend fun mf1GetEmulatorBlock(startBlock: Int, blockCount: Int): ByteArray {
        return requireMsg(
            sendCommand(ChameleonCommand.MF1_GET_BLOCK_DATA, byteArrayOf(startBlock.toByte(), blockCount.toByte())),
            ChameleonCommand.MF1_GET_BLOCK_DATA
        ).data
    }

    suspend fun getMf1EmulatorSettings(): EmulatorSettings {
        val resp = requireMsg(sendCommand(ChameleonCommand.MF1_GET_EMULATOR_CONFIG), ChameleonCommand.MF1_GET_EMULATOR_CONFIG)
        return EmulatorSettings(
            isDetectionEnabled = resp.data[0].toInt() == 1,
            isGen1a = resp.data[1].toInt() == 1,
            isGen2 = resp.data[2].toInt() == 1,
            isAntiColl = resp.data[3].toInt() == 1,
            writeMode = MifareWriteMode.fromValue(resp.data[4].toInt() and 0xFF)
        )
    }

    suspend fun setMf1Gen1aMode(enabled: Boolean) {
        sendCommand(ChameleonCommand.MF1_SET_GEN1A_MODE, byteArrayOf(if (enabled) 1 else 0))
    }

    suspend fun setMf1Gen2Mode(enabled: Boolean) {
        sendCommand(ChameleonCommand.MF1_SET_GEN2_MODE, byteArrayOf(if (enabled) 1 else 0))
    }

    suspend fun setMf1UseFirstBlockColl(enabled: Boolean) {
        sendCommand(ChameleonCommand.MF1_SET_FIRST_BLOCK_COLL, byteArrayOf(if (enabled) 1 else 0))
    }

    suspend fun setMf1WriteMode(mode: MifareWriteMode) {
        sendCommand(ChameleonCommand.MF1_SET_WRITE_MODE, byteArrayOf(mode.value.toByte()))
    }

    suspend fun isMf1DetectionMode(): Boolean =
        requireMsg(sendCommand(ChameleonCommand.MF1_GET_DETECTION_STATUS), ChameleonCommand.MF1_GET_DETECTION_STATUS)
            .data.firstOrNull()?.toInt() == 1

    suspend fun setMf1DetectionStatus(enabled: Boolean) {
        sendCommand(ChameleonCommand.MF1_SET_DETECTION_ENABLE, byteArrayOf(if (enabled) 1 else 0))
    }

    suspend fun getMf1DetectionCount(): Int {
        val resp = requireMsg(sendCommand(ChameleonCommand.MF1_GET_DETECTION_COUNT), ChameleonCommand.MF1_GET_DETECTION_COUNT)
        return ByteUtils.bytesToU32BE(resp.data, 0).toInt()
    }

    suspend fun getMf1DetectionResults(count: Int): List<DetectionResult> {
        val list = mutableListOf<DetectionResult>()
        while (list.size < count) {
            val resp = requireMsg(
                sendCommand(ChameleonCommand.MF1_GET_DETECTION_RESULT, ByteUtils.u32ToBytesBE(list.size.toLong())),
                ChameleonCommand.MF1_GET_DETECTION_RESULT
            )
            if (resp.data.isEmpty()) break
            var pos = 0
            while (pos + 18 <= resp.data.size) {
                val flags = resp.data[pos + 1].toInt() and 0xFF
                list.add(
                    DetectionResult(
                        block = resp.data[pos].toInt() and 0xFF,
                        keyType = 0x60 + (flags and 0x01),
                        isNested = ((flags shr 1) and 0x01) == 1,
                        uid = ByteUtils.bytesToU32BE(resp.data, pos + 2),
                        nt = ByteUtils.bytesToU32BE(resp.data, pos + 6),
                        nr = ByteUtils.bytesToU32BE(resp.data, pos + 10),
                        ar = ByteUtils.bytesToU32BE(resp.data, pos + 14)
                    )
                )
                pos += 18
            }
        }
        return list
    }

    // ---- LF Reader, Writer & Emulator ----

    /** Captures raw 8-bit SAADC samples of the 125 kHz field (up to 800 samples). */
    suspend fun genericLfRead(timeoutMs: Long = 8000L): ByteArray {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.ADC_GENERIC_READ, timeoutMs = timeoutMs),
            ChameleonCommand.ADC_GENERIC_READ
        )
        if (resp.status != 0x40 && resp.status != 0x00) {
            throw ChameleonCommandException(
                "LF ADC capture failed (status 0x${resp.status.toString(16)})",
                resp.status
            )
        }
        return resp.data
    }

    suspend fun readEm410x(): Pair<TagType, ByteArray>? {
        val resp = requireMsg(sendCommand(ChameleonCommand.SCAN_EM410X_TAG), ChameleonCommand.SCAN_EM410X_TAG)
        if (resp.data.isEmpty()) return null
        val d = resp.data
        return when (d.size) {
            5 -> TagType.EM410X to d
            13 -> TagType.EM410X_ELECTRA to d
            else -> if (d.size >= 2) {
                val type = TagType.fromValue(ByteUtils.bytesToU16BE(d, 0))
                val len = ByteUtils.uidSizeForLfTag(type)
                if (len > 0 && d.size >= len + 2) type to d.copyOfRange(2, 2 + len)
                else TagType.EM410X to d.copyOf(minOf(5, d.size))
            } else TagType.EM410X to d
        }
    }

    suspend fun readHidProx(): ByteArray? =
        requireMsg(sendCommand(ChameleonCommand.SCAN_HID_PROX_TAG), ChameleonCommand.SCAN_HID_PROX_TAG).data.takeIf { it.isNotEmpty() }

    suspend fun readViking(): ByteArray? =
        requireMsg(sendCommand(ChameleonCommand.SCAN_VIKING_TAG), ChameleonCommand.SCAN_VIKING_TAG).data.takeIf { it.isNotEmpty() }

    suspend fun readPac(): ByteArray? =
        requireMsg(sendCommand(ChameleonCommand.SCAN_PAC_TAG), ChameleonCommand.SCAN_PAC_TAG).data.takeIf { it.isNotEmpty() }

    suspend fun readIoProx(): ByteArray? =
        requireMsg(sendCommand(ChameleonCommand.SCAN_IO_PROX_TAG), ChameleonCommand.SCAN_IO_PROX_TAG).data.takeIf { it.isNotEmpty() }

    suspend fun readJablotron(): ByteArray? =
        requireMsg(sendCommand(ChameleonCommand.SCAN_JABLOTRON_TAG), ChameleonCommand.SCAN_JABLOTRON_TAG).data.takeIf { it.isNotEmpty() }

    suspend fun setLfEmulatorId(type: TagType, uid: ByteArray) {
        val cmd = when {
            type.isEm410x -> ChameleonCommand.SET_EM410X_EMULATOR_ID
            type == TagType.HID_PROX -> ChameleonCommand.SET_HID_PROX_EMULATOR_ID
            type == TagType.VIKING -> ChameleonCommand.SET_VIKING_EMULATOR_ID
            type == TagType.PAC -> ChameleonCommand.SET_PAC_EMULATOR_ID
            type == TagType.IO_PROX -> ChameleonCommand.SET_IO_PROX_EMULATOR_ID
            type == TagType.JABLOTRON -> ChameleonCommand.SET_JABLOTRON_EMULATOR_ID
            type == TagType.IDTECK -> ChameleonCommand.SET_IDTECK_EMULATOR_ID
            else -> throw ChameleonCommandException("Unsupported LF tag type $type")
        }
        sendCommand(cmd, uid)
    }

    suspend fun getLfEmulatorId(type: TagType): ByteArray {
        val cmd = when {
            type.isEm410x -> ChameleonCommand.GET_EM410X_EMULATOR_ID
            type == TagType.HID_PROX -> ChameleonCommand.GET_HID_PROX_EMULATOR_ID
            type == TagType.VIKING -> ChameleonCommand.GET_VIKING_EMULATOR_ID
            type == TagType.PAC -> ChameleonCommand.GET_PAC_EMULATOR_ID
            type == TagType.IO_PROX -> ChameleonCommand.GET_IO_PROX_EMULATOR_ID
            type == TagType.JABLOTRON -> ChameleonCommand.GET_JABLOTRON_EMULATOR_ID
            type == TagType.IDTECK -> ChameleonCommand.GET_IDTECK_EMULATOR_ID
            else -> return ByteArray(0)
        }
        val d = requireMsg(sendCommand(cmd), cmd).data
        if (type.isEm410x && d.size >= 2 && d.size != 5 && d.size != 13) {
            val parsedType = TagType.fromValue(ByteUtils.bytesToU16BE(d, 0))
            val len = ByteUtils.uidSizeForLfTag(parsedType)
            if (len > 0 && d.size >= len + 2) return d.copyOfRange(2, 2 + len)
        }
        return d
    }

    suspend fun writeLfToT55xx(type: TagType, uid: ByteArray, newKey: ByteArray, oldKeys: List<ByteArray>) {
        val keys = ArrayList<Byte>()
        val candidates = if (oldKeys.isEmpty()) listOf(ByteArray(4)) else oldKeys
        candidates.forEach { k -> k.forEach { keys.add(it) } }
        val payload = byteArrayOf(*uid, *newKey, *keys.toByteArray())
        val cmd = when {
            type.isEm410x && uid.size == 13 -> ChameleonCommand.WRITE_EM410X_ELECTRA_TO_T5577
            type.isEm410x -> ChameleonCommand.WRITE_EM410X_TO_T5577
            type == TagType.HID_PROX -> ChameleonCommand.WRITE_HID_PROX_TO_T5577
            type == TagType.VIKING -> ChameleonCommand.WRITE_VIKING_TO_T5577
            type == TagType.JABLOTRON -> ChameleonCommand.WRITE_JABLOTRON_TO_T5577
            type == TagType.PAC -> ChameleonCommand.WRITE_PAC_TO_T5577
            type == TagType.IO_PROX -> ChameleonCommand.WRITE_IO_PROX_TO_T5577
            type == TagType.IDTECK -> ChameleonCommand.WRITE_IDTECK_TO_T5577
            else -> throw ChameleonCommandException("Unsupported T55xx write type: $type")
        }
        requireSuccess(sendCommand(cmd, payload), cmd)
    }

    suspend fun writeT55xxBlock(block: Int, word: ByteArray, password: ByteArray? = null, page1: Boolean = false) {
        val usePwd = password != null
        val pwd = password ?: ByteArray(4)
        val resp = requireMsg(
            sendCommand(
                ChameleonCommand.WRITE_T55XX,
                byteArrayOf(block.toByte(), *word, if (usePwd) 1 else 0, *pwd, if (page1) 1 else 0)
            ),
            ChameleonCommand.WRITE_T55XX
        )
        if (resp.status != 0x40) {
            throw ChameleonCommandException("T55xx write failed (status 0x${resp.status.toString(16)})", resp.status)
        }
    }

    // ---- Sniffing & Tracing & HF14A4 ----

    suspend fun lfSniff(timeoutMs: Int = 2000): ByteArray {
        val clamped = timeoutMs.coerceIn(1, 10000)
        val resp = requireMsg(
            sendCommand(ChameleonCommand.LF_SNIFF, ByteUtils.u16ToBytesBE(clamped), timeoutMs = clamped + 3000L),
            ChameleonCommand.LF_SNIFF
        )
        return when (resp.status) {
            0x40 -> resp.data
            0x41 -> ByteArray(0)
            else -> throw ChameleonCommandException("LF sniff failed (0x${resp.status.toString(16)})", resp.status)
        }
    }

    suspend fun hf14aSniff(timeoutMs: Int = 5000): ByteArray {
        val clamped = timeoutMs.coerceIn(1, 30000)
        val resp = requireMsg(
            sendCommand(ChameleonCommand.HF14A_SNIFF, ByteUtils.u16ToBytesBE(clamped), timeoutMs = clamped + 5000L),
            ChameleonCommand.HF14A_SNIFF
        )
        return when (resp.status) {
            0x00, 0x68 -> resp.data
            0x01 -> ByteArray(0)
            else -> throw ChameleonCommandException("HF sniff failed (0x${resp.status.toString(16)})", resp.status)
        }
    }

    suspend fun hf14aAuthTrace(block: Int, keyType: Int, key: ByteArray, timeoutMs: Int = 5000): ChameleonMessage {
        val payload = byteArrayOf(
            keyType.toByte(),
            block.toByte(),
            *key,
            ((timeoutMs shr 8) and 0xFF).toByte(),
            (timeoutMs and 0xFF).toByte()
        )
        return requireMsg(
            sendCommand(ChameleonCommand.HF14A_AUTH_TRACE, payload, timeoutMs = timeoutMs + 3000L),
            ChameleonCommand.HF14A_AUTH_TRACE
        )
    }

    /** Turns the reader antenna off (drops field power so the card returns to IDLE). */
    suspend fun hf14aSetFieldOff() {
        try {
            sendCommand(ChameleonCommand.HF14A_SET_FIELD_OFF)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
    }

    suspend fun hf14a4SetAntiColl(uid: ByteArray, atqa: ByteArray, sak: Int, ats: ByteArray) {
        sendCommand(
            ChameleonCommand.HF14A4_SET_ANTI_COLL,
            byteArrayOf(uid.size.toByte(), *uid, *atqa, sak.toByte(), ats.size.toByte(), *ats)
        )
    }

    suspend fun hf14a4ClearStaticResponses() {
        sendCommand(ChameleonCommand.HF14A4_STATIC_RESP, byteArrayOf(0))
    }

    suspend fun hf14a4AddStaticResponse(cmd: ByteArray, response: ByteArray) {
        sendCommand(
            ChameleonCommand.HF14A4_STATIC_RESP,
            byteArrayOf(cmd.size.toByte(), *cmd, *ByteUtils.u16ToBytesBE(response.size), *response)
        )
    }

    // ---- ISO14443-4 (T=CL) reader APDUs ----

    data class Iso14a4ApduResponse(val data: ByteArray, val statusWord: String?)

    /** Sends one ISO7816 APDU to the card in the field (select + RATS + APDU is done by firmware). */
    suspend fun hf14a4ReaderApdu(apdu: ByteArray, timeoutMs: Long = 8000L): Iso14a4ApduResponse {
        require(apdu.isNotEmpty()) { "APDU is empty" }
        require(apdu.size <= 61) { "APDU is too long for the current firmware (max 61 bytes)" }
        val resp = requireMsg(
            sendCommand(ChameleonCommand.HF14A4_READER_APDU, apdu, timeoutMs = timeoutMs),
            ChameleonCommand.HF14A4_READER_APDU
        )
        if (resp.status != 0x00) {
            val dbg = ByteUtils.bytesToHex(resp.data, spaced = true)
            val detail = when (resp.status) {
                0x01 -> "card not found or did not answer"
                0x03 -> "APDU response CRC error"
                0x08 -> "card did not return an ATS (not ISO14443-4)"
                else -> "firmware status 0x${resp.status.toString(16)}"
            }
            throw ChameleonCommandException(
                "APDU failed: $detail" + if (dbg.isNotBlank()) " [$dbg]" else "",
                resp.status
            )
        }
        val data = resp.data
        val sw = if (data.size >= 2) ByteUtils.bytesToHex(data.copyOfRange(data.size - 2, data.size)) else null
        return Iso14a4ApduResponse(data, sw)
    }

    data class EmvScanResult(val card: CardData, val pairs: List<Pair<ByteArray, ByteArray>>)

    /** Full EMV read (PPSE -> AID -> GPO -> records) executed inside the firmware. */
    suspend fun hf14a4EmvScan(timeoutMs: Long = 20000L): EmvScanResult {
        val resp = requireMsg(
            sendCommand(ChameleonCommand.HF14A4_EMV_SCAN, timeoutMs = timeoutMs),
            ChameleonCommand.HF14A4_EMV_SCAN
        )
        if (resp.status != 0x00) {
            throw ChameleonCommandException(
                "EMV scan failed (status 0x${resp.status.toString(16)}). This is normal for cards that are not payment cards.",
                resp.status
            )
        }
        val d = resp.data
        if (d.isEmpty()) throw ChameleonCommandException("EMV scan returned no data")
        var pos = 0
        fun need(n: Int) {
            if (pos + n > d.size) throw ChameleonCommandException("Malformed EMV scan response")
        }
        need(1)
        val uidLen = d[pos].toInt() and 0xFF
        pos++
        need(uidLen + 4)
        val uid = d.copyOfRange(pos, pos + uidLen)
        pos += uidLen
        val atqa = d.copyOfRange(pos, pos + 2).reversedArray()
        pos += 2
        val sak = d[pos].toInt() and 0xFF
        pos++
        val atsLen = d[pos].toInt() and 0xFF
        pos++
        need(atsLen + 1)
        val ats = d.copyOfRange(pos, pos + atsLen)
        pos += atsLen
        val numApdus = d[pos].toInt() and 0xFF
        pos++
        val pairs = mutableListOf<Pair<ByteArray, ByteArray>>()
        for (i in 0 until numApdus) {
            need(1)
            val cmdLen = d[pos].toInt() and 0xFF
            pos++
            need(cmdLen + 2)
            val cmd = d.copyOfRange(pos, pos + cmdLen)
            pos += cmdLen
            val respLen = (d[pos].toInt() and 0xFF) or ((d[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
            need(respLen)
            val r = d.copyOfRange(pos, pos + respLen)
            pos += respLen
            pairs.add(cmd to r)
        }
        return EmvScanResult(CardData(uid = uid, atqa = atqa, sak = sak, ats = ats), pairs)
    }
}
