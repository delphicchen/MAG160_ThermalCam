package com.magnity.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

    private val renderer = Renderer()
    private val renderThread = Executors.newSingleThreadExecutor { Thread(it, "render").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    init {
        scope.launch {
            snapshotFlow { Triple(file, index, look) }.conflate().collect { (f, i, l) ->
                if (f == null) { shown = null; image = null; return@collect }
                val r = withContext(renderThread) {
                    runCatching { renderer.render(f, i, l).let { it to toImage(it.argb, it.pw, it.ph) } }
                }
                r.onSuccess { (rd, img) -> if (file === f) { shown = rd; image = img } }
                    .onFailure { if (file === f) error = it.message ?: it.javaClass.simpleName }
            }
        }
        // the newest camera frame (a StateFlow keeps only that one while a render runs)
        scope.launch {
            liveFrames.filterNotNull().collect { fr ->
                if (live !== fr.src) return@collect
                val l = look
                val r = withContext(renderThread) {
                    runCatching { renderer.renderLive(fr.src, fr.t, fr.src.width, fr.src.height, fr.n, fr.tMs, l)
                        .let { it to toImage(it.argb, it.pw, it.ph) } }
                }
                r.onSuccess { (rd, img) -> if (live === fr.src) { shown = rd; image = img } }
                    .onFailure { error = it.message ?: it.javaClass.simpleName }
            }
        }
        scope.launch { snapshotFlow { look }.drop(1).collect { Settings.saveLook(it) } }
        scope.launch { snapshotFlow { loop }.drop(1).collect { Settings.loop = it } }
        scope.launch { snapshotFlow { playing }.collectLatest { if (it) play() } }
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
                spot = null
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

    /** The cameras on this computer: a MAG160 (Mag160), then UVC ones, thermal first. */
    fun scanCameras() {
        scope.launch {
            val (mag, uvc) = withContext(Dispatchers.IO) {
                // no helper for this OS: no MAG160 entry, and nothing to say about it
                val m = Mag160.helper.map { runCatching { Mag160.present() } }.getOrNull()
                m to runCatching { UvcSource.choices() }
            }
            val list = mutableListOf<CameraChoice>()
            val notes = mutableListOf<String>()
            mag?.onSuccess { pr ->
                if (pr.count > 0) list += CameraChoice("MAG160",
                    if (pr.noAccess) S.mag160NoAccess else if (Mag160.sdkReady()) S.mag160Detail else S.sdkMissing,
                    needsSdk = true) { Mag160Source() }
            }?.onFailure { notes += S.cameraFailed("MAG160: ${it.message ?: it.javaClass.simpleName}") }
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
                file = null; times = LongArray(0); spot = null; error = null; shown = null; image = null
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
                val t = src.next(500) ?: continue
                synchronized(recLock) {
                    writer?.let { w -> w.add(t); val k = w.frames; scope.launch { recFrames = k } }
                }
                liveFrames.value = LiveFrame(src, t, n++, System.currentTimeMillis() - start)
                count++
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
            val w = MgtWriter(f, src.width, src.height)
            synchronized(recLock) { writer = w }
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
