package android.graphics

import java.awt.image.BufferedImage

/** Stand-in for Android's Bitmap: a BufferedImage (the phone sources' video fallback). */
class Bitmap(val image: BufferedImage) {
    val width get() = image.width
    val height get() = image.height
}

object BitmapFactory {
    @JvmStatic fun decodeByteArray(b: ByteArray, off: Int, len: Int): Bitmap? =
        runCatching { javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(b, off, len)) }.getOrNull()?.let { Bitmap(it) }
}
