package de.robv.android.xposed.callbacks

import android.view.View

abstract class XC_LayoutInflated(priority: Int = PRIORITY_DEFAULT) : XCallback(priority) {
    class LayoutInflatedParam : Param() {
        @JvmField var view: View? = null
        @JvmField var id: Int = 0
        @JvmField var res: android.content.res.XResources? = null
        @JvmField var variant: Int = 0
    }
    @Throws(Throwable::class)
    abstract fun handleLayoutInflated(liparam: LayoutInflatedParam)
    override fun call(param: Param) { handleLayoutInflated(param as LayoutInflatedParam) }
    companion object {
        const val VARIANT_ANY = 0
        const val VARIANT_NORMAL = 1
        const val VARIANT_LANDSCAPE = 2
        const val VARIANT_PORTRAIT = 3
    }
}
