package de.robv.android.xposed.callbacks

import android.content.pm.ApplicationInfo

abstract class XC_LoadPackage(priority: Int = PRIORITY_DEFAULT) : XCallback(priority) {
    class LoadPackageParam : Param() {
        @JvmField var packageName: String = ""
        @JvmField var processName: String = ""
        @JvmField var classLoader: ClassLoader = XC_LoadPackage::class.java.classLoader
        @JvmField var appInfo: ApplicationInfo? = null
        @JvmField var isFirstApplication: Boolean = true
    }
    @Throws(Throwable::class)
    abstract fun handleLoadPackage(lpparam: LoadPackageParam)
    override fun call(param: Param) { handleLoadPackage(param as LoadPackageParam) }
}
