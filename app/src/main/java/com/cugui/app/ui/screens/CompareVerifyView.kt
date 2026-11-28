package com.cugui.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import com.cugui.app.core.model.CardSave
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.storage.AppRepository
import com.cugui.app.core.util.Haptics
import com.cugui.app.core.verify.CardDiff
import com.cugui.app.core.verify.CardDiffResult
import com.cugui.app.core.verify.TagVerifier
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.ui.theme.MonoStyle
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompareVerifyView(
    protocol: ChameleonProtocol,
    repository: AppRepository,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cards by repository.cards.collectAsState()
    val settings by repository.settings.collectAsState()

    var leftId by remember(cards) { mutableStateOf(cards.firstOrNull()?.id) }
    var rightId by remember(cards) {
        mutableStateOf(cards.getOrNull(1)?.id ?: cards.firstOrNull()?.id)
    }
    var slot by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<CardDiffResult?>(null) }
    var resultLabel by remember { mutableStateOf("") }

    val left = cards.firstOrNull { it.id == leftId }
    val right = cards.firstOrNull { it.id == rightId }

    fun finish(diff: CardDiffResult, label: String) {
        result = diff
        resultLabel = label
        status = diff.summary
        if (settings.hapticsEnabled) {
            if (diff.identical) Haptics.success(context) else Haptics.error(context)
        }
        onShowMessage(if (diff.identical) "Identical" else "Differences found")
    }

    fun compareSaved() {
        val a = left ?: return onShowMessage("Choose the left card")
        val b = right ?: return onShowMessage("Choose the right card")
        finish(CardDiff.compare(a, b), "${a.name}  ↔  ${b.name}")
    }

    fun verifyPhysical() {
        val a = left ?: return onShowMessage("Choose a reference card first")
        if (busy) return
        scope.launch {
            busy = true
            status = "Reading physical tag..."
            try {
                val physical = TagVerifier.readPhysical(protocol, a) { status = it }
                finish(CardDiff.compare(a, physical), "${a.name}  ↔  physical tag")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                if (settings.hapticsEnabled) Haptics.error(context)
                onShowMessage("Verification failed: ${t.message}")
            }
            busy = false
        }
    }

    fun verifySlot() {
        val a = left ?: return onShowMessage("Choose a reference card first")
        if (busy) return
        scope.launch {
            busy = true
            status = "Reading Slot ${slot + 1}..."
            try {
                val fromSlot = TagVerifier.readSlot(protocol, slot, a) { status = it }
                finish(CardDiff.compare(a, fromSlot), "${a.name}  ↔  Slot ${slot + 1}")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                status = ""
                if (settings.hapticsEnabled) Haptics.error(context)
                onShowMessage("Slot verification failed: ${t.message}")
            }
            busy = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    "Compare two saved cards, or verify a written tag / emulator slot against a saved card. Differences are shown per header field and per block/page.",
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        if (cards.isEmpty()) {
            item {
                Text("No saved cards yet. Scan or create a card first.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@LazyColumn
        }

        item {
            ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionTitle("Reference and comparison")
                    CardDropdown("Left card (reference)", cards, leftId) { leftId = it }
                    CardDropdown("Right card (saved compare)", cards, rightId) { rightId = it }
                    Button(
                        onClick = { compareSaved() },
                        enabled = !busy && left != null && right != null,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Rounded.CompareArrows, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Compare Saved Cards")
                    }

                    HorizontalDivider()

                    Text("Verify against the reference card", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { verifyPhysical() },
                            enabled = !busy && left != null,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Nfc, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Physical Tag", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        FilledTonalButton(
                            onClick = { verifySlot() },
                            enabled = !busy && left != null,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.Widgets, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Slot ${slot + 1}", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        for (i in 0 until 8) {
                            FilterChip(
                                selected = slot == i,
                                onClick = { slot = i },
                                label = { Text("${i + 1}") },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }

        if (busy) {
            item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
        }
        if (status.isNotBlank()) {
            item {
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        result?.let { diff ->
            item {
                Text(resultLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            if (diff.identical) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.CheckCircle, null)
                            Spacer(Modifier.width(10.dp))
                            Text(diff.summary, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            } else {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                            Text("Differences", fontWeight = FontWeight.Bold)
                            Text(diff.summary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (diff.fields.isNotEmpty()) {
                    item { SectionTitle("Header fields") }
                    items(diff.fields) { f ->
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                                Text(f.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(f.left, style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize))
                                Text(f.right, style = MonoStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize), color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
                if (diff.blocks.isNotEmpty()) {
                    item {
                        SectionTitle("Blocks / pages (${diff.blocks.size})")
                    }
                    items(diff.blocks.take(120)) { b ->
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("#%03d".format(b.index), style = MonoStyle.copy(fontWeight = FontWeight.Bold))
                                    Spacer(Modifier.width(8.dp))
                                    InfoBadge(if (b.left.isEmpty() || b.right.isEmpty()) "missing" else "differs")
                                }
                                Text("A: ${b.leftHex}", style = MonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize))
                                Text("B: ${b.rightHex}", style = MonoStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize), color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    if (diff.blocks.size > 120) {
                        item {
                            Text("… ${diff.blocks.size - 120} more differences not shown", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardDropdown(
    label: String,
    cards: List<CardSave>,
    selectedId: String?,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = cards.firstOrNull { it.id == selectedId }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected?.let { "${it.name} (${it.tag.displayName})" } ?: "Choose card",
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            cards.forEach { c ->
                DropdownMenuItem(
                    text = { Text("${c.name} • ${c.tag.displayName} • ${c.uid}") },
                    onClick = {
                        expanded = false
                        onSelect(c.id)
                    }
                )
            }
        }
    }
}
