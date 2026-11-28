package com.cugui.app.core.model

import java.util.UUID

enum class ChameleonDevice(val displayName: String) {
    NONE("None"),
    ULTRA("Chameleon Ultra"),
    LITE("Chameleon Lite")
}

enum class ConnectionType(val label: String) {
    NONE("None"),
    USB("USB OTG"),
    BLE("Bluetooth LE")
}

enum class ChameleonCommand(val value: Int) {
    // Basic
    GET_APP_VERSION(1000),
    CHANGE_DEVICE_MODE(1001),
    GET_DEVICE_MODE(1002),
    GET_GIT_VERSION(1017),
    GET_BATTERY_CHARGE(1025),
    GET_BATTERY_CHARGE_EX(1043),

    // Slots
    SET_ACTIVE_SLOT(1003),
    SET_SLOT_TAG_TYPE(1004),
    SET_SLOT_DATA_DEFAULT(1005),
    SET_SLOT_ENABLE(1006),
    SET_SLOT_TAG_NICK(1007),
    GET_SLOT_TAG_NICK(1008),
    SAVE_SLOT_NICKS(1009),
    GET_ACTIVE_SLOT(1018),
    GET_SLOT_INFO(1019),
    DELETE_SLOT_TAG_NICK(1021),
    GET_ENABLED_SLOTS(1023),
    DELETE_SLOT_INFO(1024),
    GET_ALL_SLOT_NICKS(1038),

    // Bootloader & Device Info
    ENTER_BOOTLOADER(1010),
    GET_DEVICE_CHIP_ID(1011),
    GET_DEVICE_BLE_ADDRESS(1012),
    SAVE_SETTINGS(1013),
    RESET_SETTINGS(1014),
    SET_ANIMATION_MODE(1015),
    GET_ANIMATION_MODE(1016),
    FACTORY_RESET(1020),
    GET_DEVICE_TYPE(1033),
    GET_DEVICE_SETTINGS(1034),
    GET_DEVICE_CAPABILITIES(1035),
    GET_SLEEP_TIMEOUT(1039),
    SET_SLEEP_TIMEOUT(1040),
    GET_LONG_PRESS_THRESHOLD(1041),
    SET_LONG_PRESS_THRESHOLD(1042),

    // Buttons
    GET_BUTTON_PRESS_CONFIG(1026),
    SET_BUTTON_PRESS_CONFIG(1027),
    GET_LONG_BUTTON_PRESS_CONFIG(1028),
    SET_LONG_BUTTON_PRESS_CONFIG(1029),

    // BLE Settings
    BLE_SET_CONNECT_KEY(1030),
    BLE_GET_CONNECT_KEY(1031),
    BLE_CLEAR_BONDED_DEVICES(1032),
    BLE_GET_PAIR_ENABLE(1036),
    BLE_SET_PAIR_ENABLE(1037),

    // HF Reader
    SCAN_14A_TAG(2000),
    MF1_SUPPORT_DETECT(2001),
    MF1_NT_LEVEL_DETECT(2002),
    MF1_STATIC_NESTED_ACQUIRE(2003),
    MF1_DARKSIDE_ACQUIRE(2004),
    MF1_NT_DISTANCE_DETECT(2005),
    MF1_NESTED_ACQUIRE(2006),
    MF1_CHECK_KEY(2007),
    MF1_READ_BLOCK(2008),
    MF1_WRITE_BLOCK(2009),
    HF14A_RAW_COMMAND(2010),
    MF1_MANIPULATE_VALUE_BLOCK(2011),
    MF1_CHECK_KEYS_OF_SECTORS(2012),
    MF1_HARD_NESTED_ACQUIRE(2013),
    MF1_STATIC_ENCRYPTED_NESTED_ACQUIRE(2014),
    MF1_CHECK_KEYS_ON_BLOCK(2015),
    HF14A_SCAN_KEEP(2016),
    HF14A_AUTH_TRACE(2017),
    MF0_ULC_AUTH(2018),
    MF0_ULC_READ(2019),
    HF14A_SNIFF(2020),
    MF0_ULC_WRITE(2021),
    MF0_ULC_SET_KEY(2022),
    HF14A_SET_FIELD_ON(2100),
    HF14A_SET_FIELD_OFF(2101),
    HF14A_GET_CONFIG(2200),
    HF14A_SET_CONFIG(2201),

    // HF 14A-4 (T=CL)
    HF14A4_APDU_RECV(6000),
    HF14A4_APDU_SEND(6001),
    HF14A4_SET_ANTI_COLL(6002),
    HF14A4_STATIC_RESP(6003),
    HF14A4_READER_APDU(6004),
    HF14A4_EMV_SCAN(6005),

    // LF Reader & Writer
    SCAN_EM410X_TAG(3000),
    WRITE_EM410X_TO_T5577(3001),
    SCAN_HID_PROX_TAG(3002),
    WRITE_HID_PROX_TO_T5577(3003),
    SCAN_VIKING_TAG(3004),
    WRITE_VIKING_TO_T5577(3005),
    WRITE_EM410X_ELECTRA_TO_T5577(3006),
    ADC_GENERIC_READ(3009),
    SCAN_IO_PROX_TAG(3010),
    WRITE_IO_PROX_TO_T5577(3011),
    IO_PROX_DECODE_RAW(3012),
    IO_PROX_COMPOSE_ID(3013),
    SCAN_PAC_TAG(3014),
    WRITE_PAC_TO_T5577(3015),
    WRITE_T55XX(3016),
    WRITE_IDTECK_TO_T5577(3018),
    SCAN_JABLOTRON_TAG(3019),
    WRITE_JABLOTRON_TO_T5577(3020),
    SCAN_EM4X05_TAG(3030),
    LF_SNIFF(3031),

    // HF Emulator
    MF1_LOAD_BLOCK_DATA(4000),
    MF1_SET_ANTI_COLLISION(4001),
    MF1_SET_DETECTION_ENABLE(4004),
    MF1_GET_DETECTION_COUNT(4005),
    MF1_GET_DETECTION_RESULT(4006),
    MF1_GET_DETECTION_STATUS(4007),
    MF1_GET_BLOCK_DATA(4008),
    MF1_GET_EMULATOR_CONFIG(4009),
    MF1_GET_GEN1A_MODE(4010),
    MF1_SET_GEN1A_MODE(4011),
    MF1_GET_GEN2_MODE(4012),
    MF1_SET_GEN2_MODE(4013),
    MF1_GET_FIRST_BLOCK_COLL(4014),
    MF1_SET_FIRST_BLOCK_COLL(4015),
    MF1_GET_WRITE_MODE(4016),
    MF1_SET_WRITE_MODE(4017),
    MF1_GET_ANTI_COLL_DATA(4018),

    MF0_NTAG_GET_UID_MAGIC_MODE(4019),
    MF0_NTAG_SET_UID_MAGIC_MODE(4020),
    MF0_NTAG_READ_EMU_PAGE_DATA(4021),
    MF0_NTAG_WRITE_EMU_PAGE_DATA(4022),
    MF0_NTAG_GET_VERSION_DATA(4023),
    MF0_NTAG_SET_VERSION_DATA(4024),
    MF0_NTAG_GET_SIGNATURE_DATA(4025),
    MF0_NTAG_SET_SIGNATURE_DATA(4026),
    MF0_NTAG_GET_COUNTER_DATA(4027),
    MF0_NTAG_SET_COUNTER_DATA(4028),
    MF0_NTAG_RESET_AUTH_COUNT(4029),
    MF0_NTAG_GET_PAGE_COUNT(4030),
    MF0_NTAG_GET_WRITE_MODE(4031),
    MF0_NTAG_SET_WRITE_MODE(4032),
    MF0_NTAG_SET_DETECTION_ENABLE(4033),
    MF0_NTAG_GET_DETECTION_COUNT(4034),
    MF0_NTAG_GET_DETECTION_LOG(4035),
    MF0_NTAG_GET_DETECTION_ENABLE(4036),
    MF0_NTAG_GET_EMULATOR_CONFIG(4037),
    MF1_SET_FIELD_OFF_DO_RESET(4038),
    MF1_GET_FIELD_OFF_DO_RESET(4039),
    MF1_GET_PRNG_TYPE(4040),
    MF1_SET_PRNG_TYPE(4041),

    // LF Emulator
    SET_EM410X_EMULATOR_ID(5000),
    GET_EM410X_EMULATOR_ID(5001),
    SET_HID_PROX_EMULATOR_ID(5002),
    GET_HID_PROX_EMULATOR_ID(5003),
    SET_VIKING_EMULATOR_ID(5004),
    GET_VIKING_EMULATOR_ID(5005),
    SET_PAC_EMULATOR_ID(5006),
    GET_PAC_EMULATOR_ID(5007),
    SET_IO_PROX_EMULATOR_ID(5008),
    GET_IO_PROX_EMULATOR_ID(5009),
    SET_JABLOTRON_EMULATOR_ID(5010),
    GET_JABLOTRON_EMULATOR_ID(5011),
    SET_IDTECK_EMULATOR_ID(5012),
    GET_IDTECK_EMULATOR_ID(5013);
}

enum class TagFrequency(val value: Int, val label: String) {
    UNKNOWN(0, "Unknown"),
    LF(1, "LF (125 kHz)"),
    HF(2, "HF (13.56 MHz)")
}

enum class TagType(val value: Int, val displayName: String, val frequency: TagFrequency) {
    UNKNOWN(0, "Empty / Unknown", TagFrequency.UNKNOWN),

    // LF tags
    EM410X(100, "EM410X", TagFrequency.LF),
    EM410X_16(101, "EM410X (16)", TagFrequency.LF),
    EM410X_32(102, "EM410X (32)", TagFrequency.LF),
    EM410X_64(103, "EM410X (64)", TagFrequency.LF),
    EM410X_ELECTRA(104, "EM410X Electra", TagFrequency.LF),
    PAC(150, "PAC / Stanley", TagFrequency.LF),
    VIKING(170, "Viking", TagFrequency.LF),
    JABLOTRON(180, "Jablotron", TagFrequency.LF),
    HID_PROX(200, "HID Prox", TagFrequency.LF),
    IO_PROX(201, "ioProx", TagFrequency.LF),
    IDTECK(310, "IDTECK", TagFrequency.LF),

    // HF Mifare Classic
    MIFARE_MINI(1000, "MIFARE Mini", TagFrequency.HF),
    MIFARE_1K(1001, "MIFARE Classic 1K", TagFrequency.HF),
    MIFARE_2K(1002, "MIFARE Classic 2K", TagFrequency.HF),
    MIFARE_4K(1003, "MIFARE Classic 4K", TagFrequency.HF),

    // HF Ultralight / NTAG
    NTAG_213(1100, "NTAG213", TagFrequency.HF),
    NTAG_215(1101, "NTAG215", TagFrequency.HF),
    NTAG_216(1102, "NTAG216", TagFrequency.HF),
    ULTRALIGHT(1103, "Ultralight", TagFrequency.HF),
    ULTRALIGHT_C(1104, "Ultralight C", TagFrequency.HF),
    ULTRALIGHT_11(1105, "Ultralight EV1 (20)", TagFrequency.HF),
    ULTRALIGHT_21(1106, "Ultralight EV1 (41)", TagFrequency.HF),
    NTAG_210(1107, "NTAG210", TagFrequency.HF),
    NTAG_212(1108, "NTAG212", TagFrequency.HF),

    // HF ISO14443-4
    HF_14A_4(3000, "ISO14443-4 (T=CL)", TagFrequency.HF);

    val isMifareClassic: Boolean
        get() = this in setOf(MIFARE_MINI, MIFARE_1K, MIFARE_2K, MIFARE_4K)

    val isMifareUltralight: Boolean
        get() = this in setOf(
            NTAG_210, NTAG_212, NTAG_213, NTAG_215, NTAG_216,
            ULTRALIGHT, ULTRALIGHT_C, ULTRALIGHT_11, ULTRALIGHT_21
        )

    val isEm410x: Boolean
        get() = this in setOf(EM410X, EM410X_16, EM410X_32, EM410X_64, EM410X_ELECTRA)

    val isLf: Boolean
        get() = frequency == TagFrequency.LF

    val isHf: Boolean
        get() = frequency == TagFrequency.HF

    companion object {
        fun fromValue(value: Int): TagType = entries.firstOrNull { it.value == value } ?: UNKNOWN
    }
}

enum class AnimationSetting(val value: Int, val label: String) {
    FULL(0, "Full"),
    MINIMAL(1, "Minimal"),
    NONE(2, "None"),
    SYMMETRIC(3, "Symmetric");

    companion object {
        fun fromValue(value: Int): AnimationSetting = entries.firstOrNull { it.value == value } ?: NONE
    }
}

enum class MifareWriteMode(val value: Int, val label: String, val description: String) {
    NORMAL(0, "Normal", "Allow normal writes to emulator memory"),
    DENIED(1, "Denied", "Reject all write attempts"),
    DECEIVE(2, "Deceive", "Acknowledge writes but ignore changes"),
    SHADOW(3, "Shadow", "Allow writes in temporary RAM only");

    companion object {
        fun fromValue(value: Int): MifareWriteMode = when (value) {
            1 -> DENIED
            2 -> DECEIVE
            3, 4 -> SHADOW
            else -> NORMAL
        }
    }
}

enum class Mf1PrngType(val value: Int, val label: String) {
    STATIC(0, "Static"),
    WEAK(1, "Weak"),
    HARD(2, "Hard");

    companion object {
        fun fromValue(value: Int): Mf1PrngType = entries.firstOrNull { it.value == value } ?: WEAK
    }
}

enum class ButtonType(val value: Int, val label: String) {
    A(65, "Button A"),
    B(66, "Button B")
}

enum class ButtonConfig(val value: Int, val label: String) {
    DISABLE(0, "Disabled"),
    CYCLE_FORWARD(1, "Next Slot"),
    CYCLE_BACKWARD(2, "Previous Slot"),
    CLONE_UID(3, "Clone UID"),
    CHARGE_STATUS(4, "Battery Status"),
    NFC_FIELD_GENERATOR(5, "NFC Field Generator");

    companion object {
        fun fromValue(value: Int): ButtonConfig = entries.firstOrNull { it.value == value } ?: DISABLE
    }
}

enum class BatteryCondition(val label: String) {
    CRITICAL("Critical"),
    LOW("Low"),
    FAIR("Fair"),
    GOOD("Good"),
    EXCELLENT("Excellent"),
    UNKNOWN("Unknown")
}

data class BatteryCharge(
    val voltageMv: Int,
    val percent: Int,
    val condition: BatteryCondition? = null
)

data class FirmwareVersion(
    val legacyProtocol: Boolean,
    val version: Int
) {
    val formatted: String
        get() {
            val major = (version shr 8) and 0xFF
            val minor = version and 0xFF
            return "$major.$minor"
        }
}

data class DeviceSettings(
    val animation: AnimationSetting = AnimationSetting.NONE,
    val aPress: ButtonConfig = ButtonConfig.DISABLE,
    val bPress: ButtonConfig = ButtonConfig.DISABLE,
    val aLongPress: ButtonConfig = ButtonConfig.DISABLE,
    val bLongPress: ButtonConfig = ButtonConfig.DISABLE,
    val pairingEnabled: Boolean = false,
    val pairingKey: String = "",
    val wakeTimeSeconds: Int? = null,
    val longPressThresholdMs: Int? = null
)

data class EmulatorSettings(
    val isDetectionEnabled: Boolean = false,
    val isGen1a: Boolean = false,
    val isGen2: Boolean = false,
    val isAntiColl: Boolean = false,
    val writeMode: MifareWriteMode = MifareWriteMode.NORMAL
)

data class SlotInfo(
    val index: Int, // 0..7
    val hfType: TagType = TagType.UNKNOWN,
    val lfType: TagType = TagType.UNKNOWN,
    val hfEnabled: Boolean = false,
    val lfEnabled: Boolean = false,
    val hfName: String = "",
    val lfName: String = "",
    val isActive: Boolean = false
) {
    val hasAnyTag: Boolean
        get() = hfType != TagType.UNKNOWN || lfType != TagType.UNKNOWN
}

data class CardData(
    val uid: ByteArray,
    val atqa: ByteArray,
    val sak: Int,
    val ats: ByteArray = ByteArray(0)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardData) return false
        return uid.contentEquals(other.uid) &&
            atqa.contentEquals(other.atqa) &&
            sak == other.sak &&
            ats.contentEquals(other.ats)
    }

    override fun hashCode(): Int {
        var result = uid.contentHashCode()
        result = 31 * result + atqa.contentHashCode()
        result = 31 * result + sak
        result = 31 * result + ats.contentHashCode()
        return result
    }
}

data class DiscoveredChameleon(
    val id: String,
    val name: String,
    val device: ChameleonDevice,
    val type: ConnectionType,
    val isDfu: Boolean,
    val rssi: Int? = null
)

data class Iso7816Entry(
    val title: String,
    val apduHex: String,
    val responseHex: String,
    val sw: String? = null,
    val dataText: String? = null
)

data class CardSaveExtra(
    val ultralightSignature: ByteArray = ByteArray(0),
    val ultralightVersion: ByteArray = ByteArray(0),
    val ultralightCounters: List<Int> = emptyList(),
    /** Readable APDU transcript for ISO7816 / ISO14443-4 CPU cards. */
    val iso7816Entries: List<Iso7816Entry> = emptyList()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardSaveExtra) return false
        return ultralightSignature.contentEquals(other.ultralightSignature) &&
            ultralightVersion.contentEquals(other.ultralightVersion) &&
            ultralightCounters == other.ultralightCounters &&
            iso7816Entries == other.iso7816Entries
    }

    override fun hashCode(): Int {
        var result = ultralightSignature.contentHashCode()
        result = 31 * result + ultralightVersion.contentHashCode()
        result = 31 * result + ultralightCounters.hashCode()
        result = 31 * result + iso7816Entries.hashCode()
        return result
    }
}

data class CardSave(
    val id: String = UUID.randomUUID().toString(),
    val uid: String,
    val name: String,
    val tag: TagType,
    val sak: Int = 0,
    val atqa: ByteArray = ByteArray(0),
    val ats: ByteArray = ByteArray(0),
    val data: List<ByteArray> = emptyList(),
    val extraData: CardSaveExtra = CardSaveExtra(),
    val colorHex: String = "#059669",
    val folderId: String? = null
)

data class CardFolder(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val colorHex: String = "#059669",
    val parentId: String? = null
)

data class KeyDictionary(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val keys: List<ByteArray>,
    val keyLengthHex: Int = 12,
    val colorHex: String = "#059669"
)

data class ChameleonMessage(
    val command: Int,
    val status: Int,
    val data: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChameleonMessage) return false
        return command == other.command && status == other.status && data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = command
        result = 31 * result + status
        result = 31 * result + data.contentHashCode()
        return result
    }
}
