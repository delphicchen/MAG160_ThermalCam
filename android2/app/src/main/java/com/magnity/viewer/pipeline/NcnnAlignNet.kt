package com.magnity.viewer.pipeline

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Alignment net (fusion_train/guided/align_net.py) — estimates a residual (ddx, ddy) on top
 * of the FusionCalibration, so the existing render() + Thermal SR pipeline runs unchanged.
 *
 * Input: the thermal frame (30×40) and the visible crop of its calibrated footprint
 * (60×80), both landscape (a portrait frame goes in transposed), any range — the net
 * standardises each. Output: [ddx, ddy], where thermal content sits in the crop, as a
 * fraction of the crop's width / height; the caller divides by zoom for dx/dy.
 *
 * Assets: `assets/align/align_30x40.{param,bin}`  (or external files dir).
 * Runs on the render thread (same as NcnnGuidedSr).
 */
class NcnnAlignNet private constructor() : AutoCloseable {

    private var handle = 0L
    private var timeMs = 0f

    /** [ddx, ddy] output of the last [run] call, in crop fractions. */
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
     * @param tField  thermal, [T_H × T_W] floats
     * @param vLuma   visible crop luma, [V_H × V_W] floats
     * @return [ddx, ddy] in crop fractions, or null on failure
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
