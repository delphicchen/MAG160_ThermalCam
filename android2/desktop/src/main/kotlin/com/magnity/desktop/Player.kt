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
    /** A short note for the user (a file saved); [exportProgress] while a CSV is written. */
    var notice by mutableStateOf<String?>(null)
    var exportProgress by mutableStateOf<Float?>(null)
    /** Frame interpolation's state, for the panel. */
    var interpNote by mutableStateOf(""); private set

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
    private val interp by lazy { Interp() }          // render thread only
    private var prevShown: Rendered? = null
    private var prevFrom: Any? = null
    private var realLater: Job? = null

    init {
        scope.launch {
            var last = -2
            snapshotFlow { Triple(file, index, look) }.conflate().collect { (f, i, l) ->
                if (f == null) { shown = null; image = null; return@collect }
                val r = withContext(renderThread) {
                    runCatching { renderer.render(f, i, l).let { it to toImage(it.argb, it.pw, it.ph) } }
                }
                val (rd, img) = r.getOrElse { if (file === f) error = it.message ?: it.javaClass.simpleName; return@collect }
                if (file !== f) return@collect
                val period = if (i > 0 && i < times.size) (times[i] - times[i - 1]) / speed else 0f
                present(rd, img, f, playing && i == last + 1, period)
                last = i
            }
        }
        // the newest camera frame (a StateFlow keeps only that one while a render runs)
        scope.launch {
            var last = -2
            liveFrames.filterNotNull().collect { fr ->
                if (live !== fr.src) return@collect
                val l = look
                val r = withContext(renderThread) {
                    runCatching { renderer.renderLive(fr.src, fr.t, fr.src.width, fr.src.height, fr.n, fr.tMs, l, fr.src.baseEmissivity)
                        .let { it to toImage(it.argb, it.pw, it.ph) } }
                }
                val (rd, img) = r.getOrElse { error = it.message ?: it.javaClass.simpleName; return@collect }
                if (live !== fr.src) return@collect
                present(rd, img, fr.src, fr.n == last + 1, if (liveFps > 0f) 1000f / liveFps else 0f)
                last = fr.n
            }
        }
        scope.launch { snapshotFlow { look }.drop(1).collect { Settings.saveLook(it) } }
        scope.launch { snapshotFlow { charts }.drop(1).collect { Settings.charts = it } }
        scope.launch { snapshotFlow { loop }.drop(1).collect { Settings.loop = it } }
        scope.launch { snapshotFlow { playing }.collectLatest { if (it) play() } }
    }

    /**
     * Show a finished frame. With frame interpolation on and [rd] the frame right after the one
     * shown, the in-between picture goes up first and [rd]'s own half a [periodMs] later, as
     * the phone does; the readouts are [rd]'s throughout (an in-between picture measures
     * nothing).
     */
    private suspend fun present(rd: Rendered, img: ImageBitmap, from: Any, consecutive: Boolean, periodMs: Float) {
        val prev = prevShown.takeIf { prevFrom === from }
        prevShown = rd; prevFrom = from
        realLater?.cancel(); realLater = null
        val why = when {
            !look.interp -> null
            prev == null || !consecutive -> S.interpWaiting
            prev.pw != rd.pw || prev.ph != rd.ph || prev.w != rd.w || prev.h != rd.h -> S.interpWaiting
            periodMs !in 8f..250f -> S.interpWaiting
            else -> ""
        }
        if (why != "") { interpNote = why ?: ""; shown = rd; image = img; return }
        val mid = withContext(renderThread) {
            runCatching {
                interp.interpolate(prev!!.field, rd.field, rd.w, rd.h, rd.lo, rd.hi, prev.argb, rd.argb, rd.pw, rd.ph)
                    ?.let { toImage(it, rd.pw, rd.ph) to interp.stats.copyOf() }
            }
        }
        val (pic, st) = mid.getOrElse { interpNote = S.interpFailed(it.message ?: it.javaClass.simpleName); shown = rd; image = img; return }
            ?: run { interpNote = S.interpCut; shown = rd; image = img; return }
        interpNote = "×2 · %.0f fps · flow %.1f + warp %.1f ms".format(2000f / periodMs, st[0], st[1])
        shown = rd; image = pic
        realLater = scope.launch { delay((periodMs / 2).toLong()); if (shown === rd) image = img }
    }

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
            val b = ByteArray(px.size * 4)
            for (i in px.indices) {
                val c = px[i]; val o = i * 4
                b[o] = c.toByte(); b[o + 1] = (c shr 8).toByte(); b[o + 2] = (c shr 16).toByte(); b[o + 3] = 0xFF.toByte()
            }
            val bmp = Bitmap()
            bmp.allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
            bmp.installPixels(b)
            return bmp.asComposeImageBitmap()
        }
    }
}
