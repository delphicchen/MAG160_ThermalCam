package com.magnity.viewer.pipeline

import android.content.Context
import android.util.Log
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AI 對齊's net (search32d, [NcnnAlignNet]) with its two encoders on the NPU through LiteRT.
 *
 * The encoders are 277 M MACs of plain convolutions — the NPU's work. What follows them
 * (normalise every feature cell, correlate the thermal map with the visible window at the
 * 11 × 15 shifts, softmax, soft-argmax: 3 M MACs) is no NPU's kind of op and runs on the
 * CPU in [nativeMatch] (ncnn_align_net.cpp). Same inputs and answer as [NcnnAlignNet.run].
 *
 * Model: fusion_train/scripts/export_align_litert.py → `assets/npu/align_30x40_fp32.tflite`
 * (BN folded: CONV_2D, DEPTHWISE_CONV_2D, ADD, PAD) and its constants in the `.json`;
 * Snapdragon: compiled ahead of time per SoC by tools/qnn_prepare.py,
 * `npu/qnn/align_30x40_fp32_<SOC>.tflite`. The NPU may run it in fp16: 6e-4 of the shift at
 * most on the phone dumps (fp16 emulated), well inside [MAX_SHIFT_DIFF].
 *
 * Align thread only (ViewerViewModel), which checks it against ncnn with [compare] before use.
 */
class LiteRtAlign private constructor(
    private val model: CompiledModel,
    private val k: Consts,
) : AutoCloseable {

    private class Consts(j: JSONObject) {
        val fh = j.getInt("fh"); val fw = j.getInt("fw")
        val ry = j.getInt("ry"); val rx = j.getInt("rx")
        val c = j.getInt("c"); val temp = j.getDouble("temp").toFloat()
        val sig: String = j.getString("signature")
        val tIn: String = j.getString("t_input"); val vIn: String = j.getString("v_input")
        val ftOut: String = j.getString("ft_output"); val fvOut: String = j.getString("fv_output")
    }

    private val tBuf = model.createInputBuffer(k.tIn, k.sig)
    private val vBuf = model.createInputBuffer(k.vIn, k.sig)
    private val ftBuf = model.createOutputBuffer(k.ftOut, k.sig)
    private val fvBuf = model.createOutputBuffer(k.fvOut, k.sig)
    private val ins = mapOf(k.tIn to tBuf, k.vIn to vBuf)
    private val outs = mapOf(k.ftOut to ftBuf, k.fvOut to fvBuf)
    private val ts = FloatArray(NcnnAlignNet.T_W * NcnnAlignNet.T_H)
    private val vs = FloatArray(NcnnAlignNet.V_W * NcnnAlignNet.V_H)
    private var timeMs = 0f
    private var npuMs = 0f

    /** [ddx, ddy, confidence] of the last [run]. */
    val lastOut = FloatArray(3)

    /** The whole run (standardise, NPU, read back, match); the NPU's part of it. */
    fun lastMs(): Float = timeMs
    fun lastNpuMs(): Float = npuMs

    /** As [NcnnAlignNet.run]: [ddx, ddy, confidence], or null on failure. */
    fun run(tField: FloatArray, vLuma: FloatArray): FloatArray? {
        val t0 = System.nanoTime()
        standardise(tField, ts)
        standardise(vLuma, vs)
        tBuf.writeFloat(ts)
        vBuf.writeFloat(vs)
        val t1 = System.nanoTime()
        model.run(ins, outs, k.sig)
        val t2 = System.nanoTime()
        NpuClock.add(t2 - t1)
        val ft = ftBuf.readFloat()
        val fv = fvBuf.readFloat()
        if (ft.size != k.fh * k.fw * k.c || fv.size != (k.fh + 2 * k.ry) * (k.fw + 2 * k.rx) * k.c) {
            Log.w(TAG, "align NPU: features ${ft.size} / ${fv.size}, not the model's")
            return null
        }
        val ok = nativeMatch(ft, fv, k.fh, k.fw, k.ry, k.rx, k.c, k.temp, lastOut)
        npuMs = (t2 - t1) / 1e6f
        timeMs = (System.nanoTime() - t0) / 1e6f
        return if (ok && lastOut.all { it.isFinite() }) lastOut else null
    }

    override fun close() {
        listOf(tBuf, vBuf, ftBuf, fvBuf).forEach { runCatching { it.close() } }
        runCatching { model.close() }
    }

    /** ncnn_align_net.cpp: L2-normalise, correlate, softmax, soft-argmax → [out] (3). */
    private external fun nativeMatch(ft: FloatArray, fv: FloatArray, fh: Int, fw: Int, ry: Int, rx: Int,
                                     c: Int, temp: Float, out: FloatArray): Boolean

    companion object {
        private const val TAG = "MagViewer"
        private const val NAME = "align_30x40_fp32"
        /** The check against ncnn: shift (footprint fractions) and confidence. fp16 on the NPU
         *  costs 6e-4 / 5e-4 at most; a broken run is off by tenths. */
        private const val MAX_SHIFT_DIFF = 0.005f
        private const val MAX_CONF_DIFF = 0.02f

        init { System.loadLibrary("magviewer_ncnn") }

        /** What the app's AI 對齊 made of the NPU, for the AI speed test. */
        @Volatile var verdict = ""

        private fun asset() = if (LiteRtSr.vendor == LiteRtSr.Vendor.QUALCOMM) "npu/qnn/${NAME}_${LiteRtSr.soc}.tflite"
                              else "npu/$NAME.tflite"

        /** The encoders compiled for this phone's NPU, or null (no NPU, no model, compile failed:
         *  the reason in [why]). Most of a second the first time. */
        fun open(ctx: Context, why: (String) -> Unit = {}): LiteRtAlign? {
            if (runCatching { ctx.assets.open(asset()).close() }.isFailure) {
                why("no model for this phone (${asset()})"); return null
            }
            if (!LiteRtSr.npuAvailable(ctx)) { why("no NPU runtime"); return null }
            var model: CompiledModel? = null
            return try {
                val k = Consts(JSONObject(ctx.assets.open("npu/$NAME.json").bufferedReader().use { it.readText() }))
                val t0 = System.nanoTime()
                model = CompiledModel.create(ctx.assets, asset(), LiteRtSr.options(), LiteRtSr.environment(ctx))
                LiteRtAlign(model, k).also {
                    Log.i(TAG, "align encoders compiled for the NPU in %.0f ms".format((System.nanoTime() - t0) / 1e6))
                }
            } catch (e: Throwable) {
                runCatching { model?.close() }
                why("compile failed: ${e.message}")
                null
            }
        }

        /** A fixed test pair: a smooth pattern in the thermal crop and the same pattern in the
         *  visible window, at its density (2×) and inside its margins — something to match. */
        private fun testPair(): Pair<FloatArray, FloatArray> {
            fun f(x: Float, y: Float) = sin(0.7f * x + 0.3f * y) + cos(0.4f * x - 0.9f * y) + 0.5f * sin(0.23f * x * y / 7f)
            val t = FloatArray(NcnnAlignNet.T_W * NcnnAlignNet.T_H) { i ->
                f((i % NcnnAlignNet.T_W).toFloat(), (i / NcnnAlignNet.T_W).toFloat())
            }
            val v = FloatArray(NcnnAlignNet.V_W * NcnnAlignNet.V_H) { i ->
                // window pixel centre → thermal pixel: 28 / 20 px margins, two per thermal pixel
                f(((i % NcnnAlignNet.V_W) - 28.5f) / 2f, ((i / NcnnAlignNet.V_W) - 20.5f) / 2f)
            }
            return t to v
        }

        /** [npu] against [ncnn] on the test pair: null when it may be used, else why not;
         *  [note] gets the figures either way. Three runs each, the best time of the last two. */
        fun compare(npu: LiteRtAlign, ncnn: NcnnAlignNet, note: (String) -> Unit): String? {
            val (t, v) = testPair()
            var a: FloatArray? = null; var b: FloatArray? = null
            var npuMs = Float.MAX_VALUE; var npuNet = 0f; var cpuMs = Float.MAX_VALUE
            for (i in 0 until 3) {
                a = npu.run(t, v)?.copyOf()
                if (i > 0 && a != null && npu.lastMs() < npuMs) { npuMs = npu.lastMs(); npuNet = npu.lastNpuMs() }
                b = ncnn.run(t, v)?.copyOf()
                if (i > 0 && b != null) cpuMs = minOf(cpuMs, ncnn.lastMs())
            }
            if (a == null) return "no answer from the NPU"
            if (b == null) return "no answer from ncnn"
            val ds = maxOf(abs(a[0] - b[0]), abs(a[1] - b[1]))
            val dc = abs(a[2] - b[2])
            note("%.1f ms (NPU %.1f) vs ncnn CPU %.1f ms; off by %.4f shift, %.3f confidence (match %.3f, %.3f @ %.2f)"
                .format(npuMs, npuNet, cpuMs, ds, dc, b[0], b[1], b[2]))
            return when {
                ds > MAX_SHIFT_DIFF || dc > MAX_CONF_DIFF -> "off ncnn by %.4f shift / %.3f confidence".format(ds, dc)
                npuMs >= cpuMs -> "slower than ncnn (%.1f vs %.1f ms)".format(npuMs, cpuMs)
                else -> null
            }
        }

        /** (x − mean) / sqrt(var + 1e-4), as the net's _std. */
        private fun standardise(x: FloatArray, out: FloatArray) {
            var m = 0.0
            for (a in x) m += a
            m /= x.size
            var s = 0.0
            for (a in x) { val d = a - m; s += d * d }
            val inv = (1.0 / sqrt(s / x.size + 1e-4)).toFloat()
            val mf = m.toFloat()
            for (i in x.indices) out[i] = (x[i] - mf) * inv
        }
    }
}

/** Time this app's NPU models spend running (Thermal SR and AI 對齊), for the Debug
 *  overlay's NPU share ([com.magnity.viewer.ui.SystemLoad]). */
object NpuClock {
    private val busy = java.util.concurrent.atomic.AtomicLong()
    fun add(ns: Long) { busy.addAndGet(ns) }
    fun total(): Long = busy.get()
}
