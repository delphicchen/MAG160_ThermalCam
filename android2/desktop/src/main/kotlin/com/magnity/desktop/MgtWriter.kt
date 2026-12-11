package com.magnity.desktop

import com.magnity.viewer.media.MgtFormat
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/** Writes a temperature recording with the phone's own writer (media/MgtFormat.kt): the
 *  header, then u32 ms + w × h i16 centi-°C per frame; the frame count is patched on [close]. */
class MgtWriter(val file: File, w: Int, h: Int, emissivity: Float = 0.95f) : AutoCloseable {
    private val channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                                           StandardOpenOption.TRUNCATE_EXISTING)
    private val sink = try { MgtFormat.Sink(channel, w, h, emissivity) } catch (e: Throwable) { channel.close(); throw e }
    val frames: Int get() = sink.frames

    /** One frame of °C (clamped to the format's ±327 °C), stamped now. */
    fun add(t: FloatArray) = sink.add(t)

    override fun close() {
        try { sink.finish() } finally { channel.close() }
    }
}
