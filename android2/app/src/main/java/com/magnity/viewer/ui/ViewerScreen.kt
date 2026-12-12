package com.magnity.viewer.ui

import android.Manifest
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.magnity.viewer.R
import com.magnity.viewer.pipeline.Fusion
import com.magnity.viewer.pipeline.FusionCalibration
import com.magnity.viewer.pipeline.Palettes
import com.magnity.viewer.pipeline.SrTier
import com.magnity.viewer.usb.Gain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal val DIM = Color(0xFF8B949E)
internal val FG = Color(0xFFE6EDF3)
internal val ACCENT = Color(0xFF58A6FF)
internal val HOT = Color(0xFFF85149)
internal val COLD = Color(0xFF3FB950)
/** AF window / attention colour. */
internal val WARN = Color(0xFFD6A93D)
/** AF regions the HAL reports using (diagnostics, next to the requested [WARN] window). */
internal val HAL_AF = Color(0xFF39C5CF)

/** Height of the action and bottom-row buttons (Material's default is 40). */
private val ACTION_H = 36.dp
private val ICON_W = 52.dp

@Composable
fun ViewerScreen(vm: ViewerViewModel = viewModel()) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    // the screen stays on while a camera is connected — measuring is mostly hands-off
    val view = LocalView.current
    DisposableEffect(view, vm.connected) {
        view.keepScreenOn = vm.connected
        onDispose { view.keepScreenOn = false }
    }
    vm.playback?.let { pb ->
        PlaybackPane(vm, pb)
        return
    }
    // back: the menu closes first (the sheet does not take back itself, so it used to leave
    // the app); on the picture a first back only warns — an edge swipe while panning the
    // picture is easy — and a second within 2 s leaves
    val drawerOut = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
    var exitArmed by remember { mutableStateOf(false) }
    val exitHint = stringResource(R.string.n_back_again)
    BackHandler(enabled = !drawerOut && !exitArmed) { exitArmed = true; vm.notice = exitHint }
    LaunchedEffect(exitArmed) { if (exitArmed) { delay(2000); exitArmed = false } }
    BackHandler(enabled = drawerOut) { scope.launch { drawerState.close() } }
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Color(0xFF161B22)) {
                DrawerControls(vm, onAlign = {
                    vm.fusionAligning = true
                    scope.launch { drawerState.close() }
                }, onWizard = {
                    vm.startWizard()
                    scope.launch { drawerState.close() }
                }, onCloseDrawer = { scope.launch { drawerState.close() } })
            }
        },
    ) {
        MainPane(vm, onMenu = { scope.launch { drawerState.open() } })
    }
}

/** Picture (0..1) and thermal grid → screen px in [ThermalImage]: [z] the on-screen zoom,
 *  ([ox], [oy]) where the picture's top-left corner lands, [r] the wide-search inset. */
private class ViewGeom(val z: Float, val ox: Float, val oy: Float, dispW: Int, dispH: Int,
                       gw: Int, gh: Int, r: android.graphics.RectF?) {
    private val sw = dispW * z
    private val sh = dispH * z
    fun x(n: Float) = ox + n * sw
    fun y(n: Float) = oy + n * sh
    val left = x(r?.left ?: 0f)
    val top = y(r?.top ?: 0f)
    val cellW = (r?.width() ?: 1f) * sw / gw
    val cellH = (r?.height() ?: 1f) * sh / gh
}

/** The zoom factor over the picture while two fingers pinch it, and a second after. */
private class ZoomOsd {
    var active by mutableStateOf(false)
}

@Composable
private fun ZoomOsdLabel(osd: ZoomOsd, text: () -> String, modifier: Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(osd.active) { if (osd.active) show = true else { delay(1000); show = false } }
    if (show) {
        Text(text(), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
             modifier = modifier.background(Color(0x66000000), RoundedCornerShape(12.dp))
                 .padding(horizontal = 10.dp, vertical = 3.dp))
    }
}

/** Glides the picture's zoom to a chip's value on the frame clock; any touch stops it. */
private class ZoomGlide(private val scope: CoroutineScope, private val vm: ViewerViewModel) {
    private var job: Job? = null
    fun to(target: Float) {
        job?.cancel()
        val from = vm.viewZoom
        job = scope.launch {
            animate(from, target, animationSpec = tween(280, easing = FastOutSlowInEasing)) { v, _ ->
                vm.zoomViewAt(v)
            }
        }
    }
    fun stop() { job?.cancel(); job = null }
}

private fun zoomText(z: Float): String {
    val t = (z * 10f).roundToInt()
    return if (t % 10 == 0) "${t / 10}×" else "%.1f×".format(t / 10f)
}

/** While the picture is pinched in: a see-through 1× button; a tap glides back to the
 *  whole picture. */
@Composable
private fun ZoomResetButton(glide: ZoomGlide, modifier: Modifier) {
    Box(modifier.size(40.dp).clip(CircleShape)
            .background(Color(0x55000000))
            .border(1.dp, Color(0x99FFFFFF), CircleShape)
            .clickable { glide.to(1f) },
        contentAlignment = Alignment.Center) {
        Text(zoomText(1f), color = Color(0xDDFFFFFF), fontSize = 14.sp,
             fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
}

/**
 * Wide-search fusion: see-through +/− over the picture, zooming in on the thermal
 * footprint (up to where it fills the screen) — the two lenses' fields of view differ a
 * lot, so the inset is small at 1×.
 */
@Composable
private fun WideZoomButtons(vm: ViewerViewModel, modifier: Modifier) {
    val canIn = vm.wideView < vm.wideViewMax - 1e-3f
    val canOut = vm.wideView > 1f + 1e-3f
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
           verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("+" to canIn, "−" to canOut).forEach { (label, on) ->
            Box(Modifier.size(40.dp).clip(CircleShape)
                    .background(Color(0x55000000))
                    .border(1.dp, Color(if (on) 0x99FFFFFF else 0x33FFFFFF), CircleShape)
                    .clickable(enabled = on) { if (label == "+") vm.wideZoomIn() else vm.wideZoomOut() },
                contentAlignment = Alignment.Center) {
                Text(label, color = Color(if (on) 0xDDFFFFFF else 0x55FFFFFF),
                     fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (canOut) {
            Text("×%.1f".format(vm.wideView), color = Color(0xCCFFFFFF), fontSize = 11.sp,
                 modifier = Modifier.background(Color(0x55000000), RoundedCornerShape(4.dp))
                     .padding(horizontal = 4.dp))
        }
    }
}

/**
 * "High gain −20…150 °C ▾" (or "Auto · High …"): taps open the gain menu — high, low and
 * auto, each with the span the camera measures in it.
 */
@Composable
private fun GainChip(vm: ViewerViewModel) {
    var open by remember { mutableStateOf(false) }
    val now = vm.gainNow
    val label = if (vm.gainMode == GainMode.AUTO)
        stringResource(R.string.gain_auto_short, stringResource(
            if (now == Gain.HIGH) R.string.gain_high_short else R.string.gain_low_short))
    else stringResource(gainLabel(now))
    Box {
        Row(Modifier.height(28.dp).clip(RoundedCornerShape(14.dp))
                .background(Color(0x1FFFFFFF))
                .clickable { open = true }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, color = FG, fontSize = 12.sp, maxLines = 1)
            Text(vm.gainSpanText(now), color = DIM, fontSize = 12.sp, maxLines = 1)
            Text("▾", color = DIM, fontSize = 12.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Text(stringResource(R.string.gain_title), color = DIM, fontSize = 11.sp,
                 modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            GainMode.entries.forEach { m ->
                val title = when (m) {
                    GainMode.HIGH -> R.string.gain_high
                    GainMode.LOW -> R.string.gain_low
                    GainMode.AUTO -> R.string.gain_auto
                }
                val sub = when (m) {
                    GainMode.HIGH -> vm.gainSpanText(Gain.HIGH)
                    GainMode.LOW -> vm.gainSpanText(Gain.LOW)
                    GainMode.AUTO -> stringResource(R.string.gain_auto_hint)
                }
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(title),
                                 color = if (vm.gainMode == m) ACCENT else Color.Unspecified)
                            Text(sub, color = DIM, fontSize = 11.sp)
                        }
                    },
                    leadingIcon = { Text(if (vm.gainMode == m) "✓" else "", color = ACCENT) },
                    onClick = { vm.chooseGain(m); open = false })
            }
        }
    }
}

private enum class Glyph { PAUSE, PLAY, CAMERA, RECORD, STOP }

/** The action row's icons, drawn (the app carries no icon library); [desc] is what a
 *  screen reader says. */
@Composable
private fun ActionGlyph(g: Glyph, tint: Color, desc: String) {
    Canvas(Modifier.size(18.dp).semantics { contentDescription = desc }) {
        val s = size.minDimension
        when (g) {
            Glyph.PAUSE -> {
                drawRect(tint, Offset(s * 0.18f, s * 0.1f), Size(s * 0.24f, s * 0.8f))
                drawRect(tint, Offset(s * 0.58f, s * 0.1f), Size(s * 0.24f, s * 0.8f))
            }
            Glyph.PLAY -> drawPath(Path().apply {
                moveTo(s * 0.22f, s * 0.08f); lineTo(s * 0.9f, s * 0.5f); lineTo(s * 0.22f, s * 0.92f); close()
            }, tint)
            Glyph.CAMERA -> {
                drawRect(tint, Offset(s * 0.32f, s * 0.12f), Size(s * 0.36f, s * 0.16f))
                drawRoundRect(tint, Offset(s * 0.05f, s * 0.26f), Size(s * 0.9f, s * 0.62f),
                              CornerRadius(s * 0.1f), style = Stroke(s * 0.1f))
                drawCircle(tint, s * 0.17f, Offset(s * 0.5f, s * 0.57f))
            }
            Glyph.RECORD -> drawCircle(tint, s * 0.4f, Offset(s * 0.5f, s * 0.5f))
            Glyph.STOP -> drawRoundRect(tint, Offset(s * 0.15f, s * 0.15f), Size(s * 0.7f, s * 0.7f),
                                        CornerRadius(s * 0.08f))
        }
    }
}

@Composable
private fun srModeLabel(m: ViewerViewModel.SrMode): String = stringResource(when (m) {
    ViewerViewModel.SrMode.THERMAL -> R.string.upscaler_ncnn
    ViewerViewModel.SrMode.ANIME4K -> R.string.upscaler_anime4k
    ViewerViewModel.SrMode.BICUBIC -> R.string.upscaler_bicubic
    ViewerViewModel.SrMode.NATIVE -> R.string.sr_mode_native
})

/**
 * "Thermal SR ▾" at the bottom right: how the picture is upscaled — Thermal SR (the
 * default), Anime4K, bicubic, or not at all — each with the size it shows. Thermal SR's
 * model sizes sit under it when more than one is installed.
 */
@Composable
private fun SrModeButton(vm: ViewerViewModel, fr: FrameResult) {
    var open by remember { mutableStateOf(false) }
    val cur = vm.srMode
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.height(ACTION_H),
                       contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text(srModeLabel(cur) + " ▾", fontSize = 12.sp, maxLines = 1,
                 overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Text(stringResource(R.string.sr_mode_title), color = DIM, fontSize = 11.sp,
                 modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            ViewerViewModel.SrMode.entries.forEach { m ->
                val k = if (m == ViewerViewModel.SrMode.NATIVE) 1 else 4
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(srModeLabel(m), color = if (cur == m) ACCENT else Color.Unspecified)
                            Text("${fr.w * k}×${fr.h * k}", color = DIM, fontSize = 11.sp)
                        }
                    },
                    leadingIcon = { Text(if (cur == m) "✓" else "", color = ACCENT) },
                    onClick = { vm.chooseSrMode(m); open = false })
                // model size: lighter = less work per frame, cooler; only installed sizes
                // show (a greyed-out size read as broken). Picking one picks Thermal SR.
                if (m == ViewerViewModel.SrMode.THERMAL && vm.srTiers.size > 1) {
                    Column(Modifier.padding(start = 48.dp, end = 12.dp, bottom = 6.dp)
                                .widthIn(max = 260.dp)) {
                        Text(stringResource(R.string.sr_tier), color = DIM, fontSize = 10.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            SrTier.entries.filter { it in vm.srTiers }.forEach { t ->
                                Chip(stringResource(srTierLabel(t)),
                                     cur == ViewerViewModel.SrMode.THERMAL && vm.srTier == t) {
                                    vm.chooseSrMode(ViewerViewModel.SrMode.THERMAL)
                                    vm.chooseSrTier(t)
                                    open = false
                                }
                            }
                        }
                        Text(stringResource(R.string.sr_tier_hint), color = DIM, fontSize = 9.sp,
                             lineHeight = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun MainPane(vm: ViewerViewModel, onMenu: () -> Unit) {
    val fr = vm.lastFrame
    // palette button → 3×3 grid over the picture, each cell the live frame in one palette
    var pickPalette by remember { mutableStateOf(false) }
    BackHandler(enabled = pickPalette) { pickPalette = false }   // back closes the grid first
    val zoomScope = rememberCoroutineScope()
    val glide = remember(vm) { ZoomGlide(zoomScope, vm) }
    val zoomOsd = remember { ZoomOsd() }
    // only the crossing recomposes the pane, not every pinch step
    val zoomedIn by remember(vm) { derivedStateOf { vm.viewZoom > 1.01f } }
    val canPreview = fr != null && !fr.videoOnly && fr.temps.size >= fr.w * fr.h
    if (!canPreview) pickPalette = false
    Column(
        Modifier.fillMaxSize().background(Color(0xFF0D1117))
            .safeDrawingPadding().padding(horizontal = 10.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // gain: in the strip between the status bar and the picture, only on a camera that
        // switches gain (the picture is width-bound in portrait, so it keeps its size)
        if (vm.gainSpans.isNotEmpty()) GainChip(vm)

        // image + colour bar take everything the controls below don't need
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f),
                           contentAlignment = Alignment.Center) {
            if (fr != null) {
                val density = LocalDensity.current
                // spacer 6 + bar with its knob 26 + the label row: 40 clipped the labels
                val barH = 50.dp
                val paneWpx = with(density) { maxWidth.toPx() }
                // never negative: the keyboard can leave the pane shorter than the bar
                val paneHpx = with(density) { (maxHeight - barH).coerceAtLeast(0.dp).toPx() }
                // bitmap aspect, not the grid's: wide-search fusion shows the visible frame
                val bw = fr.bitmap.width.toFloat(); val bh = fr.bitmap.height.toFloat()
                val scale = min(paneWpx / bw, paneHpx / bh)
                val dispW = (bw * scale).roundToInt()
                val dispH = (bh * scale).roundToInt()
                val dispWdp = with(density) { dispW.toDp() }
                val dispHdp = with(density) { dispH.toDp() }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(dispWdp, dispHdp)) {
                        ThermalImage(vm, fr, dispW, dispH, glide, zoomOsd, Modifier.fillMaxSize())
                        ZoomOsdLabel(zoomOsd, { zoomText(if (fr.inset != null) vm.wideView else vm.viewZoom) },
                                     Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
                        if (fr.inset != null && !pickPalette) {
                            WideZoomButtons(vm, Modifier.align(Alignment.BottomEnd).padding(8.dp))
                        }
                        // pinched in (outside wide search): the 1× button where wide search
                        // keeps its +/−
                        val zoomBtn = fr.inset == null && !pickPalette && zoomedIn
                        if (zoomBtn) {
                            ZoomResetButton(glide, Modifier.align(Alignment.BottomEnd).padding(8.dp))
                        }
                        if (pickPalette) {
                            PaletteGrid(fr, vm.paletteName, vm.shownGamma, Modifier.fillMaxSize()) { n ->
                                if (n != null) vm.paletteName = n
                                pickPalette = false
                            }
                        }
                        // notices over the picture's foot (the bottom row holds the SR
                        // button), clear of the wide-search zoom buttons and the 1× button
                        vm.notice?.let { n ->
                            Text(n, color = Color(0xFFD6A93D), fontSize = 13.sp, maxLines = 2,
                                 overflow = TextOverflow.Ellipsis,
                                 modifier = Modifier.align(Alignment.BottomCenter)
                                     .padding(horizontal = if (fr.inset != null || zoomBtn) 56.dp else 8.dp,
                                              vertical = 8.dp)
                                     .background(Color(0xB3000000), RoundedCornerShape(6.dp))
                                     .padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                        // on-screen timing: over the image, so it never shrinks it
                        if (vm.debugOsd && vm.debugInfo.isNotEmpty()) {
                            Text(vm.debugInfo, color = Color.White, fontSize = 10.sp,
                                 fontFamily = FontFamily.Monospace, lineHeight = 12.sp,
                                 modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                                     .background(Color(0x99000000))
                                     .padding(horizontal = 4.dp, vertical = 2.dp))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (fr.videoOnly) {
                        Text(stringResource(R.string.video_only), color = DIM, fontSize = 11.sp)
                    } else {
                        ColorBar(vm.paletteName, vm.shownGamma, fr.scaleLoC, fr.scaleHiC, Modifier.width(dispWdp),
                                 onGamma = { vm.autoGamma = false; vm.displayGamma = it },
                                 auto = vm.autoGamma, onAuto = { vm.autoGamma = !vm.autoGamma })
                    }
                }
            } else {
                UsbDevicePanel(vm)
            }
        }

        // readouts; each one is also its marker's on/off switch
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Bottom, modifier = Modifier.fillMaxWidth()) {
            // the numbers at the chosen refresh rate (drawer); markers follow every frame
            val rd = vm.readingsOf(fr?.takeUnless { it.videoOnly })
            Readout("MIN", rd?.tempMin, COLD, vm.showMinRoi) { vm.showMinRoi = !vm.showMinRoi }
            Readout("MAX", rd?.tempMax, HOT, vm.showMaxRoi) { vm.showMaxRoi = !vm.showMaxRoi }
            Readout("CTR", vm.centerCelsius(rd), ACCENT, vm.showCenter) { vm.showCenter = !vm.showCenter }
            // tap here to switch SPOT on, then tap the image: SPOT (one pixel), drag: ROI
            // (mean of the box); tap here again: off and cleared
            Readout(if (vm.roiBox != null) "ROI" else "SPOT", vm.roiCelsius(rd), Color.White,
                    vm.spotOn) { vm.toggleSpot() }
            Spacer(Modifier.weight(1f))
            // stacked so four readouts still fit one row on a ~390 dp phone
            // no wrapping: a wide readout used to push ε onto a second line, the row grew
            // and the image shrank and grew with it (issue #5). Up to four lines (distance,
            // thermal fps, fps with interpolated frames while that is on, ε), set tight
            // enough to stay within the readouts' height.
            val interp = fr != null && vm.frameInterp
            val lines = (if (vm.fusionOn) 1 else 0) + (if (fr == null) 0 else if (interp) 2 else 1) + 1
            val fs = if (lines > 3) 11.sp else 12.sp
            val lh = if (lines > 3) 12.sp else 16.sp
            Column(horizontalAlignment = Alignment.End) {
                if (vm.fusionOn) Text(vm.fusionDistanceLabel, color = DIM, fontSize = fs,
                                      lineHeight = lh, maxLines = 1, softWrap = false)
                if (interp) {
                    Text("IR %.1f fps".format(vm.fps), color = ACCENT,
                         fontSize = fs, lineHeight = lh, maxLines = 1, softWrap = false)
                    Text("MEMC %.1f fps".format(vm.displayFps), color = ACCENT,
                         fontSize = fs, lineHeight = lh, maxLines = 1, softWrap = false)
                } else if (fr != null) {
                    Text("%.1f fps".format(vm.fps), color = ACCENT, fontSize = fs,
                         lineHeight = lh, maxLines = 1, softWrap = false)
                }
                // under the fps: which processor ran Thermal SR on this frame
                Text(buildAnnotatedString {
                         vm.srBadge?.let { b ->
                             withStyle(SpanStyle(color = ACCENT)) { append("SR $b") }
                             append(" · ")
                         }
                         append("ε %.2f".format(vm.emissivity))
                     }, color = DIM, fontSize = fs, lineHeight = lh, maxLines = 1, softWrap = false)
            }
        }

        if (vm.fusionOn && vm.calibPromptActive && !vm.fusionAligning && vm.wizardStep == null) {
            CalibPromptBar(vm)
        }

        if (vm.fusionOn && vm.wizardStep != null) {
            WizardPanel(vm)
        } else if (vm.fusionOn && vm.fusionAligning) {
            AlignPanel(vm)
        } else {
            // Display range in one fixed-height row: a thin two-thumb bar, draggable in
            // manual, tracking the auto range otherwise. No extra row appears, so the image
            // keeps its space.
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.height(48.dp)) {
                Text(stringResource(R.string.range), color = DIM, fontSize = 11.sp)
                RangeBar(
                    lo = vm.scaleLo, hi = vm.scaleHi,
                    domLo = vm.tempMinC, domHi = vm.tempMaxC,
                    enabled = !vm.autoScale,
                    onChange = { l, h -> vm.scaleLo = l; vm.scaleHi = h },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                OutlinedButton(onClick = { vm.autoScale = !vm.autoScale },
                               modifier = Modifier.height(34.dp),
                               contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(if (vm.autoScale) R.string.auto else R.string.manual_short), fontSize = 11.sp,
                         color = if (vm.autoScale) DIM else ACCENT)
                }
            }

            // actions: FFC (and AF on a camera with a focus motor) share the width; pause,
            // snapshot and record are icons
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.doFfc() }, enabled = vm.connected && !vm.ffcBusy,
                       modifier = Modifier.weight(1f).height(ACTION_H), contentPadding = PaddingValues(4.dp)) {
                    Text(stringResource(R.string.ffc) + if (vm.ffcBusy) "…" else "",
                         maxLines = 1, softWrap = false) }
                if (vm.canFocus) {
                    Button(onClick = { vm.doAutoFocus() }, enabled = vm.connected && !vm.afBusy,
                           modifier = Modifier.weight(1f).height(ACTION_H), contentPadding = PaddingValues(4.dp)) {
                        Text("AF" + if (vm.afBusy) "…" else "", maxLines = 1, softWrap = false) }
                }
                Button(onClick = { vm.paused = !vm.paused }, enabled = vm.connected,
                       modifier = Modifier.width(ICON_W).height(ACTION_H), contentPadding = PaddingValues(0.dp)) {
                    ActionGlyph(if (vm.paused) Glyph.PLAY else Glyph.PAUSE, LocalContentColor.current,
                                stringResource(if (vm.paused) R.string.resume else R.string.pause)) }
                FilledTonalButton(onClick = { vm.takeScreenshot() }, enabled = fr != null,
                                  modifier = Modifier.width(ICON_W).height(ACTION_H),
                                  contentPadding = PaddingValues(0.dp)) {
                    ActionGlyph(Glyph.CAMERA, LocalContentColor.current, stringResource(R.string.snap)) }
                val canRec = fr != null || vm.recording
                Button(onClick = { vm.toggleRecording() }, enabled = canRec,
                       colors = ButtonDefaults.buttonColors(
                           containerColor = if (vm.recording) Color(0xFFDA3633) else Color(0xFF5A2E2E),
                           contentColor = Color.White),
                       modifier = Modifier.width(ICON_W).height(ACTION_H), contentPadding = PaddingValues(0.dp)) {
                    if (vm.recording) ActionGlyph(Glyph.STOP, LocalContentColor.current, stringResource(R.string.stop))
                    else ActionGlyph(Glyph.RECORD, if (canRec) HOT else LocalContentColor.current,
                                     stringResource(R.string.rec)) }
            }

        }

        // menu + palette + REC timer + status
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = onMenu, contentPadding = PaddingValues(0.dp),
                           modifier = Modifier.size(ACTION_H)) { Text("☰") }
            var exp by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { if (canPreview) pickPalette = !pickPalette else exp = true },
                               modifier = Modifier.height(ACTION_H),
                               contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Text(paletteLabel(vm.paletteName), fontSize = 12.sp)
                }
                DropdownMenu(expanded = exp, onDismissRequest = { exp = false }) {
                    Palettes.NAMES.forEach { n ->
                        DropdownMenuItem(text = { Text(paletteLabel(n)) },
                                         leadingIcon = { PaletteSwatch(n, vm.shownGamma) }, onClick = {
                            vm.paletteName = n; exp = false
                        })
                    }
                }
            }
            // visible fusion on/off, next to the palette: both change how the picture is
            // drawn; its settings stay in the drawer. Highlighted while it is on.
            val cameraPermission = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                vm.fusionOn = granted
                if (!granted) vm.notice = vm.str(R.string.fusion_needs_camera)
            }
            OutlinedButton(onClick = {
                               if (!vm.fusionOn && !vm.hasCameraPermission())
                                   cameraPermission.launch(Manifest.permission.CAMERA)
                               else vm.fusionOn = !vm.fusionOn
                           },
                           modifier = Modifier.height(ACTION_H),
                           contentPadding = PaddingValues(horizontal = 8.dp),
                           colors = ButtonDefaults.outlinedButtonColors(
                               containerColor = if (vm.fusionOn) Color(0xFF1F3A5F) else Color.Transparent)) {
                Text(stringResource(R.string.fusion_short), fontSize = 12.sp,
                     color = if (vm.fusionOn) ACCENT else FG)
            }
            // timing overlay on the image — highlighted while it is on
            OutlinedButton(onClick = { vm.debugOsd = !vm.debugOsd },
                           modifier = Modifier.height(ACTION_H),
                           contentPadding = PaddingValues(horizontal = 8.dp),
                           colors = ButtonDefaults.outlinedButtonColors(
                               containerColor = if (vm.debugOsd) Color(0xFF1F3A5F) else Color.Transparent)) {
                Text("Debug", fontSize = 12.sp, color = if (vm.debugOsd) ACCENT else FG)
            }
            if (vm.recording) {
                var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                LaunchedEffect(Unit) {
                    while (true) { now = System.currentTimeMillis(); delay(500) }
                }
                val sec = ((now - vm.recordStartMs) / 1000).coerceAtLeast(0)
                Text("● %02d:%02d".format(sec / 60, sec % 60), color = HOT, fontSize = 13.sp)
            }
            val notice = vm.notice
            LaunchedEffect(notice) { if (notice != null) { delay(3000); vm.notice = null } }
            // while a picture is shown: the SR button at the bottom right (its menu lists the
            // output sizes; fps is by the readouts, notices over the picture, camera id, FPA
            // and the loop's status in the Debug overlay); before that, the status
            if (fr != null) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    SrModeButton(vm, fr)
                }
            } else {
                Column(Modifier.weight(1f)) {
                    Text(notice ?: vm.status,
                         color = if (notice != null) Color(0xFFD6A93D) else DIM,
                         fontSize = 10.sp, maxLines = 2)
                }
            }
        }
    }
}

/**
 * Shown where the image goes while no camera streams: every USB device on the bus, its
 * VID:PID in large type (what a new camera's device filter needs), and the last status —
 * a failed open says why. Copy puts the list on the clipboard to send on.
 */
@Composable
private fun UsbDevicePanel(vm: ViewerViewModel) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val copied = stringResource(R.string.n_usb_copied)
    Column(horizontalAlignment = Alignment.CenterHorizontally,
           verticalArrangement = Arrangement.spacedBy(6.dp),
           modifier = Modifier.padding(16.dp)) {
        Text(stringResource(R.string.waiting_camera), color = DIM)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.usb_devices), color = DIM, fontSize = 12.sp)
        if (vm.usbDevices.isEmpty()) {
            Text(stringResource(R.string.usb_none), color = DIM, fontSize = 12.sp)
        }
        vm.usbDevices.forEach { d ->
            Text(d.id, color = ACCENT, fontSize = 30.sp, fontFamily = FontFamily.Monospace,
                 fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            Text(listOfNotNull(d.label, d.name).joinToString(" · ").ifEmpty { "—" },
                 color = FG, fontSize = 12.sp)
        }
        Text(vm.status, color = Color(0xFFD6A93D), fontSize = 12.sp,
             textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (vm.usbDevices.isNotEmpty()) {
            OutlinedButton(onClick = {
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(
                    vm.usbDevices.joinToString("\n") { d ->
                        listOfNotNull(d.id, d.label, d.name).joinToString(" ")
                    }))
                vm.notice = copied
            }) { Text(stringResource(R.string.copy_usb_ids), fontSize = 12.sp) }
        }
    }
}

/** How far to turn text on screen so it reads upright the way the phone is held (the UI
 *  stays portrait): 0, 90, 180 or 270° clockwise. Snaps to a new side only well past the
 *  45° mark, and keeps the last one while the phone lies flat. */
@Composable
private fun rememberUprightDegrees(): Int {
    val ctx = LocalContext.current
    var device by remember { mutableIntStateOf(0) }   // the listener's 0 / 90 / 180 / 270
    DisposableEffect(ctx) {
        val l = object : android.view.OrientationEventListener(ctx) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val d = kotlin.math.abs(o - device).let { minOf(it, 360 - it) }
                if (d > 60) device = (o + 45) / 90 % 4 * 90
            }
        }
        if (l.canDetectOrientation()) l.enable()
        onDispose { l.disable() }
    }
    // the phone turned clockwise by [device]: the text turns back by as much
    return (360 - device) % 360
}

@Composable
private fun ThermalImage(
    vm: ViewerViewModel, fr: FrameResult, dispW: Int, dispH: Int,
    glide: ZoomGlide, osd: ZoomOsd, modifier: Modifier,
) {
    // thermal grid ↔ screen: through the inset rect in wide-search fusion (its own zoom),
    // otherwise through the on-screen zoom window. Read where it is used — in the draw
    // pass and at each touch — so pinching only redraws, at the display's rate.
    val r = fr.inset
    val wide = r != null
    fun geom(): ViewGeom {
        if (wide) {
            // wide search zooms in the pipeline, at the frame rate: until the next frame
            // comes, this one is scaled from the window it was made with to the pinched one
            val w0 = fr.wide ?: return ViewGeom(1f, 0f, 0f, dispW, dispH, fr.w, fr.h, r)
            val t = Fusion.wideWindow(w0[0], w0[1], w0[2], vm.wideView)
            return ViewGeom(w0[5] / t[2], (w0[3] - t[0]) / t[2] * dispW, (w0[4] - t[1]) / t[2] * dispH,
                            dispW, dispH, fr.w, fr.h, r)
        }
        return vm.viewZoom.let { z ->
            ViewGeom(z, dispW * (0.5f - vm.viewCx * z), dispH * (0.5f - vm.viewCy * z),
                     dispW, dispH, fr.w, fr.h, null)
        }
    }
    val image = remember(fr) { fr.bitmap.asImageBitmap() }
    val labelPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 34f
            setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
        }
    }
    fun grid(off: Offset): Pair<Int, Int> {
        val g = geom()
        return ((off.x - g.left) / g.cellW).toInt() to ((off.y - g.top) / g.cellH).toInt()
    }
    // the numbers and the MAX / MIN markers at the readout refresh rate
    val rd = vm.readingsOf(fr) ?: fr
    val textDeg = rememberUprightDegrees()
    // touches place SPOT / ROI only once SPOT is switched on from its readout
    Canvas(modifier.clipToBounds().pointerInput(dispW, dispH, wide) {
        // two fingers: zoom about them and move with them; one finger moves the zoomed
        // picture while SPOT is off (with SPOT on it places the spot / drags an ROI). On
        // the Initial pass, so a second finger takes the touch from SPOT / ROI. Wide
        // search: two fingers set its zoom (kept on the thermal footprint, no panning).
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            glide.stop()
            var pinch = false
            try {
                do {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    val down = ev.changes.count { it.pressed }
                    if (down >= 2 && !pinch) { pinch = true; osd.active = true }
                    if (wide) {
                        if (pinch) {
                            if (down >= 2) vm.wideZoomBy(ev.calculateZoom())
                            ev.changes.forEach { it.consume() }
                        }
                    } else if (pinch || (down == 1 && !vm.spotOn && vm.viewZoom > 1.001f)) {
                        if (down >= 2) {
                            val c = ev.calculateCentroid(useCurrent = true)
                            vm.zoomViewAt(vm.viewZoom * ev.calculateZoom(), c.x / dispW, c.y / dispH)
                        }
                        val pan = ev.calculatePan()
                        vm.panView(pan.x / dispW, pan.y / dispH)
                        ev.changes.forEach { it.consume() }
                    }
                } while (ev.changes.any { it.pressed })
            } finally { osd.active = false }
        }
    }.then(if (!vm.spotOn) Modifier else Modifier.pointerInput(fr.w, fr.h, dispW, dispH, r) {
        detectTapGestures(
            onTap = { off ->
                val (gx, gy) = grid(off)
                // outside the thermal inset there is no temperature to read
                if (gx in 0 until fr.w && gy in 0 until fr.h) vm.setSpot(gx, gy)
            },
            onLongPress = { vm.clearRoi() },
        )
    }.pointerInput(fr.w, fr.h, dispW, dispH, r) {
        // drag: an area from where the finger went down to where it is, clipped to the grid
        var x0 = 0; var y0 = 0
        detectDragGestures(
            onDragStart = { off ->
                val (gx, gy) = grid(off)
                x0 = gx.coerceIn(0, fr.w - 1); y0 = gy.coerceIn(0, fr.h - 1)
            },
        ) { change, _ ->
            change.consume()
            val (gx, gy) = grid(change.position)
            val x1 = gx.coerceIn(0, fr.w - 1); val y1 = gy.coerceIn(0, fr.h - 1)
            vm.setBox(android.graphics.Rect(minOf(x0, x1), minOf(y0, y1),
                                            maxOf(x0, x1) + 1, maxOf(y0, y1) + 1))
        }
    })) {
        val g = geom()
        val left = g.left; val top = g.top; val cellW = g.cellW; val cellH = g.cellH
        // whole screen pixels: sub-pixel steps would come from the bitmap's grid otherwise
        drawImage(image, dstOffset = IntOffset(g.ox.roundToInt(), g.oy.roundToInt()),
                  dstSize = IntSize((dispW * g.z).roundToInt(), (dispH * g.z).roundToInt()),
                  filterQuality = FilterQuality.Low)
        // zoomed in, markers outside the window are not drawn (their labels would be
        // pushed onto the picture's edge)
        fun onScreen(c: Offset) = c.x >= 0f && c.y >= 0f && c.x <= size.width && c.y <= size.height
        fun label(c: Offset, color: Color, v: Float) {
            val label = "%.1f°C".format(v)
            labelPaint.color = color.toArgb()
            val tw = labelPaint.measureText(label)
            val asc = -labelPaint.ascent(); val desc = labelPaint.descent()
            drawIntoCanvas {
                val nc = it.nativeCanvas
                nc.save()
                // upright for the way the phone is held, up and right of the marker as
                // seen that way, kept on the picture
                nc.rotate(textDeg.toFloat(), c.x, c.y)
                val b = android.graphics.RectF(0f, 0f, size.width, size.height)
                android.graphics.Matrix().apply { setRotate(-textDeg.toFloat(), c.x, c.y) }.mapRect(b)
                val tx = (c.x + 24f).coerceAtMost(b.right - tw - 4f).coerceAtLeast(b.left + 4f)
                val ty = (c.y - 20f).coerceAtLeast(b.top + asc + 4f).coerceAtMost(b.bottom - desc - 4f)
                nc.drawText(label, tx, ty, labelPaint)
                nc.restore()
            }
        }
        fun marker(pos: Int, color: Color, v: Float) {
            val c = Offset(left + (pos % fr.w + 0.5f) * cellW, top + (pos / fr.w + 0.5f) * cellH)
            if (!onScreen(c)) return
            drawCircle(color, 18f, c, style = Stroke(4f, cap = StrokeCap.Round))
            label(c, color, v)
        }
        if (vm.showMaxRoi && !fr.videoOnly) marker(rd.maxPos, HOT, rd.tempMax)
        if (vm.showMinRoi && !fr.videoOnly) marker(rd.minPos, COLD, rd.tempMin)
        if (vm.showCenter) vm.centerCelsius(rd)?.let { v ->
            // gapped crosshair on the grid's geometric centre — the measured pixels stay visible
            val c = Offset(left + fr.w * cellW / 2f, top + fr.h * cellH / 2f)
            if (onScreen(c)) {
                drawLine(ACCENT, c - Offset(24f, 0f), c - Offset(8f, 0f), 4f)
                drawLine(ACCENT, c + Offset(8f, 0f), c + Offset(24f, 0f), 4f)
                drawLine(ACCENT, c - Offset(0f, 24f), c - Offset(0f, 8f), 4f)
                drawLine(ACCENT, c + Offset(0f, 8f), c + Offset(0f, 24f), 4f)
                label(c, ACCENT, v)
            }
        }
        vm.spot?.let { (sx, sy) ->
            val c = Offset(left + (sx + 0.5f) * cellW, top + (sy + 0.5f) * cellH)
            drawLine(Color.White, c - Offset(18f, 0f), c + Offset(18f, 0f), 3f)
            drawLine(Color.White, c - Offset(0f, 18f), c + Offset(0f, 18f), 3f)
            if (!fr.videoOnly && onScreen(c)) vm.roiCelsius(rd)?.let { label(c, Color.White, it) }
        }
        vm.roiBox?.let { b ->
            val tl = Offset(left + b.left * cellW, top + b.top * cellH)
            val sz = Size(b.width() * cellW, b.height() * cellH)
            drawRect(Color.Black, tl, sz, style = Stroke(6f))
            drawRect(Color.White, tl, sz, style = Stroke(3f))
            // the mean, above the box's top-right corner
            val at = Offset(tl.x + sz.width - 24f, tl.y)
            if (!fr.videoOnly && onScreen(at)) vm.roiCelsius(rd)?.let { label(at, Color.White, it) }
        }
        // AF regions the HAL reports — dashed cyan, compare with the requested window
        fr.afHalBoxes?.forEach { b ->
            drawRect(HAL_AF, Offset(g.x(b.left), g.y(b.top)),
                     Size(g.x(b.right) - g.x(b.left), g.y(b.bottom) - g.y(b.top)),
                     style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
        }
        // visible-camera AF window: what the Auto object distance is measured on
        fr.afBox?.let { b ->
            val l = g.x(b.left); val t = g.y(b.top)
            val rr = g.x(b.right); val bb = g.y(b.bottom)
            val c = Offset((l + rr) / 2f, (t + bb) / 2f)
            if (vm.afCentreRegion) {
                drawRect(WARN.copy(alpha = 0.7f), Offset(l, t), Size(rr - l, bb - t),
                         style = Stroke(2f))
            }
            // gapped crosshair — the centre pixel stays readable
            drawLine(WARN, c - Offset(20f, 0f), c - Offset(6f, 0f), 3f)
            drawLine(WARN, c + Offset(6f, 0f), c + Offset(20f, 0f), 3f)
            drawLine(WARN, c - Offset(0f, 20f), c - Offset(0f, 6f), 3f)
            drawLine(WARN, c + Offset(0f, 6f), c + Offset(0f, 20f), 3f)
        }
    }
}

/**
 * Thin two-thumb range bar over the module's full measurement span. Either thumb can be
 * grabbed anywhere on the bar (the nearer one wins), which M3's RangeSlider made fiddly,
 * and it is far thinner than the M3 control so the row stays short.
 */
@Composable
private fun RangeBar(
    lo: Float, hi: Float, domLo: Float, domHi: Float, enabled: Boolean,
    onChange: (Float, Float) -> Unit, modifier: Modifier,
) {
    val density = LocalDensity.current
    val padPx = with(density) { 10.dp.toPx() }
    val labelPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = with(density) { 10.sp.toPx() }
        }
    }
    var barW by remember { mutableFloatStateOf(1f) }
    var active by remember { mutableIntStateOf(0) }   // 1 = low thumb, 2 = high thumb
    val span = (domHi - domLo).coerceAtLeast(0.1f)

    fun xOf(v: Float) = padPx + (v.coerceIn(domLo, domHi) - domLo) / span * (barW - 2 * padPx)
    fun valueAt(x: Float) =
        (domLo + (x - padPx) / (barW - 2 * padPx) * span).coerceIn(domLo, domHi)

    val gesture = if (!enabled) Modifier else Modifier.pointerInput(domLo, domHi) {
        detectDragGestures(
            onDragStart = { p ->
                active = if (kotlin.math.abs(p.x - xOf(lo)) <= kotlin.math.abs(p.x - xOf(hi))) 1 else 2
            },
            onDragEnd = { active = 0 },
        ) { change, _ ->
            change.consume()
            val v = valueAt(change.position.x)
            if (active == 1) onChange(v.coerceAtMost(hi - 0.5f), hi)
            else onChange(lo, v.coerceAtLeast(lo + 0.5f))
        }
    }

    Canvas(modifier.then(gesture)) {
        barW = size.width
        val cy = size.height / 2f
        val trackH = with(density) { 3.dp.toPx() }
        val r = with(density) { 7.dp.toPx() }
        val xLo = xOf(lo); val xHi = xOf(hi)
        val a = if (enabled) 1f else 0.55f

        drawLine(Color(0xFF30363D), Offset(padPx, cy), Offset(size.width - padPx, cy),
                 trackH, cap = StrokeCap.Round)
        drawLine(ACCENT.copy(alpha = a), Offset(xLo, cy), Offset(xHi, cy),
                 trackH, cap = StrokeCap.Round)
        drawCircle(COLD.copy(alpha = a), r, Offset(xLo, cy))
        drawCircle(HOT.copy(alpha = a), r, Offset(xHi, cy))

        drawIntoCanvas { c ->
            // The two moving labels sit on opposite sides of the track — above for the
            // high thumb, below for the low one — so they cannot overlap however close
            // the thumbs get. The fixed span ends share the bottom line, and the low
            // label is clamped to stay clear of them.
            val ty = cy - r - with(density) { 5.dp.toPx() }
            val by = cy + r + with(density) { 13.dp.toPx() }

            labelPaint.color = DIM.toArgb()
            val domLoTxt = "%.0f°C".format(domLo)
            val domHiTxt = "%.0f°C".format(domHi)
            val domLoW = labelPaint.measureText(domLoTxt)
            val domHiW = labelPaint.measureText(domHiTxt)
            c.nativeCanvas.drawText(domLoTxt, 0f, by, labelPaint)
            c.nativeCanvas.drawText(domHiTxt, size.width - domHiW, by, labelPaint)

            val gap = with(density) { 6.dp.toPx() }
            labelPaint.color = HOT.copy(alpha = a).toArgb()
            val hiTxt = "%.1f".format(hi)
            val hiW = labelPaint.measureText(hiTxt)
            c.nativeCanvas.drawText(hiTxt, (xHi - hiW / 2f).clampTo(0f, size.width - hiW),
                                    ty, labelPaint)

            labelPaint.color = COLD.copy(alpha = a).toArgb()
            val loTxt = "%.1f".format(lo)
            val loW = labelPaint.measureText(loTxt)
            c.nativeCanvas.drawText(loTxt,
                (xLo - loW / 2f).clampTo(domLoW + gap, size.width - domHiW - gap - loW),
                by, labelPaint)
        }
    }
}

/** coerceIn that survives an empty range: a bar squeezed narrower than what is drawn on it
 *  (the image shrinks to almost nothing while the keyboard is up) pins to [lo] instead of
 *  throwing in the draw pass. */
private fun Float.clampTo(lo: Float, hi: Float) = if (hi < lo) lo else coerceIn(lo, hi)

@Composable
internal fun ColorBar(palette: String, gamma: Float, lo: Float, hi: Float, modifier: Modifier,
                      onGamma: ((Float) -> Unit)? = null,
                      auto: Boolean = false, onAuto: (() -> Unit)? = null) {
    val lut = remember(palette, gamma) {
        android.graphics.Bitmap.createBitmap(Palettes.lut(palette, gamma), 256, 1,
            android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    // With [onGamma] the bar is also the contrast control: its knob marks where the
    // palette's middle colour sits (x = 0.5^γ); drag it along the bar, double-tap = γ 1.
    val setGamma by rememberUpdatedState(onGamma)
    val barMod = if (onGamma == null) Modifier else Modifier
        .pointerInput(Unit) {
            detectDragGestures { change, _ ->
                change.consume()
                val x = (change.position.x / size.width).coerceIn(BAR_X_MIN, BAR_X_MAX)
                setGamma?.invoke((ln(x) / ln(0.5f) * 100f).roundToInt() / 100f)
            }
        }
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { setGamma?.invoke(1f) }) }
    // [onAuto]: an AUTO γ switch right after the bar's end
    Row(modifier, verticalAlignment = Alignment.Top) {
    Column(Modifier.weight(1f)) {
        // with a knob the canvas is taller than the bar: the handle sticks out above and
        // below it (a thin line on the bar was easy to miss), and is easier to grab
        val pad = if (onGamma != null) 6.dp else 0.dp
        Canvas(Modifier.fillMaxWidth().height(14.dp + pad * 2).then(barMod)) {
            val py = pad.toPx()
            drawImage(lut, srcOffset = IntOffset.Zero, srcSize = IntSize(256, 1),
                      dstOffset = IntOffset(0, py.roundToInt()),
                      dstSize = IntSize(size.width.roundToInt(), (size.height - 2 * py).roundToInt()),
                      filterQuality = FilterQuality.Low)
            if (onGamma != null) {
                val kw = 12.dp.toPx()
                val kx = (size.width * Math.pow(0.5, gamma.toDouble()).toFloat())
                    .clampTo(kw / 2, size.width - kw / 2)
                val cr = androidx.compose.ui.geometry.CornerRadius(kw / 2)
                drawRoundRect(Color.Black, Offset(kx - kw / 2 - 2f, 0f),
                              Size(kw + 4f, size.height), cr)
                drawRoundRect(Color.White, Offset(kx - kw / 2, 2f), Size(kw, size.height - 4f), cr)
                // grip: two short dark lines
                for (dx in listOf(-2.5f, 2.5f)) {
                    val gx = kx + dx * density
                    drawLine(Color(0xFF555555), Offset(gx, size.height / 2 - 4.dp.toPx()),
                             Offset(gx, size.height / 2 + 4.dp.toPx()), strokeWidth = 1.5f * density)
                }
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Text("%.1f°C".format(lo), color = Color(0xFFC9D1D9), fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text("%.1f".format((lo + hi) / 2f) +
                     (if (onGamma != null) "  γ%.2f".format(gamma) else ""),
                 color = Color(0xFFC9D1D9), fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text("%.1f°C".format(hi), color = Color(0xFFC9D1D9), fontSize = 12.sp)
        }
    }
    if (onAuto != null) {
        Spacer(Modifier.width(6.dp))
        Text("AUTO", color = if (auto) Color.Black else DIM, fontSize = 11.sp,
             fontWeight = FontWeight.Bold,
             modifier = Modifier.padding(top = 3.dp)
                 .background(if (auto) ACCENT else Color(0xFF30363D), RoundedCornerShape(4.dp))
                 .clickable { onAuto() }
                 .padding(horizontal = 6.dp, vertical = 4.dp))
    }
    }
}

/** A readout that doubles as its marker's on/off switch — dimmed when the marker is off. */
@Composable
internal fun Readout(label: String, value: Float?, color: Color, on: Boolean,
                    onClick: () -> Unit) {
    val c = if (on) color else color.copy(alpha = 0.35f)
    Column(Modifier.clickable(onClick = onClick)) {
        Text(label, color = c, fontSize = 11.sp, maxLines = 1, softWrap = false)
        Text(value?.let { "%.1f°C".format(it) } ?: "--", color = c, fontSize = 20.sp,
             maxLines = 1, softWrap = false)
    }
}

@Composable
private fun DrawerControls(vm: ViewerViewModel, onAlign: () -> Unit, onWizard: () -> Unit,
                           onCloseDrawer: () -> Unit) {
    Column(
        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("LibreTherm", color = ACCENT, fontSize = 15.sp)

        // language names are written in their own language, so each is findable from any;
        // before Android 13 the app follows the system language (no per-app setting)
        if (vm.languageSelectable) Column {
            Text(stringResource(R.string.language), color = DIM, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("" to stringResource(R.string.lang_system), "en" to "English",
                       "zh-TW" to "繁體中文", "zh-CN" to "简体中文").forEach { (tag, label) ->
                    Chip(label, vm.appLanguage == tag, Modifier.weight(1f)) { vm.setLanguage(tag) }
                }
            }
        }

        // Thermal SR models: which upscaler and model size runs is the SR button's menu
        // (bottom right); getting and replacing the models stays here
        Column {
            Text(stringResource(R.string.upscaler_ncnn), color = DIM, fontSize = 11.sp)
            val tierNames = SrTier.entries.associateWith { stringResource(srTierLabel(it)) }
            if (!vm.ncnnModelInstalled()) {
                Text(stringResource(R.string.sr_needs_model, vm.ncnnModelDir()),
                     color = DIM, fontSize = 9.sp)
            }
            // a model for this frame size on the `sr-models` release (another camera's
            // sensor, or a newer download): offered here, fetched only on a tap
            val frameSize = vm.lastFrame?.let { it.w to it.h }
            LaunchedEffect(frameSize, vm.srImported) { vm.checkSrRemote() }
            val dl = vm.srDownload
            val pkg = vm.srRemote
            if (dl != null) {
                val (done, total) = dl
                LinearProgressIndicator(
                    progress = { if (total > 0) done.toFloat() / total else 0f },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sr_downloading, mb(done), mb(total)),
                         color = DIM, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { vm.cancelSrDownload() }) {
                        Text(stringResource(R.string.cancel), fontSize = 12.sp)
                    }
                }
            } else if (pkg != null) {
                OutlinedButton(onClick = { vm.downloadSrModel() },
                               modifier = Modifier.fillMaxWidth(),
                               contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.download_sr_model,
                                        frameSize?.let { "${it.first}×${it.second}" }
                                            ?: pkg.sizes.first(), mb(pkg.bytes)),
                         fontSize = 12.sp)
                }
            }
            // a model package = the zip of thermal_<w>x<h>_fp16.param/.bin from sr_train's
            // Colab export; it overrides the built-in model until removed
            val importModel = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()
            ) { uri -> uri?.let { vm.importSrModel(it) } }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { importModel.launch(arrayOf("*/*")) },
                               modifier = Modifier.weight(1f),
                               contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.load_sr_model), fontSize = 12.sp)
                }
                if (vm.srImported.isNotEmpty()) {
                    OutlinedButton(onClick = { vm.removeSrModel() },
                                   contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(stringResource(R.string.use_builtin), fontSize = 12.sp)
                    }
                }
            }
            Text(if (vm.srImported.isEmpty()) stringResource(R.string.sr_model_builtin)
                 else stringResource(R.string.sr_model_imported, vm.srImported.entries.joinToString("; ") {
                     (t, sizes) -> tierNames.getValue(t) + " " + sizes.joinToString() }),
                 color = DIM, fontSize = 9.sp)
        }

        Column {
            Text(stringResource(R.string.rotate), color = DIM, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(0, 90, 180, 270).forEach { deg ->
                    Chip("$deg°", vm.rotation == deg, Modifier.weight(1f)) { vm.rotation = deg }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.mirror, onCheckedChange = { vm.mirror = it })
            Text(stringResource(R.string.mirror), color = FG)
        }

        // how often the MIN / MAX / CTR / ROI numbers change: typed in Hz, 0.1 … 10
        Column {
            Text(stringResource(R.string.readout_rate), color = DIM, fontSize = 11.sp)
            fun shown() = "%.2f".format(java.util.Locale.ROOT, 1000f / vm.readoutMs.coerceAtLeast(1))
                .trimEnd('0').trimEnd('.')
            var hzText by remember { mutableStateOf(shown()) }
            val hz = hzText.trim().replace(',', '.').toFloatOrNull()?.takeIf { it in 0.1f..10f }
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            // OK button as well as the IME's Done: some keyboards (friend's phone) show no Done
            // on a number pad and Back leaves them up. A bad number falls back to the current rate.
            val commit = {
                hz?.let { vm.readoutMs = (1000f / it).roundToInt() }
                hzText = shown()
                focus.clearFocus()
                keyboard?.hide()
            }
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextField(value = hzText, singleLine = true, isError = hz == null,
                          onValueChange = { t ->
                              hzText = t
                              t.trim().replace(',', '.').toFloatOrNull()?.takeIf { it in 0.1f..10f }
                                  ?.let { vm.readoutMs = (1000f / it).roundToInt() }
                          },
                          suffix = { Text("Hz") },
                          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal,
                                                            imeAction = ImeAction.Done),
                          keyboardActions = KeyboardActions(onDone = { commit() }),
                          modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { commit() },
                               contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text(stringResource(R.string.confirm), fontSize = 12.sp)
                }
            }
            Text(stringResource(R.string.readout_rate_hint), color = if (hz == null) HOT else DIM,
                 fontSize = 9.sp)
        }
        if (vm.canFocus) Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(vm.autoFocus, onCheckedChange = { vm.autoFocus = it })
                Text(stringResource(R.string.auto_focus), color = FG)
            }

        }

        HorizontalDivider(color = Color(0xFF30363D))

        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.emissivity), color = FG, modifier = Modifier.weight(1f))
                Text("%.2f".format(vm.emissivity), color = ACCENT, fontSize = 13.sp)
            }
            Slider(vm.emissivity,
                   onValueChange = { vm.emissivity = (it * 100).roundToInt() / 100f },
                   valueRange = 0.10f..1f)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("1.00" to 1f, stringResource(R.string.emis_skin) to 0.98f,
                       stringResource(R.string.emis_matte) to 0.95f,
                       stringResource(R.string.emis_wood) to 0.90f).forEach { (label, e) ->
                    Chip(label, kotlin.math.abs(vm.emissivity - e) < 0.005f,
                         Modifier.weight(1f)) { vm.emissivity = e }
                }
            }
            Text(stringResource(R.string.emis_metal_hint),
                 color = DIM, fontSize = 9.sp)
        }

        HorizontalDivider(color = Color(0xFF30363D))

        val locationPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { granted ->
            vm.geotag = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true
            if (!vm.geotag) vm.notice = vm.str(R.string.geotag_needs_permission)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.geotag, onCheckedChange = { on ->
                if (on && !vm.hasLocationPermission()) {
                    locationPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                                                      Manifest.permission.ACCESS_COARSE_LOCATION))
                } else {
                    vm.geotag = on
                }
            })
            Column {
                Text(stringResource(R.string.geotag), color = FG)
                if (vm.geotag) {
                    Text(vm.location?.let { stringResource(R.string.location_fix, it.accuracy) }
                             ?: stringResource(R.string.waiting_location),
                         color = DIM, fontSize = 10.sp)
                }
            }
        }

        HorizontalDivider(color = Color(0xFF30363D))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.saveThermalData, onCheckedChange = { vm.saveThermalData = it })
            Column {
                Text(stringResource(R.string.save_thermal), color = FG)
                Text(stringResource(R.string.save_thermal_hint,
                                    vm.lastFrame?.let { it.w * it.h * 2 / 1024f } ?: 38f),
                     color = DIM, fontSize = 10.sp)
            }
        }
        val openCapture = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri -> uri?.let { vm.openPlayback(it) } }
        OutlinedButton(onClick = { openCapture.launch(arrayOf("*/*")); onCloseDrawer() },
                       modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.open_capture))
        }

        HorizontalDivider(color = Color(0xFF30363D))

        val cameraPermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            vm.fusionOn = granted
            if (!granted) vm.notice = vm.str(R.string.fusion_needs_camera)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.fusionOn, onCheckedChange = { on ->
                if (on && !vm.hasCameraPermission()) {
                    cameraPermission.launch(Manifest.permission.CAMERA)
                } else {
                    vm.fusionOn = on
                }
            })
            Text(stringResource(R.string.fusion), color = FG)
        }
        if (vm.fusionOn) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(stringResource(R.string.fusion_edges) to Fusion.Mode.EDGES,
                       stringResource(R.string.fusion_blend) to Fusion.Mode.BLEND,
                       stringResource(R.string.fusion_wide) to Fusion.Mode.SEARCH).forEach { (label, m) ->
                    Chip(label, vm.fusionMode == m, Modifier.weight(1f)) { vm.fusionMode = m }
                }
            }
            if (vm.fusionMode == Fusion.Mode.SEARCH) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(vm.wideAi, onCheckedChange = { vm.wideAi = it; if (it) vm.wideAiAlign = false })
                    Column {
                        Text(stringResource(R.string.wide_ai), color = FG, fontSize = 13.sp)
                        Text(stringResource(R.string.wide_ai_hint), color = DIM, fontSize = 10.sp)
                    }
                }
                // AI 對齊 + SR (alignment net, approach A) — mutually exclusive with AI 上色
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(vm.wideAiAlign && !vm.wideAi,
                             onCheckedChange = { vm.wideAiAlign = it; if (it) vm.wideAi = false })
                    Column {
                        Text(stringResource(R.string.wide_ai_align), color = FG, fontSize = 13.sp)
                        Text(stringResource(R.string.wide_ai_align_hint), color = DIM, fontSize = 10.sp)
                    }
                }
                if (vm.wideAi) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.wide_ai_lag), color = FG, fontSize = 13.sp,
                             modifier = Modifier.weight(1f))
                        Text("${vm.wideAiLagMs} ms", color = DIM, fontSize = 11.sp)
                    }
                    Slider(vm.wideAiLagMs.toFloat(),
                           onValueChange = { vm.wideAiLagMs = (it / 10f).roundToInt() * 10 },
                           valueRange = 0f..300f, steps = 29)
                    Text(stringResource(R.string.wide_ai_lag_hint), color = DIM, fontSize = 10.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(vm.wideAiGpu, onCheckedChange = { vm.wideAiGpu = it })
                        Column {
                            Text(stringResource(R.string.wide_ai_gpu), color = FG, fontSize = 13.sp)
                            Text(stringResource(R.string.wide_ai_gpu_hint), color = DIM, fontSize = 10.sp)
                        }
                    }
                }
                // C5: candidate lighter networks timed on this phone (PLAN_WIDE_COLORIZE.md)
                OutlinedButton(onClick = { vm.requestGuidedBench() }, modifier = Modifier.fillMaxWidth(),
                               contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.guided_bench), fontSize = 12.sp)
                }
                if (vm.guidedBenchText.isNotEmpty()) {
                    Text(vm.guidedBenchText, color = DIM, fontSize = 10.sp, lineHeight = 12.sp)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(when (vm.fusionMode) {
                         Fusion.Mode.EDGES -> R.string.edge_strength
                         Fusion.Mode.BLEND -> R.string.thermal_weight
                         Fusion.Mode.SEARCH -> R.string.thermal_opacity
                     }), color = FG, modifier = Modifier.weight(1f))
                Text("%.2f".format(vm.fusionStrength), color = DIM, fontSize = 11.sp)
            }
            Slider(vm.fusionStrength, onValueChange = { vm.fusionStrength = it })
            Text(stringResource(R.string.visible_rotation), color = DIM, fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(0, 90, 180, 270).forEach { deg ->
                    Chip("$deg°", vm.fusionRotation == deg, Modifier.weight(1f)) {
                        vm.fusionRotation = deg
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(vm.fusionCrosshair, onCheckedChange = { vm.fusionCrosshair = it })
                Column {
                    Text(stringResource(R.string.show_crosshair), color = FG, fontSize = 13.sp)
                    Text(stringResource(R.string.crosshair_hint),
                         color = DIM, fontSize = 10.sp)
                }
            }

            FocusLine(vm)

            // B1 data collection for image-based triangulation (PLAN_TRIANGULATION.md)
            OutlinedButton(onClick = { vm.requestFusionDump() }, modifier = Modifier.fillMaxWidth(),
                           contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(stringResource(R.string.fusion_dump, vm.fusionDumpCount), fontSize = 12.sp)
            }
            // send the dumps without adb: one zip to the share sheet; then clear them
            val dumpCtx = LocalContext.current
            val dumpScope = rememberCoroutineScope()
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = {
                    dumpScope.launch {
                        val zip = try {
                            vm.zipFusionDumps()
                        } catch (e: java.io.IOException) {
                            vm.notice = dumpCtx.getString(R.string.n_fusion_dumps_failed, e.message ?: "")
                            return@launch
                        }
                        if (zip == null) {
                            vm.notice = dumpCtx.getString(R.string.n_fusion_dumps_none)
                            return@launch
                        }
                        val uri = androidx.core.content.FileProvider.getUriForFile(
                            dumpCtx, dumpCtx.packageName + ".files", zip)
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("application/zip")
                            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        dumpCtx.startActivity(android.content.Intent.createChooser(send, zip.name))
                    }
                }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.fusion_dumps_share), fontSize = 12.sp)
                }
                OutlinedButton(onClick = { vm.clearFusionDumps() }, modifier = Modifier.weight(1f),
                               contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(stringResource(R.string.fusion_dumps_clear), fontSize = 12.sp)
                }
            }

            Text(stringResource(R.string.object_distance), color = DIM, fontSize = 11.sp)
            val distSrc = vm.fusionDistanceSource
            val effSrc = vm.effectiveDistanceSource()
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Chip(stringResource(R.string.dist_auto), distSrc == FusionCalibration.DistanceSource.AUTO,
                     Modifier.weight(1f)) {
                    vm.fusionDistanceSource = FusionCalibration.DistanceSource.AUTO
                }
                Chip(stringResource(R.string.dist_manual), distSrc == FusionCalibration.DistanceSource.MANUAL,
                     Modifier.weight(1f)) {
                    vm.fusionDistanceSource = FusionCalibration.DistanceSource.MANUAL
                }
                Chip("∞", distSrc == FusionCalibration.DistanceSource.INFINITY,
                     Modifier.weight(1f)) {
                    vm.fusionDistanceSource = FusionCalibration.DistanceSource.INFINITY
                }
            }
            if (distSrc == FusionCalibration.DistanceSource.AUTO) {
                val learned = vm.focusMap
                when {
                    effSrc == FusionCalibration.DistanceSource.MANUAL ->
                        Text(stringResource(R.string.auto_unavailable),
                             color = Color(0xFFD6A93D), fontSize = 10.sp)
                    vm.focusTrusted() -> {}
                    learned.usable ->
                        Text(stringResource(R.string.auto_learned, learned.points),
                             color = DIM, fontSize = 10.sp)
                    else ->
                        Text(stringResource(R.string.focus_uncalibrated, learned.points),
                             color = DIM, fontSize = 10.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(vm.fusionCalibPrompt, onCheckedChange = { vm.fusionCalibPrompt = it })
                    Column {
                        Text(stringResource(R.string.offer_align), color = FG, fontSize = 12.sp)
                        Text(stringResource(R.string.offer_align_hint, FusionCalibration.RANGE_TOL_M),
                             color = DIM, fontSize = 10.sp)
                    }
                }
            }
            if (effSrc == FusionCalibration.DistanceSource.MANUAL) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.distance), color = FG, modifier = Modifier.weight(1f))
                    Text(vm.distanceText(vm.fusionManualInvZ), color = ACCENT, fontSize = 12.sp)
                }
                // linear in 1/Z: equal thumb travel = equal parallax change
                Slider(value = vm.fusionManualInvZ,
                       onValueChange = {
                           vm.fusionManualInvZ = it.coerceIn(0f, FusionCalibration.MAX_INVZ)
                       },
                       valueRange = 0f..FusionCalibration.MAX_INVZ)
                InvZStopLabels()
            }

            Button(onClick = onWizard, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.wizard_button))
            }
            OutlinedButton(onClick = onAlign, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.align_live))
            }
            Text(stringResource(R.string.zoom_offset, vm.fusionZoom, vm.fusionDx, vm.fusionDy),
                 color = DIM, fontSize = 10.sp)
            CalibrationSection(vm)
        }

        HorizontalDivider(color = Color(0xFF30363D))

        // auto range floor: what it is and which way to turn it, right under the slider
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.min_span), color = FG, modifier = Modifier.weight(1f))
            Text("%.1f °C".format(vm.minSpan), color = DIM, fontSize = 11.sp)
        }
        Slider(vm.minSpan, onValueChange = { vm.minSpan = (it * 10f).roundToInt() / 10f },
               valueRange = 0.2f..3f, steps = 27)
        Text(stringResource(R.string.min_span_hint), color = DIM, fontSize = 10.sp)


        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.temporalDenoise, onCheckedChange = { vm.temporalDenoise = it })
            Text(stringResource(R.string.temporal_denoise), color = FG, modifier = Modifier.weight(1f))
            Text("%.2f".format(vm.temporalStrength), color = DIM, fontSize = 11.sp)
        }
        if (vm.temporalDenoise) {
            Slider(vm.temporalStrength, onValueChange = { vm.temporalStrength = it },
                   valueRange = 0.5f..0.95f)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.spatialDenoise && !vm.thermalSrActive,
                     onCheckedChange = { vm.spatialDenoise = it },
                     enabled = !vm.thermalSrActive)
            Column {
                Text(stringResource(R.string.spatial_denoise), color = if (vm.thermalSrActive) DIM else FG)
                if (vm.thermalSrActive) {
                    Text(stringResource(R.string.spatial_off_sr),
                         color = DIM, fontSize = 10.sp)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.detailEnhance, onCheckedChange = { vm.detailEnhance = it })
            Column {
                Text(stringResource(R.string.detail_enhance), color = FG)
                Text(stringResource(R.string.detail_enhance_hint), color = DIM, fontSize = 10.sp)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.frameInterp, onCheckedChange = { vm.frameInterp = it })
            Column {
                Text(stringResource(R.string.frame_interp), color = FG)
                Text(stringResource(R.string.frame_interp_hint), color = DIM, fontSize = 10.sp)
            }
        }
        // the Tiny1C / 1B module's own temporal filter (trails in low gain)
        if (vm.cameraKind == "tiny1c" || vm.cameraKind == "tiny1b") {
            Text(stringResource(R.string.module_tnr), color = FG)
            Text(stringResource(R.string.module_tnr_hint), color = DIM, fontSize = 10.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(-1 to stringResource(R.string.cam_default),
                       0 to stringResource(R.string.cam_off),
                       1 to "1", 2 to "2", 3 to "3").forEach { (lv, label) ->
                    Chip(label, vm.moduleTnr == lv, Modifier.weight(1f)) { vm.pickModuleTnr(lv) }
                }
            }
            Text(stringResource(R.string.ffc_interval), color = FG)
            Text(stringResource(R.string.ffc_interval_hint), color = DIM, fontSize = 10.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(-1 to stringResource(R.string.cam_default), 30 to "30s", 60 to "60s",
                       120 to "2m", 300 to "5m", 0 to stringResource(R.string.cam_off)).forEach { (s, label) ->
                    Chip(label, vm.ffcInterval == s, Modifier.weight(1f)) { vm.pickFfcInterval(s) }
                }
            }
        }
        // flat field: the ring of a bigger / add-on lens, any camera
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(vm.flatFieldOn && vm.flatField != null, onCheckedChange = { vm.flatFieldOn = it },
                     enabled = vm.flatField != null)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.flat_field), color = FG)
                vm.flatField?.let {
                    Text(stringResource(R.string.flat_field_saved, "%.1f".format(it.spanC)),
                         color = ACCENT, fontSize = 10.sp)
                }
                Text(stringResource(R.string.flat_field_hint), color = DIM, fontSize = 10.sp)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(stringResource(if (vm.flatCapturing) R.string.flat_field_busy else R.string.flat_field_calibrate),
                 false, Modifier.weight(1f), enabled = vm.connected && !vm.flatCapturing) { vm.startFlatCapture() }
            Chip(stringResource(R.string.flat_field_clear), false, Modifier.weight(1f),
                 enabled = vm.flatField != null && !vm.flatCapturing) { vm.clearFlatField() }
        }

        HorizontalDivider(color = Color(0xFF30363D))

        // the smoke test drives the MAG SDK only
        if (vm.cameraKind == "mag160") {
            Text(stringResource(R.string.sdk_test_title), color = DIM, fontSize = 10.sp)
            Text(stringResource(R.string.sdk_test_interrupts), color = DIM, fontSize = 9.sp)
            Button(onClick = { vm.runSdkSmokeTest() }, enabled = !vm.sdkBusy,
                   colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2B3D2B),
                                                        contentColor = Color.White),
                   modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (vm.sdkBusy) R.string.running else R.string.run_sdk_test))
            }
        }
        // the HIK 4117 diagnostic build's experiment (PLAN_HIK4117.md)
        if (vm.cameraKind == "hik4117") {
            Text(stringResource(R.string.hik_test_title), color = DIM, fontSize = 10.sp)
            Text(stringResource(R.string.hik_test_hint), color = DIM, fontSize = 9.sp)
            Button(onClick = { vm.runHik4117Test() }, enabled = vm.connected && !vm.sdkBusy,
                   colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2B3D2B),
                                                        contentColor = Color.White),
                   modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (vm.sdkBusy) R.string.running else R.string.run_hik_test))
            }
        }
        vm.sdkLog?.let { logText ->
            Text(logText, color = Color(0xFF9DD69D), fontSize = 9.sp,
                 fontFamily = FontFamily.Monospace,
                 modifier = Modifier
                     .fillMaxWidth()
                     .heightIn(max = 220.dp)
                     .verticalScroll(rememberScrollState()))
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            val copied = stringResource(R.string.n_report_copied)
            OutlinedButton(onClick = {
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(vm.reportText()))
                vm.notice = copied
            }) { Text(stringResource(R.string.copy_report), fontSize = 12.sp) }
        }

        HorizontalDivider(color = Color(0xFF30363D))

        Button(onClick = { vm.disconnect() }, enabled = vm.connected,
               colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5A2E2E),
                                                    contentColor = Color.White),
               modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.disconnect)) }

        Text(stringResource(R.string.help_live),
             color = DIM, fontSize = 10.sp)
    }
}

/**
 * The out-of-range offer: a line and an Align button, not a panel that takes the screen
 * over by itself — a passing focus change must not interrupt what you are looking at.
 */
@Composable
private fun CalibPromptBar(vm: ViewerViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.calib_outside, vm.fusionDistanceLabel),
             color = WARN, fontSize = 11.sp, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { vm.startPromptedAlign() },
                       contentPadding = PaddingValues(horizontal = 12.dp)) {
            Text(stringResource(R.string.align), fontSize = 12.sp)
        }
        TextButton(onClick = { vm.dismissCalibPrompt() },
                   contentPadding = PaddingValues(horizontal = 6.dp)) { Text("✕") }
    }
}

/** Live registration sliders under the image — the drawer would cover what you align. */
@Composable
private fun AlignPanel(vm: ViewerViewModel) {
    var saveDlg by remember { mutableStateOf(false) }
    Column {
        if (vm.calibPromptActive) {
            Text(stringResource(R.string.calib_outside_align, vm.fusionDistanceLabel),
                 color = Color(0xFFD6A93D), fontSize = 11.sp)
        }
        AlignSlider("ZOOM", vm.fusionZoom, 1f..3f, "×%.2f") { vm.fusionZoom = it }
        AlignSlider("X", vm.fusionDx, -0.3f..0.3f, "%+.3f") { vm.fusionDx = it }
        AlignSlider("Y", vm.fusionDy, -0.3f..0.3f, "%+.3f") { vm.fusionDy = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.fusionZoom = 1.6f; vm.fusionDx = 0f; vm.fusionDy = 0f },
                           modifier = Modifier.weight(1f)) { Text(stringResource(R.string.reset)) }
            OutlinedButton(onClick = { saveDlg = true }, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.save_ellipsis))
            }
            Button(onClick = { vm.endAligning() },
                   modifier = Modifier.weight(1f)) { Text(stringResource(R.string.done)) }
        }
    }
    if (saveDlg) SaveSampleDialog(vm, onClose = { saveDlg = false })
}

/** Metres (or "∞") → invZ; null = invalid. */
private fun parseDistance(s: String): Float? = when (s.trim().lowercase()) {
    "∞", "inf", "infinity" -> 0f
    else -> s.trim().toFloatOrNull()?.takeIf { it > 0f }?.let { 1f / it }
}

/** Metres as typed into a distance field: "3", "0.5", "∞". */
private fun distanceField(m: Float): String =
    if (m.isInfinite()) "∞" else if (m == m.toInt().toFloat()) "${m.toInt()}" else "$m"

/**
 * Guided calibration (PLAN_CALIBRATION.md): intro, one page per distance — measured
 * distance first, so X/Y can be pre-set and only nudged — then a summary that checks
 * every point against the fitted line. Replaces the align panel while it runs.
 */
@Composable
private fun WizardPanel(vm: ViewerViewModel) {
    val step = vm.wizardStep ?: return
    val n = vm.wizardSteps.size
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            step == 0 -> WizardIntro(vm)
            step <= n -> WizardCapture(vm, step, n)
            else -> WizardSummary(vm)
        }
    }
}

/** Intro: the simple run (lens spacing from a ruler, nothing else measured) by default,
 *  the measured four-distance run behind "Advanced". */
@Composable
private fun WizardIntro(vm: ViewerViewModel) {
    val simpleOk = vm.wizardSimpleAvailable()
    var adv by remember { mutableStateOf(!simpleOk) }
    var cm by remember { mutableStateOf(vm.fusionBaselineCm.takeIf { it > 0f }
        ?.let { "%.1f".format(java.util.Locale.ROOT, it) } ?: "") }
    val spacing = cm.trim().replace(',', '.').toFloatOrNull()?.takeIf { it in 1f..40f }
    Text(stringResource(R.string.wizard_title), color = FG, fontWeight = FontWeight.Bold)
    if (adv) {
        if (!simpleOk) Text(stringResource(R.string.wizard_no_optics), color = Color(0xFFD6A93D), fontSize = 11.sp)
        Text(stringResource(R.string.wizard_intro_adv), color = DIM, fontSize = 11.sp)
    } else {
        Text(stringResource(R.string.wizard_intro), color = DIM, fontSize = 11.sp)
        TextField(value = cm, onValueChange = { cm = it }, singleLine = true,
                  label = { Text(stringResource(R.string.wizard_spacing)) },
                  keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.wizardCancel() }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.cancel))
        }
        if (simpleOk) OutlinedButton(onClick = { adv = !adv }, modifier = Modifier.weight(1f)) {
            Text(stringResource(if (adv) R.string.wizard_simple else R.string.wizard_advanced))
        }
        Button(onClick = { if (!adv) vm.fusionBaselineCm = spacing!!; vm.wizardBegin(simple = !adv) },
               enabled = adv || spacing != null, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.wizard_start))
        }
    }
}

@Composable
private fun WizardCapture(vm: ViewerViewModel, step: Int, n: Int) {
    val suggest = vm.wizardSteps[step - 1]
    // simple run, past the far step: the distance comes from the alignment itself
    val computed = vm.wizardSimple && step > 1
    var text by remember(step) { mutableStateOf(distanceField(suggest)) }
    var dlg by remember(step) { mutableStateOf(!computed) }     // measure first, then align
    val invZ = if (computed) vm.wizardComputedInvZ() else parseDistance(text)
    Text(stringResource(R.string.wizard_step, step, n), color = FG, fontWeight = FontWeight.Bold)
    Text(when {
             computed -> stringResource(R.string.wizard_simple_near_hint, distanceField(suggest) + " m")
             step == 1 -> stringResource(R.string.wizard_far_hint)
             else -> stringResource(R.string.wizard_near_hint, distanceField(suggest) + " m")
         }, color = DIM, fontSize = 11.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(if (computed) R.string.wizard_computed else R.string.wizard_distance,
                            invZ?.let { vm.distanceText(it) } ?: "?"),
             color = ACCENT, fontSize = 12.sp)
        if (!computed) TextButton(onClick = { dlg = true }) { Text(stringResource(R.string.wizard_edit), fontSize = 12.sp) }
        vm.suggestedInvZ()?.let {
            Text(stringResource(R.string.wizard_lens_estimate, vm.distanceText(it)), color = DIM, fontSize = 10.sp)
        }
    }
    // ZOOM is the lenses' FOV ratio: estimated, fine-tuned once at the far step, then kept
    if (step == 1) AlignSlider("ZOOM", vm.fusionZoom, 1f..3f, "×%.2f") { vm.fusionZoom = it }
    AlignSlider("X", vm.fusionDx, -0.3f..0.3f, "%+.3f") { vm.fusionDx = it }
    AlignSlider("Y", vm.fusionDy, -0.3f..0.3f, "%+.3f") { vm.fusionDy = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.wizardCancel() }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.cancel))
        }
        if (step > 1) OutlinedButton(onClick = { vm.wizardSkip() }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.wizard_skip))
        }
        Button(onClick = { invZ?.let { vm.wizardSave(it) } }, enabled = invZ != null,
               modifier = Modifier.weight(1f)) { Text(stringResource(R.string.wizard_save)) }
    }
    if (dlg) WizardDistanceDialog(text, if (step == 1) listOf("3", "5", "∞") else listOf(distanceField(suggest)),
        onOk = { t -> text = t; dlg = false; parseDistance(t)?.let { vm.wizardSeed(it) } },
        onDismiss = { dlg = false })
}

@Composable
private fun WizardDistanceDialog(initial: String, chips: List<String>, onOk: (String) -> Unit,
                                 onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wizard_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.wizard_dist_prompt), color = DIM, fontSize = 12.sp)
                TextField(value = text, onValueChange = { text = it; error = false }, singleLine = true,
                          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    chips.forEach { v -> Chip(v, text.trim() == v, Modifier.weight(1f)) { text = v; error = false } }
                }
                if (error) Text(stringResource(R.string.enter_metres), color = HOT, fontSize = 11.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = { if (parseDistance(text) == null) error = true else onOk(text.trim()) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun WizardSummary(vm: ViewerViewModel) {
    val taken = vm.wizardTaken.entries.sortedBy { it.key }
    val fit = FusionCalibration.fit(taken.map { it.value })
    val tw = vm.lastFrame?.w ?: 160
    val th = vm.lastFrame?.h ?: 120
    var anyOff = false
    Text(stringResource(R.string.wizard_summary), color = FG, fontWeight = FontWeight.Bold)
    taken.forEach { (step, s) ->
        val r = if (fit.lineFit) fit.residualPx(s, tw, th) else null
        val off = r != null && r > ViewerViewModel.WIZARD_MAX_RESIDUAL_PX
        if (off) anyOff = true
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((r?.let { stringResource(R.string.wizard_point, vm.distanceText(s.invZ), it) }
                    ?: vm.distanceText(s.invZ)) +
                 (if (s.focusD == null) " " + stringResource(R.string.wizard_focus_unused) else ""),
                 color = if (off) Color(0xFFD6A93D) else FG, fontSize = 11.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.wizardRedo(step) }) { Text(stringResource(R.string.wizard_redo), fontSize = 12.sp) }
        }
    }
    val enough = taken.map { it.value.invZ }.distinct().size >= 2
    when {
        !enough -> Text(stringResource(R.string.wizard_need_two), color = Color(0xFFD6A93D), fontSize = 11.sp)
        anyOff -> Text(stringResource(R.string.wizard_redo_hint), color = Color(0xFFD6A93D), fontSize = 11.sp)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.wizardCancel() }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.cancel))
        }
        Button(onClick = { vm.wizardFinish() }, enabled = enough, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.wizard_finish))
        }
    }
}

/** Distance entry for saving the current alignment as a calibration sample. */
@Composable
private fun SaveSampleDialog(vm: ViewerViewModel, onClose: () -> Unit) {
    // pre-fill from the lens when it can tell the distance
    var text by remember {
        mutableStateOf(vm.suggestedInvZ()?.let { iz ->
            if (iz <= 1e-4f) "∞" else "%.2f".format(java.util.Locale.ROOT, 1f / iz)
        } ?: "3")
    }
    var error by remember { mutableStateOf(false) }
    val parse = ::parseDistance

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.save_align_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.save_align_prompt),
                     color = DIM, fontSize = 12.sp)
                vm.focusDiopters?.let { d ->
                    Text(stringResource(R.string.lens_focus_saved, d),
                         color = DIM, fontSize = 10.sp)
                }
                TextField(value = text, onValueChange = { text = it; error = false },
                          singleLine = true,
                          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                // a phone keyboard has no ∞ key — offer the usual calibration distances
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("1.5", "3", "5", "∞").forEach { v ->
                        Chip(v, text.trim() == v, Modifier.weight(1f)) { text = v; error = false }
                    }
                }
                if (error) Text(stringResource(R.string.enter_metres), color = HOT, fontSize = 11.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val invZ = parse(text)
                if (invZ == null) {
                    error = true
                } else {
                    vm.addCalibSample(invZ, vm.fusionZoom, vm.fusionDx, vm.fusionDy)
                    onClose()
                }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun AlignSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>,
                        fmt: String, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(36.dp)) {
        Text(label, color = DIM, fontSize = 11.sp, modifier = Modifier.width(40.dp))
        Slider(value, onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(fmt.format(value), color = FG, fontSize = 11.sp, modifier = Modifier.width(52.dp))
    }
}

/** String ids of the palettes' on-screen names (values/labels.xml); the pref keeps the
 *  internal name. */
/** Colour-bar knob range: x = 0.5^γ for γ 3 … ⅓. */
private const val BAR_X_MIN = 0.125f
private const val BAR_X_MAX = 0.7937f

private val PALETTE_LABELS = mapOf(
    "inferno" to R.string.palette_inferno, "ironbow" to R.string.palette_ironbow,
    "jet" to R.string.palette_jet, "gray" to R.string.palette_gray,
    "black_hot" to R.string.palette_black_hot,
    "hot" to R.string.palette_hot, "viridis" to R.string.palette_viridis,
    "rainbow" to R.string.palette_rainbow, "nipy_spectral" to R.string.palette_nipy_spectral,
)

/** The palette picker: the frame's temperatures in each palette (same range and γ as
 *  the picture), 3×3 over the image (a cell past the last palette closes it; so does the
 *  palette button). Native grid only — no
 *  upscaling, so it stays cheap enough to follow the live frame. */
@Composable
private fun PaletteGrid(fr: FrameResult, current: String, gamma: Float, modifier: Modifier,
                        onPick: (String?) -> Unit) {
    Column(modifier.background(Color(0xE60D1117)).padding(2.dp)) {
        for (row in 0 until 3) Row(Modifier.weight(1f).fillMaxWidth()) {
            for (col in 0 until 3) {
                val name = Palettes.NAMES.getOrNull(row * 3 + col)
                Box(Modifier.weight(1f).fillMaxHeight().padding(2.dp)
                        .then(if (name == current) Modifier.border(2.dp, ACCENT) else Modifier)
                        .clickable { onPick(name) },
                    contentAlignment = Alignment.Center) {
                    if (name != null) {
                        val img = remember(fr, name, gamma) { paletteThumb(fr, Palettes.lut(name, gamma)) }
                        Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                              filterQuality = FilterQuality.Low)
                        Text(paletteLabel(name), color = Color.White, fontSize = 11.sp,
                             modifier = Modifier.align(Alignment.BottomCenter)
                                 .background(Color(0x99000000)).padding(horizontal = 4.dp))
                    } else {
                        Text("✕", color = DIM, fontSize = 22.sp)
                    }
                }
            }
        }
    }
}

private fun paletteThumb(fr: FrameResult, lut: IntArray): ImageBitmap {
    val lo = fr.scaleLoC
    val k = 255f / (fr.scaleHiC - lo).coerceAtLeast(0.1f)
    val t = fr.temps
    val px = IntArray(fr.w * fr.h) { lut[((t[it] - lo) * k).toInt().coerceIn(0, 255)] }
    return android.graphics.Bitmap.createBitmap(px, fr.w, fr.h,
        android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** A small strip of the palette, for the dropdown (no temperature frame to preview). */
@Composable
private fun PaletteSwatch(name: String, gamma: Float) {
    val img = remember(name, gamma) {
        android.graphics.Bitmap.createBitmap(Palettes.lut(name, gamma), 256, 1,
            android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Image(img, null, Modifier.size(48.dp, 14.dp), contentScale = ContentScale.FillBounds,
          filterQuality = FilterQuality.Low)
}

@Composable
private fun paletteLabel(name: String): String =
    PALETTE_LABELS[name]?.let { stringResource(it) } ?: name

@Composable
private fun Chip(label: String, selected: Boolean, modifier: Modifier = Modifier,
                 enabled: Boolean = true, onClick: () -> Unit) {
    if (selected) {
        Button(onClick = onClick, modifier = modifier.height(36.dp), enabled = enabled,
               contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
            Text(label, fontSize = 11.sp)
        }
    } else {
        OutlinedButton(onClick = onClick, modifier = modifier.height(36.dp), enabled = enabled,
                       contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
            Text(label, fontSize = 11.sp, color = DIM)
        }
    }
}

private fun focusCalName(c: Int?): String = when (c) {
    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "CALIBRATED"
    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
    else -> "UNCALIBRATED"
}

/** CONTROL_AF_STATE in words; null = not reported. */
@Composable
private fun afStateName(state: Int?): String? = when (state) {
    null -> null
    CaptureResult.CONTROL_AF_STATE_INACTIVE -> stringResource(R.string.af_inactive)
    CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN,
    CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> stringResource(R.string.focusing)
    CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> stringResource(R.string.af_focused)
    CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED,
    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> stringResource(R.string.af_unfocused)
    else -> "AF $state"
}

/** One small diagnostics line: what the lens reports about its own focus distance. */
@Composable
private fun FocusLine(vm: ViewerViewModel) {
    val d = vm.focusDiopters
    val cal = focusCalName(vm.focusCalibration)
    val text = when {
        vm.focusCalibration == null && d == null -> stringResource(R.string.focus_not_reported)
        d == null || d < 0f -> stringResource(R.string.focus_cal_not_reported, cal)
        else -> stringResource(R.string.focus_reading, cal, d) +
                (vm.suggestedInvZ()?.let { " (" + vm.distanceText(it) + ")" } ?: "") +
                (afStateName(vm.afState)?.let { " · $it" } ?: "") +
                "\n" + stringResource(R.string.hal_af_region, when (val n = vm.halAfRegionCount) {
                    null -> stringResource(R.string.hal_af_not_reported)
                    0 -> stringResource(R.string.hal_af_whole_frame)
                    else -> stringResource(R.string.hal_af_boxes, n)
                }) +
                (vm.activePhysicalId?.let { " · " + stringResource(R.string.physical_lens, it, vm.lensSwitches) } ?: "")
    }
    Text(text, color = DIM, fontSize = 10.sp)
}

/**
 * Tick labels for the manual-distance slider, positioned by their 1/Z value so
 * the labels sit under the thumb stops (the slider itself is linear in 1/Z,
 * left edge = ∞, right edge = 1.5 m).
 */
@Composable
private fun InvZStopLabels() {
    val stops = FusionCalibration.DISTANCE_STOPS_M
        .map { (if (it.isInfinite()) 0f else 1f / it) to it }
        .sortedBy { it.first }
    val f = stops.map { it.first / FusionCalibration.MAX_INVZ }
    val mids = f.zipWithNext().map { (a, b) -> (a + b) / 2f }
    Row(Modifier.fillMaxWidth()) {
        f.indices.forEach { i ->
            val l = if (i == 0) 0f else mids[i - 1]
            val r = if (i == f.lastIndex) 1f else mids[i]
            val v = stops[i].second
            val label = if (v.isInfinite()) "∞"
                        else if (v == v.toInt().toFloat()) "${v.toInt()}" else "$v"
            Text(label, color = DIM, fontSize = 9.sp, textAlign = TextAlign.Center,
                 modifier = Modifier.weight((r - l).coerceAtLeast(0.01f)))
        }
    }
}

/** Saved distance samples, each with its fit residual in native thermal pixels. */
@Composable
private fun CalibrationSection(vm: ViewerViewModel) {
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri?.let { vm.exportCalibration(it) } }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.importCalibration(it) } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { exportLauncher.launch("fusion_calibration.json") },
                       enabled = vm.calibSamples.isNotEmpty(),
                       modifier = Modifier.weight(1f)) { Text(stringResource(R.string.export), fontSize = 12.sp) }
        OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json",
                                                                 "text/plain", "*/*")) },
                       modifier = Modifier.weight(1f)) { Text(stringResource(R.string.import_), fontSize = 12.sp) }
    }
    val samples = vm.calibSamples
    if (samples.isEmpty()) {
        Text(stringResource(R.string.calib_tip),
             color = DIM, fontSize = 10.sp)
        return
    }
    val fit = vm.calibFitState
    val tw = vm.lastFrame?.w ?: 160
    val th = vm.lastFrame?.h ?: 120
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.distance_fit), color = DIM, fontSize = 11.sp, modifier = Modifier.weight(1f))
        Text(LocalContext.current.resources.getQuantityString(
                 R.plurals.samples_zoom, samples.size, samples.size, fit.zoom),
             color = DIM, fontSize = 10.sp)
    }
    samples.forEachIndexed { i, s ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("%s · ×%.2f %+.3f %+.3f · Δ %.1f px".format(
                     vm.distanceText(s.invZ), s.zoom, s.dx, s.dy,
                     fit.residualPx(s, tw, th)),
                 color = FG, fontSize = 10.sp, maxLines = 1,
                 modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.deleteCalibSample(i) },
                       contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("✕", color = HOT, fontSize = 12.sp)
            }
        }
    }
    TextButton(onClick = { vm.clearCalibSamples() }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.clear_samples), color = HOT, fontSize = 11.sp)
    }
}

/** Bytes as "1.5" (MB, one decimal) for the model download labels. */
private fun mb(bytes: Long): String = "%.1f".format(bytes / 1048576f)
