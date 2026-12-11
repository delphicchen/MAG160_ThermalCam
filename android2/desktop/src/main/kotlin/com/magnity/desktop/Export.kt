package com.magnity.desktop

import com.magnity.viewer.pipeline.Palettes
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.imageio.ImageIO

/** What the window shows on top of the picture, for a snapshot. */
class Overlay(val spot: Pair<Int, Int>?, val rois: List<Roi>, val line: Line?)

/** Snapshots (PNG + a one-frame .mgt) and CSV files. */
object Export {
    private const val BAR = 74          // the colour bar's column right of the picture, px

    /** The picture as shown: markers, spot, boxes, profile line and the colour bar. */
    fun picture(r: Rendered, look: Look, o: Overlay): BufferedImage {
        val img = BufferedImage(r.pw + BAR, r.ph, BufferedImage.TYPE_INT_RGB)
        img.setRGB(0, 0, r.pw, r.ph, r.argb, 0, r.pw)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.font = Font(Font.MONOSPACED, Font.BOLD, maxOf(12, r.ph / 36))
        val sx = r.pw.toFloat() / r.w; val sy = r.ph.toFloat() / r.h
        fun px(x: Float) = (x * sx).toInt()
        fun py(y: Float) = (y * sy).toInt()
        fun centre(p: Int) = Pair(px(p % r.w + 0.5f), py(p / r.w + 0.5f))

        val (mxX, mxY) = centre(r.maxPos); ring(g, mxX, mxY, Color(0xFF5040)); label(g, mxX, mxY, "%.1f".format(r.max), r.pw)
        val (mnX, mnY) = centre(r.minPos); ring(g, mnX, mnY, Color(0x40A0FF)); label(g, mnX, mnY, "%.1f".format(r.min), r.pw)
        cross(g, r.pw / 2, r.ph / 2, Color.WHITE, 10)
        o.spot?.let { (x, y) -> r.at(x, y)?.let { v ->
            cross(g, px(x + 0.5f), py(y + 0.5f), Color(0xFFE040), 8); label(g, px(x + 0.5f), py(y + 0.5f), "%.2f °C".format(v), r.pw)
        } }
        o.rois.forEachIndexed { i, roi ->
            val c = Color(Analysis.ROI_COLOURS[i % Analysis.ROI_COLOURS.size])
            val x = px(roi.x0.toFloat()); val y = py(roi.y0.toFloat())
            val w = px(roi.x1 + 1f) - x; val h = py(roi.y1 + 1f) - y
            g.stroke = BasicStroke(3f); g.color = Color.BLACK; g.drawRect(x, y, w, h)
            g.stroke = BasicStroke(1.5f); g.color = c; g.drawRect(x, y, w, h)
            val s = Analysis.stats(r.raw, r.w, r.h, roi)
            label(g, x, y + 4, "R${i + 1} %.1f".format(s.mean), r.pw, c)
        }
        o.line?.let { l ->
            g.stroke = BasicStroke(3f); g.color = Color.BLACK
            g.drawLine(px(l.ax), py(l.ay), px(l.bx), py(l.by))
            g.stroke = BasicStroke(1.5f); g.color = Color.WHITE
            g.drawLine(px(l.ax), py(l.ay), px(l.bx), py(l.by))
            label(g, px(l.ax), py(l.ay), "A", r.pw); label(g, px(l.bx), py(l.by), "B", r.pw)
        }
        // the colour bar
        val lut = Palettes.lut(look.palette, r.gamma)
        val bx = r.pw + 10; val top = 6; val bh = r.ph - 12
        for (yy in 0 until bh) { g.color = Color(lut[255 - yy * 255 / maxOf(bh - 1, 1)]); g.drawLine(bx, top + yy, bx + 14, top + yy) }
        g.color = Color.GRAY; g.stroke = BasicStroke(1f); g.drawRect(bx, top, 14, bh)
        g.color = Color.WHITE
        g.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        g.drawString("%.1f".format(r.hi), bx + 18, top + 12)
        g.drawString("%.1f".format(r.lo), bx + 18, top + bh)
        g.drawString("ε %.2f".format(r.emissivity), bx + 18, top + bh / 2)
        g.dispose()
        return img
    }

    private fun ring(g: Graphics2D, x: Int, y: Int, c: Color) {
        g.stroke = BasicStroke(3.5f); g.color = Color.BLACK; g.drawOval(x - 7, y - 7, 14, 14)
        g.stroke = BasicStroke(2f); g.color = c; g.drawOval(x - 7, y - 7, 14, 14)
    }

    private fun cross(g: Graphics2D, x: Int, y: Int, c: Color, r: Int) {
        for ((w, cc) in listOf(3f to Color.BLACK, 1.5f to c)) {
            g.stroke = BasicStroke(w); g.color = cc
            g.drawLine(x - r, y, x + r, y); g.drawLine(x, y - r, x, y + r)
        }
    }

    private fun label(g: Graphics2D, x: Int, y: Int, text: String, right: Int, c: Color = Color.WHITE) {
        val m = g.fontMetrics
        var tx = x + 10; var ty = y - 6
        if (tx + m.stringWidth(text) > right) tx = x - 10 - m.stringWidth(text)
        if (ty - m.ascent < 0) ty = y + m.ascent + 8
        g.color = Color(0, 0, 0, 170); g.fillRect(tx - 3, ty - m.ascent - 1, m.stringWidth(text) + 6, m.height + 2)
        g.color = c; g.drawString(text, tx, ty)
    }

    /** A snapshot in [dir]: the picture as PNG and the frame's temperatures, as shown (after
     *  the emissivity), as a one-frame .mgt carrying that emissivity. Returns the PNG. */
    fun snapshot(dir: File, r: Rendered, look: Look, o: Overlay): File {
        dir.mkdirs()
        val base = "LibreTherm_" + SimpleDateFormat("yyyyMMdd_HHmmss").format(Date())
        val png = File(dir, "$base.png")
        ImageIO.write(picture(r, look, o), "png", png)
        MgtWriter(File(dir, "$base.${MgtFile.EXT}"), r.w, r.h, r.emissivity).use { it.add(r.raw) }
        return png
    }

    fun frameCsv(file: File, r: Rendered) = file.writeText(Analysis.frameCsv(r.raw, r.w, r.h))

    /**
     * Every frame of [src] as a CSV row (Analysis.seriesRow): max, min, centre, the spot and
     * the boxes, after [look]'s emissivity. Opens its own reader, so the window plays on.
     */
    fun seriesCsv(file: File, src: File, look: Look, spot: Pair<Int, Int>?, rois: List<Roi>, progress: (Float) -> Unit) {
        MgtFile(src).use { m ->
            file.bufferedWriter().use { out ->
                out.write(Analysis.seriesHeader(spot, rois)); out.write("\n")
                for (i in 0 until m.frameCount) {
                    val fr = m.frame(i)
                    // the marks are on the picture as shown: the frames turned the same way
                    val t = Renderer.orient(Renderer.withEmissivity(fr.temps, m.emissivity, look), m.width, m.height, look)
                    val (ow, oh) = Renderer.orientedSize(m.width, m.height, look)
                    out.write(Analysis.seriesRow(i, fr.tMs, t, ow, oh, spot, rois)); out.write("\n")
                    if (i % 50 == 0) progress(i / m.frameCount.toFloat())
                }
            }
        }
        progress(1f)
    }
}
