package android.content.res

import android.util.DisplayMetrics
import de.robv.android.xposed.callbacks.XC_LayoutInflated
import de.robv.android.xposed.callbacks.IXUnhook

/** 资源 hook 兼容桩：签名对齐官方，沙盒内不真正替换资源，避免模块类加载失败。 */
open class XResources(assets: AssetManager, metrics: DisplayMetrics, config: Configuration) :
    Resources(assets, metrics, config) {

    interface DrawableLoader { fun newDrawable(xres: XResources, id: Int): android.graphics.drawable.Drawable? }
    interface DimensionReplacement { fun getDimension(xres: XResources, id: Int): Float }
    interface ResourceNames { fun getResourcePackageName(id: Int): String; fun getResourceTypeName(id: Int): String; fun getResourceEntryName(id: Int): String }

    private class UnhookImpl(private val callback: XC_LayoutInflated) : IXUnhook<XC_LayoutInflated> {
        override fun unhook() {}
        override fun getCallback(): XC_LayoutInflated = callback
    }

    fun hookLayout(packageName: String, type: String, name: String, callback: XC_LayoutInflated): IXUnhook<XC_LayoutInflated> = UnhookImpl(callback)
    fun hookLayout(id: Int, callback: XC_LayoutInflated): IXUnhook<XC_LayoutInflated> = UnhookImpl(callback)
    fun hookLayout(packageName: String, type: String, name: String, variant: Int, callback: XC_LayoutInflated): IXUnhook<XC_LayoutInflated> = UnhookImpl(callback)
    fun hookLayout(id: Int, variant: Int, callback: XC_LayoutInflated): IXUnhook<XC_LayoutInflated> = UnhookImpl(callback)

    fun setReplacement(packageName: String, type: String, name: String, replacement: Any?) {}
    fun setReplacement(id: Int, replacement: Any?) {}
    fun setReplacement(packageName: String, type: String, name: String, variant: Int, replacement: Any?) {}
    fun setReplacement(id: Int, variant: Int, replacement: Any?) {}
    fun setReplacement(packageName: String, type: String, name: String, replacementId: Int) {}
    fun setReplacement(id: Int, replacementId: Int) {}

    fun getPackageName(): String = ""
    fun isFirstLoad(): Boolean = true

    companion object {
        @JvmStatic fun init(packageName: String, origRes: Resources): XResources =
            XResources(origRes.assets, origRes.displayMetrics, origRes.configuration)
        @JvmStatic fun cloneToOtherResDir(resDir: String) {}
        @JvmStatic fun setSystemWideReplacement(packageName: String, type: String, name: String, replacement: Any?) {}
        @JvmStatic fun setSystemWideReplacement(id: Int, replacement: Any?) {}
        @JvmStatic fun getSystem(): XResources = XResources(Resources.getSystem().assets, Resources.getSystem().displayMetrics, Resources.getSystem().configuration)
    }
}

open class XModuleResources(assets: AssetManager, metrics: DisplayMetrics, config: Configuration) :
    XResources(assets, metrics, config) {
    companion object {
        @JvmStatic fun createInstance(modulePath: String, origRes: Resources?): XModuleResources {
            val base = origRes ?: Resources.getSystem()
            return XModuleResources(base.assets, base.displayMetrics, base.configuration)
        }
        @JvmStatic fun createInstance(modulePath: String, origRes: XResources?): XModuleResources {
            val base: Resources = origRes ?: Resources.getSystem()
            return XModuleResources(base.assets, base.displayMetrics, base.configuration)
        }
    }
}
