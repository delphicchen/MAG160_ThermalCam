package com.magnity.desktop

import java.io.File

/**
 * The phone's Thermal SR model on the PC (native/sr/ltsr_jni.cpp: ncnn, the phone's range
 * guard): on a Vulkan GPU — Intel, AMD or NVIDIA — or on the CPU. In the jar under /sr/:
 * v6, the model the phone APK carries for ncnn (app/src/main/assets/model), and v7, the
 * phone's NPU model (sr_train/PLAN_V7.md) converted to ncnn (desktop/models/sr/): sharper,
 * about three times the work — for a discrete GPU.
 */
object ThermalSr {
    class Gpu(val index: Int, val name: String, val kind: String)

    /** [Look.srGpu]: ncnn's pick (the discrete GPU first), or the CPU. */
    const val AUTO = -2
    const val CPU = -1

    val loaded: Result<Unit> by lazy {
        runCatching { System.load(NativeFiles.extract(if (NativeFiles.windows) "ltsr.dll" else "libltsr.so").absolutePath) }
    }

    /** The Vulkan devices (probed once: the instance takes a moment); empty without a driver. */
    val gpus: List<Gpu> by lazy {
        if (loaded.isFailure) emptyList() else runCatching {
            nativeGpus().mapNotNull { s ->
                val p = s.split('\t')
                p.getOrNull(0)?.toIntOrNull()?.let { Gpu(it, p.getOrElse(1) { "?" }, p.getOrElse(2) { "" }) }
            }.filter { it.kind != "cpu" }   // llvmpipe and the like: Vulkan on the CPU, slower than ncnn's own
        }.getOrDefault(emptyList())
    }

    class Model(val name: String, val param: File, val bin: File, val frames: Int, val inCh: Int)

    /** [Look.srModel]'s values and their files' base names. */
    val MODELS = linkedMapOf("v6" to "thermal_160x120_fp16", "v7" to "thermal_v7_160x120_fp16")

    private val models = HashMap<String, Result<Model>>()

    /** A bundled model ([MODELS]; v6 for an unknown name), on disk for ncnn. */
    @Synchronized
    fun model(name: String): Result<Model> {
        val key = if (name in MODELS) name else "v6"
        return models.getOrPut(key) { load(key, MODELS.getValue(key)) }
    }

    private fun load(name: String, base: String): Result<Model> =
        runCatching {
            val dir = File(NativeFiles.cacheHome, "LibreTherm/sr")
            fun res(name: String): File {
                val bytes = ThermalSr::class.java.getResourceAsStream("/sr/$name")?.use { it.readBytes() }
                    ?: error("this build has no SR model ($name)")
                val f = File(dir, name)
                if (!f.isFile || !f.readBytes().contentEquals(bytes)) { dir.mkdirs(); f.writeBytes(bytes) }
                return f
            }
            val param = res("$base.param")
            val bin = res("$base.bin")
            val frames = paramFrames(param.readText())
            Model(name, param, bin, frames, if (frames > 1) frames else 3)
        }

    /** One model on one device; [run] from one thread. */
    class Session(val model: Model, choice: Int) : AutoCloseable {
        val gpu: Int = when {
            choice == CPU -> CPU
            choice >= 0 && gpus.any { it.index == choice } -> choice
            else -> if (gpus.isEmpty()) CPU else nativeDefaultGpu()
        }
        val device: String = gpus.firstOrNull { it.index == gpu }?.name ?: "CPU"
        private var h = nativeInit(model.param.path, model.bin.path, gpu,
                                   (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 8))
        private var out = IntArray(0)
        private var stack = FloatArray(0)
        private val t = FloatArray(3)

        init { if (h == 0L) throw IllegalStateException(nativeLastError()) }

        /** [field] (°C) and the fields before it, newest first → palette-mapped ARGB at ×4,
         *  this session's buffer, valid until the next call. */
        fun run(field: FloatArray, history: List<FloatArray>, w: Int, hh: Int, lo: Float, hi: Float, lut: IntArray): IntArray {
            val n = w * hh
            if (out.size != n * 16) out = IntArray(n * 16)
            val past = history.filter { it.size == n }.take(model.frames - 1)
            val input = if (past.isEmpty()) field else {
                if (stack.size != model.frames * n) stack = FloatArray(model.frames * n)
                field.copyInto(stack, 0, 0, n)
                past.forEachIndexed { i, f -> f.copyInto(stack, (i + 1) * n, 0, n) }
                stack
            }
            check(nativeRun(h, input, 1 + past.size, w, hh, lo, hi, lut, model.inCh, out)) { nativeLastError() }
            return out
        }

        /** The last run's network time, ms. */
        fun netMs(): Float { nativeTimings(h, t); return t[1] }

        override fun close() { if (h != 0L) { nativeRelease(h); h = 0L } }
    }

    /**
     * [AUTO]'s device: a discrete GPU when there is one; with only an integrated one (or a
     * virtual one), whichever of it and the CPU runs the model faster here — an old laptop's
     * iGPU can lose to its CPU (UHD 620: 220 ms against 93). Timed once, remembered per set of
     * devices (Settings.srAutoPick).
     */
    fun autoChoice(model: Model): Int {
        if (gpus.isEmpty()) return CPU
        val def = nativeDefaultGpu()
        if (gpus.firstOrNull { it.index == def }?.kind == "discrete") return def
        val key = model.name + "|" + gpus.joinToString("|") { it.name }
        Settings.srAutoPick?.split('\t')?.takeIf { it.size == 2 && it[0] == key }?.get(1)?.toIntOrNull()?.let { return it }
        val g = runCatching { timeRuns(model, def) }.getOrDefault(Float.MAX_VALUE)
        val c = runCatching { timeRuns(model, CPU) }.getOrDefault(Float.MAX_VALUE)
        val pick = if (c < g) CPU else def
        Settings.srAutoPick = "$key\t$pick"
        return pick
    }

    /** The model's time on [gpu], ms: the best of three runs after two warm-ups, 160×120. */
    private fun timeRuns(model: Model, gpu: Int): Float = Session(model, gpu).use { s ->
        val w = 160; val h = 120
        val f = FloatArray(w * h) { i -> 20f + (i * 7919 % 97) / 10f }
        val lut = IntArray(256) { it }
        var best = Float.MAX_VALUE
        repeat(5) { i -> s.run(f, emptyList(), w, h, 20f, 30f, lut); if (i >= 2) best = minOf(best, s.netMs()) }
        best
    }

    /** Frames a model takes: its first Convolution's input channels when the input blob is
     *  `frames` (v6), else 1 — the phone's ncnnParamFrames. */
    internal fun paramFrames(param: String): Int {
        val input = param.lineSequence().firstOrNull { it.startsWith("Input") } ?: return 1
        if (input.trim().split(Regex("\\s+")).lastOrNull() != "frames") return 1
        val conv = param.lineSequence().firstOrNull { it.startsWith("Convolution") } ?: return 1
        val kv = conv.split(Regex("\\s+")).mapNotNull { t -> t.split('=').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        val outCh = kv["0"]?.toIntOrNull()?.takeIf { it > 0 } ?: return 1
        val kw = kv["1"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        val kh = kv["11"]?.toIntOrNull()?.takeIf { it > 0 } ?: kw
        val weights = kv["6"]?.toIntOrNull() ?: return 1
        return (weights / (outCh * kw * kh)).coerceIn(1, 8)
    }

    private external fun nativeGpus(): Array<String>
    private external fun nativeDefaultGpu(): Int
    private external fun nativeLastError(): String
    private external fun nativeInit(param: String, bin: String, gpu: Int, threads: Int): Long
    private external fun nativeRelease(h: Long)
    private external fun nativeTimings(h: Long, out: FloatArray)
    private external fun nativeRun(h: Long, field: FloatArray, planes: Int, w: Int, hh: Int, lo: Float, hi: Float,
                                   lut: IntArray, inCh: Int, out: IntArray): Boolean
}
