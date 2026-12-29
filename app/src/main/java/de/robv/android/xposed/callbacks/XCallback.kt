package de.robv.android.xposed.callbacks

import java.io.Serializable

abstract class XCallback(@JvmField val priority: Int = PRIORITY_DEFAULT) : Comparable<XCallback>, Serializable {
    companion object {
        const val PRIORITY_HIGHEST = 10000
        const val PRIORITY_DEFAULT = 50
        const val PRIORITY_LOWEST = -10000
    }
    open class Param {
        private val extras = java.util.Collections.synchronizedMap(HashMap<String, Any?>())
        fun getObjectExtra(key: String): Any? = extras[key]
        fun setObjectExtra(key: String, extra: Any?) { extras[key] = extra }
    }
    @Throws(Throwable::class)
    abstract fun call(param: Param)
    override fun compareTo(other: XCallback): Int = other.priority.compareTo(priority)
}
