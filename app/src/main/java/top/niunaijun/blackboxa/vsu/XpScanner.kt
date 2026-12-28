package top.niunaijun.blackboxa.vsu

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import java.io.File
import java.util.zip.ZipFile

data class XpModule(
    val name: String,
    val packageName: String,
    val version: String,
    val description: String,
    val scope: List<String>,
    val sourceDir: String,
    val splitSourceDirs: List<String> = emptyList(),
    val icon: Drawable?,
    val imported: Boolean
)

/** 扫描本机已安装应用 + 手动导入的 APK，识别 Xposed 模块。 */
object XpScanner {

    fun scan(ctx: Context): List<XpModule> {
        val result = mutableListOf<XpModule>()
        val pm = ctx.packageManager
        try {
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (ai in apps) {
                try {
                    val mod = inspect(ctx, ai, imported = false) ?: continue
                    result.add(mod)
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            VsuStore.log(ctx, "XP 扫描失败: ${e.message}")
        }
        // 手动导入的模块 APK
        try {
            VsuStore.xpImportDir(ctx).listFiles()?.filter { it.name.endsWith(".apk") }?.forEach { f ->
                try {
                    val pi = pm.getPackageArchiveInfo(
                        f.absolutePath, PackageManager.GET_META_DATA
                    ) ?: return@forEach
                    val ai = pi.applicationInfo ?: return@forEach
                    ai.sourceDir = f.absolutePath
                    ai.publicSourceDir = f.absolutePath
                    val mod = inspect(ctx, ai, imported = true, versionOverride = pi.versionName)
                    if (mod != null && result.none { it.packageName == mod.packageName }) {
                        result.add(mod)
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return result.sortedBy { it.name.lowercase() }
    }

    private fun inspect(
        ctx: Context, ai: ApplicationInfo, imported: Boolean,
        versionOverride: String? = null
    ): XpModule? {
        val pm = ctx.packageManager
        val meta = ai.metaData
        val hasMetaFlag = meta?.getBoolean("xposedmodule", false) == true
        val initClasses = readXposedInit(ai.sourceDir)
        if (!hasMetaFlag && initClasses.isEmpty()) return null

        val desc = meta?.getString("xposeddescription") ?: ""
        val scope = mutableListOf<String>()
        try {
            val scopeRes = meta?.getInt("xposedscope", 0) ?: 0
            if (scopeRes != 0) {
                val res = pm.getResourcesForApplication(ai)
                scope.addAll(res.getStringArray(scopeRes))
            } else {
                meta?.getString("xposedscope")?.let {
                    scope.addAll(it.split(",", ";", " ").filter { s -> s.isNotBlank() })
                }
            }
        } catch (_: Exception) {
        }
        val version = versionOverride ?: try {
            pm.getPackageInfo(ai.packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }
        return XpModule(
            name = try { pm.getApplicationLabel(ai).toString() } catch (_: Exception) { ai.packageName },
            packageName = ai.packageName,
            version = version,
            description = desc,
            scope = scope,
            sourceDir = ai.sourceDir,
            splitSourceDirs = ai.splitSourceDirs?.toList() ?: emptyList(),
            icon = try { pm.getApplicationIcon(ai) } catch (_: Exception) { null },
            imported = imported
        )
    }

    /** 读取模块 APK 的 assets/xposed_init 入口类列表（新式模块为 META-INF/xposed/java_init.list）。 */
    fun readXposedInit(apkPath: String?): List<String> {
        if (apkPath.isNullOrBlank() || !File(apkPath).exists()) return emptyList()
        val entries = listOf("assets/xposed_init", "META-INF/xposed/java_init.list")
        try {
            ZipFile(apkPath).use { zip ->
                for (entry in entries) {
                    val e = zip.getEntry(entry) ?: continue
                    val text = zip.getInputStream(e).bufferedReader().readText()
                    return text.lines().map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                }
            }
        } catch (_: Exception) {
        }
        return emptyList()
    }
}
