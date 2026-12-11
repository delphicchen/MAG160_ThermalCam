package com.magnity.desktop

import java.io.File
import java.security.MessageDigest

/**
 * Raw UVC frames through the OS's camera stack (native/uvcraw*.cpp): V4L2 on Linux, Media
 * Foundation on Windows — no driver to install. The library rides in the jar
 * (`/native/<os>-x64/`) and is unpacked once to a per-user cache folder.
 */
object UvcRaw {
    data class Format(val fourcc: String, val w: Int, val h: Int) {
        override fun toString() = "$fourcc ${w}x$h"
    }

    class Device(val id: String, val name: String, val formats: List<Format>)

    /** Loaded, or why not (the camera list then says so). */
    val loaded: Result<Unit> by lazy { runCatching { load() } }

    private fun load() {
        val os = System.getProperty("os.name").lowercase()
        val (dir, name) = when {
            "win" in os -> "windows-x64" to "uvcraw.dll"
            "linux" in os -> "linux-x64" to "libuvcraw.so"
            else -> error("no camera support on ${System.getProperty("os.name")}")
        }
        val bytes = UvcRaw::class.java.getResourceAsStream("/native/$dir/$name")?.use { it.readBytes() }
            ?: error("this build has no $dir camera library")
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }
        val home = System.getenv("LOCALAPPDATA")?.let(::File)
            ?: File(System.getProperty("user.home"), ".cache")
        val f = File(home, "MagViewerDesktop/native/$hash/$name")
        if (!f.isFile || f.length() != bytes.size.toLong()) {
            f.parentFile.mkdirs()
            val tmp = File(f.parentFile, "$name.tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(f)
        }
        System.load(f.absolutePath)
    }

    fun list(): List<Device> {
        loaded.getOrThrow()
        return nativeList().mapNotNull { s ->
            val p = s.split('\t')
            if (p.size < 3) return@mapNotNull null
            val formats = p[2].split(',').mapNotNull { f ->
                val (fc, size) = f.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
                val (w, h) = size.split('x').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 } ?: return@mapNotNull null
                Format(fc, w, h)
            }
            Device(p[0], p[1], formats)
        }
    }

    /** An open stream; [read] and [close] from one thread. */
    class Stream internal constructor(private var h: Long, val format: Format) : AutoCloseable {
        /** Bytes of the next frame in [buf], 0 on timeout; throws when the camera is gone. */
        fun read(buf: ByteArray, timeoutMs: Int): Int {
            val n = nativeRead(h, buf, timeoutMs)
            if (n < 0) throw java.io.IOException("the camera stopped")
            return n
        }

        override fun close() { if (h != 0L) { nativeClose(h); h = 0L } }
    }

    fun open(id: String, f: Format): Stream {
        loaded.getOrThrow()
        val h = nativeOpen(id, f.w, f.h, fourcc(f.fourcc))
        if (h == 0L) throw java.io.IOException(nativeLastError())
        return Stream(h, f)
    }

    private fun fourcc(s: String): Int =
        s.padEnd(4).take(4).foldIndexed(0) { i, acc, c -> acc or ((c.code and 0xff) shl (8 * i)) }

    private external fun nativeList(): Array<String>
    private external fun nativeOpen(id: String, w: Int, h: Int, fourcc: Int): Long
    private external fun nativeLastError(): String
    private external fun nativeRead(h: Long, buf: ByteArray, timeoutMs: Int): Int
    private external fun nativeClose(h: Long)
}
