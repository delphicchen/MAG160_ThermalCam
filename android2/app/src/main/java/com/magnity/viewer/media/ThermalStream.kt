package com.magnity.viewer.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Radiometric capture file (".mgt") — the per-pixel temperature field behind a snapshot
 * or a recording, so a position can be measured again after the fact. The PNG/MP4 keeps
 * only palette colours; this keeps the numbers.
 *
 * The layout and the encoding live in [MgtFormat] (plain Java I/O, shared with the desktop
 * app); this is the Android side: a MediaStore entry in Download/LibreTherm to write, a SAF
 * Uri to read.
 */
object ThermalStream {

    const val EXT = MgtFormat.EXT
    const val HEADER = MgtFormat.HEADER

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** Bytes per frame: the u32 timestamp plus one i16 per pixel. */
    fun frameStride(w: Int, h: Int) = MgtFormat.frameStride(w, h)

    /**
     * Appends frames to a MediaStore entry in Download/LibreTherm. Not thread-safe; the
     * caller (recorder path) already serialises on its own lock.
     */
    class Writer(
        private val ctx: Context, val width: Int, val height: Int, val emissivity: Float,
        val startedAt: Long = System.currentTimeMillis(),
    ) {
        /** The name MediaStore actually gave the file — it may normalise the one we
         *  asked for (an unknown extension can pick up a ".bin" tail). */
        var displayName = "LibreTherm_${stamp()}.$EXT"; private set
        private val uri: Uri
        private val pfd: ParcelFileDescriptor
        private val channel: FileChannel
        private val sink: MgtFormat.Sink
        val frames: Int get() = sink.frames

        init {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/LibreTherm")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                ?: error("MediaStore insert failed")
            runCatching {
                ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                                          null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { displayName = it }
                }
            }
            pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
                ?: run {
                    runCatching { ctx.contentResolver.delete(uri, null, null) }
                    error("open $displayName failed")
                }
            channel = FileOutputStream(pfd.fileDescriptor).channel
            sink = MgtFormat.Sink(channel, width, height, emissivity, startedAt)
        }

        /** One frame of oriented °C (width*height), stamped [atMs] (wall clock). */
        fun addFrame(temps: FloatArray, atMs: Long = System.currentTimeMillis()) = sink.add(temps, atMs)

        /** Patch the frame count and publish; null (and the entry is dropped) if empty. */
        fun close(): Uri? {
            val ok = runCatching { sink.finish() }
                .onFailure { Log.e("MagViewer", "thermal stream finalise failed", it) }.isSuccess
            runCatching { channel.close() }
            runCatching { pfd.close() }
            val cr = ctx.contentResolver
            return if (ok && frames > 0) {
                cr.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
                uri
            } else {
                runCatching { cr.delete(uri, null, null) }
                null
            }
        }
    }

    /** One-shot file for a snapshot; returns the saved name, or null on failure. */
    fun writeSingle(ctx: Context, temps: FloatArray, w: Int, h: Int, emissivity: Float): String? {
        val wr = runCatching { Writer(ctx, w, h, emissivity) }
            .onFailure { Log.e("MagViewer", "thermal file failed", it) }.getOrNull() ?: return null
        wr.addFrame(temps)
        return if (wr.close() != null) wr.displayName else null
    }

    /** Random-access reader over a saved capture (SAF Uri). Close it when done. */
    class Reader(ctx: Context, uri: Uri) {
        private val r: MgtFormat.Reader = run {
            val pfd: ParcelFileDescriptor =
                ctx.contentResolver.openFileDescriptor(uri, "r") ?: error("cannot open file")
            MgtFormat.Reader(FileInputStream(pfd.fileDescriptor).channel) { pfd.close() }
        }
        val width: Int get() = r.width
        val height: Int get() = r.height
        val emissivity: Float get() = r.emissivity
        val startEpochMs: Long get() = r.startEpochMs
        val frameCount: Int get() = r.frameCount

        /** Frame [i]: temperatures in °C (width*height) and its time from the start. */
        fun frame(i: Int): MgtFormat.Reader.Frame = r.frame(i)

        fun close() = r.close()
    }
}
