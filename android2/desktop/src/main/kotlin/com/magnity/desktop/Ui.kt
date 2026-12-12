package com.magnity.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.magnity.viewer.pipeline.Palettes
import java.text.SimpleDateFormat
import java.util.Date

/** The colour bar's strip and its labels, right of the picture, px. */
private const val BAR_W = 18f
private const val BAR_GAP = 12f
private const val BAR_LABELS = 64f

@Composable
fun App(p: Player, onOpen: () -> Unit, onRecordDir: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            TopBar(p, onOpen)
            HorizontalDivider()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
                        if (p.file == null && p.live == null) {
                            Text(p.error ?: S.noFile, Modifier.align(Alignment.Center).padding(24.dp),
                                 color = Color.LightGray)
                        } else Picture(p)
                    }
                    if (p.shown != null && (p.file != null || p.live != null)) ReadoutBar(p)
                    if (p.charts && p.shown != null) Charts(p)
                    Messages(p)
                    if (p.live != null) StatusBar(p) else Transport(p)
                }
                if (p.panel) {
                    VerticalDivider()
                    SidePanel(p, onOpen, onRecordDir)
                }
            }
        }
    }
}

/** Across the top: open, camera, the picture tools, palette, AI SR and interpolation,
 *  snapshot, recording, and the side panel's switch. */
@Composable
private fun TopBar(p: Player, onOpen: () -> Unit) {
    val look = p.look
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FilledTonalButton(onClick = onOpen, contentPadding = PaddingValues(horizontal = 12.dp)) {
            Icon(AppIcons.Open, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(S.open)
        }
        CameraMenu(p)
        if (p.live?.canFfc == true)
            OutlinedButton(onClick = { p.ffc() }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text(S.ffc) }
        BarGap()
        for ((t, name) in listOf(Tool.SPOT to S.toolSpot, Tool.ROI to S.toolRoi, Tool.LINE to S.toolLine))
            FilterChip(p.tool == t, { p.tool = t }, label = { Text(name) })
        BarGap()
        PaletteMenu(p)
        FilterChip(look.sr, { p.look = look.copy(sr = !look.sr) }, label = { Text(S.srShort) })
        FilterChip(look.interp, { p.look = look.copy(interp = !look.interp) }, label = { Text(S.interpShort) })
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { p.snapshot() }, enabled = p.shown != null) { Text(S.snapshot) }
        if (p.live != null) {
            if (p.recFile != null)
                Button(onClick = { p.notice = p.stopRecording()?.let { S.saved(it.name) } }) { Text("■ " + S.stopRecord) }
            else Button(onClick = { p.notice = null; p.startRecording(java.io.File(Settings.recordDir)) }) {
                Text("● " + S.record, color = Color(0xFFFF8070))
            }
        }
        IconButton(onClick = { p.panel = !p.panel }) { Icon(AppIcons.Panel, if (p.panel) S.panelHide else S.panelShow) }
    }
}

@Composable
private fun BarGap() = Box(Modifier.padding(horizontal = 2.dp).width(1.dp).height(24.dp).background(Color.DarkGray))

/** The camera button: the one shown (or "Camera"); its menu finds the cameras plugged in. */
@Composable
private fun CameraMenu(p: Player) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true; p.scanCameras() }, contentPadding = PaddingValues(horizontal = 12.dp)) {
            if (p.live != null) Text("● ", color = Color(0xFF40D060))
            Text(p.live?.label ?: S.camera, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 220.dp))
            Text(" ▾")
        }
        DropdownMenu(open, { open = false }) {
            if (p.live != null) {
                DropdownMenuItem(text = { Text(S.disconnect) }, onClick = { open = false; p.stopLive() })
                HorizontalDivider()
            }
            for (c in p.cameras) {
                DropdownMenuItem(
                    text = {
                        Column(Modifier.widthIn(max = 380.dp)) {
                            Text(c.title, fontSize = 14.sp)
                            Text(c.detail, fontSize = 11.sp, color = Color.Gray)
                        }
                    },
                    onClick = {
                        open = false
                        // the MAG160's SDK: asked for once, kept (Mag160.importSdk)
                        if (!(c.needsSdk && !Mag160.sdkReady() && !pickSdk(p))) p.startLive(c.title, c.open)
                    },
                )
                if (c.needsSdk && Mag160.sdkReady())
                    DropdownMenuItem(text = { Text("    " + S.sdkChange, fontSize = 12.sp) },
                                     onClick = { open = false; if (pickSdk(p)) p.scanCameras() })
            }
            if (p.cameras.isEmpty())
                Text(p.cameraNote ?: S.noCameras, fontSize = 12.sp, color = Color.Gray,
                     modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 380.dp))
            HorizontalDivider()
            DropdownMenuItem(text = { Text(S.findCameras) }, onClick = { p.scanCameras() })
        }
    }
}

@Composable
private fun Swatch(name: String, w: Int = 56) {
    val lut = Palettes.lut(name)
    Box(Modifier.width(w.dp).height(12.dp).border(1.dp, Color.DarkGray)
        .background(Brush.horizontalGradient(List(16) { Color(lut[it * 17] or (0xFF shl 24)) })))
}

@Composable
private fun PaletteMenu(p: Player) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = 10.dp)) {
            Swatch(p.look.palette, 40); Spacer(Modifier.width(8.dp)); Text(S.paletteName(p.look.palette)); Text(" ▾")
        }
        DropdownMenu(open, { open = false }) {
            for (name in Palettes.NAMES)
                DropdownMenuItem(
                    text = { Row(verticalAlignment = Alignment.CenterVertically) { Swatch(name); Spacer(Modifier.width(10.dp)); Text(S.paletteName(name)) } },
                    onClick = { open = false; p.look = p.look.copy(palette = name) },
                )
        }
    }
}

/** Right under the picture: max, min, centre, the pinned spot, the pointer, each box. */
@Composable
private fun ReadoutBar(p: Player) {
    val d = p.shown ?: return
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF15151A)).padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        ReadoutChip(S.max, d.max, Color(0xFFFF5040))
        ReadoutChip(S.min, d.min, Color(0xFF40A0FF))
        ReadoutChip(S.center, d.center(), Color.White)
        ReadoutChip(S.spot, p.spot?.let { (x, y) -> d.at(x, y) }, Color(0xFFFFE040))
        ReadoutChip(S.cursor, p.hover?.let { (x, y) -> d.at(x, y) }, Color.LightGray)
        p.rois.forEachIndexed { i, b ->
            val st = Analysis.stats(d.raw, d.w, d.h, b)
            ReadoutChip("R${i + 1} ${S.mean}", st.mean, Color(Analysis.ROI_COLOURS[i % Analysis.ROI_COLOURS.size] or (0xFF shl 24)))
        }
        Spacer(Modifier.weight(1f))
        Text(when (p.tool) { Tool.SPOT -> S.spotHint; Tool.ROI -> S.roiHint; Tool.LINE -> S.lineHint },
             fontSize = 11.sp, color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ReadoutChip(k: String, v: Float?, col: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(col, RoundedCornerShape(5.dp)))
        Spacer(Modifier.width(6.dp))
        Text(k, fontSize = 12.sp, color = Color.Gray)
        Spacer(Modifier.width(6.dp))
        Text(v?.let { "%.2f °C".format(it) } ?: "—", fontSize = 16.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
    }
}

/** A file saved, or what went wrong — whichever page the side panel shows. */
@Composable
private fun Messages(p: Player) {
    val err = p.error?.takeIf { p.file != null || p.live != null }
    val note = p.notice
    if (err == null && note == null && p.exportProgress == null) return
    Row(Modifier.fillMaxWidth().background(Color(0xFF1C1C22)).padding(horizontal = 12.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        p.exportProgress?.let { Text(S.exporting(it), fontSize = 12.sp); Spacer(Modifier.width(16.dp)) }
        err?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f)) }
        if (err == null) note?.let { Text(it, fontSize = 12.sp, color = Color(0xFF80D080), modifier = Modifier.weight(1f)) }
        TextButton(onClick = { p.error = null; p.notice = null }) { Text("×") }
    }
}

/** Where a pw × ph picture fits in [size], leaving room for the colour bar; [keep] off:
 *  stretched over all of it. */
private fun fit(size: IntSize, pw: Int, ph: Int, keep: Boolean = true): Rect {
    val aw = size.width - BAR_W - BAR_GAP - BAR_LABELS
    val ah = size.height.toFloat()
    if (aw <= 0 || ah <= 0) return Rect.Zero
    if (!keep) return Rect(0f, 0f, aw, ah)
    val s = minOf(aw / pw, ah / ph)
    val w = pw * s; val h = ph * s
    val l = (aw - w) / 2; val t = (ah - h) / 2
    return Rect(l, t, l + w, t + h)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Picture(p: Player) {
    val tm = rememberTextMeasurer()
    var size by remember { mutableStateOf(IntSize.Zero) }
    val r = p.shown
    fun sensorAt(o: Offset): Pair<Int, Int>? {
        val d = r ?: return null
        val rect = fit(size, d.pw, d.ph, p.keepAspect)
        if (!rect.contains(o)) return null
        return ((o.x - rect.left) / rect.width * d.w).toInt().coerceIn(0, d.w - 1) to
               ((o.y - rect.top) / rect.height * d.h).toInt().coerceIn(0, d.h - 1)
    }
    /** [o] on the sensor grid in pixel units, held to the picture (a drag may leave it). */
    fun sensorF(o: Offset): Offset? {
        val d = r ?: return null
        val rect = fit(size, d.pw, d.ph, p.keepAspect)
        if (rect.width <= 0f) return null
        return Offset(((o.x - rect.left) / rect.width * d.w).coerceIn(0f, d.w.toFloat()),
                      ((o.y - rect.top) / rect.height * d.h).coerceIn(0f, d.h.toFloat()))
    }
    // a box or line being drawn: from where the drag began to the pointer, sensor units
    var dragA by remember { mutableStateOf<Offset?>(null) }
    var dragB by remember { mutableStateOf<Offset?>(null) }
    Canvas(
        Modifier.fillMaxSize()
            .onSizeChanged { size = it }
            .onPointerEvent(PointerEventType.Move) {
                val pos = it.changes.first().position
                p.hover = sensorAt(pos)
                if (dragA != null && it.buttons.isPrimaryPressed) dragB = sensorF(pos)
            }
            .onPointerEvent(PointerEventType.Exit) { p.hover = null }
            .onPointerEvent(PointerEventType.Press) {
                val pos = it.changes.first().position
                if (!it.buttons.isPrimaryPressed) return@onPointerEvent
                when (p.tool) {
                    Tool.SPOT -> {
                        val s = sensorAt(pos) ?: return@onPointerEvent
                        p.spot = if (p.spot != null && near(p.spot!!, s)) null else s
                    }
                    Tool.ROI, Tool.LINE -> if (sensorAt(pos) != null) { dragA = sensorF(pos); dragB = dragA }
                }
            }
            .onPointerEvent(PointerEventType.Release) {
                val a = dragA; val b = dragB; val d = r
                dragA = null; dragB = null
                if (a == null || b == null || d == null) return@onPointerEvent
                when (p.tool) {
                    Tool.ROI -> {
                        val box = Roi.of(a.x.toInt().coerceIn(0, d.w - 1) to a.y.toInt().coerceIn(0, d.h - 1),
                                         b.x.toInt().coerceIn(0, d.w - 1) to b.y.toInt().coerceIn(0, d.h - 1))
                        if (box.w >= 2 && box.h >= 2) { if (p.rois.size < Analysis.MAX_ROIS) p.rois.add(box) }
                        else {   // a click: on a box removes it
                            val x = a.x.toInt(); val y = a.y.toInt()
                            p.rois.indexOfLast { x in it.x0..it.x1 && y in it.y0..it.y1 }.takeIf { it >= 0 }?.let { p.rois.removeAt(it) }
                        }
                    }
                    Tool.LINE -> {
                        val l = Line(a.x, a.y, b.x, b.y)
                        if (l.length >= 2f) p.line = l
                    }
                    Tool.SPOT -> {}
                }
            }
    ) {
        val d = r ?: return@Canvas
        val img = p.image ?: return@Canvas
        val rect = fit(IntSize(this.size.width.toInt(), this.size.height.toInt()), d.pw, d.ph, p.keepAspect)
        if (rect.width <= 0f) return@Canvas
        drawImage(img, dstOffset = IntOffset(rect.left.toInt(), rect.top.toInt()),
                  dstSize = IntSize(rect.width.toInt(), rect.height.toInt()),
                  filterQuality = if (p.look.smooth) FilterQuality.Low else FilterQuality.None)
        fun pos(x: Int, y: Int) = Offset(rect.left + (x + 0.5f) / d.w * rect.width, rect.top + (y + 0.5f) / d.h * rect.height)
        marker(tm, pos(d.maxPos % d.w, d.maxPos / d.w), Color(0xFFFF5040), "%.1f".format(d.max), rect)
        marker(tm, pos(d.minPos % d.w, d.minPos / d.w), Color(0xFF40A0FF), "%.1f".format(d.min), rect)
        cross(Offset(rect.center.x, rect.center.y), Color.White, 10f)
        p.spot?.let { (x, y) ->
            d.at(x, y)?.let { v -> cross(pos(x, y), Color(0xFFFFE040), 8f); label(tm, pos(x, y), "%.2f °C".format(v), rect) }
        }
        fun at(x: Float, y: Float) = Offset(rect.left + x / d.w * rect.width, rect.top + y / d.h * rect.height)
        p.rois.forEachIndexed { i, b ->
            val col = Color(Analysis.ROI_COLOURS[i % Analysis.ROI_COLOURS.size] or (0xFF shl 24))
            val tl = at(b.x0.toFloat(), b.y0.toFloat()); val br = at(b.x1 + 1f, b.y1 + 1f)
            drawRect(Color.Black, tl, Size(br.x - tl.x, br.y - tl.y), style = Stroke(3f))
            drawRect(col, tl, Size(br.x - tl.x, br.y - tl.y), style = Stroke(1.5f))
            val st = Analysis.stats(d.raw, d.w, d.h, b)
            label(tm, Offset(tl.x, tl.y + 4f), "R${i + 1} %.1f".format(st.mean), rect, col)
        }
        p.line?.let { l ->
            val a = at(l.ax, l.ay); val b = at(l.bx, l.by)
            drawLine(Color.Black, a, b, 3.5f); drawLine(Color.White, a, b, 1.5f)
            label(tm, a, "A", rect); label(tm, b, "B", rect)
        }
        val da = dragA; val db = dragB
        if (da != null && db != null) {
            val a = at(da.x, da.y); val b = at(db.x, db.y)
            val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))
            if (p.tool == Tool.ROI) drawRect(Color.White, Offset(minOf(a.x, b.x), minOf(a.y, b.y)),
                                             Size(kotlin.math.abs(b.x - a.x), kotlin.math.abs(b.y - a.y)), style = Stroke(1.5f, pathEffect = dash))
            else drawLine(Color.White, a, b, 1.5f, pathEffect = dash)
        }
        p.hover?.let { (x, y) ->
            if (p.spot != p.hover) d.at(x, y)?.let { v -> label(tm, pos(x, y), "%.2f °C".format(v), rect) }
        }
        colourBar(tm, rect, d.lo, d.hi, Palettes.lut(p.look.palette, d.gamma))
    }
}

private fun near(a: Pair<Int, Int>, b: Pair<Int, Int>) = kotlin.math.abs(a.first - b.first) <= 2 && kotlin.math.abs(a.second - b.second) <= 2

private val labelStyle = TextStyle(color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace)

private fun DrawScope.label(tm: TextMeasurer, at: Offset, text: String, bounds: Rect, col: Color = Color.White) {
    val m = tm.measure(text, labelStyle.copy(color = col))
    var x = at.x + 10f; var y = at.y - m.size.height - 6f
    if (x + m.size.width > bounds.right) x = at.x - 10f - m.size.width
    if (y < bounds.top) y = at.y + 8f
    drawRect(Color(0xAA000000), Offset(x - 3f, y - 1f), Size(m.size.width + 6f, m.size.height + 2f))
    drawText(m, topLeft = Offset(x, y))
}

private fun DrawScope.cross(c: Offset, col: Color, r: Float) {
    for ((w, cc) in listOf(3f to Color.Black, 1.5f to col)) {
        drawLine(cc, Offset(c.x - r, c.y), Offset(c.x + r, c.y), w)
        drawLine(cc, Offset(c.x, c.y - r), Offset(c.x, c.y + r), w)
    }
}

private fun DrawScope.marker(tm: TextMeasurer, c: Offset, col: Color, text: String, bounds: Rect) {
    drawCircle(Color.Black, 7f, c, style = Stroke(3.5f))
    drawCircle(col, 7f, c, style = Stroke(2f))
    label(tm, c, text, bounds)
}

private fun DrawScope.colourBar(tm: TextMeasurer, pic: Rect, lo: Float, hi: Float, lut: IntArray) {
    val x = pic.right + BAR_GAP
    val top = pic.top; val h = pic.height
    val n = 64
    for (i in 0 until n) {
        val c = lut[255 - i * 255 / (n - 1)]
        drawRect(Color(c or (0xFF shl 24)), Offset(x, top + i * h / n), Size(BAR_W, h / n + 1f))
    }
    drawRect(Color.Gray, Offset(x, top), Size(BAR_W, h), style = Stroke(1f))
    val hiT = tm.measure("%.1f".format(hi), labelStyle)
    val loT = tm.measure("%.1f".format(lo), labelStyle)
    drawText(hiT, topLeft = Offset(x + BAR_W + 4f, top))
    drawText(loT, topLeft = Offset(x + BAR_W + 4f, top + h - loT.size.height))
}

@Composable
private fun Transport(p: Player) {
    val f = p.file
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { p.step(-1) }, enabled = f != null) { Icon(AppIcons.Previous, "−1") }
        IconButton(onClick = { p.playing = !p.playing }, enabled = f != null && f.frameCount > 1) {
            Icon(if (p.playing) AppIcons.Pause else AppIcons.Play, "play")
        }
        IconButton(onClick = { p.step(1) }, enabled = f != null) { Icon(AppIcons.Next, "+1") }
        val n = f?.frameCount ?: 1
        Slider(value = p.index.toFloat(), onValueChange = { p.index = it.toInt().coerceIn(0, n - 1) },
               valueRange = 0f..maxOf(1, n - 1).toFloat(), enabled = f != null && n > 1, modifier = Modifier.weight(1f))
        val t = if (f != null && p.times.isNotEmpty()) (p.times[p.index.coerceIn(0, p.times.size - 1)] - p.times[0]) / 1000f else 0f
        Text("%6.1f / %.1f s  #%d".format(t, p.durationMs() / 1000f, p.index), Modifier.padding(horizontal = 8.dp),
             fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        TextButton(onClick = { p.speed = SPEEDS[(SPEEDS.indexOf(p.speed) + 1) % SPEEDS.size] }) {
            Text("${S.speed} ${if (p.speed < 1f) p.speed.toString() else p.speed.toInt().toString()}×")
        }
        Checkbox(p.loop, { p.loop = it })
        Text(S.loop, fontSize = 13.sp)
    }
}

private val SPEEDS = listOf(0.25f, 0.5f, 1f, 2f, 4f)

/** In place of the transport while a camera is shown: what the camera sends and what is
 *  shown, the SR and interpolation at work, the recording. */
@Composable
private fun StatusBar(p: Player) {
    val src = p.live ?: return
    val small = Modifier.padding(end = 18.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("● ", color = Color(0xFF40D060))
        Text(src.label, fontSize = 13.sp, modifier = small)
        Text(S.cameraFps(p.liveFps), fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = small)
        Text(S.displayFps(p.displayFps), fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = small,
             color = if (p.displayFps < p.liveFps * 0.8f) Color(0xFFFFC060) else Color.Unspecified)
        val d = p.shown
        val srText = when {
            ThermalSr.timing -> S.srTiming
            p.look.sr -> d?.srNote?.takeIf { it.isNotEmpty() }?.let { srLabel(it) }
            else -> null
        }
        srText?.let { Text(it, fontSize = 12.sp, color = Color.Gray, modifier = small, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (p.look.interp && p.interpNote.isNotEmpty())
            Text(p.interpNote, fontSize = 12.sp, color = Color.Gray, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.weight(1f))
        if (p.recFile != null)
            Text(S.recording(p.recFrames, p.recFrames / maxOf(p.liveFps, 1f)), color = Color(0xFFFF5040),
                 fontSize = 13.sp, fontFamily = FontFamily.Monospace)
    }
}

/** "SR v6l · CPU 2T · 39.1 ms" with the model's name in the UI's words, or why SR can't run. */
private fun srLabel(note: String): String {
    if (!note.startsWith("SR ")) return S.srCannot(note)
    val name = note.removePrefix("SR ").substringBefore(" ·")
    return "SR " + S.srModelName(name).substringBefore(" — ") + note.removePrefix("SR $name")
}

@Composable
private fun SidePanel(p: Player, onOpen: () -> Unit, onRecordDir: () -> Unit) {
    Column(Modifier.width(300.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface)) {
        val tabs = listOf(S.tabDisplay, S.tabMeasure, S.tabQuality, S.tabSettings)
        // four equal tabs, the text not padded away (Material's Tab cuts "Settings" to "Settin")
        Row(Modifier.fillMaxWidth()) {
            tabs.forEachIndexed { i, name ->
                val on = p.panelTab == i
                Column(Modifier.weight(1f).clickable { p.panelTab = i }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(name, fontSize = 13.sp, maxLines = 1, modifier = Modifier.padding(vertical = 10.dp),
                         color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                         fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
                    Box(Modifier.fillMaxWidth().height(2.dp).background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent))
                }
            }
        }
        HorizontalDivider()
        val scroll = remember(p.panelTab) { androidx.compose.foundation.ScrollState(0) }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(12.dp),
               verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (p.panelTab) {
                0 -> DisplayPage(p)
                1 -> MeasurePage(p)
                2 -> QualityPage(p)
                else -> SettingsPage(p, onOpen, onRecordDir)
            }
        }
    }
}

@Composable
private fun DisplayPage(p: Player) {
    val look = p.look
    val d = p.shown
    Section(S.palette)
    for (name in Palettes.NAMES) {
        val sel = name == look.palette
        Row(
            Modifier.fillMaxWidth().clickable { p.look = look.copy(palette = name) }
                .background(if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else Color.Transparent,
                            RoundedCornerShape(4.dp)).padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Swatch(name, 90)
            Spacer(Modifier.width(10.dp))
            Text(S.paletteName(name), fontSize = 13.sp)
        }
    }

    Section(S.range)
    SwitchRow(S.auto, look.auto) { p.look = look.copy(auto = it) }
    if (!look.auto) {
        NumberField(S.low, look.lo) { p.look = look.copy(lo = it) }
        NumberField(S.high, look.hi) { p.look = look.copy(hi = it) }
    }
    d?.let { TextButton(onClick = { p.look = look.copy(auto = false, lo = round1(it.lo), hi = round1(it.hi)) }) { Text(S.useCurrent) } }

    // AUTO γ moves the knob itself; dragging it is a manual γ again (as the phone's bar)
    Section(S.gamma)
    val g = if (look.autoGamma) d?.gamma ?: look.gamma else look.gamma
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("γ %.2f".format(g), fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(70.dp))
        Slider(g, { p.look = look.copy(autoGamma = false, gamma = (it * 20).toInt() / 20f) }, valueRange = 0.4f..2.5f,
               modifier = Modifier.weight(1f))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(S.gammaAuto, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { p.look = look.copy(autoGamma = false, gamma = 1f) }) { Text("γ = 1") }
        Switch(look.autoGamma, { p.look = look.copy(autoGamma = it) })
    }
    if (look.autoGamma) Text(S.gammaAutoHint, fontSize = 11.sp, color = Color.Gray)

    Section(S.orientation)
    val locked = p.recFile != null
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { p.setOrientation(look.rotation - 90, look.mirror) }, enabled = !locked,
                       contentPadding = PaddingValues(horizontal = 10.dp)) { Text("↺ 90°") }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(onClick = { p.setOrientation(look.rotation + 90, look.mirror) }, enabled = !locked,
                       contentPadding = PaddingValues(horizontal = 10.dp)) { Text("↻ 90°") }
        Spacer(Modifier.width(10.dp))
        Text(S.rotated(look.rotation), fontSize = 13.sp)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(S.mirror, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(look.mirror, { p.setOrientation(look.rotation, it) }, enabled = !locked)
    }
    Text(if (locked) S.orientLocked else S.orientHint, fontSize = 11.sp, color = Color.Gray)
    SwitchRow(S.keepAspect, p.keepAspect) { p.keepAspect = it }
    if (!p.keepAspect) Text(S.keepAspectHint, fontSize = 11.sp, color = Color.Gray)
}

@Composable
private fun MeasurePage(p: Player) {
    val d = p.shown
    Section(S.tools)
    Text(when (p.tool) { Tool.SPOT -> S.spotHint; Tool.ROI -> S.roiHint; Tool.LINE -> S.lineHint }, fontSize = 12.sp, color = Color.Gray)
    p.spot?.let { (x, y) ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${S.spot} ($x, $y) " + (d?.at(x, y)?.let { "%.2f °C".format(it) } ?: ""),
                 fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
            TextButton(onClick = { p.spot = null }) { Text("×") }
        }
    }
    p.rois.forEachIndexed { i, b ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(Color(Analysis.ROI_COLOURS[i % Analysis.ROI_COLOURS.size] or (0xFF shl 24)), RoundedCornerShape(4.dp)))
            Spacer(Modifier.width(6.dp))
            val st = d?.let { Analysis.stats(it.raw, it.w, it.h, b) }
            Text("R${i + 1} " + (st?.let { "${S.mean} %.2f  ↑%.1f ↓%.1f".format(it.mean, it.max, it.min) } ?: ""),
                 fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
            TextButton(onClick = { p.rois.removeAt(i) }) { Text("×") }
        }
    }
    p.line?.let { l ->
        val prof = d?.let { Analysis.profile(it.raw, it.w, it.h, l) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("A→B %.0f px".format(l.length) + (prof?.let { "  ↑%.1f ↓%.1f".format(it.max(), it.min()) } ?: ""),
                 fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
            TextButton(onClick = { p.line = null }) { Text("×") }
        }
    }
    if (p.rois.isNotEmpty() || p.line != null || p.spot != null)
        TextButton(onClick = { p.rois.clear(); p.line = null; p.spot = null }) { Text(S.clearAll) }
    SwitchRow(S.charts, p.charts) { p.charts = it }

    EmissivitySection(p)

    Section(S.exportTitle)
    TextButton(onClick = { saveCsv(csvName(p, "frame${d?.index ?: 0}"))?.let(p::exportFrameCsv) }, enabled = d != null) { Text(S.exportFrame) }
    if (p.file != null && p.exportProgress == null)
        TextButton(onClick = { saveCsv(csvName(p, "series"))?.let(p::exportSeriesCsv) }) { Text(S.exportSeries) }
}

@Composable
private fun QualityPage(p: Player) {
    val look = p.look
    val d = p.shown
    Section(S.sr)
    SwitchRow(S.sr, look.sr) { p.look = look.copy(sr = it) }
    if (look.sr) {
        Text(S.srQuality, fontSize = 12.sp, color = Color.Gray)
        RadioRow(S.srAutoModel, look.srModel == ThermalSr.AUTO_MODEL) { p.look = look.copy(srModel = ThermalSr.AUTO_MODEL) }
        for (name in ThermalSr.MODELS.keys)
            RadioRow(S.srModelName(name), look.srModel == name) { p.look = look.copy(srModel = name) }
        Text(S.srDevice, fontSize = 12.sp, color = Color.Gray)
        // the devices: probed off the UI thread (Player.srGpus), the first time it is shown
        RadioRow(S.srAuto, look.srGpu == ThermalSr.AUTO) { p.look = look.copy(srGpu = ThermalSr.AUTO) }
        for (g in p.srGpus.orEmpty())
            RadioRow("${g.name} (${S.srKind(g.kind)})", look.srGpu == g.index) { p.look = look.copy(srGpu = g.index) }
        RadioRow(S.srCpu, look.srGpu == ThermalSr.CPU) { p.look = look.copy(srGpu = ThermalSr.CPU) }
        if (ThermalSr.timing) Text(S.srTiming, fontSize = 11.sp, color = Color(0xFFFFC060))
        d?.srNote?.takeIf { it.isNotEmpty() }?.let { Text(srLabel(it), fontSize = 11.sp, color = Color.Gray) }
        ThermalSr.knownTimes().takeIf { it.isNotEmpty() }?.let { known ->
            Text(S.srTimes(known.joinToString(" · ") { (n, t) ->
                S.srModelName(n).substringBefore(" — ") + " %.0f ms".format(t.ms) }), fontSize = 11.sp, color = Color.Gray)
        }
    }
    SwitchRow(S.interp, look.interp) { p.look = look.copy(interp = it) }
    if (look.interp) Text(p.interpNote.ifEmpty { S.interpHint }, fontSize = 11.sp, color = Color.Gray)

    Section(S.processing)
    SwitchRow(S.denoise, look.denoise) { p.look = look.copy(denoise = it) }
    SwitchRow(S.dde, look.dde) { p.look = look.copy(dde = it) }
    if (look.dde) Text(S.ddeHint, fontSize = 11.sp, color = Color.Gray)
    SwitchRow(S.smooth, look.smooth) { p.look = look.copy(smooth = it) }
    if (look.sr) Text(S.srSmoothHint, fontSize = 11.sp, color = Color.Gray)
    // flat field: a bigger / add-on lens's ring, per camera (learnt on the live picture)
    if (p.live != null) {
        SwitchRow(S.flatField, p.flatFieldOn && p.flatField != null) { p.setFlatOn(it) }
        p.flatField?.let { Text(S.flatSaved("%.1f".format(it.spanC)), fontSize = 11.sp, color = Color(0xFF58A6FF)) }
        Text(S.flatHint, fontSize = 11.sp, color = Color.Gray)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { p.startFlatCapture() }, enabled = !p.flatCapturing) {
                Text(if (p.flatCapturing) S.flatBusy else S.flatCalibrate)
            }
            TextButton(onClick = { p.clearFlatField() }, enabled = p.flatField != null && !p.flatCapturing) {
                Text(S.flatClear)
            }
        }
        p.flatNote?.let { Text(it, fontSize = 11.sp, color = Color(0xFFFFC060)) }
    }
}

@Composable
private fun SettingsPage(p: Player, onOpen: () -> Unit, onRecordDir: () -> Unit) {
    Section(S.languageTitle)
    for (c in S.LANGUAGES) RadioRow(S.languageName(c), S.language == c) { S.pickLanguage(c) }

    Section(S.folders)
    Text(S.recordFolderTitle, fontSize = 12.sp, color = Color.Gray)
    Text(Settings.recordDir, fontSize = 11.sp)
    TextButton(onClick = onRecordDir) { Text(S.recordFolder) }
    Text(S.snapshotFolderTitle, fontSize = 12.sp, color = Color.Gray)
    Text(Settings.snapshotDir, fontSize = 11.sp)
    TextButton(onClick = { chooseFolder(S.snapshotFolderTitle, Settings.snapshotDir)?.let { Settings.snapshotDir = it.path } }) {
        Text(S.snapshotFolder)
    }

    Section(S.info)
    p.file?.let { f ->
        Info(S.file, f.file.name)
        Info(S.size, "${f.width} × ${f.height}")
        Info(S.frames, "${f.frameCount}")
        Info(S.duration, "%.1f s".format(p.durationMs() / 1000f))
        Info(S.rate, "%.1f fps".format(p.fps()))
        Info(S.emissivity, "%.2f".format(f.emissivity))
        if (f.startEpochMs > 0) Info(S.recorded, SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date(f.startEpochMs)))
    }
    p.live?.let { src ->
        Info(S.camera, src.label)
        Info(S.size, "${src.width} × ${src.height}")
        Info(S.rate, "%.1f fps".format(p.liveFps))
        if (p.liveInfo.isNotEmpty()) Text(p.liveInfo, fontSize = 11.sp, color = Color.Gray)
    }
    if (p.file == null && p.live == null)
        Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) { Text(S.open) }
}

private fun csvName(p: Player, what: String): String =
    (p.file?.file?.nameWithoutExtension ?: "LibreTherm_" + SimpleDateFormat("yyyyMMdd_HHmmss").format(Date())) + "_$what.csv"

/** The system's save dialog for a CSV, starting in the last folder. */
private fun saveCsv(name: String): java.io.File? {
    val d = java.awt.FileDialog(null as java.awt.Frame?, S.exportTitle, java.awt.FileDialog.SAVE)
    Settings.lastDir?.let { d.directory = it }
    d.file = name
    d.isVisible = true
    val f = d.file ?: return null
    return java.io.File(d.directory, if (f.endsWith(".csv", true)) f else "$f.csv")
}

/** A folder (Swing's chooser: AWT's can't pick folders on Windows). */
private fun chooseFolder(title: String, start: String): java.io.File? {
    val c = javax.swing.JFileChooser(start)
    c.dialogTitle = title
    c.fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
    return if (c.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) c.selectedFile else null
}

@Composable
private fun EmissivitySection(p: Player) {
    val look = p.look
    Section(S.emissivity)
    val base = p.file?.emissivity ?: p.live?.baseEmissivity ?: 1f
    SwitchRow(S.emisCustom, look.emisCustom) { p.look = look.copy(emisCustom = it) }
    if (!look.emisCustom) { Text(S.emisSource(base), fontSize = 11.sp, color = Color.Gray); return }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("ε %.2f".format(look.emissivity), fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(70.dp))
        Slider(look.emissivity, { p.look = look.copy(emissivity = Math.round(it * 100) / 100f) }, valueRange = 0.10f..1f,
               modifier = Modifier.weight(1f))
    }
    Row {
        for ((name, e) in listOf("1.00" to 1f, S.emisSkin to 0.98f, S.emisMatte to 0.95f, S.emisWood to 0.90f)) {
            val on = kotlin.math.abs(look.emissivity - e) < 0.005f
            TextButton(onClick = { p.look = look.copy(emissivity = e) }, modifier = Modifier.weight(1f),
                       contentPadding = androidx.compose.foundation.layout.PaddingValues(2.dp)) {
                Text(name, fontSize = 11.sp, color = if (on) MaterialTheme.colorScheme.primary else Color.LightGray)
            }
        }
    }
    NumberField(S.reflected, look.reflected) { p.look = look.copy(reflected = it) }
    Text(S.emisSource(base), fontSize = 11.sp, color = Color.Gray)
    Text(S.emisHint, fontSize = 11.sp, color = Color.Gray)
}

/** Under the picture: the frame's histogram (coloured as drawn) and the profile along A → B. */
@Composable
private fun Charts(p: Player) {
    val d = p.shown ?: return
    val tm = rememberTextMeasurer()
    val lut = Palettes.lut(p.look.palette, d.gamma)
    val small = TextStyle(color = Color.LightGray, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    Row(Modifier.fillMaxWidth().height(170.dp).background(Color(0xFF121216)).padding(8.dp)) {
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val bins = 64
            val lo = d.min; val hi = maxOf(d.max, d.min + 0.1f)
            val hist = Analysis.histogram(d.raw, bins, lo, hi)
            val top = 16f; val bottom = size.height - 16f; val hh = bottom - top
            val peak = (hist.maxOrNull() ?: 1).coerceAtLeast(1)
            val bw = size.width / bins
            // light bars (the palette's dark end would vanish on the dark strip), the palette
            // as drawn in a band under them
            for (i in 0 until bins) {
                val t = lo + (i + 0.5f) * (hi - lo) / bins
                val v = (((t - d.lo) / (d.hi - d.lo)) * 255f).toInt().coerceIn(0, 255)
                val bh = hist[i].toFloat() / peak * (hh - 6f)
                drawRect(Color(0xFFB8BCC8), Offset(i * bw, bottom - 6f - bh), Size(bw - 1f, bh))
                drawRect(Color(lut[v] or (0xFF shl 24)), Offset(i * bw, bottom - 4f), Size(bw, 4f))
            }
            drawText(tm.measure(S.histogram, small), topLeft = Offset(0f, 0f))
            drawText(tm.measure("%.1f".format(lo), small), topLeft = Offset(0f, bottom + 1f))
            val hiT = tm.measure("%.1f °C".format(hi), small)
            drawText(hiT, topLeft = Offset(size.width - hiT.size.width, bottom + 1f))
        }
        Spacer(Modifier.width(12.dp))
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            drawText(tm.measure(S.profile, small), topLeft = Offset(0f, 0f))
            val l = p.line
            if (l == null) { drawText(tm.measure(S.noLine, small), topLeft = Offset(0f, size.height / 2)); return@Canvas }
            val v = Analysis.profile(d.raw, d.w, d.h, l)
            val mn = v.min(); val mx = maxOf(v.max(), mn + 0.1f)
            val left = 44f; val top = 16f; val bottom = size.height - 16f
            val ww = size.width - left; val hh = bottom - top
            drawRect(Color.DarkGray, Offset(left, top), Size(ww, hh), style = Stroke(1f))
            var prev: Offset? = null
            for (i in v.indices) {
                val pt = Offset(left + i * ww / (v.size - 1), bottom - (v[i] - mn) / (mx - mn) * hh)
                prev?.let { drawLine(Color.White, it, pt, 1.5f) }
                prev = pt
            }
            drawText(tm.measure("%.1f".format(mx), small), topLeft = Offset(0f, top))
            drawText(tm.measure("%.1f".format(mn), small), topLeft = Offset(0f, bottom - 14f))
            drawText(tm.measure("A", small), topLeft = Offset(left, bottom + 1f))
            val bT = tm.measure("B  %.0f px".format(l.length), small)
            drawText(bT, topLeft = Offset(size.width - bT.size.width, bottom + 1f))
        }
    }
}

@Composable
private fun RadioRow(label: String, on: Boolean, pick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = pick), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.RadioButton(selected = on, onClick = pick)
        Text(label, fontSize = 12.sp)
    }
}

private fun round1(v: Float) = Math.round(v * 10f) / 10f

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(6.dp))
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Info(k: String, v: String) {
    Row { Text(k, fontSize = 12.sp, color = Color.Gray, modifier = Modifier.width(90.dp)); Text(v, fontSize = 12.sp) }
}

@Composable
private fun SwitchRow(label: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(on, set)
    }
}

@Composable
private fun NumberField(label: String, value: Float, set: (Float) -> Unit) {
    var text by remember { mutableStateOf("%.1f".format(value)) }
    // set from outside (Use current): show it; typing that parses to the same value stays as typed
    LaunchedEffect(value) { if (text.replace(',', '.').toFloatOrNull() != value) text = "%.1f".format(value) }
    OutlinedTextField(text, { s -> text = s; s.replace(',', '.').toFloatOrNull()?.let(set) },
                      label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
}

/** Asks for the MAG160 SDK (libcoresdk.so, or the APK carrying it); true once it is in place. */
private fun pickSdk(p: Player): Boolean {
    val d = java.awt.FileDialog(null as java.awt.Frame?, S.sdkPickTitle, java.awt.FileDialog.LOAD)
    d.setFilenameFilter { _, n -> n.endsWith(".so", true) || n.endsWith(".apk", true) || n.endsWith(".zip", true) }
    d.isVisible = true
    val name = d.file ?: return false
    val why = Mag160.importSdk(java.io.File(d.directory, name))
    if (why != null) p.error = S.cameraFailed(why)
    return why == null
}
