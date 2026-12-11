package com.magnity.desktop

import java.io.File
import java.security.MessageDigest

/** The native pieces that ride in the jar (`/native/<os>-x64/`), unpacked once per version
 *  to a per-user cache folder. */
object NativeFiles {
    private val os = System.getProperty("os.name").lowercase()
    val windows = "win" in os

    /** This OS's folder in the jar, or null where there is none. */
    val osDir: String? = when {
        windows -> "windows-x64"
        "linux" in os -> "linux-x64"
        else -> null
    }

    /** %LOCALAPPDATA% or ~/.cache. */
    val cacheHome: File = System.getenv("LOCALAPPDATA")?.let(::File) ?: File(System.getProperty("user.home"), ".cache")

    /** [name] from this OS's folder in the jar, on disk; throws when this build has none. */
    fun extract(name: String, executable: Boolean = false): File {
        val dir = osDir ?: error("no native support on ${System.getProperty("os.name")}")
        val bytes = NativeFiles::class.java.getResourceAsStream("/native/$dir/$name")?.use { it.readBytes() }
            ?: error("this build has no $dir/$name")
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }
        val f = File(cacheHome, "LibreTherm/native/$hash/$name")
        if (!f.isFile || f.length() != bytes.size.toLong()) {
            f.parentFile.mkdirs()
            val tmp = File(f.parentFile, "$name.tmp")
            tmp.writeBytes(bytes)
            if (executable) tmp.setExecutable(true)
            tmp.renameTo(f)
        }
        if (executable && !f.canExecute()) f.setExecutable(true)
        return f
    }
}
