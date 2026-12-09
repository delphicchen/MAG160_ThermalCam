package com.magnity.viewer.pipeline

import android.content.Context
import android.os.Build
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Thermal SR on the NPU, stage 0 (android2/PLAN_NPU_SR.md): the end of the AI speed test.
 *
 * The bundled v6 SR as LiteRT models (`assets/npu/`, made by sr_train/scripts/export_litert.py
 * from the app's own ncnn files): fp32, a16w8 and a8w8, fixed 1×120×160×3 (NHWC, frames newest
 * first) → 1×480×640×1. On one real MAG160 frame (`sr_test_in.f32`) it times the app's own
 * ncnn SR, LiteRT on the CPU (fp32: the reference) and each model on the NPU with the CPU
 * fallback off — so a model that does not fully go onto the NPU fails instead of quietly
 * running on the CPU — and compares every output with the reference, in 8-bit levels.
 *
 * Render thread (the speed test's). Each line goes to [log] as soon as it is known: should
 * a vendor library take the app down, the lines before it are already saved.
 */
object LiteRtSrProbe {
    private const val DIR = "npu"
    private const val H = 120
    private const val W = 160
    private const val F = 3
    private const val RUNS = 10
    private val NPU_MODELS = listOf("fp32", "a16w8", "a8w8")

    fun run(ctx: Context, log: (String) -> Unit) {
        val soc = if (Build.VERSION.SDK_INT >= 31) ", SoC ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else ""
        log("Thermal SR NPU probe (v6, ${W}x$H, $F frames): Android ${Build.VERSION.SDK_INT}$soc")
        val input = ctx.assets.open("$DIR/sr_test_in.f32").use { s ->
            val bb = ByteBuffer.wrap(s.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(bb.remaining()).also { bb.get(it) }
        }
        val ncnnLevels = ncnn(ctx, input, log)
        if (Build.VERSION.SDK_INT < 31) {
            log("NPU: needs Android 12 (API 31) or later — skipped")
            return
        }
        val io = JSONObject(ctx.assets.open("$DIR/thermal_sr_${H}x$W.json").bufferedReader().use { it.readText() })
        val libDir = ctx.applicationInfo.nativeLibraryDir
        val mtk = File(libDir).list()?.filter { it.startsWith("libLiteRt") }?.sorted()
        val env = try {
            Environment.create(mapOf(Environment.Option.DispatchLibraryDir to libDir,
                                     Environment.Option.CompilerPluginLibraryDir to libDir))
        } catch (e: Throwable) {
            log("LiteRT environment FAILED ${e.javaClass.simpleName}: ${e.message}  (libs: $mtk)")
            return
        }
        try {
            log("LiteRT accelerators: ${runCatching { env.getAvailableAccelerators() }.getOrElse { "? ${it.message}" }}" +
                "  (libs: $mtk)")
            val ref = runOne(ctx, env, io, "fp32", Accelerator.CPU, true, input, null, log)
            if (ref != null && ncnnLevels != null) {
                var s = 0.0; var mx = 0f
                for (i in ref.indices) { val d = abs(ref[i] * 255f - ncnnLevels[i]); s += d; if (d > mx) mx = d }
                log("  app's ncnn SR vs LiteRT CPU fp32: mean %.2f max %.1f levels (ncnn has the range guard)"
                    .format(s / ref.size, mx))
            }
            for (m in NPU_MODELS) runOne(ctx, env, io, m, Accelerator.NPU, true, input, ref, log)
            // whatever did not go fully onto the NPU: once more with the CPU taking the rest
            runOne(ctx, env, io, "fp32", Accelerator.NPU, false, input, ref, log)
        } finally {
            runCatching { env.close() }
        }
    }

    /** The app's own SR (ncnn, Vulkan when there is a GPU) on the same frames; its output
     *  through an identity palette = levels 0..255, range guard included. */
    private fun ncnn(ctx: Context, input: FloatArray, log: (String) -> Unit): FloatArray? {
        val u = NcnnUpscaler.open(ctx, W, H) ?: run { log("ncnn SR: no model"); return null }
        return try {
            val n = W * H
            val planes = List(F) { f -> FloatArray(n) { input[it * F + f] } }
            val lut = IntArray(256) { it }
            var img = u.render(planes[0], W, H, 0f, 1f, lut, planes.drop(1))
            val net = FloatArray(RUNS) {
                img = u.render(planes[0], W, H, 0f, 1f, lut, planes.drop(1))
                u.lastTimings()[1]
            }.sorted()
            log("ncnn SR (the app's, ${u.tier.name}${if (u.fromFiles) ", imported" else ""}) on " +
                (if (u.vulkan) "Vulkan" else "CPU") + ": network median %.1f ms, min %.1f".format(net[RUNS / 2], net[0]))
            FloatArray(img.px.size) { img.px[it].toFloat() }
        } catch (e: Throwable) {
            log("ncnn SR FAILED ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            u.close()
        }
    }

    /** One model on one accelerator ([strict]: no CPU fallback): timings and the output (0..1). */
    private fun runOne(ctx: Context, env: Environment, io: JSONObject, name: String, acc: Accelerator,
                       strict: Boolean, input: FloatArray, ref: FloatArray?, log: (String) -> Unit): FloatArray? {
        val tag = "$name on ${acc.name}${if (strict) "" else " + CPU fallback"}"
        val q = io.getJSONObject(name)
        var model: CompiledModel? = null
        return try {
            val t0 = System.nanoTime()
            val opts = CompiledModel.Options(acc)
            if (strict && acc != Accelerator.CPU) opts.disableAutoFallbackToCpu()
            model = CompiledModel.create(ctx.assets, "$DIR/thermal_sr_${H}x${W}_$name.tflite", opts, env)
            val createMs = ms(t0)
            val ins = model.createInputBuffers()
            val outs = model.createOutputBuffers()
            write(ins[0], q.getJSONObject("in"), input)
            val t1 = System.nanoTime()
            model.run(ins, outs)
            val firstMs = ms(t1)
            var native = 0f
            val times = FloatArray(RUNS) {
                val t = System.nanoTime()
                model.run(ins, outs)
                native += model.lastNativeInferenceDurationNanoseconds / 1e6f
                ms(t)
            }.sorted()
            val out = read(outs[0], q.getJSONObject("out"))
            val diff = ref?.let { r ->
                var s = 0.0; var mx = 0f
                for (i in r.indices) { val d = abs(out[i] - r[i]) * 255f; s += d; if (d > mx) mx = d }
                " | vs CPU fp32: mean %.2f max %.1f levels".format(s / r.size, mx)
            } ?: ""
            log("$tag: create %.0f ms, first run %.1f ms, median %.1f ms (min %.1f, native avg %.1f)%s"
                .format(createMs, firstMs, times[RUNS / 2], times[0], native / RUNS, diff))
            ins.forEach { runCatching { it.close() } }
            outs.forEach { runCatching { it.close() } }
            out
        } catch (e: Throwable) {
            log("$tag: FAILED ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            runCatching { model?.close() }
        }
    }

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1e6f

    /** Floats into the model's input type (quantized ones: round(x / scale) + zero point). */
    private fun write(b: TensorBuffer, t: JSONObject, x: FloatArray) {
        val s = t.getDouble("scale").toFloat()
        val z = t.getInt("zero_point")
        when (t.getString("dtype")) {
            "int8" -> b.writeInt8(ByteArray(x.size) { ((x[it] / s).roundToInt() + z).coerceIn(-128, 127).toByte() })
            "int16" -> b.writeInt16(ShortArray(x.size) { ((x[it] / s).roundToInt() + z).coerceIn(-32768, 32767).toShort() })
            else -> b.writeFloat(x)
        }
    }

    private fun read(b: TensorBuffer, t: JSONObject): FloatArray {
        val s = t.getDouble("scale").toFloat()
        val z = t.getInt("zero_point")
        return when (t.getString("dtype")) {
            "int8" -> b.readInt8().let { a -> FloatArray(a.size) { (a[it] - z) * s } }
            "int16" -> b.readInt16().let { a -> FloatArray(a.size) { (a[it] - z) * s } }
            else -> b.readFloat()
        }
    }
}
