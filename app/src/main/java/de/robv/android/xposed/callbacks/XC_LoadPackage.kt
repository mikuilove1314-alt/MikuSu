package de.robv.android.xposed.callbacks

import android.content.pm.ApplicationInfo

/** VSu 内置的 Xposed API 兼容层（签名与官方 API 82 对齐的子集）。 */
abstract class XC_LoadPackage {
    class LoadPackageParam {
        // @JvmField 对齐原版 public 字段，Java 模块直读 lpparam.packageName
        @JvmField var packageName: String = ""
        @JvmField var processName: String = ""
        @JvmField var classLoader: ClassLoader = XC_LoadPackage::class.java.classLoader
        @JvmField var appInfo: ApplicationInfo? = null
        @JvmField var isFirstApplication: Boolean = true
    }
}
