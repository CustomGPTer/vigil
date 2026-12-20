// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import uk.jj.vigil.core.CameraConfig
import uk.jj.vigil.core.NormRect
import uk.jj.vigil.core.Tripwire
import uk.jj.vigil.core.Zone
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot

private enum class Tool(val label: String, val help: String) {
    WATCH("Watch", "Drag a box. Once any watch area exists, only movement inside watch areas counts."),
    IGNORE("Ignore", "Drag a box over something that moves but does not matter, such as a road or a tree."),
    MASK("Privacy mask", "Drag a box over anything that must never be recorded. It is blacked out in clips and live view."),
    LINE("Tripwire", "Drag a line across a gate or doorway. You are told when something crosses it."),
}

private val WATCH_COLOUR = Color(0xFF4FD1A5)
private val IGNORE_COLOUR = Color(0xFFF5B94C)
private val LINE_COLOUR = Color(0xFF8FB8FF)
private const val MAX_ITEMS = 8

/** Draw watch areas, ignore areas, privacy masks and tripwires on the camera's picture. */
@Composable
fun AreaEditor(config: CameraConfig, still: Bitmap?, onChange: (CameraConfig) -> Unit, onBack: () -> Unit) {
    var tool by remember { mutableStateOf(Tool.WATCH) }
    var dragStart by remember { mutableStateOf<Offset?>(null) }
    var dragNow by remember { mutableStateOf<Offset?>(null) }
    // The gesture handler lives longer than one version of the settings; always act on the latest.
    val latest by rememberUpdatedState(config)
    val currentTool by rememberUpdatedState(tool)
    val ratio = if (still != null && still.height > 0) still.width.toFloat() / still.height else 16f / 9f

    SettingsScaffold(title = "Draw on the picture", onBack = onBack) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Tool.entries.forEach { t ->
                FilterChip(selected = tool == t, onClick = { tool = t }, label = { Text(t.label) })
            }
        }
        Text(tool.help, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(ratio.coerceIn(0.5f, 2.2f))
                .clip(MaterialTheme.shapes.medium)
                .background(Color(0xFF10151A)),
        ) {
            if (still != null) {
                Image(still.asImageBitmap(), contentDescription = "The camera's picture", contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
            } else {
                Text(
                    "No picture from this camera yet. You can still draw; the box covers the whole view.",
                    style = MaterialTheme.typography.bodyMedium, color = Color(0xFF9AA4B2),
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
            }
            Canvas(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { dragStart = it; dragNow = it },
                            onDrag = { change, _ -> dragNow = change.position },
                            onDragCancel = { dragStart = null; dragNow = null },
                            onDragEnd = {
                                val a = dragStart
                                val b = dragNow
                                dragStart = null
                                dragNow = null
                                if (a != null && b != null) {
                                    val w = size.width.toFloat()
                                    val h = size.height.toFloat()
                                    add(latest, currentTool, a.x / w, a.y / h, b.x / w, b.y / h)?.let(onChange)
                                }
                            },
                        )
                    },
            ) {
                config.masks.forEach { drawBox(it, Color.Black, fill = 1f) }
                config.zones.forEach { drawBox(it.rect, if (it.mode == Zone.Mode.WATCH) WATCH_COLOUR else IGNORE_COLOUR, fill = 0.22f) }
                config.tripwires.forEach { drawWire(it) }
                val a = dragStart
                val b = dragNow
                if (a != null && b != null) {
                    if (tool == Tool.LINE) {
                        drawLine(LINE_COLOUR, a, b, strokeWidth = 5f, cap = StrokeCap.Round)
                    } else {
                        val colour = when (tool) { Tool.WATCH -> WATCH_COLOUR; Tool.IGNORE -> IGNORE_COLOUR; else -> Color.White }
                        drawRect(colour, Offset(minOf(a.x, b.x), minOf(a.y, b.y)), Size(abs(b.x - a.x), abs(b.y - a.y)), style = Stroke(4f))
                    }
                }
            }
        }

        SettingsSection("Drawn so far") {
            val empty = config.zones.isEmpty() && config.masks.isEmpty() && config.tripwires.isEmpty()
            if (empty) InfoRow("Nothing yet", subtitle = "The whole picture is watched and nothing is hidden.")
            config.zones.forEachIndexed { i, zone ->
                ItemRow(
                    colour = if (zone.mode == Zone.Mode.WATCH) WATCH_COLOUR else IGNORE_COLOUR,
                    title = (if (zone.mode == Zone.Mode.WATCH) "Watch area " else "Ignore area ") + (i + 1),
                    onDelete = { onChange(config.copy(zones = config.zones - zone)) },
                )
            }
            config.masks.forEachIndexed { i, mask ->
                ItemRow(colour = Color.Black, title = "Privacy mask ${i + 1}", onDelete = { onChange(config.copy(masks = config.masks - mask)) })
            }
            config.tripwires.forEachIndexed { i, wire ->
                ItemRow(colour = LINE_COLOUR, title = "Tripwire ${i + 1}", onDelete = { onChange(config.copy(tripwires = config.tripwires - wire)) })
                ChoiceRow(
                    "Count crossings",
                    listOf(
                        Tripwire.Direction.BOTH to "Either way",
                        Tripwire.Direction.A_TO_B to "Towards the arrow",
                        Tripwire.Direction.B_TO_A to "Against the arrow",
                    ),
                    wire.direction,
                    onChange = { d -> onChange(config.copy(tripwires = config.tripwires.map { if (it.id == wire.id) it.copy(direction = d) else it })) },
                )
            }
        }
    }
}

@Composable
private fun ItemRow(colour: Color, title: String, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(14.dp).clip(CircleShape).background(colour))
        Text(title, Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
        IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, contentDescription = "Remove $title") }
    }
}

/** Adds what was just drawn, or returns null if it was too small to be meant or the limit is reached. */
private fun add(config: CameraConfig, tool: Tool, x1: Float, y1: Float, x2: Float, y2: Float): CameraConfig? {
    val ax = x1.coerceIn(0f, 1f); val ay = y1.coerceIn(0f, 1f)
    val bx = x2.coerceIn(0f, 1f); val by = y2.coerceIn(0f, 1f)
    val id = UUID.randomUUID().toString().take(8)
    if (tool == Tool.LINE) {
        if (hypot(bx - ax, by - ay) < 0.08f || config.tripwires.size >= MAX_ITEMS) return null
        return config.copy(tripwires = config.tripwires + Tripwire(id, x1 = ax, y1 = ay, x2 = bx, y2 = by))
    }
    val rect = NormRect(ax, ay, bx, by).normalised()
    if (rect.right - rect.left < 0.04f || rect.bottom - rect.top < 0.04f) return null
    return when (tool) {
        Tool.WATCH, Tool.IGNORE -> {
            if (config.zones.size >= MAX_ITEMS) return null
            config.copy(zones = config.zones + Zone(id, rect = rect, mode = if (tool == Tool.WATCH) Zone.Mode.WATCH else Zone.Mode.IGNORE))
        }
        else -> if (config.masks.size >= MAX_ITEMS) null else config.copy(masks = config.masks + rect)
    }
}

private fun DrawScope.drawBox(r: NormRect, colour: Color, fill: Float) {
    val topLeft = Offset(r.left * size.width, r.top * size.height)
    val box = Size((r.right - r.left) * size.width, (r.bottom - r.top) * size.height)
    drawRect(colour.copy(alpha = fill), topLeft, box)
    drawRect(if (fill >= 1f) Color.White.copy(alpha = 0.7f) else colour, topLeft, box, style = Stroke(3f))
}

/** A tripwire with a short arrow at its middle pointing to its "B" side. */
private fun DrawScope.drawWire(w: Tripwire) {
    val a = Offset(w.x1 * size.width, w.y1 * size.height)
    val b = Offset(w.x2 * size.width, w.y2 * size.height)
    drawLine(LINE_COLOUR, a, b, strokeWidth = 6f, cap = StrokeCap.Round)
    val dx = b.x - a.x
    val dy = b.y - a.y
    val length = hypot(dx, dy).coerceAtLeast(1f)
    // On screen (y downwards) the right-hand side of the line, looking along it, is (-dy, dx).
    val nx = -dy / length
    val ny = dx / length
    val mid = Offset((a.x + b.x) / 2, (a.y + b.y) / 2)
    val tip = Offset(mid.x + nx * 34f, mid.y + ny * 34f)
    drawLine(LINE_COLOUR, mid, tip, strokeWidth = 5f, cap = StrokeCap.Round)
    val ux = dx / length
    val uy = dy / length
    drawLine(LINE_COLOUR, tip, Offset(tip.x - nx * 13f + ux * 10f, tip.y - ny * 13f + uy * 10f), strokeWidth = 5f, cap = StrokeCap.Round)
    drawLine(LINE_COLOUR, tip, Offset(tip.x - nx * 13f - ux * 10f, tip.y - ny * 13f - uy * 10f), strokeWidth = 5f, cap = StrokeCap.Round)
}
