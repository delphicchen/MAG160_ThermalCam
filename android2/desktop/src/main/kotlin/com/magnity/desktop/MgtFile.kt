package com.magnity.desktop

import com.magnity.viewer.media.MgtFormat
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * A radiometric capture (".mgt") opened from a file: the phone's own reader (media/MgtFormat.kt,
 * which documents the layout) over a FileChannel. Frame i is one seek away. Not thread-safe:
 * [Player] reads it from one coroutine at a time.
 */
class MgtFile(val file: File) : AutoCloseable {
    private val r = MgtFormat.Reader(FileChannel.open(file.toPath(), StandardOpenOption.READ))
    val width: Int get() = r.width
    val height: Int get() = r.height
    val emissivity: Float get() = r.emissivity
    val startEpochMs: Long get() = r.startEpochMs
    val frameCount: Int get() = r.frameCount

    /** Frame [i]: temperatures in °C (width × height, row-major) and its time from the start. */
    fun frame(i: Int): MgtFormat.Reader.Frame = r.frame(i)

    /** Time of frame [i] from the start, ms (reads just its 4 bytes). */
    fun timeOf(i: Int): Long = r.timeOf(i)

    override fun close() = r.close()

    companion object {
        const val EXT = MgtFormat.EXT
    }
}
