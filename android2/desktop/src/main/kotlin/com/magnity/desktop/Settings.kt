package com.magnity.desktop

import java.util.prefs.Preferences

/** What the desktop app remembers between runs (java.util.prefs: the registry on Windows,
 *  ~/.java on Linux). */
object Settings {
    private val p: Preferences = Preferences.userRoot().node("io/github/delphicchen/openthermal/desktop")

    fun loadLook(): Look {
        val d = Look()
        return Look(
            palette = p.get("palette", d.palette),
            gamma = p.getFloat("gamma", d.gamma),
            auto = p.getBoolean("auto", d.auto),
            lo = p.getFloat("lo", d.lo),
            hi = p.getFloat("hi", d.hi),
            denoise = p.getBoolean("denoise", d.denoise),
            dde = p.getBoolean("dde", d.dde),
            smooth = p.getBoolean("smooth", d.smooth),
        )
    }

    fun saveLook(l: Look) {
        p.put("palette", l.palette); p.putFloat("gamma", l.gamma); p.putBoolean("auto", l.auto)
        p.putFloat("lo", l.lo); p.putFloat("hi", l.hi); p.putBoolean("denoise", l.denoise)
        p.putBoolean("dde", l.dde); p.putBoolean("smooth", l.smooth)
    }

    var lastDir: String?
        get() = p.get("last_dir", null)
        set(v) { if (v == null) p.remove("last_dir") else p.put("last_dir", v) }

    /** Where camera recordings go: the last folder used, else Videos/LibreTherm (or ~/LibreTherm). */
    var recordDir: String
        get() = p.get("record_dir", null) ?: run {
            val home = java.io.File(System.getProperty("user.home"))
            val videos = java.io.File(home, "Videos")
            java.io.File(if (videos.isDirectory) videos else home, "LibreTherm").path
        }
        set(v) = p.put("record_dir", v)

    var loop: Boolean
        get() = p.getBoolean("loop", true)
        set(v) = p.putBoolean("loop", v)
}
