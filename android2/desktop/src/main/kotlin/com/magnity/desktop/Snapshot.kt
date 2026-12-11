package com.magnity.desktop

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/** `--snapshot in.mgt out.png [frame]`: one frame with the saved look to a PNG, readouts to
 *  stdout — no window (checks a build without a display; scripting). */
object Snapshot {
    fun run(args: List<String>) {
        System.setProperty("java.awt.headless", "true")
        if (args.size < 2) {
            System.err.println("usage: --snapshot in.mgt out.png [frame]")
            exitProcess(2)
        }
        MgtFile(File(args[0])).use { f ->
            val r = Renderer().render(f, args.getOrNull(2)?.toIntOrNull() ?: 0, testLook(Settings.loadLook()).copy(denoise = false))
            val img = BufferedImage(r.pw, r.ph, BufferedImage.TYPE_INT_RGB)
            img.setRGB(0, 0, r.pw, r.ph, r.argb, 0, r.pw)
            ImageIO.write(img, "png", File(args[1]))
            println("%s: %d×%d, %d frames, frame %d at %d ms: min %.2f max %.2f centre %.2f °C, range %.2f…%.2f, γ %.2f, shown %d×%d; %s"
                .format(f.file.name, f.width, f.height, f.frameCount, r.index, r.tMs, r.min, r.max, r.center(), r.lo, r.hi, r.gamma, r.w, r.h, r.srNote))
        }
    }

    /**
     * `--live-snapshot <camera # | mag160 | file.mgt> out.png [frames] [rec.mgt | -] [MAG160 SDK]`:
     * reads [frames] frames (default 50) from a camera (its number in the list printed, or the
     * MAG160 — its SDK file taken first when given) or a recording replayed as one, the way the
     * window does — optionally recording them — and draws the last.
     */
    /** LIBRETHERM_SR=off | cpu | <GPU index>, LIBRETHERM_SR_MODEL=auto | v7 | v6 | v6m | v6l and
     *  LIBRETHERM_EMIS=<ε>: the Thermal SR and emissivity settings for a test run;
     *  LIBRETHERM_ROT=<0|90|180|270>, LIBRETHERM_MIRROR=1, LIBRETHERM_AUTOGAMMA=1 likewise. */
    private fun testLook(l: Look): Look {
        var o = when (val e = System.getenv("LIBRETHERM_SR")) {
            null -> l
            "off" -> l.copy(sr = false)
            "cpu" -> l.copy(sr = true, srGpu = ThermalSr.CPU)
            else -> e.toIntOrNull()?.let { l.copy(sr = true, srGpu = it) } ?: l
        }
        System.getenv("LIBRETHERM_SR_MODEL")?.let { o = o.copy(srModel = it) }
        System.getenv("LIBRETHERM_EMIS")?.toFloatOrNull()?.let { o = o.copy(emisCustom = true, emissivity = it) }
        System.getenv("LIBRETHERM_ROT")?.toIntOrNull()?.let { o = o.copy(rotation = it) }
        System.getenv("LIBRETHERM_MIRROR")?.let { o = o.copy(mirror = it == "1") }
        System.getenv("LIBRETHERM_AUTOGAMMA")?.let { o = o.copy(autoGamma = it == "1") }
        return o
    }

    /**
     * `--export-test in.mgt outdir`: the analysis and export paths without a window — a box,
     * a profile line and a spot on frame 0, its snapshot (PNG + .mgt), the frame and series
     * CSVs, and the in-between picture of frames 0 and 1 (frame interpolation) as PNG.
     */
    fun exportTest(args: List<String>) {
        System.setProperty("java.awt.headless", "true")
        val dir = File(args.getOrElse(1) { "." }).apply { mkdirs() }
        val look = testLook(Settings.loadLook()).copy(denoise = false)
        MgtFile(File(args[0])).use { f ->
            val rn = Renderer()
            val r0 = rn.render(f, 0, look)
            // on the picture as shown (turned by LIBRETHERM_ROT / _MIRROR)
            val box = Roi(r0.w / 4, r0.h / 4, r0.w / 2, r0.h / 2)
            val line = Line(2f, r0.h / 2f, r0.w - 2f, r0.h / 2f)
            val spot = r0.w / 2 to r0.h / 3
            val st = Analysis.stats(r0.raw, r0.w, r0.h, box)
            val prof = Analysis.profile(r0.raw, r0.w, r0.h, line)
            println("frame 0: ε %.2f (file %.2f) · max %.2f min %.2f · box mean %.2f max %.2f min %.2f · profile %d pts %.2f…%.2f · %s"
                .format(r0.emissivity, f.emissivity, r0.max, r0.min, st.mean, st.max, st.min, prof.size, prof.min(), prof.max(), r0.srNote))
            val png = Export.snapshot(dir, r0, look, Overlay(spot, listOf(box), line))
            println("snapshot ${png.name} (${png.length()} B) + .mgt")
            Export.frameCsv(File(dir, "frame0.csv"), r0)
            Export.seriesCsv(File(dir, "series.csv"), f.file, look, spot, listOf(box)) {}
            println("csv: frame0 ${File(dir, "frame0.csv").readLines().size} lines, series ${File(dir, "series.csv").readLines().size} lines")
            if (f.frameCount > 1) {
                val r1 = rn.render(f, 1, look)
                val t0 = System.nanoTime()
                val mid = Interp().interpolate(r0.field, r1.field, r1.w, r1.h, r1.lo, r1.hi, r0.argb, r1.argb, r1.pw, r1.ph)
                val ms = (System.nanoTime() - t0) / 1e6
                if (mid == null) println("interp: skipped (frames too different)") else {
                    val img = BufferedImage(r1.pw, r1.ph, BufferedImage.TYPE_INT_RGB)
                    img.setRGB(0, 0, r1.pw, r1.ph, mid, 0, r1.pw)
                    ImageIO.write(img, "png", File(dir, "interp_0_1.png"))
                    var d0 = 0L; var d1 = 0L
                    for (i in mid.indices) { d0 += px(mid[i], r0.argb[i]); d1 += px(mid[i], r1.argb[i]) }
                    println("interp: %.1f ms · mean |mid−f0| %.2f, |mid−f1| %.2f levels".format(ms, d0 / (3.0 * mid.size), d1 / (3.0 * mid.size)))
                }
            }
        }
    }

    private fun px(a: Int, b: Int): Int =
        kotlin.math.abs((a shr 16 and 255) - (b shr 16 and 255)) + kotlin.math.abs((a shr 8 and 255) - (b shr 8 and 255)) +
        kotlin.math.abs((a and 255) - (b and 255))

    fun live(args: List<String>) {
        System.setProperty("java.awt.headless", "true")
        if (args.size < 2) {
            System.err.println("usage: --live-snapshot <camera # | mag160 | file.mgt> out.png [frames] [rec.mgt | -] [MAG160 SDK]")
            exitProcess(2)
        }
        val src: LiveSource = if (args[0].endsWith(".${MgtFile.EXT}")) ReplaySource(File(args[0]))
        else if (args[0] == "mag160") {
            args.getOrNull(4)?.let { sdk -> Mag160.importSdk(File(sdk))?.let { System.err.println(it); exitProcess(1) } }
            Mag160Source()
        } else {
            val cams = UvcSource.candidates()
            cams.forEachIndexed { i, (d, f) -> println("camera $i: ${d.name} [${d.id}] $f → ${CameraKind.of(f)}; all: ${d.formats}") }
            val (d, f) = cams.getOrNull(args[0].toInt()) ?: run { System.err.println("no camera ${args[0]}"); exitProcess(1) }
            UvcSource(d, f)
        }
        val want = args.getOrNull(2)?.toIntOrNull() ?: 50
        val look = testLook(Settings.loadLook())
        // recorded turned as shown, as the window does
        val (ow, oh) = Renderer.orientedSize(src.width, src.height, look)
        val rec = args.getOrNull(3)?.takeIf { it != "-" }?.let { MgtWriter(File(it), ow, oh, src.baseEmissivity) }
        val renderer = Renderer()
        var r: Rendered? = null
        val t0 = System.nanoTime()
        src.use {
            var n = 0; var timeouts = 0
            while (n < want && timeouts < 20) {
                val t = src.next(500) ?: run { timeouts++; null } ?: continue
                rec?.add(Renderer.orient(t, src.width, src.height, look))
                r = renderer.renderLive(src, t, src.width, src.height, n, (System.nanoTime() - t0) / 1_000_000, look, src.baseEmissivity)
                n++
            }
            rec?.close()
            println("${src.label}: $n frames in %.2f s (%.1f fps), $timeouts timeouts; ${src.diag()}"
                .format((System.nanoTime() - t0) / 1e9, n / ((System.nanoTime() - t0) / 1e9)))
        }
        val d = r ?: run { System.err.println("no frame"); exitProcess(1) }
        val img = BufferedImage(d.pw, d.ph, BufferedImage.TYPE_INT_RGB)
        img.setRGB(0, 0, d.pw, d.ph, d.argb, 0, d.pw)
        ImageIO.write(img, "png", File(args[1]))
        println("last frame: min %.2f max %.2f centre %.2f, range %.2f…%.2f; %d×%d %s".format(d.min, d.max, d.center(), d.lo, d.hi, d.pw, d.ph, d.srNote))
    }
}
