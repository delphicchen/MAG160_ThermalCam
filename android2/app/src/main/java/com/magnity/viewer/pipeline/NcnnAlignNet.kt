package com.magnity.viewer.pipeline

import android.content.Context
import android.util.Log
import java.io.File

/**
 * TinyAlignNet — estimates a residual (ddx, ddy) offset correction on top of the
 * FusionCalibration, so the existing render() + Thermal SR pipeline runs unchanged.
 *
 * Input: thermal field (1×Ht×Wt, float 0–1) + visible luma (1×Hv×Wv, float 0–1),
 * both pre-downsampled by the caller to the network's fixed size (30×40 and 60×80).
 * Output: FloatArray(2) — [ddx, ddy] in normalised visible coords (same units as
 * FusionCalibration's dx/dy); the caller applies a temporal EMA and adds to registration.
 *
 * Assets: `assets/align/align_30x40.{param,bin}`  (or external files dir).
 * Runs on the render thread (same as NcnnGuidedSr).
 */
class NcnnAlignNet private constructor() : AutoCloseable {

    private var handle = 0L
    private var timeMs = 0f

    /** [ddx, ddy] output of the last [run] call, in normalised visible coords. */
    val lastOut = FloatArray(2)

    fun lastMs(): Float = timeMs

    companion object {
        private const val TAG = "MagViewer"
        const val DIR = "align"
        const val PARAM = "align_30x40.param"
        const val BIN   = "align_30x40.bin"

        /** Input sizes the network expects. */
        const val T_W = 40; const val T_H = 30
        const val V_W = 80; const val V_H = 60

        init { System.loadLibrary("magviewer_ncnn") }

        fun modelDir(ctx: Context): File = File(ctx.getExternalFilesDir(null), DIR)

        fun isAvailable(ctx: Context): Boolean {
            val dir = modelDir(ctx)
            if (File(dir, PARAM).isFile && File(dir, BIN).isFile) return true
            return runCatching { ctx.assets.open("$DIR/$PARAM").close() }.isSuccess
        }

        /** Null when no model is available or it fails to load. */
        fun open(ctx: Context): NcnnAlignNet? {
            val a = NcnnAlignNet()
            val dir = modelDir(ctx)
            val fromFiles = File(dir, PARAM).isFile && File(dir, BIN).isFile
            val ok = if (fromFiles)
                a.nativeInitFile(File(dir, PARAM).absolutePath, File(dir, BIN).absolutePath)
            else
                a.nativeInitAsset(ctx.assets, "$DIR/$PARAM", "$DIR/$BIN")
            if (!ok) { a.close(); Log.w(TAG, "NcnnAlignNet: failed to load"); return null }
            Log.i(TAG, "NcnnAlignNet: loaded (${if (fromFiles) "files" else "assets"})")
            return a
        }
    }

    /**
     * Run the network.
     * @param tField  thermal field, [T_H × T_W] floats in [0, 1]
     * @param vLuma   visible luma, [V_H × V_W] floats in [0, 1]
     * @return [ddx, ddy] in normalised visible coords, or null on failure
     */
    fun run(tField: FloatArray, vLuma: FloatArray): FloatArray? {
        val t0 = System.nanoTime()
        val ok = nativeRun(tField, vLuma, lastOut)
        timeMs = (System.nanoTime() - t0) / 1e6f
        return if (ok) lastOut else null
    }

    override fun close() { if (handle != 0L) { nativeClose(); handle = 0L } }

    // ── JNI ──────────────────────────────────────────────────────────────────
    private external fun nativeInitFile(paramPath: String, binPath: String): Boolean
    private external fun nativeInitAsset(mgr: android.content.res.AssetManager,
                                         paramName: String, binName: String): Boolean
    private external fun nativeRun(tField: FloatArray, vLuma: FloatArray,
                                   out: FloatArray): Boolean
    private external fun nativeClose()
}
