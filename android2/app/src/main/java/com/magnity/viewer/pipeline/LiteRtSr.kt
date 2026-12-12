package com.magnity.viewer.pipeline

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File

/**
 * The bundled Thermal SR on the NPU through LiteRT (android2/PLAN_NPU_SR.md, stage 1).
 *
 * Only the network: [NcnnUpscaler] does the normalisation, range guard and palette around
 * it, and keeps ncnn loaded to fall back on. At the MAG160's 160×120 the model is v7
 * (sr_train/PLAN_V7.md: v6 grown to 64 × 24 convs, about 2.5× its work — NPU only, ncnn
 * keeps v6); at a Tiny's 256×192, 2.56× the pixels, it is v6 itself, or the NPU would not
 * keep up with the camera's 25 fps. Exported by sr_train/scripts/export_litert.py to
 * `assets/npu/thermal_sr_<w>x<h>_fp32.tflite`: fixed 1×h×w×frames (NHWC) → 1×4h×4w×1, one
 * file per frame shape, portrait and landscape; `thermal_sr_<w>x<h>.json`'s "model" names
 * it (v7 when missing). The NPU may run it in fp16 (test13: 0.2
 * levels at most from fp32); ops it cannot take go to the CPU rather than fail.
 *
 * Two NPU makers ([Vendor]). MediaTek: the phone's NeuroPilot compiles the plain model on
 * the phone. Snapdragon (stage 2): Qualcomm's libraries come with the app (only when it was
 * built with android2/tools/qnn_prepare.py) and the model was compiled ahead of time for the
 * phone's SoC, `npu/qnn/thermal_sr_<w>x<h>_fp32_<SOC>.tflite`; a SoC without one gets ncnn.
 *
 * Compiling for the NPU takes most of a second (test13: 768 ms), so a compiled model is kept
 * for the life of the process, one per frame shape: turning the picture does not compile it
 * again. Render thread only, like [NcnnUpscaler].
 */
internal class LiteRtSr private constructor(
    /** Which network this is (v6 / v7), for the overlay. */
    val modelName: String,
    private val model: CompiledModel,
    private val ins: List<TensorBuffer>,
    private val outs: List<TensorBuffer>,
) {
    /** One network run: [nhwc] in (h × w × frames, 0..1), the 4h × 4w output out (new array). */
    fun run(nhwc: FloatArray): FloatArray {
        ins[0].writeFloat(nhwc)
        val t0 = System.nanoTime()
        model.run(ins, outs)
        NpuClock.add(System.nanoTime() - t0)
        return outs[0].readFloat()
    }

    private fun close() {
        ins.forEach { runCatching { it.close() } }
        outs.forEach { runCatching { it.close() } }
        runCatching { model.close() }
    }

    /** An NPU's maker as LiteRT names its runtime. */
    enum class Vendor(val litert: String) { MEDIATEK("MediaTek"), QUALCOMM("Qualcomm") }

    companion object {
        private const val TAG = "MagViewer"
        private const val DIR = "npu"

        /** This phone's SoC (Build.SOC_MODEL, e.g. MT6989, SM8650) — Android 12+, else "". */
        val soc: String = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.uppercase() else ""

        val vendor: Vendor? = if (Build.VERSION.SDK_INT < 31) null else
            Build.SOC_MANUFACTURER.lowercase().let { m ->
                when {
                    "mediatek" in m -> Vendor.MEDIATEK
                    "qti" in m || "qualcomm" in m -> Vendor.QUALCOMM
                    else -> null
                }
            }

        /** LiteRT's Qualcomm dispatch library as packaged (qnn_prepare.py: not libLiteRtDispatch*,
         *  which LiteRT would find next to MediaTek's in the native lib dir). */
        private const val QC_DISPATCH = "libqc_litert_dispatch.so"

        fun asset(w: Int, h: Int) = if (vendor == Vendor.QUALCOMM) "$DIR/qnn/thermal_sr_${w}x${h}_fp32_$soc.tflite"
                                    else "$DIR/thermal_sr_${w}x${h}_fp32.tflite"

        /** Snapdragon: keep the NPU clocked for a live stream. */
        fun options(): CompiledModel.Options = CompiledModel.Options(Accelerator.NPU).also {
            if (vendor == Vendor.QUALCOMM) it.qualcommOptions = CompiledModel.QualcommOptions(
                htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.SUSTAINED_HIGH_PERFORMANCE)
        }

        private var env: Environment? = null
        private var envTried = false
        private val models = HashMap<String, LiteRtSr>()
        /** Frame shapes that failed to compile or failed [NcnnUpscaler]'s check: not again. */
        private val refused = HashMap<String, String>()

        /** What happened with the NPU per frame shape, for the AI speed test. */
        val verdicts = LinkedHashMap<String, String>()

        /** Where LiteRT looks for this phone's NPU runtime (for the speed test's log). */
        var runtimeDir: String? = null
            private set

        /**
         * The process's LiteRT environment with this phone's NPU runtime, or null when there
         * is no NPU to use. Shared with the speed test's probe, never closed.
         *
         * MediaTek: the native lib dir, as LiteRT expects (it lists it for the dispatch library
         * and compiler plugin). Snapdragon: a directory of the app's with links to Qualcomm's
         * dispatch and QNN libraries only, so LiteRT cannot pick MediaTek's from the native
         * lib dir; the DSP side finds its skeleton libraries through ADSP_LIBRARY_PATH.
         */
        @Synchronized
        fun environment(ctx: Context): Environment? {
            if (envTried) return env
            envTried = true
            if (Build.VERSION.SDK_INT < 31) return null       // LiteRT's NPU path: Android 12+
            val libDir = ctx.applicationInfo.nativeLibraryDir
            env = try {
                val dir = if (vendor == Vendor.QUALCOMM) qualcommDir(ctx, libDir) ?: return null else libDir
                runtimeDir = dir
                Environment.create(mapOf(Environment.Option.DispatchLibraryDir to dir,
                                         Environment.Option.CompilerPluginLibraryDir to dir))
            } catch (e: Throwable) {
                Log.w(TAG, "LiteRT environment failed: ${e.message}")
                null
            }
            return env
        }

        /** The Snapdragon runtime directory (links into [libDir]), or null when the app was
         *  built without Qualcomm's libraries. Made again every start: [libDir] moves on update. */
        private fun qualcommDir(ctx: Context, libDir: String): String? {
            val libs = File(libDir).listFiles().orEmpty()
            val dispatch = libs.firstOrNull { it.name == QC_DISPATCH } ?: return null
            val dir = File(ctx.noBackupFilesDir, "litert_qualcomm")
            dir.deleteRecursively()
            dir.mkdirs()
            Os.symlink(dispatch.path, File(dir, "libLiteRtDispatch_Qualcomm.so").path)
            for (f in libs) if (f.name.startsWith("libQnn")) Os.symlink(f.path, File(dir, f.name).path)
            // the DSP loads libQnnHtpV*Skel.so through the app: from here, then the system's
            Os.setenv("ADSP_LIBRARY_PATH",
                      "$libDir;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp", true)
            return dir.path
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
                model = CompiledModel.create(ctx.assets, asset(w, h), options(), environment(ctx))
                val name = runCatching {
                    ctx.assets.open("$DIR/thermal_sr_$key.json").bufferedReader().use { r ->
                        org.json.JSONObject(r.readText()).optString("model", "v7")
                    }
                }.getOrDefault("v7")
                LiteRtSr(name, model, model.createInputBuffers(), model.createOutputBuffers()).also {
                    models[key] = it
                    Log.i(TAG, "Thermal SR $key ($name) compiled for the NPU in %.0f ms".format((System.nanoTime() - t0) / 1e6))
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
