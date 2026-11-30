package com.cugui.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cugui.app.core.iso7816.DesfireKeyType
import com.cugui.app.core.iso7816.DesfireReader
import com.cugui.app.core.iso7816.DesfireUnlock
import com.cugui.app.core.iso7816.EmvReader
import com.cugui.app.core.iso7816.NdefBuilder
import com.cugui.app.core.iso7816.NdefT4T
import com.cugui.app.core.iso7816.Iso7816Reader
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.KeyValueRow
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.core.util.Haptics
import com.cugui.app.ui.components.copyToClipboard
import com.cugui.app.ui.theme.MonoStyle
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class UnlockType(val label: String) {
    AUTO("Auto"),
    AES("AES"),
    DES3("3DES")
}

private data class ApduPreset(val label: String, val hex: String)

private val apduPresets = listOf(
    ApduPreset("Get UID (00 CA 00 00 00)", "00CA000000"),
    ApduPreset("Select master file (3F00)", "00A4000C023F00"),
    ApduPreset("Read binary 16 bytes from 0", "00B000000010"),
    ApduPreset("Select NDEF application", "00A4040007D276000085010100"),
    ApduPreset("Select NDEF CC file (E103)", "00A4000C02E103"),
    ApduPreset("DESFire GET VERSION", "9060000000"),
    ApduPreset("Select EMV PPSE", "00A404000E325041592E5359532E444446303100"),
    ApduPreset("EMV GET PROCESSING OPTIONS", "80A8000002830000"),
    ApduPreset("Get CPLC", "80CA9F7F00")
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Iso7816Panel(
    protocol: ChameleonProtocol,
    initialCard: CardData?,
    initialName: String,
    repository: AppRepository,
    onEntriesChanged: (List<Iso7816Entry>) -> Unit = {},
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var card by remember(initialCard) { mutableStateOf(initialCard) }
    var name by remember(initialName) { mutableStateOf(initialName) }
    var entries by remember { mutableStateOf<List<Iso7816Entry>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var apduInput by remember { mutableStateOf("00CA000000") }
    var lastResponse by remember { mutableStateOf<Iso7816Entry?>(null) }
    var presetExpanded by remember { mutableStateOf(false) }
    var keyNoInput by remember { mutableStateOf("3") }
    var unlockKeyHex by remember { mutableStateOf("00000000000000000000000000000000") }
    var unlockType by remember { mutableStateOf(UnlockType.AUTO) }
    var emvInfo by remember { mutableStateOf<EmvReader.EmvCardInfo?>(null) }
    val appSettings by repository.settings.collectAsState()
    var ndefText by remember { mutableStateOf("https://example.com") }
    var ndefIsUri by remember { mutableStateOf(true) }
    var ndefInfo by remember { mutableStateOf<NdefT4T.Info?>(null) }
    var ndefDecoded by remember { mutableStateOf<String?>(null) }
    var ndefBusy by remember { mutableStateOf(false) }
    var apduSupported by remember { mutableStateOf<Boolean?>(null) }
    var supportsChecked by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val caps = runCatching { protocol.getDeviceCapabilities() }.getOrNull()
        apduSupported = caps?.contains(ChameleonCommand.HF14A4_READER_APDU.value)
        supportsChecked = true
    }

    LaunchedEffect(initialCard) {
        if (initialCard != null) {
            entries = emptyList()
            onEntriesChanged(emptyList())
        }
    }

    fun publishEntries(next: List<Iso7816Entry>) {
        entries = next
        onEntriesChanged(next)
    }

    fun appendEntry(entry: Iso7816Entry) {
        publishEntries(entries + entry)
    }

    val uidHex = card?.let { ByteUtils.bytesToHex(it.uid, spaced = true) } ?: ""

    fun scanCard() {
        if (busy) return
        scope.launch {
            busy = true
            status = "Scanning for ISO14443-A card..."
            catchingNonCancel {
                if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                val found = protocol.scan14443aTag() ?: error("No card in the field")
                if (found.ats.isEmpty()) error("Card found, but it has no ATS (not ISO14443-4)")
                card = found
                if (name.isBlank()) name = ByteUtils.bytesToHex(found.uid, spaced = true)
                status = "Card detected: SAK 0x%02X, ATS %d bytes".format(found.sak, found.ats.size)
            }.onFailure {
                card = null
                status = ""
                onShowMessage("Scan failed: ${it.message}")
            }
            busy = false
        }
    }

    fun runProbe() {
        val c = card ?: return
        if (busy) return
        scope.launch {
            busy = true
            emvInfo = null
            publishEntries(emptyList())
            status = "Reading card..."
            val result = catchingNonCancel {
                Iso7816Reader.probe(
                    protocol = protocol,
                    onEntry = { entry -> appendEntry(entry) },
                    onStatus = { status = it }
                )
            }
            result.onFailure { onShowMessage("Read failed: ${it.message}") }
            if (result.isSuccess) {
                val probe = result.getOrThrow()
                card = probe.card
                val hasEmvEntries = probe.entries.any {
                    it.title.contains("READ RECORD") || it.title.contains("PPSE") || it.title.contains("EMV")
                }
                if (hasEmvEntries) {
                    val parsed = EmvReader.parseEntries(probe.entries)
                    if (parsed.isUseful()) emvInfo = parsed
                }
                status = "Read complete: ${probe.entries.size} entries"
                onShowMessage("Card read complete")
            }
            busy = false
        }
    }

    fun runEmvScan() {
        if (busy) return
        scope.launch {
            busy = true
            status = "Reading credit/debit card (EMV)..."
            emvInfo = null
            val result = catchingNonCancel {
                EmvReader.read(
                    protocol = protocol,
                    onEntry = { appendEntry(it) },
                    onStatus = { status = it }
                )
            }
            val inApp = result.getOrNull()
            val pan = inApp?.pan

            // The in-app T=CL session drives ISO-DEP I-blocks through the raw 14A
            // command (2010). On firmware that leaves the RC522 receive interrupt
            // armed after RATS, the first APDU after activation is silently
            // dropped, so EmvReader returns an empty/failed-looking result instead
            // of throwing. A missing PAN therefore means "try the firmware EMV
            // scan", not "there is nothing to read".
            if (inApp != null && pan != null) {
                emvInfo = inApp
                status = "EMV read complete: ${inApp.brand ?: "card"} • ${pan.take(6)}…${pan.takeLast(4)}"
                if (appSettings.hapticsEnabled) Haptics.success(context)
                onShowMessage("Card number read")
                busy = false
                return@launch
            }

            status = "In-app EMV yielded no card number, trying firmware EMV scan..."
            // Firmware fallback (6005): the whole PPSE -> AID -> GPO -> records
            // sequence runs inside one device call and is not affected by the
            // raw-session interrupt bug.
            val fallback = catchingNonCancel { Iso7816Reader.emvScan(protocol) }
            fallback.onSuccess { (emvCard, emvEntries) ->
                card = emvCard
                publishEntries(entries + emvEntries)
                val parsed = EmvReader.parseEntries(emvEntries)
                val best = if (parsed.isUseful() || parsed.pan != null) parsed else inApp
                best?.let { emvInfo = it }
                val usable = best?.isUseful() == true || best?.pan != null
                status = if (usable) "Firmware EMV scan: ${emvEntries.size} APDU exchanges" else "No EMV payment data returned"
                if (appSettings.hapticsEnabled) {
                    if (best?.pan != null) Haptics.success(context) else Haptics.error(context)
                }
                onShowMessage(
                    when {
                        parsed.pan != null -> "Card number read (firmware scan)"
                        usable -> "Firmware EMV scan complete"
                        else -> "No EMV payment data returned"
                    }
                )
            }.onFailure { err ->
                inApp?.let { emvInfo = it }
                status = if (inApp?.isUseful() == true) "No card number exposed" else "No EMV payment data returned"
                val why = err.message ?: result.exceptionOrNull()?.message ?: "no data"
                onShowMessage("EMV read failed: $why")
            }
            busy = false
        }
    }

    fun sendManual() {
        val clean = apduInput.replace(Regex("[^0-9A-Fa-f]"), "")
        if (clean.isEmpty() || clean.length % 2 != 0) {
            onShowMessage("Enter a valid hex APDU")
            return
        }
        val apdu = ByteUtils.hexToBytes(clean)
        if (apdu.size > 61) {
            onShowMessage("APDU too long for this firmware (max 61 bytes)")
            return
        }
        if (busy) return
        scope.launch {
            busy = true
            status = "Sending APDU..."
            val entry = catchingNonCancel {
                val r = protocol.hf14a4ReaderApdu(apdu)
                Iso7816Entry(
                    title = "Manual APDU",
                    apduHex = ByteUtils.bytesToHex(apdu, spaced = true),
                    responseHex = ByteUtils.bytesToHex(r.data, spaced = true),
                    sw = r.statusWord,
                    dataText = Iso7816Reader.decodePayloadText(r.data)
                )
            }.getOrElse {
                Iso7816Entry(
                    title = "Manual APDU",
                    apduHex = ByteUtils.bytesToHex(apdu, spaced = true),
                    responseHex = it.message ?: "APDU error",
                    sw = null,
                    dataText = null
                )
            }
            lastResponse = entry
            appendEntry(entry)
            status = ""
            busy = false
        }
    }

    fun runDesfire() {
        if (busy) return
        scope.launch {
            busy = true
            status = "Reading DESFire applications and files..."
            try {
                val produced = DesfireReader.read(
                    protocol = protocol,
                    onEntry = { appendEntry(it) },
                    onStatus = { status = it }
                )
                status = "DESFire read complete: ${produced.size} entries"
                onShowMessage("DESFire read complete")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                onShowMessage("DESFire read failed: ${t.message}")
            }
            busy = false
        }
    }

    fun selectedKeyTypes(): List<DesfireKeyType> = when (unlockType) {
        UnlockType.AUTO -> listOf(DesfireKeyType.AES, DesfireKeyType.DES3)
        UnlockType.AES -> listOf(DesfireKeyType.AES)
        UnlockType.DES3 -> listOf(DesfireKeyType.DES3)
    }

    fun runUnlock() {
        if (busy) return
        val keyNo = keyNoInput.toIntOrNull()?.coerceIn(0, 13) ?: 3
        val clean = unlockKeyHex.replace(" ", "").trim()
        val key = runCatching { ByteUtils.hexToBytes(clean) }.getOrNull()
        if (key == null || key.size != 16) {
            onShowMessage("Key must be 16 bytes (32 hex characters)")
            return
        }
        scope.launch {
            busy = true
            status = "Authenticating with key $keyNo..."
            try {
                val produced = DesfireReader.read(
                    protocol = protocol,
                    unlock = DesfireUnlock(keyNo, key, selectedKeyTypes()),
                    onEntry = { appendEntry(it) },
                    onStatus = { status = it }
                )
                status = "Unlock read complete: ${produced.size} entries"
                onShowMessage("Unlock read complete")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                onShowMessage("Unlock failed: ${t.message}")
            }
            busy = false
        }
    }

    fun runTryDefaults() {
        if (busy) return
        val keyNo = keyNoInput.toIntOrNull()?.coerceIn(0, 13) ?: 3
        scope.launch {
            busy = true
            status = "Trying common DESFire keys for key $keyNo..."
            try {
                val found = DesfireReader.tryDefaultUnlock(
                    protocol = protocol,
                    keyNo = keyNo,
                    onEntry = { appendEntry(it) },
                    onStatus = { status = it }
                )
                if (found != null) {
                    status = "Key found (${found.types.first().label}). Reading files..."
                    val produced = DesfireReader.read(
                        protocol = protocol,
                        unlock = found,
                        onEntry = { appendEntry(it) },
                        onStatus = { status = it }
                    )
                    status = "Unlocked read complete: ${produced.size} entries"
                    onShowMessage("Default key worked — files read")
                } else {
                    status = ""
                    onShowMessage("No common default key matched")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                onShowMessage("Default key attempt failed: ${t.message}")
            }
            busy = false
        }
    }

    fun runNdefRead() {
        if (ndefBusy) return
        scope.launch {
            ndefBusy = true
            status = "Reading NDEF..."
            try {
                val result = NdefT4T.read(
                    protocol = protocol,
                    onEntry = { appendEntry(it) },
                    onStatus = { status = it }
                )
                ndefInfo = result.info
                ndefDecoded = result.decoded
                status = "NDEF read: ${result.message.size} bytes"
                if (appSettings.hapticsEnabled) Haptics.success(context)
                onShowMessage("NDEF read complete")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                if (appSettings.hapticsEnabled) Haptics.error(context)
                onShowMessage("NDEF read failed: ${t.message}")
            }
            ndefBusy = false
        }
    }

    fun runNdefWrite() {
        if (ndefBusy) return
        val message = if (ndefIsUri) NdefBuilder.uri(ndefText.trim()) else NdefBuilder.text(ndefText)
        if (ndefText.isBlank()) {
            onShowMessage("Enter NDEF content first")
            return
        }
        scope.launch {
            ndefBusy = true
            status = "Writing NDEF..."
            try {
                val info = NdefT4T.write(
                    protocol = protocol,
                    message = message,
                    onEntry = { appendEntry(it) },
                    onStatus = { status = it }
                )
                ndefInfo = info
                status = "NDEF written: ${message.size} bytes"
                if (appSettings.hapticsEnabled) Haptics.success(context)
                onShowMessage("NDEF written successfully")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                if (appSettings.hapticsEnabled) Haptics.error(context)
                onShowMessage("NDEF write failed: ${t.message}")
            }
            ndefBusy = false
        }
    }

    fun saveToCards() {
        val c = card ?: return
        val uid = ByteUtils.bytesToHex(c.uid, spaced = true)
        val existing = repository.cards.value.firstOrNull {
            it.tag == TagType.HF_14A_4 && it.uid.equals(uid, ignoreCase = true)
        }
        val save = CardSave(
            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
            uid = uid,
            name = name.ifBlank { uid },
            tag = TagType.HF_14A_4,
            sak = c.sak,
            atqa = c.atqa,
            ats = c.ats,
            data = existing?.data ?: emptyList(),
            extraData = CardSaveExtra(iso7816Entries = entries),
            folderId = existing?.folderId
        )
        repository.upsertCard(save)
        onShowMessage(if (existing != null) "Updated card in Cards" else "Saved to Cards")
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (supportsChecked && apduSupported == false) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    "This firmware does not report ISO14443-4 APDU support (command 6004). Flash a current ChameleonUltra firmware to use this tool — the card itself is not the problem.",
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                "ISO14443-4 (T=CL) cards contain a CPU and an ISO7816 file system. They cannot be cloned or memory-dumped — this tool reads the data the card exposes (NDEF, EMV, DESFire, Java Card) and logs every APDU. Auto Read detects MIFARE DESFire automatically and reads its applications and plain files; files protected by keys are reported but cannot be read without the key.",
                modifier = Modifier.padding(14.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }

        ElevatedCard(shape = RoundedCornerShape(18.dp)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (card == null) "No card scanned" else "ISO14443-4 card",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    if (card != null) {
                        InfoBadge("ATS ${card!!.ats.size}B")
                    }
                }

                if (card == null) {
                    Button(onClick = { scanCard() }, enabled = !busy && apduSupported != false, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        } else {
                            Icon(Icons.Rounded.Nfc, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Scan ISO14443-4 Card")
                    }
                } else {
                    val c = card!!
                    KeyValueRow("UID", uidHex, mono = true, copyable = true) { onShowMessage("UID copied") }
                    KeyValueRow("SAK", "%02X".format(c.sak), mono = true)
                    KeyValueRow("ATQA", ByteUtils.bytesToHex(c.atqa, spaced = true), mono = true)
                    KeyValueRow("ATS", ByteUtils.bytesToHex(c.ats, spaced = true), mono = true)
                    Text(
                        "Interface: ${describeAts(c.ats)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Card name") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { runProbe() },
                            enabled = !busy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.DocumentScanner, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Auto Read", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        FilledTonalButton(
                            onClick = { runEmvScan() },
                            enabled = !busy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.CreditCard, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Credit/Debit Card", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    FilledTonalButton(
                        onClick = { runDesfire() },
                        enabled = !busy && apduSupported != false,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.Memory, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("DESFire Read (applications & files)")
                    }
                    OutlinedButton(
                        onClick = { scanCard() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Re-scan Card") }
                }

                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (status.isNotBlank()) {
                    Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (card != null) {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("Unlock Protected Files (DESFire)")
                    Text(
                        "If a file's access rights require a key, authenticate with that application key first. Factory default keys are sometimes still valid on cards that were never provisioned.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = keyNoInput,
                            onValueChange = { keyNoInput = it.filter(Char::isDigit).take(2) },
                            label = { Text("Key no.") },
                            modifier = Modifier.width(96.dp),
                            singleLine = true
                        )
                        Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            UnlockType.entries.forEach { t ->
                                FilterChip(
                                    selected = unlockType == t,
                                    onClick = { unlockType = t },
                                    label = { Text(t.label, maxLines = 1) }
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = unlockKeyHex,
                        onValueChange = { unlockKeyHex = it.uppercase() },
                        label = { Text("Key (16 bytes hex)") },
                        textStyle = MonoStyle,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        supportingText = {
                            Text("${unlockKeyHex.replace(" ", "").length / 2} / 16 bytes")
                        }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { runUnlock() },
                            enabled = !busy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) { Text("Unlock & Read", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        FilledTonalButton(
                            onClick = { runTryDefaults() },
                            enabled = !busy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) { Text("Try Defaults", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                    }
                    Text(
                        "Only use default keys on your own card. DESFire limits wrong attempts per key until the next power cycle.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (card != null) {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("NDEF (Type 4 tag)")
                    Text(
                        "Read or write an NFC Forum Type 4 NDEF message. This works on tags that expose the NDEF application over ISO14443-4.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = ndefIsUri,
                            onClick = { ndefIsUri = true },
                            label = { Text("URI") }
                        )
                        FilterChip(
                            selected = !ndefIsUri,
                            onClick = { ndefIsUri = false },
                            label = { Text("Text") }
                        )
                    }
                    OutlinedTextField(
                        value = ndefText,
                        onValueChange = { ndefText = it },
                        label = { Text(if (ndefIsUri) "URI / URL" else "Text") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { runNdefRead() },
                            enabled = !ndefBusy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            if (ndefBusy) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text("Read NDEF", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Button(
                            onClick = { runNdefWrite() },
                            enabled = !ndefBusy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Write NDEF", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ndefInfo?.let { info ->
                        Text(
                            "File %04X • max %d bytes • %s".format(
                                info.fileId,
                                info.maxSize,
                                if (info.writable) "writable" else "read-only"
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    ndefDecoded?.let { decoded ->
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f))) {
                            Text(decoded, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        emvInfo?.let { info ->
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            info.brand ?: "Payment Card",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        val brand = info.brand
                        if (brand != null) InfoBadge(brand)
                    }
                    info.pan?.let { pan ->
                        KeyValueRow("Card number", groupPan(pan), mono = true, copyable = true) { onShowMessage("Card number copied") }
                    }
                    info.expiry?.let { KeyValueRow("Expiry", it, mono = true) }
                    info.holder?.let { KeyValueRow("Cardholder", it) }
                    info.selected?.let { KeyValueRow("Application", it.label ?: ByteUtils.bytesToHex(it.aid), mono = it.label == null) }
                    info.selected?.let { KeyValueRow("AID", ByteUtils.bytesToHex(it.aid), mono = true, copyable = true) { onShowMessage("AID copied") } }
                    info.country?.let { KeyValueRow("Country code", it, mono = true) }
                    info.currency?.let { KeyValueRow("Currency code", it, mono = true) }
                    info.aipHex?.let { KeyValueRow("AIP", it, mono = true) }
                    if (info.pan == null && info.track2 == null) {
                        Text(
                            "The card did not expose its number to a contactless terminal without a transaction. Application data is shown above.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (card != null) {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("Manual APDU Console")
                    ExposedDropdownMenuBox(expanded = presetExpanded, onExpandedChange = { presetExpanded = it }) {
                        OutlinedTextField(
                            value = "Choose a preset",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Presets") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = presetExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(expanded = presetExpanded, onDismissRequest = { presetExpanded = false }) {
                            apduPresets.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text(preset.label) },
                                    onClick = {
                                        presetExpanded = false
                                        apduInput = preset.hex
                                    }
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = apduInput,
                        onValueChange = { apduInput = it.uppercase() },
                        label = { Text("APDU (hex, max 61 bytes)") },
                        textStyle = MonoStyle,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { sendManual() },
                            enabled = !busy && apduSupported != false,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Send, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Send")
                        }
                        OutlinedButton(
                            onClick = {
                                val clean = apduInput.replace(" ", "").trim()
                                if (clean.isNotEmpty()) {
                                    copyToClipboard(context, "APDU", clean)
                                    onShowMessage("APDU copied")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Copy APDU") }
                    }

                    lastResponse?.let { resp ->
                        Iso7816EntryCard(resp, highlighted = true)
                    }
                }
            }
        }

        if (entries.isNotEmpty()) {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("Read Data (${entries.size} entries)", modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            copyToClipboard(context, "ISO7816 transcript", formatTranscript(uidHex, name, entries))
                            onShowMessage("Transcript copied")
                        }) { Text("Copy all") }
                    }
                    entries.forEach { entry ->
                        Iso7816EntryCard(entry)
                    }
                }
            }

            Button(
                onClick = { saveToCards() },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.SaveAlt, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Save to Cards")
            }
        }
    }
}

@Composable
fun Iso7816EntryCard(entry: Iso7816Entry, highlighted: Boolean = false) {
    val container = if (highlighted) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    Card(colors = CardDefaults.cardColors(containerColor = container), shape = RoundedCornerShape(12.dp)) {
        Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    entry.title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                entry.sw?.let { sw ->
                    InfoBadge(
                        text = "SW $sw",
                        containerColor = if (sw == "9000") MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.tertiaryContainer
                    )
                }
            }
            if (entry.apduHex.isNotBlank()) {
                Text(
                    "TX ${entry.apduHex}",
                    style = MonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (entry.responseHex.isNotBlank()) {
                Text(
                    "RX ${entry.responseHex}",
                    style = MonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize)
                )
            }
            entry.sw?.let { sw ->
                val meaning = swMeaning(sw)
                if (meaning != null) {
                    Text(meaning, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            entry.dataText?.let { text ->
                Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

fun swMeaning(sw: String): String? = when (sw.uppercase()) {
    "9000" -> "Success"
    "6282" -> "End of file reached"
    "6300" -> "Authentication failed / no information"
    "6982" -> "Security status not satisfied"
    "6985" -> "Conditions of use not satisfied"
    "6A81" -> "Function not supported"
    "6A82" -> "File or application not found"
    "6A83" -> "Record not found"
    "6A86" -> "Incorrect P1/P2"
    "6A87" -> "Lc inconsistent with P1/P2"
    "6D00" -> "Instruction not supported"
    "6E00" -> "Class not supported"
    "6F00" -> "Command aborted"
    "9100" -> "DESFire: success"
    "91AF" -> "DESFire: additional frame expected"
    "91AE" -> "DESFire: authentication error"
    "91BE" -> "DESFire: boundary error"
    "911C" -> "DESFire: illegal command"
    "911E" -> "DESFire: integrity error"
    "917E" -> "DESFire: length error"
    "919D" -> "DESFire: permission denied"
    "91A0" -> "DESFire: application not found"
    "91A1" -> "DESFire: file not found"
    "9140" -> "DESFire: no such key"
    "9162" -> "DESFire: EEPROM error"
    "9163" -> "DESFire: command aborted"
    "91F0" -> "DESFire: file already exists"
    else -> null
}

private fun describeAts(ats: ByteArray): String {
    if (ats.isEmpty()) return "no ATS"
    val sb = StringBuilder("TS=0x%02X".format(ats[0].toInt() and 0xFF))
    if (ats.size >= 2) {
        val t0 = ats[1].toInt() and 0xFF
        val fsc = t0 and 0x0F
        val present = buildList {
            if (t0 and 0x10 != 0) add("TA")
            if (t0 and 0x20 != 0) add("TB")
            if (t0 and 0x40 != 0) add("TC")
        }
        sb.append(", T0=0x%02X".format(t0))
        sb.append(", FSCI=$fsc")
        if (present.isNotEmpty()) sb.append(", interface: ${present.joinToString("+")}")
        if (ats.size > 2) sb.append(", T0 bytes: ${ByteUtils.bytesToHex(ats.copyOfRange(2, ats.size))}")
    }
    return sb.toString()
}

fun formatTranscript(uid: String, name: String, entries: List<Iso7816Entry>): String = buildString {
    appendLine("CUGUI+ ISO7816 / ISO14443-4 transcript")
    appendLine("Card: ${name.ifBlank { uid }}")
    appendLine("UID: $uid")
    appendLine("Entries: ${entries.size}")
    appendLine()
    entries.forEachIndexed { idx, e ->
        appendLine("${idx + 1}. ${e.title}" + (e.sw?.let { "  (SW $it${swMeaning(it)?.let { m -> " — $m" } ?: ""})" } ?: ""))
        if (e.apduHex.isNotBlank()) appendLine("   TX: ${e.apduHex}")
        if (e.responseHex.isNotBlank()) appendLine("   RX: ${e.responseHex}")
        e.dataText?.let { appendLine("   → ${it.replace("\n", "\n   ")}") }
        appendLine()
    }
}


/** runCatching that keeps coroutine cancellation working. */
private inline fun <T> catchingNonCancel(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }


private fun groupPan(pan: String): String {
    val clean = pan.filter(Char::isDigit)
    if (clean.length < 12) return pan
    return clean.chunked(4).joinToString(" ")
}
