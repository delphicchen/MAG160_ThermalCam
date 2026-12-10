package android.graphics

/**
 * Desktop stand-in for the one Android class the shared pipeline names
 * (ImageOps.boxMean): the same fields and meaning — right / bottom exclusive.
 */
class Rect(@JvmField var left: Int = 0, @JvmField var top: Int = 0,
           @JvmField var right: Int = 0, @JvmField var bottom: Int = 0) {
    fun width() = right - left
    fun height() = bottom - top
}
