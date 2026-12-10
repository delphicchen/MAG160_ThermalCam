package com.magnity.viewer.pipeline

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Wide search's AI colouring: the visible-guided thermal network (fusion_train/guided,
 * android2/PLAN_WIDE_COLORIZE.md) through ncnn.
 *
 * In go the thermal field and the visible frame over the footprint the registration
 * predicts; out comes the thermal image at 4× in that visible crop's geometry, lined up
 * with what the camera sees (the network corrects the parallax of objects nearer or
 * farther than the distance in use, and AF / zoom error), palette-mapped, plus its
 * coverage. [Fusion.composeWide] draws it into the wide view in place of the thermal inset.
 *
 * The export has a fixed shape, so there is one model per network input size:
 * `guided_<w>x<h>.{param,bin}`, in `<files>/guided/` (pushed or imported for testing —
 * it wins) or the APK's `assets/guided/`. A frame size with neither (a Tiny2C's) gets the
 * plain wide view. On the CPU `guided_int8_<w>x<h>` comes first where there is one: the
 * same network with most convs in int8, the matching part in fp32 (test6).
 *
 * Like [NcnnUpscaler], inference runs on whatever thread calls [render] — the ViewModel's
 * render thread.
 */
class NcnnGuidedSr private constructor() : AutoCloseable {

    private var handle = 0L
    var vulkan = false; private set
    /** Loaded from the external files dir, not the APK. */
    var fromFiles = false; private set
    /** The int8 model (CPU). */
    var int8 = false; private set
    private val timings = FloatArray(3)
    private var out = IntArray(0)
    private var cover = ByteArray(0)

    /** What [render] returns: palette-mapped pixels (4w×4h, upright crop geometry) and
     *  coverage 0..255 of the same size — this object's own buffers, valid until the next
     *  call. */
    class Result(val img: ArgbImage, val cover: ByteArray)

    /** The network's inputs and outputs of a [render] with `keep`, in its own geometry
     *  (transposed when it ran transposed): for the fusion dump. */
    class Kept(val t: FloatArray, val v: ByteArray, val field: ByteArray, val cover: ByteArray)

    /** The network put out NaN / Inf — on the GPU, reopen on the CPU. */
    class NonFiniteException : RuntimeException("non-finite output")

    companion object {
        private const val TAG = "MagViewer"
        const val DIR = "guided"

        init {
            System.loadLibrary("magviewer_ncnn")
        }

        fun modelDir(ctx: Context): File = File(ctx.getExternalFilesDir(null), DIR)

        private fun names(w: Int, h: Int, int8: Boolean = false): Pair<String, String> {
            val stem = if (int8) "guided_int8_${w}x$h" else "guided_${w}x$h"
            return "$stem.param" to "$stem.bin"
        }

        private fun inAssets(ctx: Context, name: String): Boolean =
            runCatching { ctx.assets.open("$DIR/$name").close() }.isSuccess

        /** A model for network input [w]×[h] exists, in the files dir or the APK. */
        fun isAvailable(ctx: Context, w: Int, h: Int): Boolean {
            val (p, b) = names(w, h)
            val dir = modelDir(ctx)
            return (File(dir, p).isFile && File(dir, b).isFile) || inAssets(ctx, p)
        }

        /** Null when there is no model for this input size or it fails to load. */
        fun open(ctx: Context, w: Int, h: Int, useVulkan: Boolean = true): NcnnGuidedSr? {
            val g = NcnnGuidedSr()
            g.vulkan = useVulkan && g.nativeGpuAvailable()
            val dir = modelDir(ctx)
            // files before assets; on the CPU the int8 model before the float one
            val kinds = if (g.vulkan) listOf(false) else listOf(true, false)
            val pick = kinds.firstOrNull { q -> names(w, h, q).let { (p, b) -> File(dir, p).isFile && File(dir, b).isFile } }
                ?.let { it to true }
                ?: kinds.firstOrNull { q -> inAssets(ctx, names(w, h, q).first) }?.let { it to false }
            if (pick == null) {
                Log.i(TAG, "no guided model for ${w}x$h")
                return null
            }
            val (q, fromFiles) = pick
            val (p, b) = names(w, h, q)
            g.handle = if (fromFiles) g.nativeInit(File(dir, p).absolutePath, File(dir, b).absolutePath, g.vulkan)
                       else g.nativeInitAsset(ctx.assets, "$DIR/$p", "$DIR/$b", g.vulkan)
            if (g.handle == 0L) {
                Log.e(TAG, "guided model failed to load")
                return null
            }
            g.fromFiles = fromFiles
            g.int8 = q
            Log.i(TAG, "guided model $p (${if (fromFiles) "files" else "assets"}), vulkan=${g.vulkan}")
            return g
        }

        const val BENCH_DIR = "guided_bench"

        @JvmStatic private external fun nativeBench(
            assets: android.content.res.AssetManager, names: Array<String>, params: Array<String>,
            bins: Array<String>, stages: Array<String>, w: Int, h: Int,
        ): String

        /**
         * The AI speed test (drawer): the models listed in `assets/guided_bench/models.txt`
         * (`name|param|bin|stages` per line, asset paths, all exported for a 120×160 field —
         * the MAG160 upright) timed on Vulkan, stage by stage, and on the CPU. Blocks for
         * seconds: run it where nothing else uses the GPU. One line per model.
         */
        fun bench(ctx: Context): String {
            val rows = ctx.assets.open("$BENCH_DIR/models.txt").bufferedReader().readLines()
                .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { it.split('|') }.filter { it.size == 4 }
            return nativeBench(ctx.assets, rows.map { it[0] }.toTypedArray(),
                               rows.map { it[1] }.toTypedArray(), rows.map { it[2] }.toTypedArray(),
                               rows.map { it[3] }.toTypedArray(), 120, 160)
        }
    }

    private external fun nativeInit(param: String, bin: String, useVulkan: Boolean): Long
    private external fun nativeInitAsset(
        assets: android.content.res.AssetManager, param: String, bin: String,
        useVulkan: Boolean,
    ): Long
    private external fun nativeRelease(handle: Long)
    private external fun nativeTimings(handle: Long, out: FloatArray)
    private external fun nativeKept(handle: Long, t: FloatArray, v: ByteArray, field: ByteArray,
                                    cover: ByteArray): Boolean
    private external fun nativeRun(
        handle: Long, field: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
        luma: ByteArray, lw: Int, lh: Int, rot: Int,
        cropL: Float, cropT: Float, cropW: Float, cropH: Float, transpose: Boolean,
        lut: IntArray, out: IntArray, cover: ByteArray, keep: Boolean,
    ): Int

    private external fun nativeGpuAvailable(): Boolean

    /**
     * [field] (w×h °C, oriented as the display) and the visible frame [luma] (sensor
     * orientation, [rot] its mounting rotation) → the thermal image over [crop] (left, top,
     * width, height in upright visible pixels: the footprint the registration predicts).
     * [transpose]: the cameras sit side by side, so the parallax runs along x — the model
     * loaded must be the one for h×w. [keep]: also keep the network's inputs / outputs
     * ([kept]). Throws if inference fails; [NonFiniteException] for NaN / Inf output.
     */
    fun render(
        field: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
        luma: ByteArray, lw: Int, lh: Int, rot: Int, crop: FloatArray, transpose: Boolean,
        lut: IntArray, keep: Boolean = false,
    ): Result {
        val n = w * h * 16
        if (out.size != n) { out = IntArray(n); cover = ByteArray(n) }
        when (nativeRun(handle, field, w, h, lo, hi, luma, lw, lh, rot,
                        crop[0], crop[1], crop[2], crop[3], transpose, lut, out, cover, keep)) {
            0 -> return Result(ArgbImage(out, w * 4, h * 4), cover)
            2 -> throw NonFiniteException()
            else -> throw IllegalStateException("guided inference failed")
        }
    }

    /** The last [render] with `keep`, for a w×h field; null if there is none. */
    fun kept(w: Int, h: Int): Kept? {
        val n = w * h
        val k = Kept(FloatArray(n), ByteArray(n * 16), ByteArray(n * 16), ByteArray(n * 16))
        return k.takeIf { nativeKept(handle, k.t, k.v, k.field, k.cover) }
    }

    /** The last [render]'s split in ms: input fill, network, palette + copy-out. */
    fun lastTimings(): FloatArray {
        if (handle != 0L) nativeTimings(handle, timings)
        return timings
    }

    override fun close() {
        if (handle != 0L) nativeRelease(handle)
        handle = 0L
    }
}
