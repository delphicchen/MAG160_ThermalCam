package com.magnity.viewer.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

/**
 * The radiometric capture format (".mgt") on a plain FileChannel — no Android: the phone
 * (ThermalStream, over MediaStore / SAF file descriptors) and the desktop app (over files) both
 * read and write through this, so the two can never drift apart.
 *
 * Layout (little-endian, header 32 bytes, then frames back to back):
 *
 *     0  "MAGT"          magic
 *     4  u16 version     1
 *     6  u16 headerSize  32
 *     8  u16 width       oriented grid (rotation/mirror already applied)
 *     10 u16 height
 *     12 u16 flags       0
 *     14 u16 reserved
 *     16 i64 startEpoch  wall clock of frame 0, ms
 *     24 f32 emissivity  ε in effect
 *     28 u32 frameCount  patched on close; 0 = derive from the file length
 *     32 frames: u32 tMs (since startEpoch) + width*height i16 centi-°C
 *
 * Fixed frame stride means frame i is one seek away — a player scrubs without an index.
 * i16 centi-°C spans ±327 °C at 0.01 °C, well past the modules' ranges.
 */
object MgtFormat {
    const val EXT = "mgt"
    const val HEADER = 32
    const val VERSION = 1
    private val MAGIC = byteArrayOf('M'.code.toByte(), 'A'.code.toByte(), 'G'.code.toByte(), 'T'.code.toByte())

    /** Bytes per frame: the u32 timestamp plus one i16 per pixel. */
    fun frameStride(w: Int, h: Int) = 4 + w * h * 2

    /**
     * Appends frames to [channel] (written from its start): the header now, a frame per
     * [add], the frame count patched by [finish]. Not thread-safe — the caller serialises.
     */
    class Sink(
        private val channel: FileChannel, val width: Int, val height: Int, val emissivity: Float,
        val startedAt: Long = System.currentTimeMillis(),
    ) {
        private val buf = ByteBuffer.allocate(frameStride(width, height)).order(ByteOrder.LITTLE_ENDIAN)
        var frames = 0; private set

        init {
            val head = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
            head.put(MAGIC)
            head.putShort(VERSION.toShort())
            head.putShort(HEADER.toShort())
            head.putShort(width.toShort())
            head.putShort(height.toShort())
            head.putShort(0)                 // flags
            head.putShort(0)                 // reserved
            head.putLong(startedAt)
            head.putFloat(emissivity)
            head.putInt(0)                   // frameCount, patched in finish()
            head.flip()
            channel.write(head, 0L)
            channel.position(HEADER.toLong())
        }

        /** One frame of °C (width*height), stamped [atMs] (wall clock); clamped to ±327 °C. */
        fun add(temps: FloatArray, atMs: Long = System.currentTimeMillis()) {
            if (temps.size != width * height) return
            buf.clear()
            buf.putInt((atMs - startedAt).coerceIn(0L, 0xFFFFFFFFL).toInt())
            for (v in temps) buf.putShort((v * 100f).roundToInt().coerceIn(-32768, 32767).toShort())
            buf.flip()
            while (buf.hasRemaining()) channel.write(buf)
            frames++
        }

        /** Patch the frame count and flush; the caller closes the channel. */
        fun finish() {
            if (frames > 0) {
                val n = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(frames).also { it.flip() }
                channel.write(n, 28L)
            }
            channel.force(false)
        }
    }

    /** Random-access reader over [channel]; [close] closes it (and runs [onClose]). */
    class Reader(private val channel: FileChannel, private val onClose: () -> Unit = {}) : AutoCloseable {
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
                if (width <= 0 || height <= 0 || width > 4096 || height > 4096)
                    error("bad frame size ${width}x$height")
                stride = frameStride(width, height)
                // a recording cut short (crash, battery) never got its count patched
                val avail = ((channel.size() - headerSize) / stride).toInt()
                frameCount = if (declared in 1..avail) declared else avail
                if (frameCount <= 0) error("file holds no frames")
                buf = ByteBuffer.allocate(stride).order(ByteOrder.LITTLE_ENDIAN)
            } catch (e: Throwable) {
                close()
                throw e
            }
        }

        /** Frame [i]: temperatures in °C (width*height, row-major) and its time from the start. */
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

        override fun close() {
            runCatching { channel.close() }
            runCatching { onClose() }
        }
    }
}
