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

    /** The value of [Look.srModel] that picks the model by speed ([autoModel]). */
    const val AUTO_MODEL = "auto"

    /** The models from the lightest to the sharpest, for [autoModel]. */
    val LIGHT_FIRST = listOf("v6l", "v6m", "v6", "v7")

    /** Set while [autoModel] or [cpuThreads] is timing the models (shown in the status bar). */
    @Volatile var timing = false; private set

    /**
     * CPU threads for ncnn: LIBRETHERM_SR_THREADS, else the fastest of a few counts for the
     * lite model on this machine, timed once and remembered — on a 4-core / 8-thread laptop
     * (i5-8250U) 2 threads beat 7 (40 ms against 80): a 160×120 frame is too small to share
     * across many.
     */
    val cpuThreads: Int by lazy {
        System.getenv("LIBRETHERM_SR_THREADS")?.toIntOrNull()?.let { return@lazy it.coerceIn(1, 64) }
        val n = Runtime.getRuntime().availableProcessors()
        val key = "threads|$n"
        Settings.srTimed(key)?.toIntOrNull()?.let { return@lazy it }
        val fallback = (n / 2).coerceIn(1, 4)
        val m = model("v6l").getOrNull() ?: return@lazy fallback
        timing = true
        try {
            val best = listOf(1, 2, 4, 6, (n - 1).coerceIn(1, 8)).distinct().filter { it <= n }
                .associateWith { c -> runCatching { timeRuns(m, CPU, c) }.getOrDefault(Float.MAX_VALUE) }
                .minByOrNull { it.value }?.takeIf { it.value < Float.MAX_VALUE }?.key ?: fallback
            Settings.setSrTimed(key, best.toString())
            best
        } finally { timing = false }
    }

    /** A model's AUTO device and its time there. */
    class Timed(val device: Int, val ms: Float)
    private val timed = HashMap<String, Timed>()

    /**
     * [name]'s AUTO device and time on it: a discrete GPU when there is one; with only an
     * integrated one, whichever of it and the CPU runs the model faster here — an old laptop's
     * iGPU can lose to its CPU (UHD 620: v6 231 ms against 106). Timed once per model and set
     * of devices, remembered (Settings.srTimed); null when the model can't run.
     */
    @Synchronized
    fun timedAuto(name: String): Timed? {
        timed[name]?.let { return it }
        val key = "auto|$name|" + gpus.joinToString("|") { it.name } + "|${Runtime.getRuntime().availableProcessors()}"
        Settings.srTimed(key)?.split('\t')?.takeIf { it.size == 2 }?.let { p ->
            val d = p[0].toIntOrNull(); val ms = p[1].toFloatOrNull()
            if (d != null && ms != null && (d == CPU || gpus.any { it.index == d })) return Timed(d, ms).also { timed[name] = it }
        }
        val m = model(name).getOrNull() ?: return null
        timing = true
        try {
            val def = if (gpus.isEmpty()) CPU else nativeDefaultGpu()
            val discrete = gpus.firstOrNull { it.index == def }?.kind == "discrete"
            val g = if (def == CPU) Float.MAX_VALUE else runCatching { timeRuns(m, def) }.getOrDefault(Float.MAX_VALUE)
            val c = if (discrete && g < Float.MAX_VALUE) Float.MAX_VALUE
                    else runCatching { timeRuns(m, CPU) }.getOrDefault(Float.MAX_VALUE)
            val t = when {
                g == Float.MAX_VALUE && c == Float.MAX_VALUE -> return null
                discrete && g < Float.MAX_VALUE -> Timed(def, g)
                c <= g -> Timed(CPU, c)
                else -> Timed(def, g)
            }
            Settings.setSrTimed(key, "${t.device}\t${t.ms}")
            timed[name] = t
            return t
        } finally { timing = false }
    }

    /** The timings made so far ([timedAuto]), lightest model first. */
    @Synchronized
    fun knownTimes(): List<Pair<String, Timed>> = LIGHT_FIRST.mapNotNull { n -> timed[n]?.let { n to it } }

    /**
     * AUTO quality: the sharpest model that runs within [budgetMs] on its AUTO device —
     * timed from the lightest up, stopping at the first that is too slow (a sharper one only
     * takes longer); the lightest when none fits.
     */
    fun autoModel(budgetMs: Float): String {
        var pick = LIGHT_FIRST.first()
        for (name in LIGHT_FIRST) {
            val t = timedAuto(name) ?: break
            if (t.ms > budgetMs) break
            pick = name
        }
        return pick
    }

    class Model(val name: String, val param: File, val bin: File, val frames: Int, val inCh: Int)

    /** [Look.srModel]'s values and their files' base names, sharpest (and slowest) first: the
     *  phone's NPU model, then the phone's v6 and its medium (48) and lite (32) versions. */
    val MODELS = linkedMapOf("v7" to "thermal_v7_160x120_fp16", "v6" to "thermal_160x120_fp16",
                             "v6m" to "thermal_v6medium_160x120_fp16", "v6l" to "thermal_v6lite_160x120_fp16")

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
    class Session(val model: Model, choice: Int, threads: Int = -1) : AutoCloseable {
        val gpu: Int = when {
            choice == CPU -> CPU
            choice >= 0 && gpus.any { it.index == choice } -> choice
            else -> if (gpus.isEmpty()) CPU else nativeDefaultGpu()
        }
        val device: String = gpus.firstOrNull { it.index == gpu }?.name ?: "CPU"
        private var h = nativeInit(model.param.path, model.bin.path, gpu,
                                   if (gpu != CPU) 1 else if (threads > 0) threads else cpuThreads)
        val threads: Int = if (gpu != CPU) 0 else if (threads > 0) threads else cpuThreads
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

        /** The last run's input fill, network and palette + copy-out, ms. */
        fun timings(): FloatArray { nativeTimings(h, t); return t.copyOf() }

        override fun close() { if (h != 0L) { nativeRelease(h); h = 0L } }
    }

    /** [AUTO]'s device for [model] ([timedAuto]); the CPU when it can't be timed. */
    fun autoChoice(model: Model): Int = timedAuto(model.name)?.device ?: CPU

    /** `--sr-bench [runs] [w h]`: each model's net time on the CPU (and each GPU), median and
     *  90th percentile of [runs] after three warm-ups, with the history a live view has. */
    fun bench(args: List<String>) {
        val runs = args.getOrNull(0)?.toIntOrNull() ?: 20
        val w = args.getOrNull(1)?.toIntOrNull() ?: 160; val h = args.getOrNull(2)?.toIntOrNull() ?: 120
        val f = FloatArray(w * h) { i -> 20f + (i * 7919 % 97) / 10f }
        val hist = listOf(f.copyOf(), f.copyOf())
        val lut = IntArray(256) { it }
        println("SR bench ${w}×$h, $runs runs, CPU threads $cpuThreads")
        for (dev in listOf(CPU) + gpus.map { it.index }) for (name in MODELS.keys) {
            val mr = model(name)
            val m = mr.getOrNull() ?: run { println("$name: ${mr.exceptionOrNull()?.message}"); null } ?: continue
            runCatching {
                Session(m, dev).use { s ->
                    repeat(3) { s.run(f, hist, w, h, 20f, 30f, lut) }
                    val t = FloatArray(runs) { s.run(f, hist, w, h, 20f, 30f, lut); s.netMs() }.sorted()
                    println("%-4s %-34s median %6.1f ms  p90 %6.1f ms".format(name, s.device, t[runs / 2], t[(runs * 9) / 10]))
                }
            }.onFailure { println("$name on $dev: ${it.message}") }
        }
    }

    /** The model's time on [gpu] with [threads] CPU threads, ms: the median of five runs after
     *  two warm-ups, a 160×120 frame with a live view's history. */
    private fun timeRuns(model: Model, gpu: Int, threads: Int = -1): Float = Session(model, gpu, threads).use { s ->
        val w = 160; val h = 120
        val f = FloatArray(w * h) { i -> 20f + (i * 7919 % 97) / 10f }
        val hist = listOf(f.copyOf(), f.copyOf())
        val lut = IntArray(256) { it }
        repeat(2) { s.run(f, hist, w, h, 20f, 30f, lut) }
        FloatArray(5) { s.run(f, hist, w, h, 20f, 30f, lut); s.netMs() }.sorted()[2]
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
