package com.cugui.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cugui.app.core.model.ChameleonCommand
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.launch

private enum class TermTone { OUTPUT, INPUT, OK, ERROR, MUTED }

private data class TermLine(val text: String, val tone: TermTone)

private val termBackground = Color(0xFF0D1117)
private val termDefault = Color(0xFFD0D7DE)
private val termGreen = Color(0xFF3FB950)
private val termRed = Color(0xFFF85149)
private val termBlue = Color(0xFF58A6FF)
private val termMuted = Color(0xFF8B949E)

@Composable
fun CommandTerminalView(
    protocol: ChameleonProtocol,
    onShowMessage: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var lines by remember {
        mutableStateOf(
            listOf(
                TermLine("CUGUI+ command terminal", TermTone.OK),
                TermLine("Type 'help' for the command list.", TermTone.MUTED)
            )
        )
    }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf<List<String>>(emptyList()) }
    val listState = rememberLazyListState()

    fun append(text: String, tone: TermTone = TermTone.OUTPUT) {
        lines = (lines + TermLine(text, tone)).takeLast(500)
    }

    fun appendBlock(text: String, tone: TermTone = TermTone.OUTPUT) {
        text.split('\n').forEach { append(it, tone) }
    }

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) {
            listState.animateScrollToItem(lines.lastIndex)
        }
    }

    fun runCommand(raw: String) {
        val command = raw.trim()
        if (command.isEmpty()) return
        input = ""
        history = (history + command).takeLast(30)
        append("> $command", TermTone.INPUT)
        val firstSpace = command.indexOf(' ')
        val verb = (if (firstSpace >= 0) command.substring(0, firstSpace) else command).lowercase()
        val rest = if (firstSpace >= 0) command.substring(firstSpace + 1).trim() else ""
        val arg1 = rest.substringBefore(' ').trim()
        val arg2 = rest.substringAfter(' ', "").trim()

        when (verb) {
            "help", "?" -> appendBlock(
                """
                Commands:
                  help                     show this list
                  info                     connection and device summary
                  battery                  battery voltage / percent
                  settings                 read device settings
                  caps                     supported command IDs
                  mode reader|emulator     switch device mode
                  slot <1-8>               activate a hardware slot
                  cmd <id> [hex]           send a Chameleon command
                  hf <hex>                 send raw ISO14443-A bytes
                  apdu <hex>               send an ISO7816 reader APDU
                  clear                    clear the terminal
                  history                  show recent commands
                """.trimIndent(),
                TermTone.OUTPUT
            )

            "clear" -> lines = emptyList()

            "history" -> {
                if (history.isEmpty()) append("No commands yet.", TermTone.MUTED)
                else history.forEach { append("  $it", TermTone.MUTED) }
            }

            "info" -> scope.launch {
                busy = true
                runCatching {
                    val reader = protocol.isReaderDeviceMode()
                    val battery = protocol.getBatteryCharge()
                    val fw = protocol.getFirmwareVersion()
                    val type = protocol.getDeviceType()
                    append("Device : ${type.displayName}", TermTone.OK)
                    append("Firmware: v${fw.formatted}", TermTone.OUTPUT)
                    append("Mode   : ${if (reader) "Reader" else "Emulator"}", TermTone.OUTPUT)
                    append("Battery: ${battery.percent}% (${battery.voltageMv} mV)", TermTone.OUTPUT)
                }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                busy = false
            }

            "battery" -> scope.launch {
                busy = true
                runCatching {
                    val b = protocol.getBatteryCharge()
                    append("${b.percent}%  ${b.voltageMv} mV${b.condition?.let { "  ${it.label}" } ?: ""}", TermTone.OK)
                }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                busy = false
            }

            "settings" -> scope.launch {
                busy = true
                runCatching {
                    val s = protocol.getDeviceSettings()
                    append("animation=${s.animation.label}  A=${s.aPress.label}  B=${s.bPress.label}", TermTone.OUTPUT)
                    append("long A=${s.aLongPress.label}  long B=${s.bLongPress.label}", TermTone.OUTPUT)
                    append("pairing=${s.pairingEnabled}  key=${s.pairingKey}  sleep=${s.wakeTimeSeconds ?: "-"}s", TermTone.OUTPUT)
                }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                busy = false
            }

            "caps" -> scope.launch {
                busy = true
                runCatching {
                    val caps = protocol.getDeviceCapabilities()
                    append("${caps.size} commands: ${caps.joinToString(" ")}", TermTone.OK)
                }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                busy = false
            }

            "mode" -> scope.launch {
                busy = true
                val reader = when (arg1.lowercase()) {
                    "reader", "r" -> true
                    "emulator", "e", "tag" -> false
                    else -> null
                }
                if (reader == null) {
                    append("usage: mode reader|emulator", TermTone.ERROR)
                } else {
                    runCatching {
                        protocol.setReaderDeviceMode(reader)
                        append("Mode set to ${if (reader) "Reader" else "Emulator"}", TermTone.OK)
                    }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                }
                busy = false
            }

            "slot" -> scope.launch {
                busy = true
                val slot = arg1.toIntOrNull()
                if (slot == null || slot !in 1..8) {
                    append("usage: slot <1-8>", TermTone.ERROR)
                } else {
                    runCatching {
                        protocol.activateSlot(slot - 1)
                        append("Slot ${slot} active", TermTone.OK)
                    }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                }
                busy = false
            }

            "cmd" -> scope.launch {
                busy = true
                val id = arg1.toIntOrNull()
                if (id == null) {
                    append("usage: cmd <commandId> [hexPayload]", TermTone.ERROR)
                } else {
                    runCatching {
                        val payload = if (arg2.isBlank()) ByteArray(0) else ByteUtils.hexToBytes(arg2)
                        val resp = protocol.sendRawCommand(id, payload)
                        if (resp == null) {
                            append("$id -> no response (skipReceive)", TermTone.MUTED)
                        } else {
                            append("status=0x${resp.status.toString(16)} len=${resp.data.size}", if (resp.status == 0x68 || resp.status == 0x00 || resp.status == 0x40) TermTone.OK else TermTone.OUTPUT)
                            if (resp.data.isNotEmpty()) append("data=${ByteUtils.bytesToHex(resp.data, spaced = true)}", TermTone.OUTPUT)
                        }
                    }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                }
                busy = false
            }

            "hf", "raw" -> scope.launch {
                busy = true
                runCatching {
                    if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                    val bytes = ByteUtils.hexToBytes(rest)
                    val resp = protocol.send14ARaw(bytes)
                    append("TX ${ByteUtils.bytesToHex(bytes, spaced = true)}", TermTone.MUTED)
                    append("RX ${ByteUtils.bytesToHex(resp, spaced = true)}", TermTone.OK)
                }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                busy = false
            }

            "apdu" -> scope.launch {
                busy = true
                runCatching {
                    val bytes = ByteUtils.hexToBytes(rest)
                    if (bytes.isEmpty()) error("empty APDU")
                    if (bytes.size > 61) error("APDU too long (max 61 bytes)")
                    val resp = protocol.hf14a4ReaderApdu(bytes)
                    append("TX ${ByteUtils.bytesToHex(bytes, spaced = true)}", TermTone.MUTED)
                    append("RX ${ByteUtils.bytesToHex(resp.data, spaced = true)}", TermTone.OK)
                }.onFailure { append("ERR: ${it.message}", TermTone.ERROR) }
                busy = false
            }

            else -> append("Unknown command '$verb'. Type 'help'.", TermTone.ERROR)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Command Terminal",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
            }
            TextButton(onClick = { runCommand("help") }) { Text("Help") }
            TextButton(onClick = { lines = emptyList() }) { Text("Clear") }
        }

        if (history.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                history.takeLast(4).reversed().forEach { h ->
                    AssistChip(
                        onClick = {
                            input = h
                        },
                        label = { Text(h, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
        }

        Surface(
            color = termBackground,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(lines) { line ->
                    Text(
                        text = line.text,
                        style = MonoStyle.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = when (line.tone) {
                            TermTone.INPUT -> termBlue
                            TermTone.OK -> termGreen
                            TermTone.ERROR -> termRed
                            TermTone.MUTED -> termMuted
                            TermTone.OUTPUT -> termDefault
                        }
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(">", style = MonoStyle.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary))
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("cmd 1000", style = MonoStyle) },
                textStyle = MonoStyle,
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (!busy) runCommand(input) })
            )
            FilledIconButton(
                onClick = { if (!busy) runCommand(input) },
                enabled = !busy
            ) {
                Icon(Icons.Rounded.Send, contentDescription = "Send")
            }
        }
    }
}
