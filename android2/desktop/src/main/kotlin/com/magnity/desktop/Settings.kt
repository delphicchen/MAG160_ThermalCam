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
            srModel = p.get("sr_model", d.srModel),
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
        p.putBoolean("sr", l.sr); p.putInt("sr_gpu", l.srGpu); p.put("sr_model", l.srModel); p.putBoolean("interp", l.interp)
        p.putBoolean("emis_custom", l.emisCustom); p.putFloat("emissivity", l.emissivity); p.putFloat("reflected", l.reflected)
    }

    /** Rotation (0/90/180/270) and mirror for [key]: "file" for recordings, "cam:<name>" per
     *  camera, as the phone keeps its mirror per camera. Not part of [saveLook]. */
    fun orientation(key: String): Pair<Int, Boolean> =
        p.getInt("rotation@$key", 0).let { if (it in setOf(0, 90, 180, 270)) it else 0 } to p.getBoolean("mirror@$key", false)

    fun setOrientation(key: String, rotation: Int, mirror: Boolean) {
        p.putInt("rotation@$key", rotation); p.putBoolean("mirror@$key", mirror)
    }

    /** Thermal SR's AUTO pick: "<the GPUs' names>\t<device>" (ThermalSr.autoChoice). */
    var srAutoPick: String?
        get() = p.get("sr_auto_pick", null)
        set(v) { if (v == null) p.remove("sr_auto_pick") else p.put("sr_auto_pick", v) }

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

    /** The analysis charts under the picture (histogram, profile). */
    var charts: Boolean
        get() = p.getBoolean("charts", false)
        set(v) = p.putBoolean("charts", v)

    var loop: Boolean
        get() = p.getBoolean("loop", true)
        set(v) = p.putBoolean("loop", v)
}
