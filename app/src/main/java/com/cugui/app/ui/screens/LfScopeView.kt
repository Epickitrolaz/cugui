package com.cugui.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cugui.app.core.lf.LfScopeDecoder
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.util.Haptics
import com.cugui.app.ui.components.InfoBadge
import com.cugui.app.ui.components.KeyValueRow
import com.cugui.app.ui.components.SectionTitle
import com.cugui.app.ui.components.copyToClipboard
import com.cugui.app.ui.theme.MonoStyle
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

@Composable
fun LfScopeView(
    protocol: ChameleonProtocol,
    hapticsEnabled: Boolean,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var samples by remember { mutableStateOf<ByteArray>(ByteArray(0)) }
    var segments by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var analysis by remember { mutableStateOf<LfScopeDecoder.Analysis?>(null) }

    fun capture(long: Boolean) {
        if (busy) return
        scope.launch {
            busy = true
            status = if (long) "Capturing 5 buffers..." else "Capturing..."
            try {
                if (!protocol.isReaderDeviceMode()) protocol.setReaderDeviceMode(true)
                val out = ByteArrayOutputStream()
                val count = if (long) 5 else 1
                for (i in 0 until count) {
                    val chunk = protocol.genericLfRead()
                    out.write(chunk)
                }
                val data = out.toByteArray()
                samples = data
                segments = count
                analysis = LfScopeDecoder.analyze(data)
                status = "Captured ${data.size} samples"
                if (hapticsEnabled) {
                    if (analysis?.em4100Id != null) Haptics.success(context) else Haptics.tick(context)
                }
                onShowMessage("LF capture: ${data.size} samples")
            } catch (t: Throwable) {
                status = ""
                analysis = null
                if (hapticsEnabled) Haptics.error(context)
                onShowMessage("LF capture failed: ${t.message}")
            }
            busy = false
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                "Captures the raw 8-bit SAADC waveform from the 125 kHz field (up to 800 samples per buffer, roughly 8 ms at ~100 kHz). Hold the Chameleon on the LF tag or reader. The decoder looks for a complete EM4100 Manchester frame; a long capture concatenates five buffers to improve the odds.",
                modifier = Modifier.padding(14.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { capture(false) },
                enabled = !busy,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
            ) {
                if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.GraphicEq, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Capture", maxLines = 1, softWrap = false)
            }
            FilledTonalButton(
                onClick = { capture(true) },
                enabled = !busy,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("Long (5x)", maxLines = 1, softWrap = false)
            }
        }

        if (status.isNotBlank()) {
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }

        if (samples.isNotEmpty()) {
            Surface(
                color = Color(0xFF0D1117),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(220.dp)
            ) {
                ScopePlot(samples = samples, segments = segments)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        copyToClipboard(context, "LF samples", ByteUtils.bytesToHex(samples, spaced = true))
                        onShowMessage("Samples copied")
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Copy Samples") }
                OutlinedButton(
                    onClick = {
                        samples = ByteArray(0)
                        analysis = null
                        status = ""
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Clear") }
            }

            analysis?.let { a ->
                ElevatedCard(shape = RoundedCornerShape(18.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SectionTitle("Analysis")
                        KeyValueRow("Samples", "${a.sampleCount} (${segments} buffer${if (segments == 1) "" else "s"})")
                        KeyValueRow("Range", "${a.min} … ${a.max}  (avg ${"%.1f".format(a.mean)})")
                        KeyValueRow("Transitions", "${a.transitions}")
                        a.halfBitSamples?.let { KeyValueRow("Half-bit", "$it samples") }
                        a.estimatedBaud?.let { KeyValueRow("Bit rate", "~${it.toInt()} baud") }
                        if (a.runHistogram.isNotEmpty()) {
                            KeyValueRow("Pulse lengths", a.runHistogram.joinToString("  ") { "${it.first}×${it.second}" })
                        }
                        a.em4100Id?.let { id ->
                            InfoBadge(
                                "EM4100: $id",
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Text(a.notes, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScopePlot(samples: ByteArray, segments: Int) {
    Canvas(
        modifier = Modifier.fillMaxSize().padding(8.dp)
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Grid.
        for (i in 1..9) {
            drawLine(
                color = Color(0x22FFFFFF),
                start = Offset(w * i / 10f, 0f),
                end = Offset(w * i / 10f, h),
                strokeWidth = 1f
            )
        }
        for (i in 1..4) {
            drawLine(
                color = Color(0x18FFFFFF),
                start = Offset(0f, h * i / 5f),
                end = Offset(w, h * i / 5f),
                strokeWidth = 1f
            )
        }

        // Segment boundaries for long captures.
        if (segments > 1) {
            val per = samples.size / segments
            for (s in 1 until segments) {
                val x = w * (per * s).toFloat() / samples.size.coerceAtLeast(1)
                drawLine(Color(0x66FFB86C), Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
            }
        }

        val min = samples.minOf { it.toInt() and 0xFF }
        val max = samples.maxOf { it.toInt() and 0xFF }
        val range = (max - min).coerceAtLeast(1)
        val path = Path()
        val n = samples.size
        for (i in 0 until n) {
            val x = if (n <= 1) 0f else w * i.toFloat() / (n - 1)
            val v = (samples[i].toInt() and 0xFF) - min
            val y = h - (v.toFloat() / range) * h
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = Color(0xFF58A6FF), style = Stroke(width = 1.2f))
    }
}
