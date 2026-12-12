package com.magnity.desktop

import com.magnity.viewer.pipeline.AutoGamma
import com.magnity.viewer.pipeline.DetailEnhance
import com.magnity.viewer.pipeline.ImageOps
import com.magnity.viewer.pipeline.Palettes
import com.magnity.viewer.pipeline.TemporalDenoise
import java.io.File

/**
 * `--pipeline-bench <file.mgt> [frames]`: each stage of a frame's way to the screen, timed on a
 * recording — at its own size and scaled to 256 × 192 (the Tiny cameras) — then the whole
 * [Renderer] as the live view runs it, SR off and on. Median ms per frame; nothing is shown.
 */
object PipelineBench {
    fun run(args: List<String>) {
        val f = MgtFile(File(args.firstOrNull() ?: error("usage: --pipeline-bench <file.mgt> [frames]")))
        val n = (args.getOrNull(1)?.toIntOrNull() ?: 200).coerceAtMost(f.frameCount)
        val frames = List(n) { f.frame(it).temps }
        println("${f.file.name}: ${f.width}×${f.height}, $n frames")
        stages(frames, f.width, f.height)
        val tw = 256; val th = 192
        stages(frames.map { ImageOps.resizeBilinear(it, f.width, f.height, tw, th) }, tw, th)
        f.close()
    }

    private fun stages(frames: List<FloatArray>, w: Int, h: Int) {
        println("\n== $w×$h")
        val t = LinkedHashMap<String, MutableList<Long>>()
        fun <T> lap(name: String, block: () -> T): T {
            val t0 = System.nanoTime()
            return block().also { t.getOrPut(name) { mutableListOf() } += System.nanoTime() - t0 }
        }
        val dn = TemporalDenoise(); val dde = DetailEnhance(); val ag = AutoGamma(); val interp = Interp()
        // hashes of the in-between frames and the DDE output: a change in either shows (two
        // builds that should draw the same print the same)
        var hash = 1125899906842597L
        var ddeHash = 1125899906842597L
        var prev: Pair<FloatArray, IntArray>? = null
        repeat(2) { pass ->               // the first pass warms the JIT up
            t.clear()
            for (raw in frames) {
                val o = lap("orient 90°") { ImageOps.orient(raw, w, h, 90, false) }
                val ow = h; val oh = w
                val s = lap("denoise") { dn.apply(o, 0).copyOf() }
                val (lo, hi) = lap("autoRange") { ImageOps.autoRange(s, 1f) }
                val d = lap("DDE") { dde.apply(s, ow, oh, lo, hi) }
                if (pass == 1) for (v in d) ddeHash = 31 * ddeHash + v.toRawBits()
                val g = lap("AUTO γ") { ag.update(d, lo, hi) }
                val lut = lap("palette LUT") { Palettes.lut("ironbow", g) }
                val argb = lap("bicubic ×4 + palette") {
                    val up = ImageOps.resizeBicubic(d, ow, oh, ow * 4, oh * 4)
                    val k = 255f / (hi - lo)
                    IntArray(up.size) { i -> val v = ((up[i] - lo) * k + 0.5f).toInt(); lut[if (v < 0) 0 else if (v > 255) 255 else v] }
                }
                lap("toImage") { Player.toImage(argb, ow * 4, oh * 4) }
                prev?.let { (pf, pp) ->
                    val mid = lap("interp ×2 (native)") { interp.interpolate(pf, d, ow, oh, lo, hi, pp, argb, ow * 4, oh * 4) }
                    if (pass == 1 && mid != null) for (v in mid) hash = 31 * hash + v
                    t.getOrPut("  └ flow") { mutableListOf() } += (interp.stats[0] * 1e6f).toLong()
                    t.getOrPut("  └ warp") { mutableListOf() } += (interp.stats[1] * 1e6f).toLong()
                }
                prev = d.copyOf() to argb
            }
            if (pass == 1) report(t)
        }
        println("  interp output hash %016x · DDE output hash %016x".format(hash, ddeHash))
        // SR alone, on each device it can use: fill / network / palette as the native side
        // times them, and the whole call as Kotlin sees it
        val model = ThermalSr.model("v6l").getOrNull()
        if (model != null) for (dev in listOf(ThermalSr.CPU) + ThermalSr.gpus.map { it.index }) {
            val s = runCatching { ThermalSr.Session(model, dev) }.getOrNull() ?: continue
            val lut = Palettes.lut("ironbow", 1f)
            val hist = ArrayDeque<FloatArray>()
            val parts = Array(4) { ArrayList<Long>() }
            frames.take(40).forEachIndexed { i, raw ->
                val (lo, hi) = ImageOps.autoRange(raw, 1f)
                val t0 = System.nanoTime()
                s.run(raw, hist, w, h, lo, hi, lut)
                val all = System.nanoTime() - t0
                hist.addFirst(raw); while (hist.size > 2) hist.removeLast()
                if (i >= 5) { val tm = s.timings(); for (k in 0..2) parts[k] += (tm[k] * 1e6f).toLong(); parts[3] += all }
            }
            println("  SR v6l %-28s fill %.2f · net %.2f · palette %.2f · call %.2f ms".format(
                s.device.take(28), med(parts[0]), med(parts[1]), med(parts[2]), med(parts[3])))
            s.close()
        }
        for (sr in listOf(false, true)) {
            val r = Renderer()
            val look = Look(sr = sr, dde = true, autoGamma = true, srModel = if (sr) "v6l" else ThermalSr.AUTO_MODEL)
            val src = Any()
            val times = ArrayList<Long>()
            var note = ""
            frames.forEachIndexed { i, raw ->
                val t0 = System.nanoTime()
                val rd = r.renderLive(src, raw, w, h, i, i * 40L, look)
                Player.toImage(rd.argb, rd.pw, rd.ph)
                if (i >= frames.size / 4) times += System.nanoTime() - t0
                note = rd.srNote
            }
            println("  %-24s %6.2f ms  %s".format("Renderer + toImage" + if (sr) " (SR)" else "", med(times), note))
        }
    }

    private fun med(l: List<Long>): Float = l.sorted()[l.size / 2] / 1e6f

    private fun report(t: Map<String, List<Long>>) {
        var sum = 0f
        for ((k, v) in t) {
            val m = med(v); if (!k.startsWith(" ")) sum += m
            println("  %-24s %6.2f ms  (p90 %.2f)".format(k, m, v.sorted()[v.size * 9 / 10] / 1e6f))
        }
        println("  %-24s %6.2f ms".format("sum of medians", sum))
    }
}
