package com.cugui.app.core.nfc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.MifareUltralight
import android.nfc.tech.Ndef
import android.nfc.tech.NfcA
import android.provider.Settings
import com.cugui.app.core.model.CardData
import com.cugui.app.core.model.MifareClassicType
import com.cugui.app.core.model.MifareUltralightHelper
import com.cugui.app.core.model.TagType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Thin wrapper around Android's reader mode. The phone's NFC controller is
 * abstracted by the platform; individual tag technologies are only available
 * when the controller/OEM exposes them, which is why every operation checks
 * [PhoneTagCapabilities] before it is offered in the UI.
 */
class PhoneNfcController(context: Context) {

    data class PhoneTagCapabilities(
        val mifareClassic: Boolean = false,
        val ultralight: Boolean = false,
        val isoDep: Boolean = false,
        val ndef: Boolean = false,
        val nfcA: Boolean = false
    ) {
        val anyHf: Boolean get() = mifareClassic || ultralight || isoDep || nfcA
    }

    private val appContext = context.applicationContext
    private val adapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(appContext)
    private val opMutex = Mutex()

    private val _tag = MutableStateFlow<Tag?>(null)
    val tag: StateFlow<Tag?> = _tag.asStateFlow()

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    private var activity: Activity? = null
    private var readerMode = false
    private var waiter: CompletableDeferred<Tag>? = null

    val hasNfc: Boolean get() = adapter != null
    val isEnabled: Boolean get() = adapter?.isEnabled == true

    fun openNfcSettings() {
        runCatching {
            appContext.startActivity(
                Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** Must be called from an Activity (Compose effect). Idempotent. */
    fun start(activity: Activity) {
        val nfc = adapter ?: return
        if (readerMode && this.activity === activity) return
        stop()
        this.activity = activity
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
            NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
        runCatching {
            nfc.enableReaderMode(activity, { discovered -> publishTag(discovered) }, flags, null)
            readerMode = true
            _status.value = "Ready — hold a tag on the phone's NFC area"
        }.onFailure {
            _status.value = "Could not enable phone NFC reader mode: ${it.message}"
        }
    }

    fun stop() {
        val nfc = adapter ?: return
        if (readerMode) {
            runCatching { nfc.disableReaderMode(activity) }
        }
        readerMode = false
        activity = null
        _tag.value = null
        waiter?.cancel()
        waiter = null
    }

    fun clearTag() {
        _tag.value = null
    }

    private fun publishTag(tag: Tag) {
        _tag.value = tag
        waiter?.let { if (!it.isCompleted) it.complete(tag) }
    }

    /**
     * Returns the tag already in the field, or waits for the next one. The
     * tag stays valid only while it is physically present; every operation
     * catches TagLostException and asks the user to scan again.
     */
    /**
     * Android reader mode has no tag-lost callback, so a cached Tag can be
     * stale after the user removes the card. Probe it before reusing it.
     */
    suspend fun isTagPresent(tag: Tag): Boolean = withContext(Dispatchers.IO) {
        val tech = NfcA.get(tag) ?: IsoDep.get(tag) ?: MifareClassic.get(tag) ?: MifareUltralight.get(tag)
            ?: return@withContext false
        runCatching {
            tech.connect()
            tech.close()
            true
        }.getOrDefault(false)
    }

    suspend fun awaitTag(timeoutMs: Long = 20_000L): Tag? {
        _tag.value?.let { current ->
            if (isTagPresent(current)) return current
            _tag.value = null
        }
        _status.value = "Scanning — hold the tag on the phone's NFC area"
        val deferred = CompletableDeferred<Tag>()
        waiter = deferred
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (waiter === deferred) waiter = null
            _status.value = ""
        }
    }

    suspend fun <T> withTag(tag: Tag, block: suspend (Tag) -> T): T =
        opMutex.withLock {
            withContext(Dispatchers.IO) { block(tag) }
        }

    fun capabilities(tag: Tag): PhoneTagCapabilities {
        val techs = (tag.techList ?: emptyArray()).toSet()
        return PhoneTagCapabilities(
            mifareClassic = MifareClassic::class.java.name in techs,
            ultralight = MifareUltralight::class.java.name in techs,
            isoDep = IsoDep::class.java.name in techs,
            ndef = Ndef::class.java.name in techs,
            nfcA = NfcA::class.java.name in techs
        )
    }

    fun toCardData(tag: Tag): CardData {
        val nfcA = NfcA.get(tag)
        // CardData.atqa is stored in big-endian presentation order throughout
        // the app, while Android returns the wire order.
        val atqa = runCatching { nfcA?.atqa?.reversedArray() }.getOrNull() ?: ByteArray(2)
        val sak = runCatching { nfcA?.sak?.toInt() ?: 0 }.getOrDefault(0) and 0xFF
        val ats = runCatching { IsoDep.get(tag)?.hiLayerResponse }.getOrNull() ?: ByteArray(0)
        return CardData(
            uid = tag.id ?: ByteArray(0),
            atqa = atqa,
            sak = sak,
            ats = ats
        )
    }

    suspend fun detectTagType(tag: Tag): TagType = withContext(Dispatchers.IO) {
        val mfc = MifareClassic.get(tag)
        if (mfc != null) {
            return@withContext when (mfc.size) {
                320 -> TagType.MIFARE_MINI
                2048 -> TagType.MIFARE_2K
                4096 -> TagType.MIFARE_4K
                else -> TagType.MIFARE_1K
            }
        }
        val mfu = MifareUltralight.get(tag)
        if (mfu != null) {
            val version = readUltralightVersion(tag)
            if (version.isNotEmpty()) return@withContext MifareUltralightHelper.typeFromVersion(version)
            return@withContext if (mfu.type == MifareUltralight.TYPE_ULTRALIGHT_C) {
                TagType.ULTRALIGHT_C
            } else {
                TagType.ULTRALIGHT
            }
        }
        if (IsoDep.get(tag) != null) return@withContext TagType.HF_14A_4
        TagType.UNKNOWN
    }

    fun classicTypeFor(tag: Tag): MifareClassicType? {
        val mfc = MifareClassic.get(tag) ?: return null
        return MifareClassicType.fromBlockCount(mfc.blockCount)
    }

    suspend fun readUltralightVersion(tag: Tag): ByteArray = withContext(Dispatchers.IO) {
        val nfcA = NfcA.get(tag)
        if (nfcA != null) {
            return@withContext runCatching {
                nfcA.connect()
                try {
                    nfcA.transceive(byteArrayOf(0x60))
                } finally {
                    runCatching { nfcA.close() }
                }
            }.getOrDefault(ByteArray(0))
        }
        val mfu = MifareUltralight.get(tag) ?: return@withContext ByteArray(0)
        runCatching {
            mfu.connect()
            try {
                mfu.transceive(byteArrayOf(0x60))
            } finally {
                runCatching { mfu.close() }
            }
        }.getOrDefault(ByteArray(0))
    }

    suspend fun readUltralightPages(tag: Tag, pageCount: Int): List<ByteArray> =
        withContext(Dispatchers.IO) {
            val mfu = MifareUltralight.get(tag) ?: return@withContext emptyList()
            val pages = ArrayList<ByteArray>(pageCount)
            runCatching {
                mfu.connect()
                try {
                    var page = 0
                    while (page < pageCount) {
                        val remaining = pageCount - page
                        if (remaining >= 4) {
                            val chunk = runCatching { mfu.readPages(page) }.getOrNull()
                            if (chunk != null && chunk.size >= 16) {
                                for (i in 0 until 4) {
                                    pages.add(chunk.copyOfRange(i * 4, i * 4 + 4))
                                }
                                page += 4
                                continue
                            }
                        }
                        val one = runCatching { mfu.readPages(page) }.getOrNull()
                        if (one == null || one.size < 4) break
                        pages.add(one.copyOfRange(0, 4))
                        page++
                    }
                } finally {
                    runCatching { mfu.close() }
                }
            }
            pages
        }
}
