package com.magnity.desktop

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * The MAG160 through magbridge (native/magbridge): the vendor's Android arm64 SDK run under a
 * JIT in a child process, so the temperatures are the vendor's own. The SDK is not shipped:
 * the user points to libcoresdk.so once — or to the LibreTherm / MagViewer APK that carries
 * it — and a copy is kept in [storageDir], where the SDK also caches the camera's calibration.
 */
object Mag160 {
    val storageDir = File(NativeFiles.cacheHome, "LibreTherm/mag160")
    val sdkFile = File(storageDir, "libcoresdk.so")
    private const val APK_LIB = "lib/arm64-v8a/libcoresdk.so"
    private const val APK_LIB32 = "lib/armeabi-v7a/libcoresdk.so"

    /** The helper for this OS, or why there is none (no MAG160 entry then). */
    val helper: Result<File> by lazy {
        runCatching { NativeFiles.extract(if (NativeFiles.windows) "magbridge.exe" else "magbridge", executable = true) }
    }

    fun sdkReady() = sdkFile.isFile && sdkFile.length() > 0

    /** MAG160s on USB; [noAccess] when one is there but this user may not open it. */
    class Presence(val count: Int, val noAccess: Boolean)

    fun present(): Presence {
        val exe = helper.getOrThrow()
        val p = ProcessBuilder(exe.path, "--list").redirectErrorStream(false).start()
        p.outputStream.close()
        if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); error("magbridge --list timed out") }
        val words = p.inputStream.bufferedReader().readText().trim().split(' ')
        val n = words.firstOrNull()?.toIntOrNull() ?: error("magbridge --list: ${words.joinToString(" ")}")
        return Presence(maxOf(n, 0), words.getOrNull(1) == "access")
    }

    /** Takes libcoresdk.so (arm64-v8a), or an APK carrying it; null when done, else why not. */
    fun importSdk(f: File): String? {
        val bytes = runCatching {
            if (f.name.endsWith(".apk", true) || f.name.endsWith(".zip", true)) ZipFile(f).use { z ->
                val e = z.getEntry(APK_LIB) ?: return if (z.getEntry(APK_LIB32) != null) S.sdkArm32 else S.sdkNotInApk
                z.getInputStream(e).use { it.readBytes() }
            } else f.readBytes()
        }.getOrElse { return it.message ?: it.javaClass.simpleName }
        val elf = bytes.size > 64 && bytes[0] == 0x7f.toByte() && bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() && bytes[3] == 'F'.code.toByte()
        if (!elf) return S.sdkNotSdk
        val machine = (bytes[18].toInt() and 0xff) or ((bytes[19].toInt() and 0xff) shl 8)
        if (machine == 40) return S.sdkArm32                    // EM_ARM: the 32-bit build
        if (machine != 183 || !contains(bytes, "MAG_StartProcessImage") || !contains(bytes, "libusb_wrap_fd"))
            return S.sdkNotSdk
        storageDir.mkdirs()
        val tmp = File(storageDir, "libcoresdk.so.tmp")
        tmp.writeBytes(bytes)
        sdkFile.delete()
        if (!tmp.renameTo(sdkFile)) return "cannot write ${sdkFile.path}"
        return null
    }

    private fun contains(b: ByteArray, s: String): Boolean {
        val k = s.toByteArray()
        outer@ for (i in 0..b.size - k.size) {
            for (j in k.indices) if (b[i + j] != k[j]) continue@outer
            return true
        }
        return false
    }
}

/** A MAG160, streamed by the magbridge child process (its messages: native/magbridge/host.cpp). */
class Mag160Source : LiveSource {
    private class Frame(val seq: Int, val t: FloatArray)

    private val proc: Process
    private val inp: DataInputStream
    private val frames = ArrayBlockingQueue<Frame>(2)
    @Volatile private var failure: String? = null
    @Volatile private var lastFfc = ""
    private var count = 0L
    private var dropped = 0L
    private var lastSeq = -1

    override val width: Int
    override val height: Int
    override val label: String
    private val serial: String
    override val baseEmissivity: Float
    /** The SDK's ambient °C (its correction block), for the log; null from an older helper. */
    val ambient: Float?
    override val canFfc = true

    init {
        val exe = Mag160.helper.getOrThrow()
        if (!Mag160.sdkReady()) throw IllegalStateException(S.sdkMissing)
        proc = ProcessBuilder(exe.path, Mag160.sdkFile.path, Mag160.storageDir.path)
            .redirectError(File(Mag160.storageDir, "magbridge.log"))
            .start()
        inp = DataInputStream(proc.inputStream.buffered(1 shl 17))
        // the first message: INFO, or why the camera could not be linked
        val (tag, payload) = try { readMessage() } catch (e: EOFException) {
            proc.waitFor(2, TimeUnit.SECONDS)
            throw IllegalStateException("magbridge exited (${exitText()})")
        }
        if (tag == "ERR ") { proc.waitFor(2, TimeUnit.SECONDS); throw IllegalStateException(explain(String(payload))) }
        if (tag != "INFO") { proc.destroyForcibly(); throw IllegalStateException("magbridge: $tag first") }
        val f = String(payload).split('\t')
        width = f[0].toInt(); height = f[1].toInt()
        serial = f.getOrElse(2) { "" }
        // the SDK's own correction: the ε its temperatures assume (an older helper: none, 1.0)
        baseEmissivity = f.getOrNull(5)?.toFloatOrNull()?.takeIf { it in 0.05f..1f } ?: 1f
        ambient = f.getOrNull(6)?.toFloatOrNull()
        label = "MAG160 · ${serial.substringAfter('-', serial)}"
        Thread({ pump() }, "magbridge").apply { isDaemon = true; start() }
    }

    /** The child's messages: frames to the queue (the oldest dropped), the rest noted. */
    private fun pump() {
        try {
            while (true) {
                val (tag, p) = readMessage()
                when (tag) {
                    "FRAM" -> {
                        val seq = le(p, 0); val w = le(p, 4); val h = le(p, 8)
                        if (w != width || h != height) continue
                        val t = FloatArray(w * h) { i -> le(p, 12 + 4 * i) / 1000f }
                        while (!frames.offer(Frame(seq, t))) { frames.poll(); dropped++ }
                    }
                    "FFC " -> lastFfc = if (le(p, 0) != 0) "FFC ok" else "FFC failed"
                    "ERR " -> { failure = explain(String(p)); return }
                }
            }
        } catch (e: Exception) {
            if (failure == null) failure = "magbridge exited (${exitText()})"
        }
    }

    override fun next(timeoutMs: Int): FloatArray? {
        val f = frames.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        if (f == null) { failure?.let { throw java.io.IOException(it) }; return null }
        count++; lastSeq = f.seq
        return f.t
    }

    @Synchronized override fun ffc() {
        runCatching { proc.outputStream.write("ffc\n".toByteArray()); proc.outputStream.flush() }
    }

    override fun diag() = "$serial · $count frames · seq $lastSeq · $dropped dropped" + (if (lastFfc.isEmpty()) "" else " · $lastFfc")

    override fun close() {
        synchronized(this) { runCatching { proc.outputStream.write("quit\n".toByteArray()); proc.outputStream.close() } }
        if (!proc.waitFor(3, TimeUnit.SECONDS)) proc.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
    }

    private fun readMessage(): Pair<String, ByteArray> {
        val head = ByteArray(8)
        inp.readFully(head)
        val n = le(head, 4)
        if (n < 0 || n > 64 shl 20) throw java.io.IOException("magbridge: bad message length $n")
        val p = ByteArray(n)
        inp.readFully(p)
        return String(head, 0, 4, Charsets.US_ASCII) to p
    }

    private fun exitText(): String =
        if (proc.isAlive) "still running" else "code ${proc.exitValue()}; log: ${File(Mag160.storageDir, "magbridge.log").path}"

    private fun explain(why: String) = when {
        why.startsWith("access") -> S.mag160NoAccess
        why.startsWith("no MAG160") -> S.mag160NotFound
        else -> why
    }

    private fun le(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
}
