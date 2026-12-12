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
            autoGamma = p.getBoolean("auto_gamma", d.autoGamma),
            auto = p.getBoolean("auto", d.auto),
            lo = p.getFloat("lo", d.lo),
            hi = p.getFloat("hi", d.hi),
            denoise = p.getBoolean("denoise", d.denoise),
            dde = p.getBoolean("dde", d.dde),
            smooth = p.getBoolean("smooth", d.smooth),
            sr = p.getBoolean("sr", d.sr),
            srGpu = p.getInt("sr_gpu", d.srGpu),
            srModel = p.get("sr_quality", d.srModel),   // "sr_model" (v6 / v7) before AUTO quality: dropped
            interp = p.getBoolean("interp", d.interp),
            emisCustom = p.getBoolean("emis_custom", d.emisCustom),
            emissivity = p.getFloat("emissivity", d.emissivity),
            reflected = p.getFloat("reflected", d.reflected),
        )
    }

    fun saveLook(l: Look) {
        p.put("palette", l.palette); p.putFloat("gamma", l.gamma); p.putBoolean("auto_gamma", l.autoGamma); p.putBoolean("auto", l.auto)
        p.putFloat("lo", l.lo); p.putFloat("hi", l.hi); p.putBoolean("denoise", l.denoise)
        p.putBoolean("dde", l.dde); p.putBoolean("smooth", l.smooth)
        p.putBoolean("sr", l.sr); p.putInt("sr_gpu", l.srGpu); p.put("sr_quality", l.srModel); p.putBoolean("interp", l.interp)
        p.putBoolean("emis_custom", l.emisCustom); p.putFloat("emissivity", l.emissivity); p.putFloat("reflected", l.reflected)
    }

    /** Rotation (0/90/180/270) and mirror for [key]: "file" for recordings, "cam:<name>" per
     *  camera, as the phone keeps its mirror per camera. Not part of [saveLook]. */
    fun orientation(key: String): Pair<Int, Boolean> =
        p.getInt("rotation@$key", 0).let { if (it in setOf(0, 90, 180, 270)) it else 0 } to p.getBoolean("mirror@$key", false)

    fun setOrientation(key: String, rotation: Int, mirror: Boolean) {
        p.putInt("rotation@$key", rotation); p.putBoolean("mirror@$key", mirror)
    }

    /** Thermal SR's timings on this machine (ThermalSr.cpuThreads, timedAuto): key → value. */
    fun srTimed(key: String): String? = p.node("sr_timed").get(prefKey(key), null)
    fun setSrTimed(key: String, v: String) = p.node("sr_timed").put(prefKey(key), v)
    /** java.util.prefs keys: at most 80 characters, no '/'. */
    private fun prefKey(k: String) = k.replace('/', '_').let { if (it.length <= 72) it else it.take(56) + "#" + Integer.toHexString(it.hashCode()) }

    /** Take each camera's flat field (FlatField) off its frames. */
    var flatFieldOn: Boolean
        get() = p.getBoolean("flat_field_on", true)
        set(v) = p.putBoolean("flat_field_on", v)

    /** Flat fields (FlatField.encode) per camera key, as files: a 256×192 one is longer than
     *  a preference may be (8 KB). %APPDATA%\LibreTherm\flat, else ~/.config/LibreTherm/flat. */
    private val flatDir: java.io.File
        get() = (System.getenv("APPDATA")?.let { java.io.File(it, "LibreTherm") }
                 ?: java.io.File(System.getenv("XDG_CONFIG_HOME")
                                 ?: (System.getProperty("user.home") + "/.config"), "LibreTherm")).resolve("flat")
    private fun flatFile(key: String) =
        java.io.File(flatDir, prefKey(key).replace(Regex("[^A-Za-z0-9._@#-]"), "_") + ".txt")
    fun flatField(key: String): String? = runCatching { flatFile(key).readText() }.getOrNull()
    fun setFlatField(key: String, v: String?) {
        runCatching {
            val f = flatFile(key)
            if (v == null) f.delete() else { f.parentFile.mkdirs(); f.writeText(v) }
        }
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

    /** Where snapshots go: the last folder used, else Pictures/LibreTherm (or ~/LibreTherm). */
    var snapshotDir: String
        get() = p.get("snapshot_dir", null) ?: run {
            val home = java.io.File(System.getProperty("user.home"))
            val pics = java.io.File(home, "Pictures")
            java.io.File(if (pics.isDirectory) pics else home, "LibreTherm").path
        }
        set(v) = p.put("snapshot_dir", v)

    /** The UI language: "system", "zh-TW", "zh-CN" or "en" (S.LANGUAGES). */
    var language: String
        get() = p.get("language", "system")
        set(v) = p.put("language", v)

    /** The side panel: shown, and the page open in it (0 display … 3 settings). */
    var panel: Boolean
        get() = p.getBoolean("panel", true)
        set(v) = p.putBoolean("panel", v)
    var panelTab: Int
        get() = p.getInt("panel_tab", 0).coerceIn(0, 3)
        set(v) = p.putInt("panel_tab", v)

    /** The picture keeps its proportions (else it is stretched to the window). */
    var keepAspect: Boolean
        get() = p.getBoolean("keep_aspect", true)
        set(v) = p.putBoolean("keep_aspect", v)

    /** The window's last size, dp, and whether it was maximised. */
    var windowSize: Pair<Int, Int>?
        get() = p.getInt("window_w", 0).takeIf { it >= 400 }?.let { w -> p.getInt("window_h", 0).takeIf { it >= 300 }?.let { w to it } }
        set(v) { if (v != null) { p.putInt("window_w", v.first); p.putInt("window_h", v.second) } }
    var windowMaximized: Boolean
        get() = p.getBoolean("window_max", false)
        set(v) = p.putBoolean("window_max", v)

    /** The analysis charts under the picture (histogram, profile). */
    var charts: Boolean
        get() = p.getBoolean("charts", false)
        set(v) = p.putBoolean("charts", v)

    var loop: Boolean
        get() = p.getBoolean("loop", true)
        set(v) = p.putBoolean("loop", v)
}
