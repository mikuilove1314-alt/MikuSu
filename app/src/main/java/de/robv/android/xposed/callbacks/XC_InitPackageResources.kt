package de.robv.android.xposed.callbacks

abstract class XC_InitPackageResources(priority: Int = PRIORITY_DEFAULT) : XCallback(priority) {
    class InitPackageResourcesParam : Param() {
        @JvmField var packageName: String = ""
        @JvmField var res: android.content.res.XResources? = null
    }
    @Throws(Throwable::class)
    abstract fun handleInitPackageResources(resparam: InitPackageResourcesParam)
    override fun call(param: Param) { handleInitPackageResources(param as InitPackageResourcesParam) }
}
