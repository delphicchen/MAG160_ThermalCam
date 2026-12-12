package com.magnity.viewer.pipeline

import android.content.Context
import android.util.Log
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Thermal super-resolution through ncnn + Vulkan (fp16).
 *
 * The model is trained by `sr_train/`. A model in the app's external files dir wins over
 * the one built into the APK (`assets/model/`), which is how you try a new model without
 * rebuilding: the drawer's "Load SR model" imports a package ([importPackage] — the zip
 * of `thermal_<w>x<h>_fp16.param/.bin` that sr_train's Colab export produces), or push
 * the files by hand:
 *
 *   adb push thermal_120x160_fp16.param /sdcard/Android/data/io.github.delphicchen.openthermal/files/model/
 *   adb push thermal_120x160_fp16.bin   /sdcard/Android/data/io.github.delphicchen.openthermal/files/model/
 *
 * Files are named per input size (the portrait default is 120×160, the unrotated frame
 * 160×120), but the exported SRVGG graph has no fixed shape (no input size, ×4 Interp), so
 * when nothing matches a frame size — a Tiny2C's 256×192 — the built-in model runs on it.
 *
 * Both model generations run: the first release is 3-channel (the grey field replicated
 * into R=G=B, the outputs averaged), the v2 recipe 1-channel. Which one is read from the
 * `.param` when the model loads ([ncnnParamInputChannels]).
 *
 * Models come in sizes ([SrTier]: full 64/10, medium 48/10, lite 32/10), each with its own
 * files dir; the user picks one, and a lighter one runs cooler on any phone.
 *
 * v6 models take several frames ([frames] > 1): the current field and the ones before it
 * (sr_train/PLAN_V6.md). They are told apart by their input blob, `frames` instead of
 * `data` — the frame count alone would look like the first release's RGB input.
 *
 * Like [Anime4kGpu], inference runs on whatever thread calls [render]; ncnn has no
 * per-thread context of its own, and the ViewModel's render thread is the only caller.
 *
 * With an NPU ([open]'s `useNpu`; android2/PLAN_NPU_SR.md) the bundled full model runs there
 * instead, through [LiteRtSr], when it passes a check the first time for its frame shape: it
 * must draw what ncnn draws and be faster. The normalisation, range guard and palette stay
 * here, and ncnn stays loaded: should the NPU fail on a frame, ncnn takes over for good.
 */
class NcnnUpscaler private constructor() : AutoCloseable {

    private var handle = 0L
    var vulkan = false; private set
    /** The network's input channels: 1, 3 (the first release's RGB), or the frame count. */
    var inChannels = 3; private set
    /** Fields the network takes, current first: 1, or N for a v6 multi-frame model. */
    var frames = 1; private set
    /** Loaded from the external files dir (an imported or pushed model), not the APK. */
    var fromFiles = false; private set
    /** The size of the loaded model, read from its `.param`. */
    var tier = SrTier.FULL; private set
    private val timings = FloatArray(3)
    private var out = IntArray(0)
    /** The NPU model, when this upscaler runs on it ([npu]); its frame shape. */
    private var npuSr: LiteRtSr? = null
    private var npuW = 0
    private var npuH = 0
    private var nhwc = FloatArray(0)
    private var npuNetMs = 0f
    private var lastOnNpu = false
    /** The network runs on the NPU (LiteRT), not ncnn. */
    val npu: Boolean get() = npuSr != null
    /** The NPU's network (v6 / v7, see [LiteRtSr]); "" when on ncnn. */
    val npuModel: String get() = npuSr?.modelName ?: ""

    companion object {
        private const val TAG = "MagViewer"
        /** The NPU check: at most this far from ncnn, mean 8-bit levels, and at most this
         *  share of ncnn's time per frame. At 160×120 the NPU runs v7 and ncnn v6, so the
         *  two differ by the models too: 0.77 levels on the check's frames in PyTorch (v6
         *  against v6 on the NPU was 0.03 in test14, as at a Tiny's 256×192). A broken NPU
         *  result is tens of levels off. */
        private const val NPU_MAX_DIFF = 2.5f
        private const val NPU_MAX_TIME_SHARE = 0.9f

        init {
            System.loadLibrary("magviewer_ncnn")
        }

        /** `<files>/model` for the full model (as before tiers), `<files>/model-lite` … */
        fun modelDir(ctx: Context, tier: SrTier = SrTier.FULL): File =
            File(ctx.getExternalFilesDir(null), tier.dir)

        /** Input sizes ("120x160", …) with a complete model of [tier] in the files dir. */
        fun importedSizes(ctx: Context, tier: SrTier): List<String> =
            SrModelFiles.importedSizes(modelDir(ctx, tier))

        /** Install a model package into its tier's dir; see [SrModelFiles.install]. */
        fun importPackage(ctx: Context, input: InputStream): SrModelFiles.Installed =
            SrModelFiles.install(input) { modelDir(ctx, it) }

        /** Drop every imported model; the APK's own takes over again. */
        fun removeImported(ctx: Context) {
            SrTier.entries.forEach { modelDir(ctx, it).deleteRecursively() }
        }

        /** `<files>/<tier dir>/thermal_<w>x<h>_fp16.{param,bin}` for this input size. */
        fun modelFiles(ctx: Context, w: Int, h: Int, tier: SrTier = SrTier.FULL): Pair<File, File> {
            val dir = modelDir(ctx, tier)
            return File(dir, "thermal_${w}x${h}_fp16.param") to
                File(dir, "thermal_${w}x${h}_fp16.bin")
        }

        private fun assetNames(tier: SrTier, w: Int, h: Int) =
            "${tier.dir}/thermal_${w}x${h}_fp16.param" to "${tier.dir}/thermal_${w}x${h}_fp16.bin"

        private fun inAssets(ctx: Context, names: Pair<String, String>): Boolean =
            runCatching { ctx.assets.open(names.first).close() }.isSuccess

        /** The bundled model for this size, else the bundled 160×120 one (size-agnostic). */
        private fun assetFor(ctx: Context, tier: SrTier, w: Int, h: Int): Pair<String, String>? =
            assetNames(tier, w, h).takeIf { inAssets(ctx, it) }
                ?: assetNames(tier, 160, 120).takeIf { inAssets(ctx, it) }

        /** An imported model of [tier] for another frame size — the graph has no fixed
         *  shape, so it runs on this one too. */
        private fun anyFiles(ctx: Context, tier: SrTier): Pair<File, File>? =
            importedSizes(ctx, tier).firstOrNull()?.let { sz ->
                val (w, h) = sz.split('x').map { it.toInt() }
                modelFiles(ctx, w, h, tier)
            }

        fun isInstalled(ctx: Context, w: Int, h: Int, tier: SrTier = SrTier.FULL): Boolean {
            val (p, b) = modelFiles(ctx, w, h, tier)
            return (p.isFile && b.isFile) || assetFor(ctx, tier, w, h) != null ||
                anyFiles(ctx, tier) != null
        }

        /** Sizes the user can pick: bundled or imported, for any frame size. */
        fun availableTiers(ctx: Context): Set<SrTier> = SrTier.entries.filter { t ->
            importedSizes(ctx, t).isNotEmpty() || assetFor(ctx, t, 160, 120) != null
        }.toSet()

        /**
         * Null when no model of [tier] is installed (not even a bundled one). A file pushed
         * into the external dir wins over a bundled asset, so a bundled model can be
         * overridden for testing without rebuilding; an imported model for another frame
         * size comes last. [useNpu]: run the bundled full model on the NPU when there is
         * one and it passes the check (see the class doc).
         */
        fun open(ctx: Context, w: Int, h: Int, tier: SrTier = SrTier.FULL,
                 useNpu: Boolean = false): NcnnUpscaler? {
            var (p, b) = modelFiles(ctx, w, h, tier)
            var fromFiles = p.isFile && b.isFile
            val asset = if (fromFiles) null else assetFor(ctx, tier, w, h)
            if (!fromFiles && asset == null) {
                val any = anyFiles(ctx, tier)
                if (any == null) {
                    Log.i(TAG, "no ${tier.name} ncnn model for ${w}x$h in assets or ${modelDir(ctx, tier)}")
                    return null
                }
                p = any.first; b = any.second; fromFiles = true
            }
            val u = NcnnUpscaler()
            u.vulkan = u.nativeGpuAvailable()
            u.handle = if (asset == null) {
                u.nativeInit(p.absolutePath, b.absolutePath, u.vulkan)
            } else {
                u.nativeInitAsset(ctx.assets, asset.first, asset.second, u.vulkan)
            }
            if (u.handle == 0L) {
                Log.e(TAG, "ncnn model failed to load")
                return null
            }
            val param = runCatching {
                if (asset == null) p.readText()
                else ctx.assets.open(asset.first).use { it.readBytes().decodeToString() }
            }.getOrDefault("")
            u.frames = ncnnParamFrames(param)
            u.inChannels = if (u.frames > 1) u.frames else ncnnParamInputChannels(param)
            u.tier = SrTier.of(ncnnParamFeat(param))
            u.fromFiles = fromFiles
            Log.i(TAG, "ncnn model ${w}x$h (${asset?.first ?: p.name}): " +
                (if (u.frames > 1) "${u.frames}-frame" else "${u.inChannels}-channel") +
                " input, ${u.tier.name}")
            if (useNpu && asset != null && u.tier == SrTier.FULL && u.frames > 1) u.attachNpu(ctx, w, h)
            return u
        }
    }

    private external fun nativeInit(param: String, bin: String, useVulkan: Boolean): Long
    private external fun nativeInitAsset(
        assets: android.content.res.AssetManager, param: String, bin: String,
        useVulkan: Boolean,
    ): Long
    private external fun nativeRelease(handle: Long)
    private external fun nativeTimings(handle: Long, out: FloatArray)
    private external fun nativeGpuAvailable(): Boolean
    private external fun nativeRun(
        handle: Long, field: FloatArray, planes: Int, w: Int, h: Int, lo: Float, hi: Float,
        lut: IntArray, inChannels: Int, out: IntArray,
    ): Boolean
    private external fun nativePrepNhwc(
        handle: Long, field: FloatArray, planes: Int, w: Int, h: Int, lo: Float, hi: Float,
        inChannels: Int, dst: FloatArray,
    ): Boolean
    private external fun nativePost(
        handle: Long, net: FloatArray, w: Int, h: Int, lut: IntArray, out: IntArray,
    ): Boolean

    /**
     * Run on the NPU from now on if [LiteRtSr] has a model for this frame shape and, the
     * first time in this process, it passes on a made-up frame: within [NPU_MAX_DIFF] of
     * ncnn and at most [NPU_MAX_TIME_SHARE] of its time per frame. Costs the compile (most
     * of a second) and a few frames' time, once per shape.
     */
    private fun attachNpu(ctx: Context, w: Int, h: Int) {
        val sr = LiteRtSr.obtain(ctx, w, h) ?: return
        npuW = w; npuH = h
        if (LiteRtSr.isAccepted(w, h)) { npuSr = sr; return }
        try {
            val planes = testFrames(w, h, frames)
            val lut = IntArray(256) { it }
            fun timed(): Float {
                val t = System.nanoTime()
                render(planes[0], w, h, 0f, 1f, lut, planes.drop(1))
                return (System.nanoTime() - t) / 1e6f
            }
            timed()                                   // ncnn's first run builds its pipelines
            val ncnnMs = FloatArray(3) { timed() }.sorted()[1]
            val ref = out.copyOf()
            npuSr = sr
            timed()
            check(lastOnNpu) { "the first run fell back to ncnn" }
            val npuMs = FloatArray(3) { timed() }.sorted()[1]
            check(lastOnNpu) { "a run fell back to ncnn" }
            var sum = 0.0
            for (i in ref.indices) sum += kotlin.math.abs((out[i] and 0xff) - (ref[i] and 0xff))
            val diff = (sum / ref.size).toFloat()
            val note = "%.1f ms vs ncnn %s %.1f ms a frame, %.2f levels apart"
                .format(npuMs, if (vulkan) "Vulkan" else "CPU", ncnnMs, diff)
            when {
                diff > NPU_MAX_DIFF -> { npuSr = null; LiteRtSr.refuse(w, h, "draws differently: $note") }
                npuMs > ncnnMs * NPU_MAX_TIME_SHARE -> { npuSr = null; LiteRtSr.refuse(w, h, "not faster: $note") }
                else -> LiteRtSr.accept(w, h, note)
            }
        } catch (e: Throwable) {
            npuSr = null
            LiteRtSr.refuse(w, h, "check failed: ${e.message}")
        }
    }

    /** The current field and its history, packed for a multi-frame model (reused). */
    private var stack = FloatArray(0)

    /**
     * Scalar field in, palette-mapped 4× pixels out — this object's own buffer, valid
     * until the next call (see [ArgbImage]). Throws if inference fails. [history] is the
     * fields before this one, newest first (same size, °C); only a multi-frame model reads
     * it, and with fewer than it takes the current field stands in for the missing ones.
     */
    fun render(
        field: FloatArray, w: Int, h: Int, lo: Float, hi: Float, lut: IntArray,
        history: List<FloatArray> = emptyList(),
    ): ArgbImage {
        val ow = w * 4
        val oh = h * 4
        if (out.size != ow * oh) out = IntArray(ow * oh)
        val n = w * h
        val past = history.filter { it.size == n }.take(frames - 1)
        val input: FloatArray
        if (past.isEmpty()) {
            input = field
        } else {
            if (stack.size != frames * n) stack = FloatArray(frames * n)
            field.copyInto(stack, 0, 0, n)
            past.forEachIndexed { i, f -> f.copyInto(stack, (i + 1) * n, 0, n) }
            input = stack
        }
        val sr = npuSr?.takeIf { w == npuW && h == npuH }
        if (sr != null) {
            try {
                val ic = inChannels
                if (nhwc.size != n * ic) nhwc = FloatArray(n * ic)
                check(nativePrepNhwc(handle, input, 1 + past.size, w, h, lo, hi, ic, nhwc)) { "NPU input fill failed" }
                val t0 = System.nanoTime()
                val o = sr.run(nhwc)
                npuNetMs = (System.nanoTime() - t0) / 1e6f
                check(nativePost(handle, o, w, h, lut, out)) { "NPU output failed" }
                lastOnNpu = true
                return ArgbImage(out, ow, oh)
            } catch (e: Throwable) {
                Log.e(TAG, "Thermal SR on the NPU failed — ncnn from here on", e)
                npuSr = null
                LiteRtSr.refuse(w, h, "a run failed: ${e.message}")
            }
        }
        lastOnNpu = false
        check(nativeRun(handle, input, 1 + past.size, w, h, lo, hi, lut, inChannels, out)) {
            "ncnn inference failed"
        }
        return ArgbImage(out, ow, oh)
    }

    /** The last [render]'s split in ms: input fill, network, palette + copy-out. */
    fun lastTimings(): FloatArray {
        if (handle != 0L) nativeTimings(handle, timings)
        if (lastOnNpu) timings[1] = npuNetMs          // the native side only times ncnn's net
        return timings
    }

    override fun close() {
        npuSr = null                                  // LiteRtSr keeps the compiled model
        if (handle != 0L) nativeRelease(handle)
    }
}

/**
 * A made-up thermal-looking scene for the NPU check, values 0..1: smooth warm blobs, a hard
 * edge and a little fixed noise, [n] frames each shifted a pixel further (current first).
 */
private fun testFrames(w: Int, h: Int, n: Int): List<FloatArray> {
    var seed = 12345
    val noise = FloatArray(w * h) {
        seed = seed * 1103515245 + 12345
        ((seed ushr 16) and 0x7fff) / 32767f - 0.5f
    }
    return List(n) { f ->
        FloatArray(w * h) { i ->
            val x = i % w + f
            val y = i / w
            val v = 0.45f + 0.25f * kotlin.math.sin(x / 9f) * kotlin.math.cos(y / 13f) +
                (if (x > w / 2 && y < h * 2 / 3) 0.2f else 0f) + 0.03f * noise[i]
            v.coerceIn(0f, 1f)
        }
    }
}

/**
 * Input channel count of an ncnn model, from its `.param` text: the first Convolution's
 * weight count (`6=`) over its output channels (`0=`) and kernel area (`1=` × `11=`). For
 * SRVGGNetCompact that is 1728 / (64·3·3) = 3 for the first release and 576 → 1 for the
 * v2 recipe. Anything unreadable counts as 3, the original contract.
 */
internal fun ncnnParamInputChannels(param: String): Int {
    val kv = firstConvolution(param) ?: return 3
    val outCh = kv["0"]?.toIntOrNull()?.takeIf { it > 0 } ?: return 3
    val kw = kv["1"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    val kh = kv["11"]?.toIntOrNull()?.takeIf { it > 0 } ?: kw
    val weights = kv["6"]?.toIntOrNull() ?: return 3
    val c = weights / (outCh * kw * kh)
    return if (c == 1 || c == 3) c else 3
}

/**
 * Frames a model takes: its first Convolution's input channels when the input blob is
 * `frames` (a v6 multi-frame model, sr_train/PLAN_V6.md), else 1. The name is what tells
 * a 3-frame model from the first release's 3-channel RGB one.
 */
internal fun ncnnParamFrames(param: String): Int {
    val input = param.lineSequence().firstOrNull { it.startsWith("Input") } ?: return 1
    if (input.trim().split(Regex("\\s+")).lastOrNull() != "frames") return 1
    val kv = firstConvolution(param) ?: return 1
    val outCh = kv["0"]?.toIntOrNull()?.takeIf { it > 0 } ?: return 1
    val kw = kv["1"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    val kh = kv["11"]?.toIntOrNull()?.takeIf { it > 0 } ?: kw
    val weights = kv["6"]?.toIntOrNull() ?: return 1
    return (weights / (outCh * kw * kh)).coerceIn(1, 8)
}

/** SRVGGNetCompact's width (num_feat): the first Convolution's output channels; null if
 *  unreadable. */
internal fun ncnnParamFeat(param: String): Int? =
    firstConvolution(param)?.get("0")?.toIntOrNull()?.takeIf { it > 0 }

/** `key=value` options of the first Convolution layer in an ncnn `.param`. */
private fun firstConvolution(param: String): Map<String, String>? {
    val line = param.lineSequence().firstOrNull { it.startsWith("Convolution") } ?: return null
    return line.split(Regex("\\s+"))
        .mapNotNull { t -> t.split('=').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
        .toMap()
}

/**
 * Thermal SR model sizes, by SRVGGNetCompact width (num_feat; all three are 10 convs deep).
 * Compute per frame goes with the width squared: medium ≈ 57 %, lite ≈ 26 % of full — less
 * heat and battery on any phone, and the only way a weak one keeps up. A model's tier is
 * read from its own `.param`, so a package lands in the right [dir] whatever its name; the
 * full model keeps the original `model/` (imported files, and the APK's assets).
 */
enum class SrTier(val feat: Int, val dir: String) {
    FULL(64, "model"), MEDIUM(48, "model-medium"), LITE(32, "model-lite");

    companion object {
        /** The tier of a model [feat] channels wide; any other width counts as full. */
        fun of(feat: Int?): SrTier = entries.firstOrNull { it.feat == feat } ?: FULL
    }
}

/**
 * Model files in the app's external dir: which sizes are complete, and installing a model
 * package. Kept apart from [NcnnUpscaler] so it carries no native library.
 */
object SrModelFiles {
    private val MODEL_FILE = Regex("""thermal_(\d+)x(\d+)_fp16\.(param|bin)""")
    private const val PACKAGE_MAX_BYTES = 64L shl 20
    /** First line of every ncnn .param. */
    private const val NCNN_PARAM_MAGIC = "7767517"

    /** Input sizes ("120x160", …) with a complete model in [dir]. */
    fun importedSizes(dir: File): List<String> {
        val names = dir.list()?.toSet() ?: return emptyList()
        return names.mapNotNull { MODEL_FILE.matchEntire(it) }
            .map { "${it.groupValues[1]}x${it.groupValues[2]}" }.distinct()
            .filter { "thermal_${it}_fp16.param" in names && "thermal_${it}_fp16.bin" in names }
            .sorted()
    }

    /** What [install] put where: the package's model size, its dir and input sizes. */
    data class Installed(val tier: SrTier, val dir: File, val sizes: List<String>)

    /**
     * Install a model package — a zip of `thermal_<w>x<h>_fp16.param/.bin` pairs — into
     * the dir [dirFor] gives its [SrTier] (read from the models' width, all sizes in a
     * package alike), staged next to it, replacing whatever that tier had imported
     * before — or, with [merge], only the sizes the package carries (a downloaded model).
     * Folders inside the zip are ignored (entries are matched by file name only, so
     * nothing lands outside the dir), and nothing is replaced unless every size in the
     * package has both files and a real ncnn .param. Throws with a readable message.
     * Blocking I/O — call off the main thread.
     */
    fun install(input: InputStream, merge: Boolean = false, dirFor: (SrTier) -> File): Installed {
        val root = dirFor(SrTier.FULL).parentFile
        val staging = File(root, "model.import").apply { deleteRecursively(); mkdirs() }
        try {
            var total = 0L
            val buf = ByteArray(1 shl 16)
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val name = e.name.substringAfterLast('/').substringAfterLast('\\')
                    if (e.isDirectory || !MODEL_FILE.matches(name)) continue
                    File(staging, name).outputStream().use { out ->
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            total += n
                            require(total <= PACKAGE_MAX_BYTES) { "package is larger than 64 MB" }
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            val files = staging.list()?.toSet().orEmpty()
            val sizes = files.mapNotNull { MODEL_FILE.matchEntire(it) }
                .map { "${it.groupValues[1]}x${it.groupValues[2]}" }.distinct().sorted()
            require(sizes.isNotEmpty()) { "no thermal_<w>x<h>_fp16.param/.bin in the package" }
            val tiers = mutableSetOf<SrTier>()
            for (sz in sizes) {
                val p = File(staging, "thermal_${sz}_fp16.param")
                require(p.isFile && File(staging, "thermal_${sz}_fp16.bin").isFile) {
                    "thermal_$sz: the .param and the .bin must both be in the package"
                }
                require(p.bufferedReader().use { it.readLine()?.trim() } == NCNN_PARAM_MAGIC) {
                    "thermal_${sz}_fp16.param is not an ncnn model"
                }
                tiers += SrTier.of(ncnnParamFeat(p.readText()))
            }
            require(tiers.size == 1) { "the package mixes model sizes (${tiers.joinToString()})" }
            val tier = tiers.single()
            val dir = dirFor(tier)
            if (merge && dir.isDirectory) {
                for (f in staging.listFiles().orEmpty()) {
                    val dst = File(dir, f.name)
                    dst.delete()
                    check(f.renameTo(dst)) { "could not install into $dir" }
                }
            } else {
                dir.deleteRecursively()
                check(staging.renameTo(dir)) { "could not install into $dir" }
            }
            return Installed(tier, dir, sizes)
        } finally {
            staging.deleteRecursively()          // no-op after a successful rename
        }
    }
}
