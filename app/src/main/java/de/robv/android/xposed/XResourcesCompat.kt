package de.robv.android.xposed

import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.util.DisplayMetrics

/** 部分模块按 de.robv 包引用 XResources/XModuleResources 的兼容别名类。 */
open class XResources(assets: AssetManager, metrics: DisplayMetrics, config: Configuration) :
    android.content.res.XResources(assets, metrics, config) {
    companion object {
        @JvmStatic fun init(packageName: String, origRes: Resources): XResources =
            XResources(origRes.assets, origRes.displayMetrics, origRes.configuration)
    }
}

open class XModuleResources(assets: AssetManager, metrics: DisplayMetrics, config: Configuration) :
    android.content.res.XModuleResources(assets, metrics, config) {
    companion object {
        @JvmStatic fun createInstance(modulePath: String, origRes: Resources?): XModuleResources {
            val base = origRes ?: Resources.getSystem()
            return XModuleResources(base.assets, base.displayMetrics, base.configuration)
        }
    }
}

interface IXposedMod

interface IXposedHookCmdInit {
    class CmdInitParam {
        @JvmField var modulePath: String? = null
        @JvmField var args: Array<String> = emptyArray()
    }
    @Throws(Throwable::class)
    fun initCmdApp(cmdParam: CmdInitParam)
}

object SELinuxHelper {
    @JvmStatic fun getAppDataFileService(): Any? = null
    @JvmStatic fun getContext(): String = ""
    @JvmStatic fun isSELinuxEnabled(): Boolean = true
    @JvmStatic fun isSELinuxEnforced(): Boolean = true
}
