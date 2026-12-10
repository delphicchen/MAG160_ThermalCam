package com.magnity.viewer.pipeline

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer

/**
 * The bundled Thermal SR on the NPU through LiteRT (android2/PLAN_NPU_SR.md, stage 1).
 *
 * Only the network: [NcnnUpscaler] does the normalisation, range guard and palette around
 * it, so the NPU and ncnn draw the same picture, and keeps ncnn loaded to fall back on. The
 * model is the app's own v6 ncnn graph converted by sr_train/scripts/export_litert.py,
 * `assets/npu/thermal_sr_<w>x<h>_fp32.tflite`: fixed 1×h×w×frames (NHWC) → 1×4h×4w×1, one
 * file per frame shape, portrait and landscape. The NPU may run it in fp16 (test13: 0.2
 * levels at most from fp32); ops it cannot take go to the CPU rather than fail.
 *
 * Compiling for the NPU takes most of a second (test13: 768 ms), so a compiled model is kept
 * for the life of the process, one per frame shape: turning the picture does not compile it
 * again. Render thread only, like [NcnnUpscaler].
 */
internal class LiteRtSr private constructor(
    private val model: CompiledModel,
    private val ins: List<TensorBuffer>,
    private val outs: List<TensorBuffer>,
) {
    /** One network run: [nhwc] in (h × w × frames, 0..1), the 4h × 4w output out (new array). */
    fun run(nhwc: FloatArray): FloatArray {
        ins[0].writeFloat(nhwc)
        model.run(ins, outs)
        return outs[0].readFloat()
    }

    private fun close() {
        ins.forEach { runCatching { it.close() } }
        outs.forEach { runCatching { it.close() } }
        runCatching { model.close() }
    }

    companion object {
        private const val TAG = "MagViewer"
        private const val DIR = "npu"

        fun asset(w: Int, h: Int) = "$DIR/thermal_sr_${w}x${h}_fp32.tflite"

        private var env: Environment? = null
        private var envTried = false
        private val models = HashMap<String, LiteRtSr>()
        /** Frame shapes that failed to compile or failed [NcnnUpscaler]'s check: not again. */
        private val refused = HashMap<String, String>()

        /** What happened with the NPU per frame shape, for the AI speed test. */
        val verdicts = LinkedHashMap<String, String>()

        /**
         * The process's LiteRT environment with MediaTek's NPU libraries (bundled, loaded
         * from the app's native lib dir), or null when there is no NPU to use. Shared with
         * the speed test's probe, never closed.
         */
        @Synchronized
        fun environment(ctx: Context): Environment? {
            if (envTried) return env
            envTried = true
            if (Build.VERSION.SDK_INT < 31) return null       // LiteRT's NPU path: Android 12+
            val libDir = ctx.applicationInfo.nativeLibraryDir
            env = try {
                Environment.create(mapOf(Environment.Option.DispatchLibraryDir to libDir,
                                         Environment.Option.CompilerPluginLibraryDir to libDir))
            } catch (e: Throwable) {
                Log.w(TAG, "LiteRT environment failed: ${e.message}")
                null
            }
            return env
        }

        @Synchronized
        fun npuAvailable(ctx: Context): Boolean = environment(ctx)?.let { e ->
            runCatching { Accelerator.NPU in e.getAvailableAccelerators() }.getOrDefault(false)
        } ?: false

        /** The compiled model for this frame shape, or null (no NPU, no model, refused). */
        @Synchronized
        fun obtain(ctx: Context, w: Int, h: Int): LiteRtSr? {
            val key = "${w}x$h"
            models[key]?.let { return it }
            if (key in refused) return null
            if (runCatching { ctx.assets.open(asset(w, h)).close() }.isFailure) return null
            if (!npuAvailable(ctx)) return null
            val t0 = System.nanoTime()
            var model: CompiledModel? = null
            return try {
                model = CompiledModel.create(ctx.assets, asset(w, h), CompiledModel.Options(Accelerator.NPU),
                                             environment(ctx))
                LiteRtSr(model, model.createInputBuffers(), model.createOutputBuffers()).also {
                    models[key] = it
                    Log.i(TAG, "Thermal SR $key compiled for the NPU in %.0f ms".format((System.nanoTime() - t0) / 1e6))
                }
            } catch (e: Throwable) {
                runCatching { model?.close() }
                refuse(w, h, "compile failed: ${e.message}")
                null
            }
        }

        /** Never use the NPU for this frame shape again in this process (it failed a check). */
        @Synchronized
        fun refuse(w: Int, h: Int, why: String) {
            val key = "${w}x$h"
            models.remove(key)?.close()
            if (key in refused) return                // keep the first reason
            refused[key] = why
            verdicts[key] = "not used — $why"
            Log.w(TAG, "Thermal SR $key on the NPU: $why")
        }

        @Synchronized
        fun accept(w: Int, h: Int, note: String) {
            verdicts["${w}x$h"] = "in use — $note"
            Log.i(TAG, "Thermal SR ${w}x$h on the NPU: $note")
        }

        @Synchronized
        fun isAccepted(w: Int, h: Int): Boolean = verdicts["${w}x$h"]?.startsWith("in use") == true
    }
}
