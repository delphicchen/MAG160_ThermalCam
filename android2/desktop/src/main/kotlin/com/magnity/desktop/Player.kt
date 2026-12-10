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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.util.concurrent.Executors

/**
 * The playback state behind the window: the open recording, the frame shown, the look.
 * Frames are rendered on one background thread, the newest request wins; playback follows
 * the frames' own timestamps (× [speed]), skipping frames rather than falling behind.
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
