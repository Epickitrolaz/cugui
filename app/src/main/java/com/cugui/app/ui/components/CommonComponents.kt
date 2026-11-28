package com.cugui.app.ui.components

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.cugui.app.core.model.*
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.ui.theme.MonoStyle

fun requiredBlePermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
} else {
    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
}

fun hasBlePermissions(context: Context): Boolean =
    requiredBlePermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

@Composable
fun rememberBlePermissionRequester(onResult: (Boolean) -> Unit): () -> Unit {
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { map ->
        onResult(map.values.all { it })
    }
    return { launcher.launch(requiredBlePermissions()) }
}

fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Composable
fun SectionTitle(title: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        trailing?.invoke()
    }
}

@Composable
fun InfoBadge(
    text: String,
    icon: ImageVector? = null,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(8.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
            }
            Text(text = text, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun KeyValueRow(
    label: String,
    value: String,
    mono: Boolean = false,
    copyable: Boolean = false,
    onCopied: (() -> Unit)? = null
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (copyable && value.isNotBlank()) {
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            copyToClipboard(context, label, value)
                            onCopied?.invoke()
                        }
                } else Modifier
            )
            .padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 96.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value.ifBlank { "—" },
            style = if (mono) MonoStyle.copy(fontSize = MaterialTheme.typography.bodyMedium.fontSize) else MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f)
        )
        if (copyable && value.isNotBlank()) {
            Icon(
                Icons.Rounded.ContentCopy,
                contentDescription = "Copy $label",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
fun KeyMatrixGrid(
    sectorCount: Int,
    checkMarks: List<KeyCheckMark>,
    validKeys: List<ByteArray>,
    modifier: Modifier = Modifier
) {
    if (sectorCount <= 0) return
    val columns = 4
    val rows = (sectorCount + columns - 1) / columns
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (r in 0 until rows) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (c in 0 until columns) {
                        val sector = r * columns + c
                        if (sector < sectorCount) {
                            val markA = checkMarks.getOrElse(sector) { KeyCheckMark.NONE }
                            val markB = checkMarks.getOrElse(40 + sector) { KeyCheckMark.NONE }
                            SectorChip(
                                sector = sector,
                                markA = markA,
                                markB = markB,
                                modifier = Modifier.weight(1f)
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        KeyMatrixLegend()
    }
}

@Composable
fun KeyMatrixLegend(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LegendItem("Found", Color(0xFF16A34A))
        LegendItem("Checking", Color(0xFFD97706))
        LegendItem("Failed", Color(0xFFDC2626))
        LegendItem("Unchecked", MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
    }
}

@Composable
private fun LegendItem(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

@Composable
private fun SectorChip(sector: Int, markA: KeyCheckMark, markB: KeyCheckMark, modifier: Modifier = Modifier) {
    val allFound = (markA == KeyCheckMark.FOUND || markA == KeyCheckMark.DISABLED) &&
        (markB == KeyCheckMark.FOUND || markB == KeyCheckMark.DISABLED)
    val anyChecking = markA == KeyCheckMark.CHECKING || markB == KeyCheckMark.CHECKING
    val anyFailed = markA == KeyCheckMark.FAILED || markB == KeyCheckMark.FAILED
    val bg = when {
        anyChecking -> Color(0xFFD97706).copy(alpha = 0.16f)
        allFound -> Color(0xFF16A34A).copy(alpha = 0.15f)
        anyFailed -> Color(0xFFDC2626).copy(alpha = 0.16f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    }

    Surface(
        modifier = modifier,
        color = bg,
        shape = RoundedCornerShape(10.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "%02d".format(sector),
                style = MonoStyle.copy(fontWeight = FontWeight.Bold, fontSize = MaterialTheme.typography.labelMedium.fontSize),
                color = if (anyFailed && !allFound) Color(0xFFDC2626) else MaterialTheme.colorScheme.onSurface
            )
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                KeyLetterPill("A", markA)
                KeyLetterPill("B", markB)
            }
        }
    }
}

@Composable
private fun KeyLetterPill(letter: String, mark: KeyCheckMark) {
    val (bg, fg) = when (mark) {
        KeyCheckMark.FOUND -> Color(0xFF16A34A) to Color.White
        KeyCheckMark.CHECKING -> Color(0xFFD97706) to Color.White
        KeyCheckMark.FAILED -> Color(0xFFDC2626) to Color.White
        KeyCheckMark.DISABLED -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.outline
        KeyCheckMark.NONE -> MaterialTheme.colorScheme.outline.copy(alpha = 0.30f) to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .size(18.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = letter,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun HexDumpViewer(
    card: CardSave,
    onEditBlock: ((Int, ByteArray) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var showAscii by remember { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${card.data.size} ${if (card.tag.isMifareUltralight) "pages" else "blocks"}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FilterChip(
                selected = showAscii,
                onClick = { showAscii = !showAscii },
                label = { Text("ASCII") },
                leadingIcon = { Icon(Icons.Rounded.TextFields, null, modifier = Modifier.size(16.dp)) }
            )
        }
        Spacer(Modifier.height(6.dp))
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            itemsIndexed(card.data) { idx, block ->
                val isTrailer = card.tag.isMifareClassic &&
                    (if (idx < 128) idx % 4 == 3 else (idx - 128) % 16 == 15)
                val isBlock0 = idx == 0
                val rowBg = when {
                    isBlock0 -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
                    isTrailer -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                    else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                }
                val hexText = if (block.isEmpty()) "— empty —" else ByteUtils.bytesToHex(block, spaced = true)
                val display = if (showAscii && block.isNotEmpty()) {
                    block.joinToString("") { b ->
                        val c = b.toInt() and 0xFF
                        if (c in 32..126) c.toChar().toString() else "."
                    }
                } else hexText

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(rowBg)
                        .then(
                            if (onEditBlock != null && block.isNotEmpty()) {
                                Modifier.clickable { onEditBlock(idx, block) }
                            } else Modifier
                        )
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "%03d".format(idx),
                        style = MonoStyle.copy(fontWeight = FontWeight.Bold, fontSize = MaterialTheme.typography.labelMedium.fontSize),
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = display,
                        style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        maxLines = 1
                    )
                    if (onEditBlock != null && block.isNotEmpty()) {
                        Icon(
                            Icons.Rounded.Edit,
                            contentDescription = "Edit",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .size(14.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SlotPickerSheet(
    title: String = "Load into Slot",
    onDismiss: () -> Unit,
    onSelectSlot: (Int) -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "Choose one of the 8 hardware slots on your Chameleon.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            for (row in 0..1) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (col in 0..3) {
                        val slot = row * 4 + col
                        FilledTonalButton(
                            onClick = { onSelectSlot(slot) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 46.dp),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "Slot ${slot + 1}",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EditHexBlockDialog(
    blockIndex: Int,
    initialBytes: ByteArray,
    onDismiss: () -> Unit,
    onSave: (ByteArray) -> Unit
) {
    var hexInput by remember { mutableStateOf(ByteUtils.bytesToHex(initialBytes, spaced = true)) }
    val expectedLen = initialBytes.size
    val cleanLen = hexInput.replace(" ", "").length
    val valid = ByteUtils.isValidHex(hexInput) && cleanLen == expectedLen * 2

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Block / Page $blockIndex") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = hexInput,
                    onValueChange = { hexInput = it.uppercase() },
                    label = { Text("Hex ($expectedLen bytes)") },
                    textStyle = MonoStyle,
                    isError = !valid,
                    supportingText = {
                        if (!valid) Text("Enter exactly $expectedLen bytes (${expectedLen * 2} hex chars)")
                    },
                    singleLine = false
                )
            }
        },
        confirmButton = {
            Button(
                enabled = valid,
                onClick = { onSave(ByteUtils.hexToBytes(hexInput)) }
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
