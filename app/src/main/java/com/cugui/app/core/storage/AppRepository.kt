package com.cugui.app.core.storage

import android.content.Context
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class ThemePreference(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark")
}

data class AppSettings(
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val dynamicColor: Boolean = true,
    val autoScan: Boolean = true,
    val autoConnect: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val backgroundLogging: Boolean = false
)

class AppRepository(context: Context) {
    private val prefs = context.getSharedPreferences("cugui_plus_prefs", Context.MODE_PRIVATE)
    private val cardsFile = File(context.filesDir, "cards.json")
    private val foldersFile = File(context.filesDir, "folders.json")
    private val dictsFile = File(context.filesDir, "dictionaries.json")
    private val readerEventsFile = File(context.filesDir, "reader_events.json")

    private val _cards = MutableStateFlow<List<CardSave>>(emptyList())
    val cards: StateFlow<List<CardSave>> = _cards.asStateFlow()

    private val _folders = MutableStateFlow<List<CardFolder>>(emptyList())
    val folders: StateFlow<List<CardFolder>> = _folders.asStateFlow()

    private val _dictionaries = MutableStateFlow<List<KeyDictionary>>(emptyList())
    val dictionaries: StateFlow<List<KeyDictionary>> = _dictionaries.asStateFlow()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _readerEvents = MutableStateFlow<List<ReaderEvent>>(emptyList())
    val readerEvents: StateFlow<List<ReaderEvent>> = _readerEvents.asStateFlow()

    init {
        loadAll()
    }

    private fun loadSettings(): AppSettings = AppSettings(
        theme = ThemePreference.entries.getOrElse(prefs.getInt("theme", 0)) { ThemePreference.SYSTEM },
        dynamicColor = prefs.getBoolean("dynamic_color", true),
        autoScan = prefs.getBoolean("auto_scan", true),
        autoConnect = prefs.getBoolean("auto_connect", false),
        hapticsEnabled = prefs.getBoolean("haptics_enabled", true),
        backgroundLogging = prefs.getBoolean("background_logging", false)
    )

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putInt("theme", next.theme.ordinal)
            .putBoolean("dynamic_color", next.dynamicColor)
            .putBoolean("auto_scan", next.autoScan)
            .putBoolean("auto_connect", next.autoConnect)
            .putBoolean("haptics_enabled", next.hapticsEnabled)
            .putBoolean("background_logging", next.backgroundLogging)
            .apply()
    }

    private fun loadAll() {
        _cards.value = readCards()
        _readerEvents.value = readReaderEvents()
        _folders.value = readFolders()
        val dicts = readDictionaries()
        if (dicts.isEmpty()) {
            val defaultDict = KeyDictionary(
                id = "builtin-default-mfc",
                name = "Built-in MIFARE Classic Keys",
                keys = MifareClassicHelper.defaultKeys,
                keyLengthHex = 12,
                colorHex = "#059669"
            )
            _dictionaries.value = listOf(defaultDict)
            saveDictionaries(_dictionaries.value)
        } else {
            _dictionaries.value = dicts
        }
    }

    // ---- Reader events (emulator detection log) ----

    fun addReaderEvents(events: List<ReaderEvent>): Int {
        if (events.isEmpty()) return 0
        val list = _readerEvents.value.toMutableList()
        val seen = list.mapTo(HashSet()) { it.dedupeKey }
        var added = 0
        for (e in events) {
            if (seen.add(e.dedupeKey)) {
                list.add(e)
                added++
            }
        }
        if (added > 0) {
            val trimmed = if (list.size > 3000) list.takeLast(3000) else list
            _readerEvents.value = trimmed
            saveReaderEvents(trimmed)
        }
        return added
    }

    fun clearReaderEvents() {
        _readerEvents.value = emptyList()
        saveReaderEvents(emptyList())
    }

    private fun readReaderEvents(): List<ReaderEvent> = runCatching {
        if (!readerEventsFile.exists()) return emptyList()
        val arr = JSONArray(readerEventsFile.readText())
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            ReaderEvent(
                timestamp = o.optLong("ts"),
                uid = o.optLong("uid"),
                block = o.optInt("block"),
                keyType = o.optInt("keyType", 0x60),
                isNested = o.optBoolean("nested"),
                nt = o.optLong("nt"),
                nr = o.optLong("nr"),
                ar = o.optLong("ar")
            )
        }
    }.getOrDefault(emptyList())

    private fun saveReaderEvents(list: List<ReaderEvent>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { e ->
                arr.put(JSONObject().apply {
                    put("ts", e.timestamp)
                    put("uid", e.uid)
                    put("block", e.block)
                    put("keyType", e.keyType)
                    put("nested", e.isNested)
                    put("nt", e.nt)
                    put("nr", e.nr)
                    put("ar", e.ar)
                })
            }
            readerEventsFile.writeText(arr.toString())
        }
    }

    // ---- Cards ----

    fun upsertCard(card: CardSave) {
        val list = _cards.value.toMutableList()
        val idx = list.indexOfFirst { it.id == card.id }
        if (idx >= 0) list[idx] = card else list.add(0, card)
        _cards.value = list
        saveCards(list)
    }

    fun deleteCard(cardId: String) {
        val list = _cards.value.filterNot { it.id == cardId }
        _cards.value = list
        saveCards(list)
    }

    fun upsertFolder(folder: CardFolder) {
        val list = _folders.value.toMutableList()
        val idx = list.indexOfFirst { it.id == folder.id }
        if (idx >= 0) list[idx] = folder else list.add(folder)
        _folders.value = list
        saveFolders(list)
    }

    fun deleteFolder(folderId: String) {
        val folderList = _folders.value.filterNot { it.id == folderId }
        val cardList = _cards.value.map { if (it.folderId == folderId) it.copy(folderId = null) else it }
        _folders.value = folderList
        _cards.value = cardList
        saveFolders(folderList)
        saveCards(cardList)
    }

    // ---- Dictionaries ----

    fun upsertDictionary(dict: KeyDictionary) {
        val list = _dictionaries.value.toMutableList()
        val idx = list.indexOfFirst { it.id == dict.id }
        if (idx >= 0) list[idx] = dict else list.add(dict)
        _dictionaries.value = list
        saveDictionaries(list)
    }

    fun deleteDictionary(dictId: String) {
        val list = _dictionaries.value.filterNot { it.id == dictId }
        _dictionaries.value = list
        saveDictionaries(list)
    }

    fun parseDictionaryText(name: String, rawText: String): KeyDictionary {
        val allowedSizes = setOf(12, 8, 32)
        var detectedLen = 0
        val seen = HashSet<String>()
        val keys = mutableListOf<ByteArray>()

        for (rawLine in rawText.lineSequence()) {
            var line = rawLine.trim().replace('#', ' ')
            if (line.contains(' ')) line = line.substringBefore(' ')
            if (line.length in allowedSizes && ByteUtils.isValidHex(line)) {
                if (detectedLen == 0) detectedLen = line.length
                if (line.length == detectedLen) {
                    val upper = line.uppercase()
                    if (seen.add(upper)) {
                        keys.add(ByteUtils.hexToBytes(upper))
                    }
                }
            }
        }
        return KeyDictionary(
            name = name,
            keys = keys,
            keyLengthHex = detectedLen.takeIf { it > 0 } ?: 12
        )
    }

    private fun readCards(): List<CardSave> = runCatching {
        if (!cardsFile.exists()) return emptyList()
        val arr = JSONArray(cardsFile.readText())
        List(arr.length()) { CardConverters.jsonToCard(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    private fun saveCards(list: List<CardSave>) {
        val arr = JSONArray()
        list.forEach { arr.put(CardConverters.cardToJson(it)) }
        cardsFile.writeText(arr.toString())
    }

    private fun readFolders(): List<CardFolder> = runCatching {
        if (!foldersFile.exists()) return emptyList()
        val arr = JSONArray(foldersFile.readText())
        List(arr.length()) {
            val o = arr.getJSONObject(it)
            CardFolder(
                id = o.getString("id"),
                name = o.getString("name"),
                colorHex = o.optString("color", "#059669"),
                parentId = if (o.has("parentId") && !o.isNull("parentId")) o.getString("parentId") else null
            )
        }
    }.getOrDefault(emptyList())

    private fun saveFolders(list: List<CardFolder>) {
        val arr = JSONArray()
        list.forEach { f ->
            arr.put(JSONObject().apply {
                put("id", f.id)
                put("name", f.name)
                put("color", f.colorHex)
                f.parentId?.let { put("parentId", it) }
            })
        }
        foldersFile.writeText(arr.toString())
    }

    private fun readDictionaries(): List<KeyDictionary> = runCatching {
        if (!dictsFile.exists()) return emptyList()
        val arr = JSONArray(dictsFile.readText())
        List(arr.length()) { idx ->
            val o = arr.getJSONObject(idx)
            val keysArr = o.getJSONArray("keys")
            val keys = List(keysArr.length()) { k -> ByteUtils.hexToBytes(keysArr.getString(k)) }
            KeyDictionary(
                id = o.getString("id"),
                name = o.getString("name"),
                keys = keys,
                keyLengthHex = o.optInt("keyLength", 12),
                colorHex = o.optString("color", "#059669")
            )
        }
    }.getOrDefault(emptyList())

    private fun saveDictionaries(list: List<KeyDictionary>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id)
                put("name", d.name)
                put("keyLength", d.keyLengthHex)
                put("color", d.colorHex)
                put("keys", JSONArray(d.keys.map { ByteUtils.bytesToHex(it) }))
            })
        }
        dictsFile.writeText(arr.toString())
    }
}
