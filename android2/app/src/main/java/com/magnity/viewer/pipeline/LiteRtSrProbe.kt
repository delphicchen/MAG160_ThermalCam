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
 * Thermal SR on the NPU (android2/PLAN_NPU_SR.md): the end of the AI speed test.
 *
 * The NPU's SR, v7, as LiteRT models (`assets/npu/`, made by sr_train/scripts/export_litert.py
 * --pth; sr_train/PLAN_V7.md), fixed 1×h×w×3 (NHWC, frames newest first) → 1×4h×4w×1: the
 * landscape 160×120 and the portrait 120×160 (what the app runs on a turned picture), fp32.
 * The int8 / int16 ones (a8w8, a16w8) and the v7 size-timing models were dropped after
 * test15 / test16; their names stay listed and are skipped when not bundled. The ncnn SR it
 * is timed against is still v6. On one real MAG160 frame (`sr_test_in.f32`, landscape) it times the
 * app's own ncnn SR, LiteRT on the CPU (fp32: the reference) and each model on the NPU with
 * the CPU fallback off — so a model that does not fully go onto the NPU fails instead of
 * quietly running partly on the CPU — and compares every output with the reference, in
 * 8-bit levels. It also says what the app's own SR made of the NPU ([LiteRtSr.verdicts]).
 *
 * Snapdragon (stage 2): the NPU runs the models compiled ahead of time for this SoC
 * (`npu/qnn/<name>_<SOC>.tflite`, fp32 only) — once per HTP performance mode — and the CPU
 * reference the plain ones; a SoC without compiled models is said so and skipped.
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
    /** The CPU reference is slow (test13: 430 ms) and its time is not the point. */
    private const val CPU_RUNS = 2
    private val NPU_MODELS = listOf("fp32", "a16w8", "a8w8")
    private val FLOAT_IO = JSONObject("{\"dtype\":\"float32\",\"scale\":0,\"zero_point\":0}")

    fun run(ctx: Context, log: (String) -> Unit) {
        val soc = if (Build.VERSION.SDK_INT >= 31)
            ", SoC ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL} (NPU runtime: ${LiteRtSr.vendor?.litert ?: "none"})" else ""
        log("Thermal SR NPU probe (v7, ${W}x$H, $F frames): Android ${Build.VERSION.SDK_INT}$soc")
        val input = ctx.assets.open("$DIR/sr_test_in.f32").use { s ->
            val bb = ByteBuffer.wrap(s.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(bb.remaining()).also { bb.get(it) }
        }
        val ncnnLevels = ncnn(ctx, input, log)
        if (Build.VERSION.SDK_INT < 31) {
            log("NPU: needs Android 12 (API 31) or later — skipped")
            return
        }
        val io = JSONObject(ctx.assets.open("$DIR/thermal_sr_${W}x$H.json").bufferedReader().use { it.readText() })
        val libDir = ctx.applicationInfo.nativeLibraryDir
        val npuLibs = { d: String? ->
            File(d ?: libDir).list()?.filter { it.startsWith("libLiteRt") || it.startsWith("libQnn") || it.startsWith("libqc_") }
                ?.sorted()
        }
        // the app's own environment (its SR may be using it): shared, not closed here
        val env = LiteRtSr.environment(ctx) ?: run {
            log("LiteRT environment FAILED or no NPU runtime (logcat has why)  (libs: ${npuLibs(null)})")
            return
        }
        val mtk = npuLibs(LiteRtSr.runtimeDir)
        log("LiteRT accelerators: ${runCatching { env.getAvailableAccelerators() }.getOrElse { "? ${it.message}" }}" +
            "  (libs: $mtk)")
        log("App's Thermal SR on the NPU: " + LiteRtSr.verdicts.entries.joinToString("; ") { "${it.key} ${it.value}" }
            .ifEmpty { "not tried yet (it is, with Thermal SR on and the full model)" })
        log("App's AI align on the NPU: " + LiteRtAlign.verdict.ifEmpty { "not tried yet (it is, in AI 對齊 + SR)" })
        alignCheck(ctx, log)
        val land = Model(W, H, io)
        val ref = runOne(ctx, env, land, "fp32", Accelerator.CPU, true, input, null, log, CPU_RUNS)
        if (ref != null && ncnnLevels != null) {
            var s = 0.0; var mx = 0f
            for (i in ref.indices) {
                val d = abs(ref[i].coerceIn(0f, 1f) * 255f - ncnnLevels[i]); s += d; if (d > mx) mx = d
            }
            log("  app's ncnn SR (v6) vs LiteRT CPU fp32 (v7): mean %.2f max %.1f levels (ncnn has the range guard)"
                .format(s / ref.size, mx))
        }
        val npuModels = NPU_MODELS.filter { has(ctx, path(land, it, Accelerator.NPU)) }
        if (npuModels.isEmpty()) {
            log("NPU: no model compiled for this SoC (${LiteRtSr.soc}) — ${path(land, "fp32", Accelerator.NPU)} missing")
            return
        }
        var failed = npuModels.count { runOne(ctx, env, land, it, Accelerator.NPU, true, input, ref, log) == null }
        if (LiteRtSr.vendor == LiteRtSr.Vendor.QUALCOMM) {
            // the app runs SUSTAINED_HIGH_PERFORMANCE (LiteRtSr.options); the plain run above is DEFAULT
            for (mode in listOf(CompiledModel.QualcommOptions.HtpPerformanceMode.SUSTAINED_HIGH_PERFORMANCE,
                                CompiledModel.QualcommOptions.HtpPerformanceMode.BURST))
                runOne(ctx, env, land, "fp32", Accelerator.NPU, true, input, ref, log, qc = mode)
        }
        // the portrait model, the frame turned (what the app runs on a turned picture)
        val port = Model(H, W, JSONObject().put("fp32", JSONObject().put("in", FLOAT_IO).put("out", FLOAT_IO)))
        val turned = FloatArray(input.size).also { t ->
            for (y in 0 until H) for (x in 0 until W) for (c in 0 until F) t[(x * H + y) * F + c] = input[(y * W + x) * F + c]
        }
        val pref = runOne(ctx, env, port, "fp32", Accelerator.CPU, true, turned, null, log, CPU_RUNS)
        if (runOne(ctx, env, port, "fp32", Accelerator.NPU, true, turned, pref, log) == null) failed++
        // whatever did not go fully onto the NPU: once more with the CPU taking the rest
        if (failed > 0) runOne(ctx, env, land, "fp32", Accelerator.NPU, false, input, ref, log)
        // model sizes timed with filler weights (`timing_*`, none bundled since v7 shipped):
        // their speed only (MediaTek: compiled on the phone)
        val timing = if (LiteRtSr.vendor == LiteRtSr.Vendor.QUALCOMM) emptyList() else
            ctx.assets.list(DIR).orEmpty().filter { it.startsWith("timing_") && it.endsWith("_fp32.tflite") }.sorted()
        if (timing.isNotEmpty()) log("candidate sizes (weights are filler: time only):")
        for (f in timing) {
            val m = Model(W, H, port.io, f.removeSuffix("_${W}x${H}_fp32.tflite"))
            runOne(ctx, env, m, "fp32", Accelerator.NPU, true, input, null, log)
        }
    }

    /** One model file set: frame [w] × [h], its I/O types (export_litert.py's json) and the
     *  file names' prefix. */
    private class Model(val w: Int, val h: Int, val io: JSONObject, val prefix: String = "thermal_sr")

    /** The model file for [acc]: Snapdragon's NPU takes the one compiled for this SoC. */
    private fun path(m: Model, name: String, acc: Accelerator) =
        if (acc == Accelerator.NPU && LiteRtSr.vendor == LiteRtSr.Vendor.QUALCOMM)
            "$DIR/qnn/${m.prefix}_${m.w}x${m.h}_${name}_${LiteRtSr.soc}.tflite"
        else "$DIR/${m.prefix}_${m.w}x${m.h}_$name.tflite"

    private fun has(ctx: Context, asset: String) = runCatching { ctx.assets.open(asset).close() }.isSuccess

    /** AI 對齊's encoders on the NPU against its ncnn net, as the app checks them, on
     *  instances of its own (the app's align thread may be using its pair). */
    private fun alignCheck(ctx: Context, log: (String) -> Unit) {
        var why = ""
        val t0 = System.nanoTime()
        val npu = LiteRtAlign.open(ctx) { why = it } ?: run { log("AI align on the NPU: $why"); return }
        val compileMs = ms(t0)
        val net = NcnnAlignNet.open(ctx) ?: run { npu.close(); log("AI align: no ncnn net"); return }
        try {
            var note = ""
            val refused = LiteRtAlign.compare(npu, net) { note = it }
            log("AI align on the NPU: compiled in %.0f ms; $note — ${refused ?: "passes"}".format(compileMs))
        } catch (e: Throwable) {
            log("AI align on the NPU FAILED ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            npu.close(); net.close()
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
    private fun runOne(ctx: Context, env: Environment, m: Model, name: String, acc: Accelerator,
                       strict: Boolean, input: FloatArray, ref: FloatArray?, log: (String) -> Unit,
                       runs: Int = RUNS, qc: CompiledModel.QualcommOptions.HtpPerformanceMode? = null): FloatArray? {
        val tag = (if (m.prefix == "thermal_sr") "" else m.prefix.removePrefix("timing_") + " ") +
            "${m.w}x${m.h} $name on ${acc.name}${qc?.let { " $it" } ?: ""}${if (strict) "" else " + CPU fallback"}"
        val q = m.io.getJSONObject(name)
        var model: CompiledModel? = null
        return try {
            val t0 = System.nanoTime()
            val opts = CompiledModel.Options(acc)
            if (strict && acc != Accelerator.CPU) opts.disableAutoFallbackToCpu()
            if (qc != null) opts.qualcommOptions = CompiledModel.QualcommOptions(htpPerformanceMode = qc)
            model = CompiledModel.create(ctx.assets, path(m, name, acc), opts, env)
            val createMs = ms(t0)
            val ins = model.createInputBuffers()
            val outs = model.createOutputBuffers()
            write(ins[0], q.getJSONObject("in"), input)
            val t1 = System.nanoTime()
            model.run(ins, outs)
            val firstMs = ms(t1)
            var native = 0f
            val times = FloatArray(runs) {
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
                .format(createMs, firstMs, times[runs / 2], times[0], native / runs, diff))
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
