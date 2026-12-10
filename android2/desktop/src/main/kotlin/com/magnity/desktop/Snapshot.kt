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
            val r = Renderer().render(f, args.getOrNull(2)?.toIntOrNull() ?: 0, Settings.loadLook().copy(denoise = false))
            val img = BufferedImage(r.pw, r.ph, BufferedImage.TYPE_INT_RGB)
            img.setRGB(0, 0, r.pw, r.ph, r.argb, 0, r.pw)
            ImageIO.write(img, "png", File(args[1]))
            println("%s: %d×%d, %d frames, frame %d at %d ms: min %.2f max %.2f centre %.2f °C, range %.2f…%.2f"
                .format(f.file.name, f.width, f.height, f.frameCount, r.index, r.tMs, r.min, r.max, r.center(), r.lo, r.hi))
        }
    }
}
