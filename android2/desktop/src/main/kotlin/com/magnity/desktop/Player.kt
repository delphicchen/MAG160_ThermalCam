package com.magnity.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.magnity.viewer.pipeline.FlatField
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * The state behind the window: the open recording or the live camera, the frame shown, the
 * look. Frames are rendered on one background thread, the newest request wins; playback
 * follows the frames' own timestamps (× [speed]), skipping frames rather than falling behind.
 * A camera is read on its own thread ([startLive]); [startRecording] writes its frames to a
 * .mgt as they arrive, every one, whatever the display keeps up with.
 */
class Player(private val scope: CoroutineScope) {
    var file by mutableStateOf<MgtFile?>(null); private set
    /** Each frame's time from the start, ms. */
    var times = LongArray(0); private set
    var index by mutableIntStateOf(0)
    var playing by mutableStateOf(false)
    var speed by mutableFloatStateOf(1f)
    var loop by mutableStateOf(Settings.loop)
    var look by mutableStateOf(Settings.loadLook())
    var shown by mutableStateOf<Rendered?>(null); private set
    var image by mutableStateOf<ImageBitmap?>(null); private set
    var error by mutableStateOf<String?>(null)
    /** Pinned spot and the pointer, in sensor pixels. */
    var spot by mutableStateOf<Pair<Int, Int>?>(null)
    var hover by mutableStateOf<Pair<Int, Int>?>(null)
    /** What a click or a drag on the picture does; the boxes and the profile line drawn. */
    var tool by mutableStateOf(Tool.SPOT)
    val rois = mutableStateListOf<Roi>()
    var line by mutableStateOf<Line?>(null)
    /** The histogram / profile charts under the picture. */
    var charts by mutableStateOf(Settings.charts)
    /** The side panel: shown, its page (0 display, 1 measure, 2 quality, 3 settings); the
     *  picture kept in proportion or stretched to the window. */
    var panel by mutableStateOf(Settings.panel)
    var panelTab by mutableIntStateOf(Settings.panelTab)
    var keepAspect by mutableStateOf(Settings.keepAspect)
    /** A short note for the user (a file saved); [exportProgress] while a CSV is written. */
    var notice by mutableStateOf<String?>(null)
    var exportProgress by mutableStateOf<Float?>(null)
    /** Frame interpolation's state, for the panel. */
    var interpNote by mutableStateOf(""); private set
    /** Pictures put on screen per second (in-between ones counted): what the eye gets, against
     *  [liveFps], what the camera sends. */
    var displayFps by mutableFloatStateOf(0f); private set
    private val shownCount = java.util.concurrent.atomic.AtomicInteger()

    /** The camera shown, while one is; [file] is null then. */
    var live by mutableStateOf<LiveSource?>(null); private set
    var liveFps by mutableFloatStateOf(0f); private set
    var liveInfo by mutableStateOf(""); private set
    /** The recording being written, and its frames so far. */
    var recFile by mutableStateOf<File?>(null); private set
    var recFrames by mutableIntStateOf(0); private set
    /** Cameras found by the last [scanCameras], or why there are none. */
    var cameras by mutableStateOf<List<CameraChoice>>(emptyList()); private set
    var cameraNote by mutableStateOf<String?>(null); private set
    /** Thermal SR's Vulkan devices, probed once in the background; null until then. */
    var srGpus by mutableStateOf<List<ThermalSr.Gpu>?>(null); private set
    init { scope.launch { srGpus = withContext(Dispatchers.IO) { ThermalSr.gpus } } }

    private class LiveFrame(val src: LiveSource, val t: FloatArray, val n: Int, val tMs: Long)
    private val liveFrames = MutableStateFlow<LiveFrame?>(null)
    @Volatile private var liveThread: Thread? = null
    private val recLock = Any()
    private var writer: MgtWriter? = null
    /** The orientation the recording was started in: its frames are written turned so (the
     *  phone's .mgt holds the oriented grid), whatever the picture does meanwhile. */
    private var recRotation = 0
    private var recMirror = false
    /** Whose orientation [look] carries: "file", or "cam:<name>" (Settings.orientation). */
    private var orientKey = "file"

    private val renderer = Renderer()
    private val renderThread = Executors.newSingleThreadExecutor { Thread(it, "render").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    /** Frame interpolation on its own thread: the next frame renders (SR) while the last two
     *  are blended, so a slow SR no longer leaves no time for it. */
    private val interpThread = Executors.newSingleThreadExecutor { Thread(it, "interp").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    private val interp by lazy { Interp() }          // interp thread only
    /** Where [present] runs: off the UI thread, which can sit in the GPU's glFinish for up to a
     *  second (Skiko on XWayland, a window not on screen) — the pipeline, the recording's
     *  readouts and the pacing keep going; only the drawing waits. */
    private val presentThread = Executors.newSingleThreadExecutor { Thread(it, "present").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    /** A rendered frame for [present]; [motion]: part of a moving sequence (a camera, playback),
     *  not a still or a step — only those get in-between pictures. */
    private class Ready(val rd: Rendered, val img: ImageBitmap, val from: Any, val motion: Boolean)
    private val ready = MutableStateFlow<Ready?>(null)
    private var prevShown: Rendered? = null
    private var prevFrom: Any? = null
    private var realLater: Job? = null

    init {
        // both collectors run on the render thread itself, not the UI thread (see presentThread)
        scope.launch(renderThread) {
            var last = -2
            snapshotFlow { Triple(file, index, look) }.conflate().collect { (f, i, l) ->
                if (f == null) { shown = null; image = null; return@collect }
                val r = withContext(renderThread) {
                    runCatching { renderer.render(f, i, l).let { it to toImage(it.argb, it.pw, it.ph) } }
                }
                val (rd, img) = r.getOrElse { if (file === f) error = it.message ?: it.javaClass.simpleName; return@collect }
                if (file !== f) return@collect
                ready.value = Ready(rd, img, f, playing && i > last && i - last <= 4)
                last = i
            }
        }
        // the newest camera frame (a StateFlow keeps only that one while a render runs)
        scope.launch(renderThread) {
            liveFrames.filterNotNull().collect { fr ->
                if (live !== fr.src) return@collect
                val l = look
                val r = runCatching {
                    val t0 = System.nanoTime()
                    val rd = renderer.renderLive(fr.src, fr.t, fr.src.width, fr.src.height, fr.n, fr.tMs, l, fr.src.baseEmissivity)
                    val t1 = System.nanoTime()
                    val img = toImage(rd.argb, rd.pw, rd.ph)
                    prof.add(0, t1 - t0); prof.add(1, System.nanoTime() - t1)
                    rd to img
                }
                val (rd, img) = r.getOrElse { error = it.message ?: it.javaClass.simpleName; return@collect }
                if (live !== fr.src) return@collect
                ready.value = Ready(rd, img, fr.src, true)
            }
        }
        // the second stage: in-between pictures, then on screen (the newest rendered frame)
        scope.launch(presentThread) { ready.filterNotNull().collect { present(it) } }
        // the pictures shown each second; AUTO quality's budget from the source's frame rate
        scope.launch(Dispatchers.Default) {
            while (true) {
                delay(1000)
                displayFps = shownCount.getAndSet(0).toFloat()
                prof.report(displayFps)
                // a camera's first seconds (a few frames while it starts) would ask for v7
                val fps = if (live != null) liveFps else if (file != null) fps() * speed else 0f
                if (fps >= 5f) renderer.srBudgetMs = 750f / fps
            }
        }
        scope.launch { snapshotFlow { look }.drop(1).collect { Settings.saveLook(it) } }
        scope.launch { snapshotFlow { charts }.drop(1).collect { Settings.charts = it } }
        scope.launch { snapshotFlow { panel }.drop(1).collect { Settings.panel = it } }
        scope.launch { snapshotFlow { panelTab }.drop(1).collect { Settings.panelTab = it } }
        scope.launch { snapshotFlow { keepAspect }.drop(1).collect { Settings.keepAspect = it } }
        scope.launch { snapshotFlow { loop }.drop(1).collect { Settings.loop = it } }
        scope.launch { snapshotFlow { playing }.collectLatest { if (it) play() } }
    }

    private var lastArrival = 0L
    private var arrivalMs = 0f

    /**
     * Show a rendered frame. With frame interpolation on and [r] following the frame shown in a
     * moving sequence, an in-between picture of the two goes up first and [r]'s own half the
     * time between arrivals later — twice the pictures the renderer makes, whatever it keeps
     * up with (frames it skipped don't matter: the blend spans the gap). The readouts are
     * [r]'s throughout (an in-between picture measures nothing).
     */
    private suspend fun present(r: Ready) {
        val rd = r.rd
        val now = System.nanoTime()
        if (lastArrival != 0L) {
            val dt = (now - lastArrival) / 1e6f
            arrivalMs = if (arrivalMs <= 0f || dt > 1000f) dt.coerceAtMost(1000f) else arrivalMs * 0.8f + dt * 0.2f
        }
        lastArrival = now
        val prev = prevShown?.takeIf { r.motion && prevFrom === r.from && it.pw == rd.pw && it.ph == rd.ph && it.w == rd.w && it.h == rd.h }
        prevShown = rd; prevFrom = r.from
        val gap = prev?.let { rd.tMs - it.tMs } ?: -1L
        val why = when {
            !look.interp -> null
            !r.motion -> ""
            prev == null || gap !in 1L..400L -> S.interpWaiting
            else -> "go"
        }
        if (why != "go") { realLater?.cancel(); interpNote = why ?: ""; show(rd, r.img); return }
        val mid = withContext(interpThread) {
            val t0 = System.nanoTime()
            runCatching {
                interp.interpolate(prev!!.field, rd.field, rd.w, rd.h, rd.lo, rd.hi, prev.argb, rd.argb, rd.pw, rd.ph)
                    ?.let { toImage(it, rd.pw, rd.ph) to interp.stats.copyOf() }
            }.also { prof.add(2, System.nanoTime() - t0) }
        }
        // the frame before's own picture, if still waiting, has had its turn: this one is newer
        realLater?.cancel(); realLater = null
        val (pic, st) = mid.getOrElse { interpNote = S.interpFailed(it.message ?: it.javaClass.simpleName); show(rd, r.img); return }
            ?: run { interpNote = S.interpCut; show(rd, r.img); return }
        interpNote = S.interpOn(st[0] + st[1])
        show(rd, pic)
        val half = (arrivalMs / 2f).coerceIn(4f, 200f)
        realLater = scope.launch(presentThread) { delay(half.toLong()); if (shown === rd) { image = r.img; shownCount.incrementAndGet() } }
    }

    /** LIBRETHERM_PROFILE=1: each second, the frames rendered and the mean render, picture
     *  and interpolation times, to stderr. */
    private val prof = Prof(System.getenv("LIBRETHERM_PROFILE") != null)
    private class Prof(val on: Boolean) {
        private val sum = LongArray(3); private val n = IntArray(3)
        @Synchronized fun add(i: Int, ns: Long) { if (on) { sum[i] += ns; n[i]++ } }
        @Synchronized fun report(shown: Float) {
            if (!on) return
            fun ms(i: Int) = if (n[i] == 0) 0f else sum[i] / 1e6f / n[i]
            System.err.println("prof: rendered %d (%.1f ms) + image %.1f ms; blended %d (%.1f ms); shown %.0f"
                .format(n[0], ms(0), ms(1), n[2], ms(2), shown))
            sum.fill(0); n.fill(0)
        }
    }

    private fun show(rd: Rendered, img: ImageBitmap) { shown = rd; image = img; shownCount.incrementAndGet() }

    /** Spot, boxes and line go with the picture they were drawn on. */
    private fun clearMarks() { spot = null; rois.clear(); line = null }

    /** Turn or mirror the picture, remembered for what is shown; locked while recording. */
    fun setOrientation(rotation: Int, mirror: Boolean) {
        if (recFile != null) return
        val r = ((rotation % 360) + 360) % 360
        if (r == look.rotation && mirror == look.mirror) return
        clearMarks(); prevShown = null
        look = look.copy(rotation = r, mirror = mirror)
        Settings.setOrientation(orientKey, r, mirror)
    }

    /** [look] with [key]'s remembered orientation; marks drawn in another one are dropped. */
    private fun useOrientation(key: String) {
        orientKey = key
        val (r, m) = Settings.orientation(key)
        if (r != look.rotation || m != look.mirror) { clearMarks(); look = look.copy(rotation = r, mirror = m) }
    }

    /** The picture as shown, with its marks, to the snapshot folder (PNG + one-frame .mgt). */
    fun snapshot() {
        val r = shown ?: return
        val o = Overlay(spot, rois.toList(), line); val l = look
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { Export.snapshot(File(Settings.snapshotDir), r, l, o) } }
                .onSuccess { notice = S.saved(it.path) }
                .onFailure { error = S.saveFailed(it.message ?: it.javaClass.simpleName) }
        }
    }

    /** The frame shown, °C per pixel, as CSV. */
    fun exportFrameCsv(to: File) {
        val r = shown ?: return
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { Export.frameCsv(to, r) } }
                .onSuccess { notice = S.saved(to.path) }
                .onFailure { error = S.saveFailed(it.message ?: it.javaClass.simpleName) }
        }
    }

    /** Every frame of the open recording's readouts (max, min, centre, spot, boxes) as CSV. */
    fun exportSeriesCsv(to: File) {
        val src = file?.file ?: return
        if (exportProgress != null) return
        val l = look; val sp = spot; val rs = rois.toList()
        exportProgress = 0f
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { Export.seriesCsv(to, src, l, sp, rs) { v -> scope.launch { exportProgress = v } } }
            }.onSuccess { notice = S.saved(to.path) }
             .onFailure { error = S.saveFailed(it.message ?: it.javaClass.simpleName) }
            exportProgress = null
        }
    }

    fun open(f: File) {
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                runCatching { MgtFile(f).let { m -> m to LongArray(m.frameCount) { m.timeOf(it) } } }
            }
            opened.onSuccess { (m, t) ->
                stopLive()
                val old = file
                playing = false
                times = t
                index = 0
                if (old == null || old.width != m.width || old.height != m.height) clearMarks()
                useOrientation("file")
                error = null
                file = m
                Settings.lastDir = f.absoluteFile.parent
                // after any render of it still running on that thread
                if (old != null) scope.launch(renderThread) { old.close() }
            }.onFailure { error = S.openFailed(it.message ?: it.javaClass.simpleName) }
        }
    }

    fun step(d: Int) {
        val f = file ?: return
        playing = false
        index = (index + d).coerceIn(0, f.frameCount - 1)
    }

    /** Until [playing] goes false: move [index] along the timestamps. A seek or a speed change
     *  while playing starts the clock again from there. */
    private suspend fun play() {
        val f = file ?: run { playing = false; return }
        val n = f.frameCount
        if (n < 2) { playing = false; return }
        if (index >= n - 1) index = 0
        var at = index; var t0 = times[at]; var wall0 = System.nanoTime(); var sp = speed
        while (playing) {
            if (index != at || speed != sp) { at = index; t0 = times[at]; wall0 = System.nanoTime(); sp = speed }
            val target = t0 + ((System.nanoTime() - wall0) / 1e6 * sp).toLong()
            var i = at
            while (i + 1 < n && times[i + 1] <= target) i++
            if (i != at) { index = i; at = i }
            if (i >= n - 1) {
                if (!loop) { playing = false; return }
                delay(((times[n - 1] - times[n - 2]).coerceIn(1, 200) / sp).toLong())
                index = 0; at = 0; t0 = times[0]; wall0 = System.nanoTime()
                continue
            }
            delay(((times[i + 1] - target) / sp).toLong().coerceIn(1, 50))
        }
    }

    private var hik: Result<Boolean> = Result.success(false)

    /** The cameras on this computer: a MAG160 (Mag160), a HIK 4117, then UVC ones, thermal first. */
    fun scanCameras() {
        scope.launch {
            val (mag, uvc) = withContext(Dispatchers.IO) {
                // no helper for this OS: no MAG160 entry, and nothing to say about it
                val m = Mag160.helper.map { runCatching { Mag160.present() } }.getOrNull()
                Triple(m, runCatching { UvcSource.choices() }, runCatching { HikSource.present() })
            }.let { (m, u, h) -> hik = h; m to u }
            val list = mutableListOf<CameraChoice>()
            val notes = mutableListOf<String>()
            mag?.onSuccess { pr ->
                if (pr.count > 0) list += CameraChoice("MAG160",
                    if (pr.noAccess) S.mag160NoAccess else if (Mag160.sdkReady()) S.mag160Detail else S.sdkMissing,
                    needsSdk = true) { Mag160Source() }
            }?.onFailure { notes += S.cameraFailed("MAG160: ${it.message ?: it.javaClass.simpleName}") }
            if (hik.getOrDefault(false)) list += CameraChoice("HIK 4117", S.hikDetail) { HikSource() }
            uvc.onSuccess { list += it }.onFailure { notes += S.cameraFailed(it.message ?: it.javaClass.simpleName) }
            cameras = list
            cameraNote = (notes + listOfNotNull(S.noCamera.takeIf { list.isEmpty() && notes.isEmpty() })).joinToString("\n").ifEmpty { null }
        }
    }

    /** A shutter calibration on the camera shown, where it has one. */
    fun ffc() { live?.takeIf { it.canFfc }?.ffc() }

    /** Flat field (FlatField: a bigger / add-on lens's ring) of the camera shown, taken off
     *  each of its frames while [flatFieldOn], before the recording and the display see it. */
    var flatField by mutableStateOf<FlatField?>(null); private set
    var flatFieldOn by mutableStateOf(Settings.flatFieldOn); private set
    var flatCapturing by mutableStateOf(false); private set
    var flatNote by mutableStateOf<String?>(null); private set
    @Volatile private var flatCapture: FlatField.Capture? = null
    @Volatile private var flatNow: FlatField? = null        // the camera thread's copies
    @Volatile private var flatApply = Settings.flatFieldOn
    private var flatKey = ""

    fun setFlatOn(on: Boolean) { flatFieldOn = on; flatApply = on; Settings.flatFieldOn = on }

    fun startFlatCapture() {
        val src = live ?: return
        if (flatCapture != null) return
        flatNote = S.flatHold
        flatCapturing = true
        flatCapture = FlatField.Capture(src.width, src.height)
    }

    fun clearFlatField() {
        Settings.setFlatField(flatKey, null)
        flatField = null; flatNow = null; flatNote = null
    }

    private fun loadFlat(key: String) {
        flatKey = key
        val f = FlatField.decode(Settings.flatField(key))
        flatField = f; flatNow = f; flatNote = null
    }

    /** The camera thread: [c] has its frames. */
    private fun finishFlat(c: FlatField.Capture) {
        flatCapture = null
        val res = c.result()
        val key = flatKey
        scope.launch {
            flatCapturing = false
            val f = res.field
            if (f == null) {
                flatNote = if (res.moved) S.flatMoved("%.1f".format(res.movedC)) else S.flatFailed("%.0f".format(res.spanC))
                return@launch
            }
            Settings.setFlatField(key, f.encode())
            flatField = f; flatNow = f
            setFlatOn(true)
            flatNote = if (res.small) S.flatSmall("%.2f".format(f.spanC)) else S.flatDone("%.1f".format(f.spanC))
        }
    }

    /** Show [open]'s camera, in place of a file or another camera. */
    fun startLive(label: String, open: () -> LiveSource) {
        val prev = liveThread
        stopLive()
        scope.launch {
            // the camera may be the one just shown: its thread lets go of it first
            val r = withContext(Dispatchers.IO) { prev?.join(2000); runCatching(open) }
            r.onSuccess { src ->
                playing = false
                file?.let { old -> scope.launch(renderThread) { old.close() } }
                file = null; times = LongArray(0); clearMarks(); error = null; shown = null; image = null
                useOrientation("cam:$label")
                loadFlat("flat@cam:$label")
                live = src
                liveThread = Thread({ readLive(src) }, "camera").apply { isDaemon = true; start() }
            }.onFailure { error = S.cameraFailed("$label: ${it.message ?: it.javaClass.simpleName}") }
        }
    }

    /** The camera thread: every frame to the recording, the newest to the display. */
    private fun readLive(src: LiveSource) {
        var n = 0; var count = 0; var t0 = System.nanoTime(); val start = System.currentTimeMillis()
        try {
            while (live === src && !Thread.currentThread().isInterrupted) {
                val t = src.next(500)
                if (t != null) {
                    // the lens ring: learnt from the uncorrected frames, then taken off before
                    // the recording and the display see them
                    flatCapture?.let { c -> c.add(t); if (c.done) finishFlat(c) }
                    if (flatApply) flatNow?.apply(t, src.width, src.height)
                    synchronized(recLock) {
                        writer?.let { w ->
                            w.add(Renderer.orient(t, src.width, src.height, recRotation, recMirror))
                            val k = w.frames; scope.launch { recFrames = k }
                        }
                    }
                    liveFrames.value = LiveFrame(src, t, n++, System.currentTimeMillis() - start)
                    count++
                }
                val now = System.nanoTime()
                if (now - t0 >= 1_000_000_000L) {
                    val fps = count * 1e9f / (now - t0); val d = src.diag()
                    scope.launch { liveFps = fps; liveInfo = d }
                    count = 0; t0 = now
                }
            }
        } catch (e: Throwable) {
            if (live === src) scope.launch { error = S.cameraLost(e.message ?: e.javaClass.simpleName); stopLive() }
        } finally {
            runCatching { src.close() }
        }
    }

    fun stopLive() {
        stopRecording()
        val src = live ?: return
        live = null                                  // the camera thread sees it and closes the camera
        liveThread = null
        liveFps = 0f; liveInfo = ""
        flatCapture = null; flatCapturing = false; flatField = null; flatNow = null; flatNote = null
        if (file == null) { shown = null; image = null }
        liveFrames.value = null
        check(src !== live)
    }

    /** Start writing the camera's frames to a new .mgt in [dir]. */
    fun startRecording(dir: File) {
        val src = live ?: return
        val f = File(dir, "LibreTherm_" + SimpleDateFormat("yyyyMMdd_HHmmss").format(Date()) + "." + MgtFile.EXT)
        runCatching {
            dir.mkdirs()
            // the camera's own readings and emissivity (a custom ε is applied again on playback),
            // turned as shown, like the phone's
            val l = look
            val (ow, oh) = Renderer.orientedSize(src.width, src.height, l)
            val w = MgtWriter(f, ow, oh, src.baseEmissivity)
            synchronized(recLock) { recRotation = l.rotation; recMirror = l.mirror; writer = w }
            recFile = f; recFrames = 0
            Settings.recordDir = dir.path
        }.onFailure { error = S.recordFailed(it.message ?: it.javaClass.simpleName) }
    }

    /** Close the recording; returns it, or null when none was running. */
    fun stopRecording(): File? {
        val w = synchronized(recLock) { writer.also { writer = null } } ?: return null
        runCatching { w.close() }.onFailure { error = S.recordFailed(it.message ?: it.javaClass.simpleName) }
        val f = recFile
        recFile = null
        return f
    }

    /** Length of the recording, ms. */
    fun durationMs(): Long = if (times.isEmpty()) 0 else times.last() - times.first()

    /** Frames per second from the timestamps. */
    fun fps(): Float = if (times.size < 2 || durationMs() <= 0) 0f else (times.size - 1) * 1000f / durationMs()

    companion object {
        /** ARGB pixels → a Compose image (Skia BGRA). */
        fun toImage(px: IntArray, w: Int, h: Int): ImageBitmap {
            // an ARGB int stored little-endian is B, G, R, A in memory — Skia's BGRA_8888 — so
            // one bulk copy instead of a per-pixel loop (the alpha byte is ignored: OPAQUE)
            val b = ByteArray(w * h * 4)
            java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(px, 0, w * h)
            val bmp = Bitmap()
            bmp.allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
            bmp.installPixels(b)
            return bmp.asComposeImageBitmap()
        }
    }
}
