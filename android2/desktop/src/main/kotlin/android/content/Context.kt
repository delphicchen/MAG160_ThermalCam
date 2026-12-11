package android.content

/**
 * Stand-in for the bits of Android's Context the phone's camera sources use on the PC: the
 * USB service (com.magnity.desktop.LibUsb underneath) and preferences (java.util.prefs).
 */
open class Context {
    open fun getSystemService(name: String): Any? = if (name == USB_SERVICE) android.hardware.usb.UsbManager() else null
    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences = SharedPreferences.Prefs(name)

    companion object {
        const val USB_SERVICE = "usb"
        const val MODE_PRIVATE = 0
    }
}

/** Stand-in for Android's SharedPreferences: strings, ints, longs and booleans in
 *  java.util.prefs under LibreTherm/<name>. */
interface SharedPreferences {
    fun getString(key: String, def: String?): String?
    fun getInt(key: String, def: Int): Int
    fun getLong(key: String, def: Long): Long
    fun getBoolean(key: String, def: Boolean): Boolean
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, v: String?): Editor
        fun putInt(key: String, v: Int): Editor
        fun putLong(key: String, v: Long): Editor
        fun putBoolean(key: String, v: Boolean): Editor
        fun remove(key: String): Editor
        fun apply()
        fun commit(): Boolean
    }

    class Prefs(name: String) : SharedPreferences {
        private val p = java.util.prefs.Preferences.userRoot().node("LibreTherm").node(name)
        override fun getString(key: String, def: String?) = p.get(key, def)
        override fun getInt(key: String, def: Int) = p.getInt(key, def)
        override fun getLong(key: String, def: Long) = p.getLong(key, def)
        override fun getBoolean(key: String, def: Boolean) = p.getBoolean(key, def)
        override fun edit(): Editor = object : Editor {
            private val ops = mutableListOf<() -> Unit>()
            override fun putString(key: String, v: String?) = apply { ops += { if (v == null) p.remove(key) else p.put(key, v) } }
            override fun putInt(key: String, v: Int) = apply { ops += { p.putInt(key, v) } }
            override fun putLong(key: String, v: Long) = apply { ops += { p.putLong(key, v) } }
            override fun putBoolean(key: String, v: Boolean) = apply { ops += { p.putBoolean(key, v) } }
            override fun remove(key: String) = apply { ops += { p.remove(key) } }
            override fun apply() { ops.forEach { it() }; ops.clear(); runCatching { p.flush() } }
            override fun commit(): Boolean { apply(); return true }
        }
    }
}
