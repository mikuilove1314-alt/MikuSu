package top.niunaijun.blackboxa.vsu

import android.content.Context
import java.io.File
import java.util.Properties

/**
 * VSu 自有配置存储。宿主进程写入 files/vsu/vsu.properties；
 * 同时镜像一份到每个分身的数据目录，分身进程注入时直接读自己数据目录的副本，
 * 避免跨目录访问被 IO 重定向影响。
 */
object VsuStore {
    const val MODE_CLEAN = "clean"
    const val MODE_ROOT = "root"

    // ---- KernelSU 虚拟激活模式：lkm / gki（默认 LKM，仅沙盒内模拟显示） ----
    const val ACT_LKM = "lkm"
    const val ACT_GKI = "gki"

    fun activationMode(ctx: Context): String =
        if (get(ctx, "ksu.activation", ACT_LKM) == ACT_GKI) ACT_GKI else ACT_LKM

    fun setActivationMode(ctx: Context, mode: String) {
        put(ctx, "ksu.activation", if (mode == ACT_GKI) ACT_GKI else ACT_LKM)
        writeActivationFile(ctx)
        log(ctx, "KSU 虚拟激活模式 -> ${activationMode(ctx)}（重启管理器分身生效）")
    }

    /** 激活模式文件，供虚拟 ksud 脚本读取（env 缺失时兜底）。 */
    fun activationFile(ctx: Context) = File(dir(ctx), "activation.txt")

    fun writeActivationFile(ctx: Context) {
        try { activationFile(ctx).writeText(activationMode(ctx) + "\n") } catch (_: Exception) {}
    }

    fun dir(ctx: Context): File = File(ctx.filesDir, "vsu").apply { mkdirs() }
    fun binDir(ctx: Context): File = File(dir(ctx), "bin").apply { mkdirs() }
    fun rootHome(ctx: Context): File = File(dir(ctx), "root_home").apply { mkdirs() }
    fun suReqDir(ctx: Context): File = File(dir(ctx), "su_req").apply { mkdirs() }
    fun xpImportDir(ctx: Context): File = File(dir(ctx), "xp_imports").apply { mkdirs() }

    /** 模块 APK 沙盒共享副本目录：宿主复制进来，分身进程直接读，避免分身内查不到宿主已装模块。 */
    fun xpModuleDir(ctx: Context, modulePkg: String): File =
        File(File(dir(ctx), "xp_modules"), modulePkg).apply { mkdirs() }

    /** 已复制的模块 APK（base 在前，splits 在后）；无副本返回空。 */
    fun moduleApkFiles(ctx: Context, modulePkg: String): List<String> {
        val files = xpModuleDir(ctx, modulePkg).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".apk") && it.length() > 0 }
            ?: return emptyList()
        return files.sortedBy { if (it.name == "base.apk") "" else it.name }
            .map { it.absolutePath }
    }

    /**
     * 宿主侧把模块 APK（base+splits）复制进沙盒共享目录。
     * 分身进程的 PackageManager 是虚拟化的，查不到宿主已装模块
     * （真机日志「XP模块未找到: org.jiu.diao」即此因），必须靠副本加载。
     */
    fun ensureModuleCopy(ctx: Context, modulePkg: String, sourcePaths: List<String>): Boolean {
        return try {
            val dst = xpModuleDir(ctx, modulePkg)
            var ok = false
            sourcePaths.filter { it.isNotBlank() }.forEachIndexed { i, path ->
                val src = File(path)
                if (!src.exists()) return@forEachIndexed
                val name = if (i == 0) "base.apk" else "split_$i.apk"
                val out = File(dst, name)
                if (!out.exists() || out.length() != src.length() ||
                    out.lastModified() < src.lastModified()
                ) {
                    src.copyTo(out, overwrite = true)
                    out.setReadable(true, false)
                }
                ok = true
            }
            if (ok) log(ctx, "XP 模块副本就绪 $modulePkg -> ${moduleApkFiles(ctx, modulePkg).size} 个 APK")
            ok
        } catch (e: Exception) {
            log(ctx, "XP 模块副本失败 $modulePkg: ${e.message}")
            false
        }
    }
    /** 模块配置镜像：shared_prefs XML 放 xp_prefs/<mod>/，files 放 xp_config/<mod>/。 */
    fun xpPrefsDir(ctx: Context, modulePkg: String): File =
        File(File(dir(ctx), "xp_prefs"), modulePkg).apply { mkdirs() }

    fun xpConfigDir(ctx: Context, modulePkg: String): File =
        File(File(dir(ctx), "xp_config"), modulePkg).apply { mkdirs() }

    /**
     * 同步模块配置进沙盒镜像（v0.1.6）。文字替换类模块的规则/开关存在
     * 模块应用自身数据里，注入进程读不到就是空规则、hook 成功也无效果。
     * 来源依次尝试：①模块分身数据目录（把模块克隆进沙盒、在沙盒内设置
     * 规则，最可靠）②宿主私有目录（通常无权限，读不到如实记录）
     * ③外部存储 Android/data/<mod>/files（部分模块把规则放这里）。
     * 返回同步摘要并写日志，模块页手动同步按钮与注入前自动同步共用。
     */
    fun syncModuleConfig(ctx: Context, modulePkg: String): String {
        var prefs = 0
        var files = 0
        val sources = mutableListOf<String>()
        fun copyPrefs(from: File, label: String) {
            if (!from.isDirectory) return
            from.listFiles()?.filter { it.isFile && it.name.endsWith(".xml") }
                ?.forEach { f ->
                    try {
                        val dst = File(xpPrefsDir(ctx, modulePkg), f.name)
                        if (!dst.exists() || dst.length() != f.length() ||
                            dst.lastModified() < f.lastModified()
                        ) f.copyTo(dst, overwrite = true)
                        prefs++
                        if (label !in sources) sources.add(label)
                    } catch (_: Exception) {
                    }
                }
        }
        fun copyFiles(from: File, label: String, root: File = from, depth: Int = 0) {
            if (!from.isDirectory || depth > 3) return
            from.listFiles()?.forEach { f ->
                try {
                    if (f.isDirectory) copyFiles(f, label, root, depth + 1)
                    else if (f.length() in 1..2_000_000) {
                        val rel = f.absolutePath.removePrefix(root.absolutePath)
                        val dst = File(xpConfigDir(ctx, modulePkg), "files${rel}")
                        dst.parentFile?.mkdirs()
                        if (!dst.exists() || dst.length() != f.length() ||
                            dst.lastModified() < f.lastModified()
                        ) f.copyTo(dst, overwrite = true)
                        files++
                        if (label !in sources) sources.add(label)
                    }
                } catch (_: Exception) {
                }
            }
        }
        try {
            val cloneData = top.niunaijun.blackbox.core.env.BEnvironment
                .getDataDir(modulePkg, 0)
            if (cloneData != null) {
                copyPrefs(File(cloneData, "shared_prefs"), "模块分身")
                copyFiles(File(cloneData, "files"), "模块分身")
            }
        } catch (_: Exception) {
        }
        for (base in listOf("/data/data/$modulePkg", "/data/user/0/$modulePkg")) {
            copyPrefs(File(base, "shared_prefs"), "宿主私有")
            copyFiles(File(base, "files"), "宿主私有")
        }
        for (base in listOf(
            "/storage/emulated/0/Android/data/$modulePkg/files",
            "/sdcard/Android/data/$modulePkg/files"
        )) {
            copyFiles(File(base), "外部存储")
        }
        // v0.4.3 回滚 v0.4.2 默认配置镜像生成：不生成、不覆盖
        // 任何配置；仅清理 v0.4.2 生成的空 map 镜像文件，
        // 恢复 v0.4.1 无配置时的行为，避免空配置误导模块。
        if (prefs == 0) {
            try {
                val def = File(xpPrefsDir(ctx, modulePkg), modulePkg + "_preferences.xml")
                if (def.exists() && def.readText().contains("<map />")) def.delete()
                xpConfigDir(ctx, modulePkg)
                File(xpConfigDir(ctx, modulePkg), "files").mkdirs()
            } catch (_: Exception) {
            }
        }
        val summary = if (prefs == 0 && files == 0) {
            "未同步到配置（宿主私有目录无权限且模块未克隆进沙盒；" +
                "请把模块也克隆进沙盒，在沙盒内打开模块设置规则后再同步）"
        } else {
            "已同步 prefs=$prefs files=$files 来源=${sources.joinToString()}"
        }
        log(ctx, "XP 模块配置同步 $modulePkg: $summary")
        return summary
    }

    /** 管理器应用清单（分身+宿主应用）：pkg\t名称，供 KSU 管理器列表补齐。 */
    fun managerAppListFile(ctx: Context) = File(dir(ctx), "manager_apps.txt")

    fun writeManagerAppList(ctx: Context, apps: List<Pair<String, String>>) {
        try {
            managerAppListFile(ctx).writeText(
                apps.distinctBy { it.first }.sortedBy { it.first }
                    .joinToString("\n") { "${it.first}\t${it.second}" } + "\n"
            )
        } catch (_: Exception) {
        }
    }

    fun readManagerApps(ctx: Context): List<Pair<String, String>> = try {
        managerAppListFile(ctx).readLines()
            .mapNotNull { line ->
                val parts = line.split("\t", limit = 2)
                if (parts[0].isBlank()) null
                else parts[0] to (parts.getOrNull(1) ?: parts[0])
            }
    } catch (_: Exception) {
        emptyList()
    }

    private fun propsFile(ctx: Context) = File(dir(ctx), "vsu.properties")
    private fun logFile(ctx: Context) = File(dir(ctx), "vsu.log")

    @Synchronized
    fun load(ctx: Context): Properties {
        val p = Properties()
        val f = propsFile(ctx)
        if (f.exists()) f.inputStream().use { p.load(it) }
        return p
    }

    @Synchronized
    fun save(ctx: Context, p: Properties) {
        propsFile(ctx).outputStream().use { p.store(it, "VSu config") }
    }

    fun get(ctx: Context, key: String, def: String = ""): String =
        load(ctx).getProperty(key, def)

    fun put(ctx: Context, key: String, value: String) {
        val p = load(ctx); p.setProperty(key, value); save(ctx, p)
    }

    // ---- 分身模式：clean / root ----
    fun mode(ctx: Context, pkg: String): String = get(ctx, "mode.$pkg", MODE_CLEAN)
    fun setMode(ctx: Context, pkg: String, mode: String) = put(ctx, "mode.$pkg", mode)

    // ---- 管理器模式：只有用户从「克隆管理器」入口添加或手动开启才是管理器 ----
    // v0.2.6：普通添加绝不按包名自动判定管理器（KSU 一添加就是管理器
    // 的反馈源于旧 mgr 残留标志 + 入口标志粘滞）。setManager 记录
    // explicit 来源，迁移时清理未安装分身的残留标志。
    fun isManager(ctx: Context, pkg: String): Boolean = get(ctx, "mgr.$pkg") == "1"
    fun setManager(ctx: Context, pkg: String, on: Boolean) {
        val p = load(ctx)
        p.setProperty("mgr.$pkg", if (on) "1" else "0")
        p.setProperty("mgr.src.$pkg", if (on) "explicit" else "")
        save(ctx, p)
    }

    /**
     * v0.2.6 迁移：清理已删除分身残留的 mgr/mode/su/disabled 标志。
     * 旧版删除分身不清配置，重新普通添加同一应用（如 KernelSU）
     * 会继承旧管理器标志，看起来「一添加就是管理器」。
     */
    fun migrateManagerFlags(ctx: Context, installed: Set<String>) {
        val p = load(ctx)
        var cleared = 0
        for (key in p.stringPropertyNames().toList()) {
            val pkg = when {
                key.startsWith("mgr.src.") -> key.removePrefix("mgr.src.")
                key.startsWith("mgr.") -> key.removePrefix("mgr.")
                key.startsWith("mode.") -> key.removePrefix("mode.")
                key.startsWith("disabled.") -> key.removePrefix("disabled.")
                else -> null
            } ?: continue
            if (pkg !in installed) {
                p.remove(key); cleared++
            }
        }
        if (cleared > 0) {
            save(ctx, p)
            log(ctx, "管理器标志迁移：清理已删除分身残留配置 $cleared 项")
        }
    }

    /**
     * v0.4.5：清理分身的 WebView 数据残留。
     * 分身进程用 WebView.setDataDirectorySuffix("0:<pkg>:<process>")，
     * 数据落在宿主私有目录 app_webview_* 下，不在分身数据目录内，
     * 删分身/清数据时引擎删不到。残留的旧缓存/Cookie 会让重克隆后
     * 登录验证页（如 QQ accounts.qq.com/safe/verify）报 ERR_CACHE_MISS。
     */
    fun clearWebViewData(ctx: Context, pkg: String) {
        try {
            val hostData = ctx.filesDir.parentFile ?: return
            var removed = 0
            hostData.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name.startsWith("app_webview") && f.name.contains(pkg)) {
                    if (f.deleteRecursively()) removed++
                }
            }
            if (removed > 0) log(ctx, "清理 WebView 残留 $pkg 目录=$removed")
        } catch (_: Exception) {}
    }

    /** v0.4.5 一次性迁移：清掉历代分身 WebView 残留目录（宿主自身 app_webview 保留）。 */
    fun migrateWebViewResidue(ctx: Context) {
        if (get(ctx, "webview.clean.v045") == "1") return
        try {
            val hostData = ctx.filesDir.parentFile
            var removed = 0
            hostData?.listFiles()?.forEach { f ->
                if (f.isDirectory && f.name.startsWith("app_webview_")) {
                    if (f.deleteRecursively()) removed++
                }
            }
            log(ctx, "WebView 残留迁移清理 目录=$removed")
        } catch (_: Exception) {}
        put(ctx, "webview.clean.v045", "1")
    }

    /** 删除分身时清掉其全部 VSu 配置，重新添加是全新普通分身。 */
    fun clearCloneConfig(ctx: Context, pkg: String) {
        val p = load(ctx)
        for (key in listOf(
            "mgr.$pkg", "mgr.src.$pkg", "mode.$pkg", "disabled.$pkg",
            "su.$pkg", "su.src.$pkg"
        )) p.remove(key)
        for (key in p.stringPropertyNames().filter { it.startsWith("scope.") }) {
            if (key == "scope.migrated" || key == "scope.manual.v1") continue
            val cur = p.getProperty(key, "").split(",")
                .filter { it.isNotBlank() && it != pkg }
            p.setProperty(key, cur.joinToString(","))
        }
        save(ctx, p)
        writeSuPolicyFile(ctx)
    }

    // ---- 桌面图标顺序：长按拖动排列后持久化 ----
    fun desktopOrder(ctx: Context): List<String> =
        get(ctx, "desktop.order").split(",").filter { it.isNotBlank() }

    fun setDesktopOrder(ctx: Context, pkgs: List<String>) =
        put(ctx, "desktop.order", pkgs.joinToString(","))

    // ---- 桌面图标槽位（v0.2.7）：pkg:slot，支持拖到空格位 ----
    fun desktopSlots(ctx: Context): Map<String, Int> =
        get(ctx, "desktop.slots").split(",").mapNotNull { part ->
            val i = part.lastIndexOf(':')
            if (i <= 0) null
            else part.substring(i + 1).toIntOrNull()
                ?.let { part.substring(0, i) to it }
        }.toMap()

    fun setDesktopSlots(ctx: Context, slots: Map<String, Int>) {
        put(
            ctx, "desktop.slots",
            slots.entries.joinToString(",") { "${it.key}:${it.value}" }
        )
        // 顺序与槽位保持一致（旧逻辑/排序兜底）
        setDesktopOrder(
            ctx, slots.entries.sortedBy { it.value }.map { it.key }
        )
    }

    // ---- 侧边栏把手位置（v0.4.6）：edge:frac，edge=left/right/top/bottom ----
    fun sideHandlePos(ctx: Context): Pair<String, Float> {
        val raw = get(ctx, "desktop.sidehandle", "right:0.42")
        val i = raw.lastIndexOf(':')
        if (i <= 0) return "right" to 0.42f
        val edge = raw.substring(0, i)
        val frac = raw.substring(i + 1).toFloatOrNull()?.coerceIn(0.05f, 0.95f) ?: 0.42f
        return (if (edge in listOf("left", "right", "top", "bottom")) edge else "right") to frac
    }

    fun setSideHandlePos(ctx: Context, edge: String, frac: Float) =
        put(ctx, "desktop.sidehandle", "$edge:${frac.coerceIn(0.05f, 0.95f)}")

    // ---- 自定义桌面壁纸（v0.2.7） ----
    fun wallpaperFile(ctx: Context) = File(dir(ctx), "wallpaper.jpg")
    fun hasWallpaper(ctx: Context): Boolean =
        wallpaperFile(ctx).let { it.exists() && it.length() > 0 }
    fun clearWallpaper(ctx: Context) {
        try { wallpaperFile(ctx).delete() } catch (_: Exception) {}
    }

    // ---- 分身禁用状态（管理器 pm disable 映射，启动时拦截） ----
    fun isDisabled(ctx: Context, pkg: String): Boolean = get(ctx, "disabled.$pkg") == "1"
    fun setDisabled(ctx: Context, pkg: String, on: Boolean) =
        put(ctx, "disabled.$pkg", if (on) "1" else "0")

    // ---- 分身冻结状态（v0.4.8：冻结=停进程+禁止启动，解冻恢复；按分身 key 区分多开） ----
    fun isFrozen(ctx: Context, key: String): Boolean = get(ctx, "frozen.$key") == "1"
    fun setFrozen(ctx: Context, key: String, on: Boolean) =
        put(ctx, "frozen.$key", if (on) "1" else "0")

    /** 分身包名清单文件，供虚拟 shell 的 pm list packages 读取。 */
    fun cloneListFile(ctx: Context) = File(dir(ctx), "clones.txt")
    fun writeCloneList(ctx: Context, pkgs: List<String>) {
        try { cloneListFile(ctx).writeText(pkgs.distinct().sorted().joinToString("\n") + "\n") } catch (_: Exception) {}
    }

    // ---- su 授权策略：allow / deny / ask ----
    // 授权以管理器应用为准：管理器内开关经 setAppProfile hook / ksud profile
    // 命令同步到这里；VSu 超级用户页展示同一份策略，改动同样写回（双向同步）。
    fun suPolicy(ctx: Context, pkg: String): String = get(ctx, "su.$pkg", "ask")

    /** 策略来源：manager（管理器授权）/ vsu（VSu 界面）/ 空（默认询问）。 */
    fun suPolicySource(ctx: Context, pkg: String): String = get(ctx, "su.src.$pkg", "")

    fun setSuPolicy(ctx: Context, pkg: String, policy: String, source: String = "vsu") {
        val p = load(ctx)
        p.setProperty("su.$pkg", policy)
        p.setProperty("su.src.$pkg", source)
        save(ctx, p)
        writeSuPolicyFile(ctx)
    }

    /** 管理器应用内授权同步入口：给哪个应用 root 就给哪个，立即持久化。 */
    fun setSuPolicyFromManager(ctx: Context, pkg: String, allow: Boolean, from: String) {
        setSuPolicy(ctx, pkg, if (allow) "allow" else "deny", "manager")
        log(ctx, "管理器授权同步 from=$from pkg=$pkg -> ${if (allow) "allow" else "deny"}")
    }

    /** 已授权（allow）的应用数，供 KSU 管理器 superuserCount 显示。 */
    fun suAllowCount(ctx: Context): Int {
        val all = load(ctx)
        val pkgs = mutableSetOf<String>()
        for (key in all.stringPropertyNames()) {
            when {
                key.startsWith("su.") && !key.startsWith("su.src.") &&
                    all.getProperty(key) == "allow" -> pkgs.add(key.removePrefix("su."))
                key.startsWith("mgr.") && all.getProperty(key) == "1" ->
                    pkgs.add(key.removePrefix("mgr."))
            }
        }
        return pkgs.size
    }

    /** su 策略文件（脚本用 grep 读）：每行 pkg=allow|deny。 */
    fun writeSuPolicyFile(ctx: Context) {
        try {
            val policyFile = File(dir(ctx), "su_policy.txt")
            val all = load(ctx)
            val lines = all.stringPropertyNames()
                .filter { it.startsWith("su.") && !it.startsWith("su.src.") }
                .map { "${it.removePrefix("su.")}=${all.getProperty(it)}" }
                .toMutableList()
            // 管理器模式与 KSU 管理器默认允许 su，避免分身内弹窗失败导致 shell 挂起
            for (key in all.stringPropertyNames().filter { it.startsWith("mgr.") }) {
                if (all.getProperty(key) == "1") {
                    val p = key.removePrefix("mgr.")
                    lines.removeAll { it.startsWith("$p=") }
                    lines.add("$p=allow")
                }
            }
            policyFile.writeText(lines.joinToString("\n") + "\n")
            writeActivationFile(ctx)
        } catch (e: Exception) {
            log(ctx, "writeSuPolicyFile 失败: ${e.message}")
        }
    }

    // ---- XP 模块作用域：scope.<modulePkg> = clonePkg1,clonePkg2 ----
    // 作用域是注入的唯一依据：模块只注入作用域内勾选的分身。
    // 旧格式 xp.<clonePkg>=module 列表在首次读取时迁移到 scope。
    @Synchronized
    private fun migrateScopeLocked(ctx: Context) {
        val p = load(ctx)
        if (p.getProperty("scope.migrated") == "1") return
        for (key in p.stringPropertyNames().filter { it.startsWith("xp.") }) {
            val clone = key.removePrefix("xp.")
            for (mod in p.getProperty(key).split(",").filter { it.isNotBlank() }) {
                val cur = p.getProperty("scope.$mod", "")
                    .split(",").filter { it.isNotBlank() }.toMutableSet()
                cur.add(clone)
                p.setProperty("scope.$mod", cur.joinToString(","))
            }
        }
        p.setProperty("scope.migrated", "1")
        save(ctx, p)
        migrateScopeManualLocked(ctx)
    }

    /**
     * v0.1.5 迁移：旧版管理器模式会把管理器分身自动加进所有模块作用域，
     * 一次性清理（KSU 管理器包名 + mgr=1 分身从各作用域移除），
     * 之后作用域完全由用户手动勾选。用户手动勾的其他分身保留。
     */
    @Synchronized
    private fun migrateScopeManualLocked(ctx: Context) {
        val p = load(ctx)
        if (p.getProperty("scope.manual.v1") == "1") return
        val managers = mutableSetOf(
            "me.weishu.kernelsu", "com.rifsxd.ksunext", "me.weishu.kernelsu.next"
        )
        for (key in p.stringPropertyNames().filter { it.startsWith("mgr.") }) {
            if (p.getProperty(key) == "1") managers.add(key.removePrefix("mgr."))
        }
        var removed = 0
        for (key in p.stringPropertyNames().filter { it.startsWith("scope.") }) {
            if (key == "scope.migrated" || key == "scope.manual.v1") continue
            val cur = p.getProperty(key, "").split(",")
                .filter { it.isNotBlank() }.toMutableSet()
            val before = cur.size
            cur.removeAll(managers)
            removed += before - cur.size
            p.setProperty(key, cur.joinToString(","))
        }
        p.setProperty("scope.manual.v1", "1")
        save(ctx, p)
        if (removed > 0) log(ctx, "XP 作用域迁移：移除自动添加的管理器分身 $removed 处，作用域改手动勾选")
    }

    /** 一键重置全部模块作用域为空（模块页按钮）。 */
    fun resetAllXpScopes(ctx: Context) {
        val p = load(ctx)
        for (key in p.stringPropertyNames().filter { it.startsWith("scope.") }) {
            if (key == "scope.migrated" || key == "scope.manual.v1") continue
            p.setProperty(key, "")
        }
        save(ctx, p)
        log(ctx, "XP 作用域已全部重置为空（手动勾选才注入）")
    }

    /** 用户为模块设置的作用域；null 表示从未设置（默认空，手动勾选才注入）。 */
    fun xpScope(ctx: Context, modulePkg: String): MutableSet<String>? {
        migrateScopeLocked(ctx)
        val p = load(ctx)
        if (!p.containsKey("scope.$modulePkg")) return null
        return p.getProperty("scope.$modulePkg", "")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
    }

    fun setXpScope(ctx: Context, modulePkg: String, clones: Set<String>) {
        migrateScopeLocked(ctx)
        put(ctx, "scope.$modulePkg", clones.joinToString(","))
    }

    /**
     * 某分身实际应注入的模块：仅用户手动勾选的作用域。
     * v0.1.5 起默认作用域为空：新识别/导入模块不自动作用于任何分身，
     * 管理器分身也不自动包含；declaredScopes 仅作 UI 参考展示，不再参与注入。
     */
    fun xpModulesForClone(
        ctx: Context, clonePkg: String,
        declaredScopes: Map<String, List<String>> = emptyMap()
    ): MutableSet<String> {
        migrateScopeLocked(ctx)
        val p = load(ctx)
        val result = mutableSetOf<String>()
        val modules = mutableSetOf<String>()
        for (key in p.stringPropertyNames().filter { it.startsWith("scope.") }) {
            if (key == "scope.migrated") continue
            modules.add(key.removePrefix("scope."))
        }
        for (mod in modules) {
            if (!p.containsKey("scope.$mod")) continue
            val effective = p.getProperty("scope.$mod", "")
                .split(",").filter { it.isNotBlank() }.toSet()
            if (clonePkg in effective) result.add(mod)
        }
        return result
    }

    /** 兼容旧调用：某分身已启用的模块（按作用域计算，不含声明作用域兜底）。 */
    fun xpEnabled(ctx: Context, clonePkg: String): MutableSet<String> =
        xpModulesForClone(ctx, clonePkg)

    /** 兼容旧调用：把某分身的模块列表写回各模块作用域。 */
    fun setXpEnabled(ctx: Context, clonePkg: String, modules: Set<String>) {
        migrateScopeLocked(ctx)
        val p = load(ctx)
        val allMods = mutableSetOf<String>()
        for (key in p.stringPropertyNames().filter { it.startsWith("scope.") }) {
            if (key != "scope.migrated") allMods.add(key.removePrefix("scope."))
        }
        allMods.addAll(modules)
        for (mod in allMods) {
            val cur = p.getProperty("scope.$mod", "")
                .split(",").filter { it.isNotBlank() }.toMutableSet()
            if (mod in modules) cur.add(clonePkg) else cur.remove(clonePkg)
            p.setProperty("scope.$mod", cur.joinToString(","))
        }
        save(ctx, p)
    }

    // 日志降噪：XP 配置同步/副本就绪每次刷新都刷屏，把 管理器报错链路
    // 编号行淹没。嘈杂类同内容 10 分钟内只记一次，任意连续重复
    // 只记一次；管理器报错链路/失败类永不限频。
    private val logLastAt = mutableMapOf<String, Long>()
    private var logLastMsg = ""

    @Synchronized
    fun log(ctx: Context, msg: String) {
        try {
            val noisy = msg.contains("模块配置同步") ||
                msg.contains("模块副本就绪") ||
                msg.contains("KSU 分身清单") ||
                msg.contains("KSU 列表查询")
            val now = System.currentTimeMillis()
            if (msg == logLastMsg) return
            if (noisy) {
                val last = logLastAt[msg] ?: 0L
                if (now - last < 10 * 60 * 1000L) return
                logLastAt[msg] = now
            }
            logLastMsg = msg
            val f = logFile(ctx)
            if (f.exists() && f.length() > 512 * 1024) f.writeText("")
            f.appendText("${java.text.SimpleDateFormat("MM-dd HH:mm:ss").format(java.util.Date())} $msg\n")
        } catch (_: Exception) {
        }
    }

    fun readLog(ctx: Context): String =
        try { logFile(ctx).readText().takeLast(60000) } catch (_: Exception) { "" }

    @Synchronized
    fun clearLog(ctx: Context) {
        try { logFile(ctx).writeText("") } catch (_: Exception) {}
        logLastMsg = ""
        logLastAt.clear()
    }

    /**
     * 把该分身相关的配置快照镜像到分身数据目录 files/vsu_config.properties，
     * 并写 su 策略文件供 su 脚本读取。cloneDataDir 由调用方用 BEnvironment 取得。
     */
    fun syncToClone(
        ctx: Context, clonePkg: String, cloneDataDir: File?,
        declaredScopes: Map<String, List<String>> = emptyMap()
    ) {
        try {
            val snap = Properties()
            snap.setProperty("pkg", clonePkg)
            snap.setProperty("mode", mode(ctx, clonePkg))
            snap.setProperty("manager", if (isManager(ctx, clonePkg)) "1" else "0")
            snap.setProperty("ksu.activation", activationMode(ctx))
            snap.setProperty("su.policy", suPolicy(ctx, clonePkg))
            // 注入列表严格按作用域计算：勾选才注入，未勾选不注入
            snap.setProperty(
                "xp.modules",
                xpModulesForClone(ctx, clonePkg, declaredScopes).joinToString(",")
            )
            snap.setProperty("host.files", ctx.filesDir.absolutePath)
            val targets = mutableListOf<File>()
            if (cloneDataDir != null) {
                targets.add(File(cloneDataDir, "files").apply { mkdirs() })
            }
            for (t in targets) {
                File(t, "vsu_config.properties").outputStream().use {
                    snap.store(it, "VSu clone config")
                }
            }
            writeSuPolicyFile(ctx)
        } catch (e: Exception) {
            log(ctx, "syncToClone $clonePkg 失败: ${e.message}")
        }
    }
}
