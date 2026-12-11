package com.magnity.desktop

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Reader for the phone's radiometric capture (".mgt", media/ThermalStream.kt in the phone app,
 * which documents the layout): a 32-byte header, then fixed-size frames of a u32 time (ms
 * since the start) and width × height i16 centi-°C, little-endian. Frame i is one seek away.
 * Not thread-safe: [Player] reads it from one coroutine at a time.
 */
class MgtFile(val file: File) : AutoCloseable {
    private val channel: FileChannel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
    val width: Int
    val height: Int
    val emissivity: Float
    val startEpochMs: Long
    val frameCount: Int
    private val stride: Int
    private val headerSize: Int
    private val buf: ByteBuffer

    init {
        try {
            val head = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
            if (channel.read(head, 0L) < HEADER) error("not a temperature capture")
            head.flip()
            val magic = ByteArray(4).also { head.get(it) }
            if (!magic.contentEquals(MAGIC)) error("not a temperature capture")
            val version = head.short.toInt() and 0xFFFF
            if (version > VERSION) error("capture version $version is newer than this app")
            headerSize = (head.short.toInt() and 0xFFFF).coerceAtLeast(HEADER)
            width = head.short.toInt() and 0xFFFF
            height = head.short.toInt() and 0xFFFF
            head.short                                  // flags
            head.short                                  // reserved
            startEpochMs = head.long
            emissivity = head.float
            val declared = head.int
            if (width <= 0 || height <= 0 || width > 4096 || height > 4096) error("bad frame size ${width}x$height")
            stride = 4 + width * height * 2
            // a recording cut short (crash, battery) never got its count patched
            val avail = ((channel.size() - headerSize) / stride).toInt()
            frameCount = if (declared in 1..avail) declared else avail
            if (frameCount <= 0) error("file holds no frames")
            buf = ByteBuffer.allocate(stride).order(ByteOrder.LITTLE_ENDIAN)
        } catch (e: Throwable) {
            channel.close()
            throw e
        }
    }

    /** Frame [i]: temperatures in °C (width × height, row-major) and its time from the start. */
    class Frame(val temps: FloatArray, val tMs: Long)

    fun frame(i: Int): Frame {
        val idx = i.coerceIn(0, frameCount - 1)
        buf.clear()
        var pos = headerSize.toLong() + idx.toLong() * stride
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n <= 0) break
            pos += n
        }
        while (buf.hasRemaining()) buf.put(0)     // a truncated tail reads as 0 °C
        buf.flip()
        val tMs = buf.int.toLong() and 0xFFFFFFFFL
        val out = FloatArray(width * height)
        for (p in out.indices) out[p] = buf.short / 100f
        return Frame(out, tMs)
    }

    /** Time of frame [i] from the start, ms (reads just its 4 bytes). */
    fun timeOf(i: Int): Long {
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        channel.read(b, headerSize.toLong() + i.coerceIn(0, frameCount - 1).toLong() * stride)
        b.flip()
        return if (b.remaining() == 4) b.int.toLong() and 0xFFFFFFFFL else 0L
    }

    override fun close() = channel.close()

    companion object {
        const val EXT = "mgt"
        private const val HEADER = 32
        private const val VERSION = 1
        private val MAGIC = "MAGT".toByteArray(Charsets.US_ASCII)
    }
}
