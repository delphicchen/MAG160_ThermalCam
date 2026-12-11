package android.util

/** Stand-in for Android's Log: to stderr when LIBRETHERM_LOG is set. */
object Log {
    private val on = System.getenv("LIBRETHERM_LOG") != null
    private fun out(level: String, tag: String, msg: String, t: Throwable?): Int {
        if (on) { System.err.println("$level/$tag: $msg"); t?.printStackTrace() }
        return 0
    }
    @JvmStatic fun d(tag: String, msg: String) = out("D", tag, msg, null)
    @JvmStatic fun i(tag: String, msg: String) = out("I", tag, msg, null)
    @JvmStatic fun w(tag: String, msg: String) = out("W", tag, msg, null)
    @JvmStatic fun w(tag: String, msg: String, t: Throwable?) = out("W", tag, msg, t)
    @JvmStatic fun e(tag: String, msg: String) = out("E", tag, msg, null)
    @JvmStatic fun e(tag: String, msg: String, t: Throwable?) = out("E", tag, msg, t)
}
