package com.magnity.desktop

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Writes a temperature recording in the phone's format ([MgtFile] reads it): the header,
 *  then u32 ms + w × h i16 centi-°C per frame; the frame count is patched on [close]. */
class MgtWriter(val file: File, private val w: Int, private val h: Int, emissivity: Float = 0.95f) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")
    private val start = System.currentTimeMillis()
    private val frame = ByteBuffer.allocate(4 + w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
    var frames = 0; private set

    init {
        raf.setLength(0)
        val head = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        head.put("MAGT".toByteArray(Charsets.US_ASCII))
        head.putShort(1).putShort(32).putShort(w.toShort()).putShort(h.toShort()).putShort(0).putShort(0)
        head.putLong(start).putFloat(emissivity).putInt(0)
        raf.write(head.array())
    }

    /** One frame of °C (clamped to the format's ±327 °C). */
    fun add(t: FloatArray) {
        frame.clear()
        frame.putInt((System.currentTimeMillis() - start).toInt())
        for (i in 0 until w * h) frame.putShort((t[i] * 100f).roundToInt().coerceIn(-32768, 32767).toShort())
        raf.write(frame.array())
        frames++
    }

    override fun close() {
        raf.seek(28)
        raf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frames).array())
        raf.close()
    }
}
