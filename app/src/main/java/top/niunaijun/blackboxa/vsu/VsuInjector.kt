package top.niunaijun.blackboxa.vsu

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Context
import android.system.Os
import android.util.Log
import android.widget.Toast
import dalvik.system.DexClassLoader
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.util.Properties
import top.niunaijun.blackbox.BlackBoxCore

/**
 * 分身进程注入入口，由 BlackBoxLoader 的 AppLifecycleCallback 在
 * Application.onCreate 之前调用。干净模式下什么都不做；
 * Root 模式下暴露虚拟 su；按配置加载已启用的 XP 模块。
 */
object VsuInjector {
    private const val TAG = "VSu-Injector"
    /** KernelSU 管理器及常见变体包名（仅 Root 模式分身内做激活模拟）。 */
    val KSU_MANAGER_PKGS = setOf(
        "me.weishu.kernelsu",
        "com.rifsxd.ksunext",
        "me.weishu.kernelsu.next",
        "com.sukisu.ultra"
    )

    /**
     * 通用管理器适配（v0.2.7）：不只 KernelSU。Magisk / APatch /
     * KernelSU Next / SukiSU / LSPosed 克隆后（Root/管理器模式）
     * 都走通用层：应用列表返回沙盒分身、libsu root 门控、虚拟
     * su/命令脚本、su 策略同步；KSU 系另加 Natives 激活模拟。
     */
    val MANAGER_PKGS = KSU_MANAGER_PKGS + setOf(
        "com.topjohnwu.magisk",
        "me.bmax.apatch",
        "org.lsposed.manager"
    )

    /** 模拟的 KernelSU 版本号（11959 ≈ v1.0.1），仅沙盒内显示。 */
    private const val KSU_SIM_VERSION = 11959

    fun beforeApplicationOnCreate(packageName: String, processName: String, application: Application) {
        val t0 = System.currentTimeMillis()
        try {
            val hostCtx = BlackBoxCore.getContext() ?: return
            val cfg = readConfig(application, hostCtx, packageName)
            // 模式只认用户配置：普通添加/干净模式即使是 KSU 管理器包名
            // 也不暴露虚拟 su、不做激活模拟（此前按包名强制 Root，
            // 导致徽标显示「干净」但管理器内仍显示工作中）。
            // 只有 Root 模式（克隆管理器会自动切 Root）才激活。
            val manager = cfg.getProperty("manager", "0") == "1"
            val mode = cfg.getProperty("mode", VsuStore.MODE_CLEAN)
            val modules = cfg.getProperty("xp.modules", "")
                .split(",").filter { it.isNotBlank() && it != "__vsu_example__" }
            installCrashLogger(hostCtx, packageName)
            Log.i(TAG, "分身启动 pkg=$packageName process=$processName mode=$mode xp=$modules")
            VsuStore.log(hostCtx, "分身启动 $packageName ($processName) 模式=$mode XP模块=${modules.size}")

            val activation = cfg.getProperty("ksu.activation", VsuStore.ACT_LKM)
            // 管理器报错链路[0]：注入决策。管理器列表无数据时先看这行：
            // mode 不是 root 或未判定为 KSU 包 = 模拟根本没装上，
            // 后面 [1]-[6] 不会出现（普通添加/干净模式即如此，
            // 必须克隆管理器或切 Root 模式后重启分身）。
            if (packageName in MANAGER_PKGS || manager) {
                VsuStore.log(
                    hostCtx,
                    "管理器报错链路[0] 注入决策 pkg=$packageName mode=$mode " +
                        "manager=$manager 是KSU包=${packageName in KSU_MANAGER_PKGS} " +
                        "将安装模拟=${mode == VsuStore.MODE_ROOT}"
                )
            }
            if (mode != VsuStore.MODE_ROOT) {
                // 干净模式：普通分身不暴露虚拟 root 文件/路径
                installCleanModeGuard(hostCtx, packageName)
            }
            if (mode == VsuStore.MODE_ROOT) {
                setupVirtualSu(hostCtx, packageName, activation)
                if (packageName in KSU_MANAGER_PKGS) {
                    installKsuManagerSim(hostCtx, packageName, application, activation)
                } else if (manager || packageName in MANAGER_PKGS) {
                    // 通用管理器层：Magisk/APatch/LSPosed 等同样
                    // 识别沙盒应用列表 + 显示虚拟 root 状态
                    installGenericManagerSim(hostCtx, packageName, application)
                }
            }
            if (modules.isNotEmpty()) {
                loadXpModules(hostCtx, packageName, processName, application, modules)
                installModuleUiGuard(hostCtx, packageName, modules)
            }
            val cost = System.currentTimeMillis() - t0
            VsuStore.log(hostCtx, "注入完成 $packageName 模式=$mode 耗时=${cost}ms")
            // 存活心跳：注入后 5 秒进程还活着才写。MT 类应用启动
            // true 却无界面、无 Java 崩溃时，靠心跳有无区分
            // 「静默被杀」与「活着但界面没起来」。
            Thread {
                try {
                    Thread.sleep(5000)
                    VsuStore.log(hostCtx, "分身存活心跳 $packageName 注入后5秒进程存活")
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true }.start()
            // 启动看门狗：注入后 8 秒 Application 仍未走完 onCreate
            // （黑屏），把卡点阶段写进日志供回传定位
            if (mode == VsuStore.MODE_ROOT) {
                Thread {
                    try {
                        Thread.sleep(8000)
                        VsuStore.log(
                            hostCtx,
                            "启动看门狗 $packageName Root 模式注入已完成" +
                                "（耗时 ${cost}ms），若仍黑屏卡点在应用自身" +
                                "启动链路（shell/RootService 等待），" +
                                "请回传本日志 KSU 相关行"
                        )
                    } catch (_: Exception) {
                    }
                }.apply { isDaemon = true }.start()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "注入失败", t)
            try {
                VsuStore.log(
                    BlackBoxCore.getContext() ?: return,
                    "注入失败 $packageName: ${t.javaClass.simpleName}: ${t.message}"
                )
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 分身进程崩溃捕获：MT 管理器等打不开时把崩溃栈写进 VSu 日志，
     * 用户回传即可定位（签名校验/native 加载/加固壳等），再链回
     * 原 handler 不改变崩溃行为。
     */
    @Volatile private var crashLoggerInstalled = false
    private fun installCrashLogger(hostCtx: Context, pkg: String) {
        if (crashLoggerInstalled) return
        crashLoggerInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                VsuStore.log(
                    hostCtx,
                    "分身崩溃 $pkg 线程=${thread.name} " +
                        "${e.javaClass.name}: ${e.message}\n" +
                        android.util.Log.getStackTraceString(e).take(1500)
                )
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, e)
        }
    }


    /**
     * v0.4.0 模块功能页闪退防护：模块注入 QQ 等应用后，在宿主
     * 设置里点模块功能入口，通常是打开模块自己的 Activity；
     * 该 Activity 不在分身清单/类加载器里，抛 ActivityNotFound/
     * ClassNotFound 直接闪退整个分身。拦截 Activity 启动异常与
     * 主线程未捕获异常：记录日志、提示用户，不让分身崩溃。
     */
    @Volatile private var moduleGuardInstalled = false
    private fun installModuleUiGuard(hostCtx: Context, pkg: String, modules: List<String>) {
        if (moduleGuardInstalled) return
        moduleGuardInstalled = true
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val t = param.getThrowable() ?: return
                val intent = param.args.firstOrNull() as? Intent
                val comp = intent?.component?.flattenToShortString() ?: intent?.action ?: "?"
                VsuStore.log(hostCtx, "模块功能页打开失败已拦截 $pkg 目标=$comp " +
                    "${t.javaClass.simpleName}: ${t.message}（模块设置页不在沙盒内，请克隆模块进沙盒设置规则）")
                param.setResult(null)
                try {
                    Handler(Looper.getMainLooper()).post {
                        try { Toast.makeText(hostCtx, "模块设置页无法在沙盒内打开，请克隆模块设置规则", Toast.LENGTH_LONG).show() } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }
        }
        try {
            XposedBridge.hookMethod(Activity::class.java.getMethod("startActivity", Intent::class.java), hook)
            XposedBridge.hookMethod(Activity::class.java.getMethod("startActivity", Intent::class.java, Bundle::class.java), hook)
            XposedBridge.hookMethod(Activity::class.java.getMethod("startActivityForResult", Intent::class.java, Int::class.javaPrimitiveType), hook)
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "模块功能页防护安装失败 $pkg: ${t.message}")
        }
        // 主线程兜底：模块回调抛异常不闪退分身，记录后继续跑消息循环
        try {
            Handler(Looper.getMainLooper()).post {
                while (true) {
                    try { Looper.loop() } catch (t: Throwable) {
                        val stack = android.util.Log.getStackTraceString(t)
                        val moduleRelated = modules.any { stack.contains(it) } ||
                            t is android.content.ActivityNotFoundException ||
                            t is ClassNotFoundException || t is NoClassDefFoundError
                        VsuStore.log(hostCtx, "分身主线程异常${if (moduleRelated) "(模块相关,已拦截不闪退)" else "(已拦截)"} $pkg " +
                            "${t.javaClass.name}: ${t.message}\n" + stack.take(1200))
                        try { Toast.makeText(hostCtx, "模块功能异常，已拦截，分身未闪退", Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
                    }
                }
            }
        } catch (_: Throwable) {}
    }


    /**
     * 干净模式环境一致性（v0.4.9）：普通分身 Java 层扫描 root
     * 文件/路径时答不存在，su/magisk/ksud 命令不暴露；仅授权
     * Root 模式可见虚拟 root。native 直接 syscall 扫不到此层，
     * 不保证不被强检测识别。
     */
    @Volatile private var cleanGuardDone = false
    private fun installCleanModeGuard(hostCtx: Context, pkg: String) {
        if (cleanGuardDone) return
        cleanGuardDone = true
        val rootPaths = listOf("/data/adb", "magisk", "ksud", "/ksu", "/ap/",
            "supersu", "superuser", "/system/bin/su", "/system/xbin/su",
            "/sbin/su", "busybox", "lspd", "zygisk")
        try {
            val exists = File::class.java.getDeclaredMethod("exists")
            XposedBridge.hookMethod(exists, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val path = (param.thisObject as? File)?.absolutePath ?: return
                        if (rootPaths.any { path.contains(it, true) }) {
                            param.setResult(false)
                        }
                    } catch (_: Throwable) {}
                }
            })
            val start = ProcessBuilder::class.java.getDeclaredMethod("start")
            XposedBridge.hookMethod(start, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val pb = param.thisObject as? ProcessBuilder ?: return
                        val cmd = pb.command().toMutableList()
                        val base = cmd.firstOrNull()?.substringAfterLast('/') ?: return
                        if (base in listOf("su", "magisk", "ksud", "apatch")) {
                            cmd[0] = "/system/bin/false"
                            pb.command(cmd)
                        }
                    } catch (_: Throwable) {}
                }
            })
            VsuStore.log(hostCtx, "干净模式守卫已安装 $pkg：root 路径/命令不暴露")
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "干净模式守卫失败 $pkg: ${t.message}")
        }
    }

    private fun readConfig(application: Application, hostCtx: Context, pkg: String): Properties {
        // 优先读宿主最新配置，作用域修改即时生效；读不到（IO 重定向）再用快照
        try {
            val hostProps = VsuStore.load(hostCtx)
            if (hostProps.stringPropertyNames().isNotEmpty()) {
                val p = Properties()
                p.setProperty("mode", VsuStore.mode(hostCtx, pkg))
                p.setProperty("manager", if (VsuStore.isManager(hostCtx, pkg)) "1" else "0")
                p.setProperty("ksu.activation", VsuStore.activationMode(hostCtx))
                p.setProperty(
                    "xp.modules",
                    VsuStore.xpModulesForClone(hostCtx, pkg).joinToString(",")
                )
                return p
            }
        } catch (_: Exception) {
        }
        val p = Properties()
        try {
            val snap = File(application.filesDir, "vsu_config.properties")
            if (snap.exists()) {
                snap.inputStream().use { p.load(it) }
                return p
            }
        } catch (_: Exception) {
        }
        p.setProperty("mode", VsuStore.MODE_CLEAN)
        p.setProperty("ksu.activation", VsuStore.ACT_LKM)
        p.setProperty("xp.modules", "")
        return p
    }

    /** 把 assets 里的 su/id/whoami 等脚本释放到宿主 bin 目录并设可执行。 */
    /** 管理器 flavor：KSU 环境绝不暴露 magisk/apatch 命令与目录，
     * 否则 KSU 模块页判定「因与 Magisk 有冲突，所有模块不可用」。 */
    fun managerFlavor(pkg: String): String = when {
        pkg in KSU_MANAGER_PKGS -> "ksu"
        pkg == "com.topjohnwu.magisk" -> "magisk"
        pkg == "me.bmax.apatch" -> "apatch"
        else -> "ksu"
    }

    fun ensureBinaries(ctx: Context, flavor: String = "ksu"): File {
        val bin = File(VsuStore.binDir(ctx).parentFile, "bin-$flavor").apply { mkdirs() }
        val extra = when (flavor) {
            "magisk" -> listOf("magisk")
            "apatch" -> listOf("apatch")
            else -> listOf("ksud")
        }
        // 清掉旧版混放的冲突命令
        for (stale in listOf("magisk", "apatch", "ksud")) {
            if (stale !in extra) File(bin, stale).delete()
        }
        for (name in listOf("su", "id", "whoami", "hostname", "mount",
            "pm", "am", "cmd", "settings", "dumpsys") + extra) {
            val out = File(bin, name)
            try {
                ctx.assets.open("vsu/bin/$name").use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                out.setExecutable(true, false)
                out.setReadable(true, false)
            } catch (e: Exception) {
                Log.e(TAG, "释放 $name 失败", e)
            }
        }
        return bin
    }

    private fun setupVirtualSu(
        hostCtx: Context, pkg: String, activation: String = VsuStore.ACT_LKM
    ) {
        val bin = ensureBinaries(hostCtx, managerFlavor(pkg))
        // 刷新策略文件，确保脚本读到最新授权
        VsuStore.syncToClone(hostCtx, pkg, null)
        val policy = File(VsuStore.dir(hostCtx), "su_policy.txt")
        val oldPath = Os.getenv("PATH") ?: "/system/bin:/system/xbin"
        Os.setenv("PATH", "${bin.absolutePath}:$oldPath", true)
        Os.setenv("VSU_PKG", pkg, true)
        Os.setenv("VSU_BIN", bin.absolutePath, true)
        Os.setenv("VSU_SU_POLICY", policy.absolutePath, true)
        Os.setenv("VSU_SU_REQ", VsuStore.suReqDir(hostCtx).absolutePath, true)
        Os.setenv("VSU_ROOT_HOME", VsuStore.rootHome(hostCtx).absolutePath, true)
        Os.setenv("VSU_CLONES", VsuStore.cloneListFile(hostCtx).absolutePath, true)
        Os.setenv("VSU_MANAGER_APPS", VsuStore.managerAppListFile(hostCtx).absolutePath, true)
        Os.setenv("VSU_MGR",
            if (VsuStore.isManager(hostCtx, pkg)) "1" else "0", true)
        // 激活模式（lkm/gki）供管理器分身与虚拟 ksud 读取，默认 LKM
        Os.setenv("VSU_ACTIVATION", activation, true)
        Log.i(TAG, "虚拟 su 已暴露 pkg=$pkg bin=$bin activation=$activation")
    }

    /**
     * hook 自检：hook 自己的探针方法并改返回值，验证 Pine 在当前系统
     * （安卓17 ART）是否真生效，结果写 VSu 日志（模块页可见）。
     */
    @JvmStatic
    fun hookProbe(): String = "orig"

    @JvmStatic
    fun hookProbeArg(s: String): String = s

    @Volatile private var selfChecked = false

    private fun hookSelfCheck(hostCtx: Context, application: Application) {
        if (selfChecked) return
        selfChecked = true
        try {
            val m = VsuInjector::class.java.getDeclaredMethod("hookProbe")
            val unhook = XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.setResult("hooked")
                }
            })
            val result = hookProbe()
            unhook.unhook()
            val ok = result == "hooked"
            VsuStore.log(
                hostCtx,
                "hook 自检 ${if (ok) "通过" else "失败"}（Pine 返回值替换 result=$result）"
            )
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "hook 自检失败: ${t.javaClass.simpleName}: ${t.message}")
        }
        // 参数修改自检（v0.1.6）：文字替换类模块靠 before 里改 param.args
        // 生效，必须验证 Pine 桥接真把改后参数应用到原方法，而不只是
        // setResult。探针方法 + 真实 TextView.setText 各验一次，只写日志。
        try {
            val m = VsuInjector::class.java.getDeclaredMethod(
                "hookProbeArg", String::class.java
            )
            val unhook = XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.args[0] = "vsu-arg-hooked"
                }
            })
            val result = hookProbeArg("orig")
            unhook.unhook()
            VsuStore.log(
                hostCtx,
                "hook 参数自检 ${if (result == "vsu-arg-hooked") "通过" else "失败"}" +
                    "（before 改 param.args result=$result）"
            )
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "hook 参数自检失败: ${t.javaClass.simpleName}: ${t.message}")
        }
        try {
            val setText = android.widget.TextView::class.java.getDeclaredMethod(
                "setText", CharSequence::class.java
            )
            val unhook = XposedBridge.hookMethod(setText, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args.firstOrNull() == "vsu-probe-orig") {
                        param.args[0] = "vsu-probe-hooked"
                    }
                }
            })
            val tv = android.widget.TextView(application)
            tv.setText("vsu-probe-orig")
            val shown = tv.text?.toString()
            unhook.unhook()
            VsuStore.log(
                hostCtx,
                "TextView.setText 参数自检 ${if (shown == "vsu-probe-hooked") "通过" else "失败"}" +
                    "（显示文本=$shown）"
            )
        } catch (t: Throwable) {
            VsuStore.log(
                hostCtx,
                "TextView.setText 参数自检失败: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    private fun loadXpModules(
        hostCtx: Context, pkg: String, processName: String,
        application: Application, modules: List<String>
    ) {
        // 模块日志/hook 结果同步进 VSu 日志，模块页可定位无效果原因
        XposedBridge.logListener = { msg -> VsuStore.log(hostCtx, msg) }
        // XSharedPreferences 镜像目录：模块配置从分身数据目录同步过来
        val prefsBase = File(VsuStore.dir(hostCtx), "xp_prefs").apply { mkdirs() }
        de.robv.android.xposed.XSharedPreferences.prefsBaseDir = prefsBase
        hookSelfCheck(hostCtx, application)
        installModuleContextHook(hostCtx, application, modules)
        for (modPkg in modules) {
            try {
                val apkPaths = findModuleApks(hostCtx, modPkg)
                if (apkPaths.isEmpty()) {
                    Log.w(TAG, "XP 模块未找到: $modPkg")
                    VsuStore.log(
                        hostCtx,
                        "XP 模块未找到: $modPkg（沙盒副本/宿主已装/导入目录均无，" +
                            "请回 MikuSu 模块页刷新后重启分身）"
                    )
                    continue
                }
                val apkPath = apkPaths.first()
                val initClasses = XpScanner.readXposedInit(apkPath)
                if (initClasses.isEmpty()) {
                    Log.w(TAG, "XP 模块无入口类: $modPkg")
                    VsuStore.log(
                        hostCtx,
                        "XP 模块无入口类: $modPkg（无 xposed_init/java_init.list，无法注入）"
                    )
                    continue
                }
                // 注入前同步模块配置（规则/开关）：读不到配置 hook 也无效果
                VsuStore.syncModuleConfig(hostCtx, modPkg)
                val optDir = File(application.cacheDir, "vsu_xp_opt").apply { mkdirs() }
                // v0.4.1 模块 native 库：分身内虚拟 PM 查不到模块
                // nativeLibraryDir（真机 lzlnb.cnm.hook 报
                // UnsatisfiedLinkError couldn't find libcnm.so，
                // DexClassLoader native 目录只有 /system/lib64，
                // 继而 UiTask 初始化 NoClassDefFoundError cnm0.dex）。
                // 从模块 APK 提取 lib/<abi>/ 下的 .so 到
                // files/vsu/xp_modules/<pkg>/lib/ 并传给
                // DexClassLoader，System.loadLibrary 走模块
                // 类加载器的 native 搜索路径即可命中。
                val extractedNativeDir = extractModuleNativeLibs(hostCtx, modPkg, apkPaths)
                val nativeDir = extractedNativeDir ?: try {
                    hostCtx.packageManager.getApplicationInfo(modPkg, 0).nativeLibraryDir
                } catch (_: Exception) { null }
                synchronized(loadedModulePkgs) {
                    if (nativeDir != null) moduleNativeDirs[modPkg] = nativeDir
                }
                // base + split APK 一并进 DexClassLoader，避免模块类缺失
                val loader = DexClassLoader(
                    apkPaths.joinToString(":"), optDir.absolutePath, nativeDir,
                    VsuInjector::class.java.classLoader
                )
                synchronized(loadedModulePkgs) {
                    moduleLoaders[modPkg] = loader
                    moduleApkPaths[modPkg] = apkPaths
                }
                // v0.4.3 回滚 v0.4.2 LiteBox native 预加载：真机 QQ
                // 静默退出（心跳=false 进程存活=false），上一版能进。
                // System.load 触发 native 初始化若 abort 无法捕获，
                // 改懒加载：只确保目录、记录核心库就绪，模块入口
                // 自行 loadLibrary 时走 DexClassLoader native 路径。
                if (modPkg == "cn.lzlnb.litebox") {
                    try {
                        File(VsuStore.xpConfigDir(hostCtx, modPkg), "files").mkdirs()
                        File(VsuStore.xpConfigDir(hostCtx, modPkg), "cache").mkdirs()
                        val core = nativeDir?.let { File(it, "liblitebox-core.so") }
                        VsuStore.log(hostCtx, "LiteBox 适配 native 核心懒加载 coreExists=${core?.exists()} nativeDir=$nativeDir")
                    } catch (t: Throwable) {
                        VsuStore.log(hostCtx, "LiteBox 适配目录准备失败: ${t.javaClass.simpleName}: ${t.message}")
                    }
                    VsuStore.log(hostCtx, "LiteBox 适配 目标=$pkg 进程=$processName 入口=QQ设置→LiteBox（勾选QQ后完整重启分身生效）")
                }
                for (clsName in initClasses) {
                    try {
                        val clazz = loader.loadClass(clsName)
                        val instance = instantiateModule(clazz, hostCtx, pkg, processName, application)
                        if (instance == null) {
                            VsuStore.log(hostCtx, "XP 模块入口无法实例化 $modPkg/$clsName")
                            continue
                        }
                        var handled = false
                        val hooksBefore = XposedBridge.hookCount
                        val entryT0 = System.currentTimeMillis()
                        VsuStore.log(hostCtx, "XP 入口调用开始 $modPkg/$clsName -> $pkg 进程=$processName")
                        if (instance is IXposedHookZygoteInit) {
                            val sp = IXposedHookZygoteInit.StartupParam().apply {
                                modulePath = apkPath; startsSystemServer = false
                            }
                            instance.initZygote(sp)
                            handled = true
                        }
                        if (instance is IXposedHookLoadPackage) {
                            val lp = XC_LoadPackage.LoadPackageParam().apply {
                                packageName = pkg
                                this.processName = processName
                                classLoader = application.classLoader
                                appInfo = application.applicationInfo
                                isFirstApplication = true
                            }
                            instance.handleLoadPackage(lp)
                            handled = true
                            val delta = XposedBridge.hookCount - hooksBefore
                            Log.i(TAG, "XP 模块已加载 $modPkg/$clsName -> $pkg")
                            VsuStore.log(hostCtx, "XP 模块已加载 $modPkg -> $pkg（旧式 API）" +
                                " 入口耗时=${System.currentTimeMillis() - entryT0}ms 新增hook=$delta" +
                                if (delta == 0) "（入口未注册hook，可能等Application.onCreate或配置开关关闭）" else "")
                            if (delta == 0) scheduleDeferredHookCheck(hostCtx, modPkg, pkg)
                        }
                        if (!handled) {
                            // 新式 libxposed 入口：onModuleLoaded/onPackageLoaded/onPackageReady
                            handled = invokeModernModule(
                                instance, hostCtx, pkg, processName, application
                            )
                            if (handled) {
                                val delta = XposedBridge.hookCount - hooksBefore
                                VsuStore.log(hostCtx, "XP 模块已加载 $modPkg -> $pkg（新式 libxposed）新增hook=$delta")
                                if (delta == 0) scheduleDeferredHookCheck(hostCtx, modPkg, pkg)
                            }
                        }
                        if (!handled) {
                            VsuStore.log(
                                hostCtx,
                                "XP 模块入口不兼容 $modPkg/$clsName：" +
                                    "未实现旧式 IXposedHookLoadPackage，也无新式 onPackageLoaded 入口"
                            )
                        }
                    } catch (t: Throwable) {
                        Log.e(TAG, "XP 模块入口失败 $modPkg/$clsName", t)
                        VsuStore.log(
                            hostCtx,
                            "XP 模块入口失败 $modPkg/$clsName: ${t.javaClass.name}: ${t.message}\n" +
                                Log.getStackTraceString(t).take(1200)
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "XP 模块加载失败 $modPkg", t)
                VsuStore.log(
                    hostCtx,
                    "XP 模块加载失败 $modPkg: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }
    }

    /** 入口未立即注册 hook 时，Application.onCreate 后再核查一次并写诊断。 */
    private fun scheduleDeferredHookCheck(hostCtx: Context, modPkg: String, pkg: String) {
        val before = XposedBridge.hookCount
        Thread {
            try {
                Thread.sleep(6000)
                val delta = XposedBridge.hookCount - before
                VsuStore.log(hostCtx, "XP 入口延迟核查 $modPkg -> $pkg 6秒后新增hook=$delta" +
                    if (delta == 0) "（模块仍未运行：可能配置开关默认关、只认主进程、或等模块自身设置开启）" else "（模块已延迟注册hook，正在运行）")
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 模块 APK 路径（base + splits）。
     * 优先沙盒共享副本：分身进程 PackageManager 已虚拟化，查不到宿主已装
     * 模块（迪奥模块 org.jiu.diao 未找到即此因），宿主已把 APK 复制进
     * files/vsu/xp_modules/<pkg>/。其次宿主 PM，最后手动导入目录。
     */
    private fun findModuleApks(hostCtx: Context, modPkg: String): List<String> {
        val copies = VsuStore.moduleApkFiles(hostCtx, modPkg)
        if (copies.isNotEmpty()) {
            VsuStore.log(hostCtx, "XP 模块副本命中 $modPkg: ${copies.joinToString()}")
            return copies
        }
        try {
            val ai = hostCtx.packageManager.getApplicationInfo(modPkg, 0)
            val paths = mutableListOf(ai.sourceDir)
            ai.splitSourceDirs?.let { paths.addAll(it) }
            return paths.filter { !it.isNullOrBlank() }
        } catch (_: Exception) {
        }
        val pm = hostCtx.packageManager
        VsuStore.xpImportDir(hostCtx).listFiles()?.forEach { f ->
            try {
                val pi = pm.getPackageArchiveInfo(f.absolutePath, 0)
                if (pi?.packageName == modPkg) return listOf(f.absolutePath)
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    /**
     * 模块 Context 承接（v0.1.6）：许多模块在目标进程里用
     * createPackageContext(模块包名) 读自己的 SharedPreferences/文件，
     * 但沙盒虚拟 PM 里没有模块包（未克隆时），调用抛 NameNotFound，
     * 模块拿到空规则。hook createPackageContext，对已加载模块返回
     * 指向配置镜像目录的 Context，规则读取走同步过来的配置。
     */
    @Volatile private var moduleContextHooked = false
    private val loadedModulePkgs = mutableSetOf<String>()
    private val moduleLoaders = mutableMapOf<String, ClassLoader>()
    private val moduleApkPaths = mutableMapOf<String, List<String>>()
    private val moduleNativeDirs = mutableMapOf<String, String>()

    /**
     * 提取模块 APK（base+splits）内 lib/<abi>/ 下的 .so 到
     * files/vsu/xp_modules/<pkg>/lib/，返回该目录路径；
     * 无 .so 返回 null。按设备 ABI 优先序取第一个有库的 ABI，
     * 文件大小一致则跳过重复提取。
     */
    private fun extractModuleNativeLibs(
        hostCtx: Context, modPkg: String, apkPaths: List<String>
    ): String? {
        return try {
            val libDir = File(VsuStore.xpModuleDir(hostCtx, modPkg), "lib")
                .apply { mkdirs() }
            val abis = android.os.Build.SUPPORTED_ABIS?.toList()
                ?: listOf("arm64-v8a", "armeabi-v7a")
            var chosenAbi: String? = null
            val extracted = mutableListOf<String>()
            for (abi in abis) {
                for (apk in apkPaths) {
                    try {
                        java.util.zip.ZipFile(apk).use { zip ->
                            val entries = zip.entries()
                            while (entries.hasMoreElements()) {
                                val e = entries.nextElement()
                                if (e.isDirectory) continue
                                val prefix = "lib/$abi/"
                                if (!e.name.startsWith(prefix)) continue
                                val fileName = e.name.removePrefix(prefix)
                                if (fileName.isBlank() || fileName.contains("/")) continue
                                if (!fileName.endsWith(".so")) continue
                                val out = File(libDir, fileName)
                                if (!out.exists() || out.length() != e.size) {
                                    zip.getInputStream(e).use { input ->
                                        out.outputStream().use { input.copyTo(it) }
                                    }
                                    out.setReadable(true, false)
                                    out.setExecutable(true, false)
                                }
                                if (fileName !in extracted) extracted.add(fileName)
                                chosenAbi = abi
                            }
                        }
                    } catch (t: Throwable) {
                        VsuStore.log(hostCtx, "XP 模块 native 提取失败 $modPkg/$apk: ${t.message}")
                    }
                }
                if (extracted.isNotEmpty()) break
            }
            if (extracted.isEmpty()) {
                VsuStore.log(hostCtx, "XP 模块无 native 库 $modPkg（APK 内无 lib/<abi>/ 下的 .so）")
                null
            } else {
                VsuStore.log(
                    hostCtx,
                    "XP 模块 native 库已提取 $modPkg abi=$chosenAbi " +
                        "库=${extracted.joinToString()} -> ${libDir.absolutePath}"
                )
                libDir.absolutePath
            }
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "XP 模块 native 提取异常 $modPkg: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun installModuleContextHook(
        hostCtx: Context, application: Application, modules: List<String>
    ) {
        synchronized(loadedModulePkgs) { loadedModulePkgs.addAll(modules) }
        if (moduleContextHooked) return
        moduleContextHooked = true
        try {
            val wrapper = android.content.ContextWrapper::class.java
            for (m in wrapper.declaredMethods) {
                if (m.name != "createPackageContext") continue
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val target = param.args?.firstOrNull() as? String ?: return
                        val isModule = synchronized(loadedModulePkgs) {
                            target in loadedModulePkgs
                        }
                        if (!isModule) return
                        param.setResult(ModuleContext(application, hostCtx, target))
                        VsuStore.log(hostCtx, "模块 Context 已承接 createPackageContext($target)")
                    }
                })
            }
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "模块 Context hook 失败: ${t.message}")
        }
    }

    /** 指向模块配置镜像的 Context：prefs/files/dataDir 都落镜像目录。 */
    private class ModuleContext(
        base: Context, private val hostCtx: Context, private val modPkg: String
    ) : android.content.ContextWrapper(base) {
        override fun getPackageName(): String = modPkg
        override fun getClassLoader(): ClassLoader =
            synchronized(loadedModulePkgs) { moduleLoaders[modPkg] } ?: super.getClassLoader()
        private val moduleResources: android.content.res.Resources? by lazy {
            try {
                val paths = synchronized(loadedModulePkgs) { moduleApkPaths[modPkg] } ?: emptyList()
                if (paths.isEmpty()) null else {
                    val am = android.content.res.AssetManager::class.java.newInstance()
                    val add = am.javaClass.getMethod("addAssetPath", String::class.java)
                    paths.forEach { add.invoke(am, it) }
                    @Suppress("DEPRECATION")
                    android.content.res.Resources(am, base.resources.displayMetrics, base.resources.configuration)
                }
            } catch (t: Throwable) {
                VsuStore.log(hostCtx, "模块资源加载失败 $modPkg: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
        }
        override fun getResources(): android.content.res.Resources =
            moduleResources ?: super.getResources()
        override fun getAssets(): android.content.res.AssetManager =
            moduleResources?.assets ?: super.getAssets()
        override fun getSharedPreferences(
            name: String, mode: Int
        ): android.content.SharedPreferences =
            ModulePrefs(File(VsuStore.xpPrefsDir(hostCtx, modPkg), "$name.xml"))
        override fun getFilesDir(): File =
            File(VsuStore.xpConfigDir(hostCtx, modPkg), "files").apply { mkdirs() }
        override fun getCacheDir(): File =
            File(VsuStore.xpConfigDir(hostCtx, modPkg), "cache").apply { mkdirs() }
        override fun getDataDir(): File = VsuStore.xpConfigDir(hostCtx, modPkg)
        override fun getApplicationInfo(): android.content.pm.ApplicationInfo {
            val ai = android.content.pm.ApplicationInfo(super.getApplicationInfo())
            ai.packageName = modPkg
            ai.dataDir = VsuStore.xpConfigDir(hostCtx, modPkg).absolutePath
            val paths = synchronized(loadedModulePkgs) { moduleApkPaths[modPkg] }
            if (!paths.isNullOrEmpty()) {
                ai.sourceDir = paths.first()
                ai.publicSourceDir = paths.first()
                if (paths.size > 1) ai.splitSourceDirs = paths.drop(1).toTypedArray()
            }
            synchronized(loadedModulePkgs) { moduleNativeDirs[modPkg] }
                ?.let { ai.nativeLibraryDir = it }
            return ai
        }
        override fun createPackageContext(
            packageName: String, flags: Int
        ): Context =
            if (packageName == modPkg) this
            else super.createPackageContext(packageName, flags)
    }

    /** 镜像 XML 文件-backed SharedPreferences（可读可写，写回镜像）。 */
    private class ModulePrefs(
        private val file: File
    ) : android.content.SharedPreferences {
        private val values: MutableMap<String, Any?> = try {
            de.robv.android.xposed.XSharedPreferences(file).all
                .mapValues { it.value }.toMutableMap()
        } catch (_: Throwable) {
            mutableMapOf()
        }

        override fun getAll(): Map<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
            values[key] as? Set<String> ?: defValues
        override fun getInt(key: String, defValue: Int): Int =
            (values[key] as? Number)?.toInt() ?: defValue
        override fun getLong(key: String, defValue: Long): Long =
            (values[key] as? Number)?.toLong() ?: defValue
        override fun getFloat(key: String, defValue: Float): Float =
            (values[key] as? Number)?.toFloat() ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(
            listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?
        ) {}

        override fun edit(): android.content.SharedPreferences.Editor {
            val pending = HashMap(values)
            return object : android.content.SharedPreferences.Editor {
                override fun putString(k: String, v: String?) = apply {
                    if (v == null) pending.remove(k) else pending[k] = v
                }
                override fun putStringSet(k: String, v: Set<String>?) = apply {
                    if (v == null) pending.remove(k) else pending[k] = v
                }
                override fun putInt(k: String, v: Int) = apply { pending[k] = v }
                override fun putLong(k: String, v: Long) = apply { pending[k] = v }
                override fun putFloat(k: String, v: Float) = apply { pending[k] = v }
                override fun putBoolean(k: String, v: Boolean) = apply { pending[k] = v }
                override fun remove(k: String) = apply { pending.remove(k) }
                override fun clear() = apply { pending.clear() }
                override fun commit(): Boolean {
                    values.clear(); values.putAll(pending); persist(); return true
                }
                override fun apply() {
                    values.clear(); values.putAll(pending); persist()
                }
            }
        }

        private fun persist() {
            try {
                file.parentFile?.mkdirs()
                val sb = StringBuilder("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
                fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
                    .replace(">", "&gt;").replace("\"", "&quot;")
                for ((k, v) in values) {
                    when (v) {
                        is String -> sb.append(
                            "    <string name=\"${esc(k)}\">${esc(v)}</string>\n"
                        )
                        is Boolean -> sb.append(
                            "    <boolean name=\"${esc(k)}\" value=\"$v\" />\n"
                        )
                        is Int -> sb.append("    <int name=\"${esc(k)}\" value=\"$v\" />\n")
                        is Long -> sb.append("    <long name=\"${esc(k)}\" value=\"$v\" />\n")
                        is Float -> sb.append("    <float name=\"${esc(k)}\" value=\"$v\" />\n")
                        is Set<*> -> {
                            sb.append("    <set name=\"${esc(k)}\">\n")
                            v.forEach { sb.append("        <string>${esc(it.toString())}</string>\n") }
                            sb.append("    </set>\n")
                        }
                    }
                }
                sb.append("</map>\n")
                file.writeText(sb.toString())
            } catch (_: Exception) {
            }
        }
    }

    /** 实例化模块入口：无参构造优先；新式 libxposed 的接口参数构造用动态代理承接。 */
    private fun instantiateModule(
        clazz: Class<*>, hostCtx: Context, pkg: String,
        processName: String, application: Application
    ): Any? {
        val ctors = clazz.declaredConstructors.sortedBy { it.parameterCount }
        for (ctor in ctors) {
            try {
                ctor.isAccessible = true
                val args = ctor.parameterTypes.map { t ->
                    when {
                        t.isInterface -> modernInterfaceProxy(
                            t, hostCtx, pkg, processName, application
                        )
                        t == String::class.java -> pkg
                        t == Boolean::class.javaPrimitiveType -> false
                        t == Int::class.javaPrimitiveType -> 0
                        else -> null
                    }
                }.toTypedArray()
                return ctor.newInstance(*args)
            } catch (t: Throwable) {
                VsuStore.log(
                    hostCtx,
                    "XP 入口构造尝试失败 ${clazz.name}(${ctor.parameterCount}参): ${t.message}"
                )
            }
        }
        return null
    }

    /** 调用新式 libxposed 入口方法（onModuleLoaded/onPackageLoaded/onPackageReady）。 */
    private fun invokeModernModule(
        instance: Any, hostCtx: Context, pkg: String,
        processName: String, application: Application
    ): Boolean {
        var called = false
        for (name in listOf("onModuleLoaded", "onPackageLoaded", "onPackageReady")) {
            val method = instance.javaClass.methods.firstOrNull {
                it.name == name && it.parameterCount == 1
            } ?: continue
            try {
                val paramType = method.parameterTypes[0]
                val arg = if (paramType.isInterface) {
                    modernInterfaceProxy(paramType, hostCtx, pkg, processName, application)
                } else {
                    buildParamObject(paramType, pkg, processName, application)
                }
                method.isAccessible = true
                method.invoke(instance, arg)
                called = true
                VsuStore.log(hostCtx, "XP 新式入口已调用 ${instance.javaClass.name}#$name")
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: t
                VsuStore.log(
                    hostCtx,
                    "XP 新式入口失败 ${instance.javaClass.name}#$name: " +
                        "${cause.javaClass.simpleName}: ${cause.message}"
                )
            }
        }
        return called
    }

    private fun buildParamObject(
        type: Class<*>, pkg: String, processName: String, application: Application
    ): Any? = try {
        val ctor = type.declaredConstructors.sortedBy { it.parameterCount }.first()
        ctor.isAccessible = true
        val args = ctor.parameterTypes.map { t ->
            when {
                t == String::class.java -> pkg
                t == Boolean::class.javaPrimitiveType -> true
                t == Int::class.javaPrimitiveType -> 0
                ClassLoader::class.java.isAssignableFrom(t) -> application.classLoader
                else -> null
            }
        }.toTypedArray()
        val obj = ctor.newInstance(*args)
        fun setField(name: String, value: Any?) {
            try {
                type.getDeclaredField(name).apply { isAccessible = true }.set(obj, value)
            } catch (_: Throwable) {
            }
        }
        setField("packageName", pkg)
        setField("processName", processName)
        setField("classLoader", application.classLoader)
        setField("appInfo", application.applicationInfo)
        setField("isFirstPackage", true)
        obj
    } catch (_: Throwable) {
        null
    }

    /**
     * 新式 libxposed 接口动态代理：承接 XposedModuleInterface/XposedInterface
     * 的 hook 调用（转到 XposedBridge/Pine）与参数接口的包名/类加载器查询。
     */
    private fun modernInterfaceProxy(
        iface: Class<*>, hostCtx: Context, pkg: String,
        processName: String, application: Application
    ): Any {
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when {
                method.name == "hook" && args != null && args.isNotEmpty() &&
                    args[0] is java.lang.reflect.Member -> {
                    val member = args[0] as java.lang.reflect.Member
                    val hooker = args.getOrNull(1)
                    val unhook = XposedBridge.hookMethod(member, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (hooker == null) return
                            try {
                                val intercept = hooker.javaClass.methods.firstOrNull {
                                    it.name == "intercept" && it.parameterCount == 1
                                } ?: return
                                val chainType = intercept.parameterTypes[0]
                                var proceeded = false
                                val chain = java.lang.reflect.Proxy.newProxyInstance(
                                    chainType.classLoader, arrayOf(chainType)
                                ) { _, cm, _ ->
                                    when (cm.name) {
                                        "getExecutable", "getMethod" -> param.method
                                        "getThisObject" -> param.thisObject
                                        "getArgs" -> param.args
                                        "proceed" -> {
                                            proceeded = true
                                            XposedBridge.invokeOriginalMethod(
                                                param.method!!, param.thisObject, param.args
                                            )
                                        }
                                        else -> defaultReturn(cm.returnType)
                                    }
                                }
                                val result = intercept.invoke(hooker, chain)
                                if (!proceeded) param.setResult(result)
                            } catch (t: Throwable) {
                                val cause = (t as? java.lang.reflect.InvocationTargetException)
                                    ?.targetException ?: t
                                VsuStore.log(
                                    hostCtx,
                                    "XP 新式 hook 回调异常 ${member.name}: ${cause.message}"
                                )
                            }
                        }
                    })
                    // 返回 HookHandle 代理（unhook 方法）
                    val handleType = method.returnType
                    if (handleType.isInterface) {
                        java.lang.reflect.Proxy.newProxyInstance(
                            handleType.classLoader, arrayOf(handleType)
                        ) { _, hm, _ ->
                            if (hm.name == "unhook") unhook.unhook()
                            defaultReturn(hm.returnType)
                        }
                    } else null
                }
                method.name == "getRemotePreferences" || method.name == "getSharedPreferences" ->
                    ModulePrefs(File(VsuStore.xpPrefsDir(hostCtx, pkg), "remote_preferences.xml"))
                method.name.contains("packageName", true) -> pkg
                method.name.contains("processName", true) -> processName
                method.name.contains("classLoader", true) -> application.classLoader
                method.name.contains("appInfo", true) -> application.applicationInfo
                method.name.contains("firstPackage", true) -> true
                method.name.contains("systemServer", true) -> false
                method.name == "toString" -> "VSuModernProxy($pkg)"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === args?.firstOrNull()
                else -> defaultReturn(method.returnType)
            }
        }
        return java.lang.reflect.Proxy.newProxyInstance(
            iface.classLoader ?: VsuInjector::class.java.classLoader,
            arrayOf(iface), handler
        )
    }

    private fun defaultReturn(type: Class<*>): Any? = when {
        type == Boolean::class.javaPrimitiveType -> false
        type == Int::class.javaPrimitiveType -> 0
        type == Long::class.javaPrimitiveType -> 0L
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        type == String::class.java -> ""
        type.isArray -> java.lang.reflect.Array.newInstance(type.componentType, 0)
        java.util.List::class.java.isAssignableFrom(type) -> emptyList<Any>()
        else -> null
    }

    /**
     * KernelSU 管理器激活模拟（仅沙盒内）：hook 管理器 Java 层检测入口
     * （me.weishu.kernelsu.Natives 的 JNI 方法），返回合理的版本号与工作状态，
     * 使首页显示「工作中/已激活」。不真刷写、不加载内核模块。
     * 多点兜底：按方法名+返回类型匹配，未知版本把方法清单记入 VSu 日志供回传。
     */
    /**
     * 通用管理器模拟（Magisk/APatch/LSPosed 等，仅沙盒内）：
     * - 应用列表：PM 查询返回沙盒分身（同 KSU 路径）
     * - root 状态：libsu Shell.isRoot/getStatus、rootAvailable 门控
     * - 命令：magisk/apatch/ksud/pm 等映射虚拟脚本，su 走虚拟 su
     *   并按 VSu 策略授权（管理器开关同步的策略在此生效）
     * - 文件：/data/adb/magisk、/data/adb/ap 等存在性应答
     */
    private fun installGenericManagerSim(
        hostCtx: Context, pkg: String, application: Application
    ) {
        try {
            val flavor = managerFlavor(pkg)
            val bin = ensureBinaries(hostCtx, flavor)
            val adb = File(VsuStore.rootHome(hostCtx), "data/adb").apply { mkdirs() }
            File(adb, "modules").mkdirs()
            // 只建本 flavor 目录，清掉其他管理器残留防冲突判定
            val own = when (flavor) { "magisk" -> "magisk"; "apatch" -> "ap"; else -> "ksu" }
            for (d in listOf("magisk", "ap", "ksu")) {
                if (d == own) File(adb, d).mkdirs() else File(adb, d).deleteRecursively()
            }
            installKsuRootServiceHook(hostCtx, application)
            installFakeKsuService(hostCtx, application)
            installKsuAppListHook(hostCtx, application)
            hookKsuFileAndExec(hostCtx, bin, flavor)
            val label = when (pkg) {
                "com.topjohnwu.magisk" -> "Magisk"
                "me.bmax.apatch" -> "APatch"
                "org.lsposed.manager" -> "LSPosed"
                else -> "管理器"
            }
            VsuStore.log(hostCtx, "通用管理器模拟 $pkg（$label）已安装：列表/root/命令（虚拟）")
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    Toast.makeText(
                        application, "MikuSu：$label 虚拟 Root（仅沙盒内）",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (_: Throwable) {
                }
            }, 600)
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "通用管理器模拟失败 $pkg: ${t.message}")
        }
    }

    private fun installKsuManagerSim(
        hostCtx: Context, pkg: String, application: Application,
        activation: String = VsuStore.ACT_LKM
    ) {
        val lkm = activation != VsuStore.ACT_GKI
        val modeLabel = if (lkm) "LKM" else "GKI"
        try {
            // 虚拟 /data/adb 目录结构（rootHome 下）+ ksud 脚本
            val bin = ensureBinaries(hostCtx, "ksu")
            val adb = File(VsuStore.rootHome(hostCtx), "data/adb").apply { mkdirs() }
            File(adb, "modules").mkdirs()
            File(adb, "ksu").mkdirs()
            // v0.4.9：清 Magisk/APatch 残留，KSU 不再判冲突
            File(adb, "magisk").deleteRecursively()
            File(adb, "ap").deleteRecursively()
            try {
                File(bin, "ksud").copyTo(File(adb, "ksud"), overwrite = true)
                File(adb, "ksud").setExecutable(true, false)
            } catch (_: Exception) {
            }
            Os.setenv("VSU_KSUD", File(bin, "ksud").absolutePath, true)

            val cl = application.classLoader
            var hooked = 0
            for (clsName in listOf(
                "me.weishu.kernelsu.Natives",
                "com.rifsxd.ksunext.Natives",
                "me.weishu.kernelsu.ksu.Natives"
            )) {
                val clazz = try { cl.loadClass(clsName) } catch (_: Throwable) { null }
                    ?: continue
                val methods = clazz.declaredMethods
                VsuStore.log(
                    hostCtx,
                    "KSU 管理器模拟 $pkg 类=$clsName 方法=" +
                        methods.joinToString { "${it.name}:${it.returnType.simpleName}" }
                )
                for (m in methods) {
                    // 授权以管理器为准：拦截 setAppProfile/getAppProfile，
                    // 管理器内开关 root 同步写入 VSu su 策略，读取时按策略返回。
                    if (m.name.contains("setAppProfile", true) ||
                        m.name.contains("setProfile", true)
                    ) {
                        try {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    try {
                                        val profile = param.args?.firstOrNull()
                                        val target = profileFieldString(
                                            profile, "name", "key", "packageName", "pkg"
                                        )
                                        val allow = profileFieldBoolean(
                                            profile, "allowSu", "allow_su", "allowRoot"
                                        )
                                        if (!target.isNullOrBlank() && allow != null) {
                                            VsuStore.setSuPolicyFromManager(
                                                hostCtx, target, allow, pkg
                                            )
                                        } else {
                                            VsuStore.log(
                                                hostCtx,
                                                "KSU setAppProfile 未解析 target=$target allow=$allow"
                                            )
                                        }
                                    } catch (t: Throwable) {
                                        VsuStore.log(hostCtx, "KSU setAppProfile 同步失败: ${t.message}")
                                    }
                                    param.setResult(
                                        when (m.returnType) {
                                            Boolean::class.javaPrimitiveType -> true
                                            Int::class.javaPrimitiveType -> 0
                                            else -> null
                                        }
                                    )
                                }
                            })
                            hooked++
                        } catch (_: Throwable) {
                        }
                        continue
                    }
                    if (m.name.contains("getAppProfile", true) ||
                        m.name.contains("getProfile", true)
                    ) {
                        // v0.1.7：改 before 直接构造返回，绝不跑原 JNI。
                        // v0.1.6 的 after 修补仍让原 JNI 逐个应用执行
                        // prctl supercall，沙盒内无内核时每个都慢/挂，
                        // 管理器超级用户列表一直「正在刷新…」。
                        // 现在按 VSu 策略即时构造 Profile 返回。
                        try {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    val t0 = System.currentTimeMillis()
                                    try {
                                        val key = param.args?.firstOrNull { it is String }
                                            as? String
                                        val uid = (param.args?.firstOrNull {
                                            it is Int
                                        } as? Int) ?: 0
                                        val allow = key != null &&
                                            (VsuStore.suPolicy(hostCtx, key) == "allow" ||
                                                VsuStore.isManager(hostCtx, key) ||
                                                key in KSU_MANAGER_PKGS)
                                        val profile = buildProfileObject(
                                            m.returnType, key, uid, allow
                                        )
                                        param.setResult(profile)
                                        val n = profileQueryCount.incrementAndGet()
                                        if (n == 1 || n % 20 == 0) {
                                            VsuStore.log(
                                                hostCtx,
                                                "管理器报错链路[6] getAppProfile 第${n}次 key=$key uid=$uid " +
                                                    "allow=$allow result=${profile != null} " +
                                                    "耗时=${System.currentTimeMillis() - t0}ms"
                                            )
                                        }
                                    } catch (t: Throwable) {
                                        VsuStore.log(hostCtx, "KSU getAppProfile 失败: ${t.message}")
                                        param.setResult(null)
                                    }
                                }
                            })
                            hooked++
                        } catch (_: Throwable) {
                        }
                        continue
                    }
                    // 方法名规范化：Kotlin 属性 isManager 的 getter 是
                    // getIsManager()，旧版精确匹配 "isManager" 没命中又被
                    // 兜底 hook 成 false，导致底部导航消失（fullFeatured
                    // = isManager && !requireNewKernel && rootAvailable）。
                    val n = m.name.lowercase()
                        .removePrefix("get").removePrefix("is")
                    val value: Any? = when {
                        // 激活模式：LKM 进去就是 LKM，GKI 进去就是 GKI
                        n.contains("lkm") -> when (m.returnType) {
                            Boolean::class.javaPrimitiveType -> lkm
                            String::class.java -> modeLabel
                            Int::class.javaPrimitiveType -> if (lkm) 1 else 0
                            else -> null
                        }
                        n.contains("gki") -> when (m.returnType) {
                            Boolean::class.javaPrimitiveType -> !lkm
                            String::class.java -> modeLabel
                            Int::class.javaPrimitiveType -> if (lkm) 0 else 1
                            else -> null
                        }
                        n == "mode" && m.returnType == String::class.java -> modeLabel
                        // UAPI 版本：kernel/manager 两侧返回一致，兼容性门控通过
                        n.contains("uapiversion") &&
                            m.returnType == Int::class.javaPrimitiveType -> 2
                        n.contains("version") &&
                            (m.returnType == Int::class.javaPrimitiveType ||
                                m.returnType == Integer::class.java) -> KSU_SIM_VERSION
                        n.contains("version") &&
                            m.returnType == String::class.java ->
                            "$KSU_SIM_VERSION-$KSU_SIM_VERSION"
                        // 底部导航门控三件套，缺一不可
                        n == "manager" -> true
                        n == "fullfeatured" -> true
                        n == "requirenewkernel" -> false
                        n == "rootavailable" -> true
                        n.contains("username") && m.returnType == String::class.java -> ""
                        n.contains("safemode") -> false
                        n.contains("suenabled") -> true
                        n.contains("umount") -> false
                        n.contains("superusercount") ->
                            maxOf(1, VsuStore.suAllowCount(hostCtx))
                        n.contains("initialized") -> true
                        n == "ksu" || n.contains("kernelsu") -> true
                        else -> null
                    }
                    if (value == null) {
                        // 不再兜底 hook 未知方法：旧版把未知 boolean 全
                        // hook 成 false，正是导航消失的原因。未知 JNI 方法
                        // 无内核时本就返回默认值，管理器可正常处理。
                        continue
                    }
                    if (n in listOf(
                            "manager", "fullfeatured", "requirenewkernel",
                            "rootavailable", "lkm", "gki"
                        ) || n.contains("uapiversion")
                    ) {
                        VsuStore.log(hostCtx, "KSU 导航/模式检测 ${m.name} -> $value")
                    }
                    try {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                param.setResult(value)
                            }
                        })
                        hooked++
                    } catch (t: Throwable) {
                        Log.w(TAG, "KSU hook ${m.name} 失败", t)
                    }
                }
            }
            // rootAvailable() 在 util 包（非 Natives），底部导航门控之一
            for (clsName in listOf(
                "me.weishu.kernelsu.ui.util.ShellUtilsKt",
                "me.weishu.kernelsu.util.ShellUtilsKt",
                "me.weishu.kernelsu.ui.util.UtilsKt",
                "me.weishu.kernelsu.util.UtilsKt"
            )) {
                val clazz = try { cl.loadClass(clsName) } catch (_: Throwable) { null }
                    ?: continue
                for (m in clazz.declaredMethods) {
                    if (m.name.lowercase().contains("rootavailable") &&
                        m.returnType == Boolean::class.javaPrimitiveType
                    ) {
                        try {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    param.setResult(true)
                                }
                            })
                            hooked++
                            VsuStore.log(hostCtx, "KSU 导航/模式检测 $clsName#${m.name} -> true")
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            installKsuRootServiceHook(hostCtx, application)
            installFakeKsuService(hostCtx, application)
            installKsuAppListHook(hostCtx, application)
            installProfileDexScan(hostCtx, application)
            hookKsuFileAndExec(hostCtx, bin, "ksu")
            // 链路看门狗：15 秒后汇总各步计数，卡在哪步一目了然
            Thread {
                try {
                    Thread.sleep(15000)
                    VsuStore.log(hostCtx,
                        "管理器报错链路[7] 看门狗汇总 getAppProfile次数=" +
                        profileQueryCount.get() + " 列表查询次数=" +
                        listQueryCount.get() + "（为0=管理器没走到该步，" +
                        "看[1]-[5]停在哪）")
                } catch (_: Throwable) {}
            }.apply { isDaemon = true }.start()
            Log.i(TAG, "KSU 管理器激活模拟已安装 pkg=$pkg hooked=$hooked mode=$modeLabel")
            VsuStore.log(
                hostCtx,
                "KSU 管理器激活模拟 $pkg hook数=$hooked 版本=$KSU_SIM_VERSION 模式=$modeLabel（虚拟）"
            )
            VsuStore.log(
                hostCtx,
                "管理器报错链路[0] hook 安装汇总 Natives等=$hooked " +
                    "假服务=${fakeIfaceRef != null}；进超级用户页后应依次出现 " +
                    "[1]root门控 [2]bindOrTask [3]asInterface [4]getUserIds " +
                    "[5]getPackages [6]getAppProfile，停在哪步卡在哪步"
            )
            // Toast 延时到主线程队列弹出，不阻塞 Application 启动链路
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    Toast.makeText(
                        application, "MikuSu：KernelSU $modeLabel 虚拟激活（仅沙盒内）",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (_: Throwable) {
                }
            }, 600)
        } catch (t: Throwable) {
            Log.e(TAG, "KSU 管理器模拟失败", t)
            VsuStore.log(hostCtx, "KSU 管理器模拟失败 $pkg: ${t.message}")
        }
    }

    /** 反射读 Profile 对象的字符串字段（name/key/packageName 等多版本兼容）。 */
    private fun profileFieldString(obj: Any?, vararg names: String): String? {
        if (obj == null) return null
        if (obj is String) return obj
        for (name in names) {
            try {
                val f = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }
                (f.get(obj) as? String)?.let { if (it.isNotBlank()) return it }
            } catch (_: Throwable) {
            }
            try {
                val getter = obj.javaClass.methods.firstOrNull {
                    it.name.equals("get$name", true) && it.parameterCount == 0
                }
                (getter?.invoke(obj) as? String)?.let { if (it.isNotBlank()) return it }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /** 反射读 Profile 对象的布尔字段（allowSu 等）。 */
    private fun profileFieldBoolean(obj: Any?, vararg names: String): Boolean? {
        if (obj == null) return null
        for (name in names) {
            try {
                val f = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }
                (f.get(obj) as? Boolean)?.let { return it }
            } catch (_: Throwable) {
            }
            try {
                val getter = obj.javaClass.methods.firstOrNull {
                    (it.name.equals("get$name", true) ||
                        it.name.equals("is$name", true) ||
                        it.name.equals(name, true)) && it.parameterCount == 0
                }
                (getter?.invoke(obj) as? Boolean)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private val profileQueryCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val listQueryCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 修补 Profile 对象字段（原 JNI 返回或 Unsafe 构造的都走这里）。 */
    private fun patchProfileFields(obj: Any, key: String?, uid: Int, allow: Boolean) {
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                try {
                    f.isAccessible = true
                    when {
                        f.name in listOf("name", "key", "packageName", "pkg") &&
                            f.type == String::class.java ->
                            if ((f.get(obj) as? String).isNullOrBlank()) {
                                f.set(obj, key ?: "")
                            }
                        f.name in listOf("allowSu", "allow_su", "allowRoot") ->
                            f.set(obj, allow)
                        // 无自定义配置语义：默认 profile，避免管理器
                        // hasCustomProfile 恒 true 全标「自定义」
                        f.name in listOf("rootUseDefault", "nonRootUseDefault") ->
                            f.set(obj, true)
                        // v3.3.1 Profile：currentUid=应用 uid，
                        // uid/gid 是 root 侧身份（0），不能填应用 uid
                        f.name == "currentUid" &&
                            f.type == Int::class.javaPrimitiveType ->
                            f.setInt(obj, uid)
                        f.name in listOf("uid", "gid", "namespace") &&
                            f.type == Int::class.javaPrimitiveType ->
                            f.setInt(obj, 0)
                        f.name == "context" && f.type == String::class.java ->
                            f.set(obj, "u:r:ksu:s0")
                        f.name == "flags" &&
                            f.type == Long::class.javaPrimitiveType ->
                            f.setLong(obj, 1L)
                        // Unsafe 构造时引用字段全 null，Kotlin 非空字段被
                        // 管理器读取会 NPE；给字符串/集合/嵌套对象填默认值
                        f.type == String::class.java && f.get(obj) == null ->
                            f.set(obj, "")
                        java.util.List::class.java.isAssignableFrom(f.type) &&
                            f.get(obj) == null -> f.set(obj, emptyList<Any>())
                        f.type.isArray && f.get(obj) == null -> f.set(
                            obj,
                            java.lang.reflect.Array.newInstance(f.type.componentType, 0)
                        )
                        !f.type.isPrimitive && f.get(obj) == null &&
                            !f.type.name.startsWith("java.") &&
                            !f.type.isEnum && !f.type.isInterface -> {
                            val nested = allocateInstance(f.type)
                            if (nested != null) {
                                patchProfileFields(nested, key, uid, allow)
                                f.set(obj, nested)
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            c = c.superclass
        }
    }

    /** Unsafe.allocateInstance 绕过 Kotlin 非空参数构造校验。 */
    private fun allocateInstance(type: Class<*>): Any? = try {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null)
        unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(theUnsafe, type)
    } catch (_: Throwable) {
        null
    }

    /**
     * 构造管理器 Profile 返回对象：优先 Unsafe 绕构造器（Kotlin data
     * class 非空校验会让反射构造失败，旧版返回 null 卡死列表），
     * 失败再退反射构造。绝不轻易返回 null。
     */
    private fun buildProfileObject(
        type: Class<*>, key: String?, uid: Int, allow: Boolean
    ): Any? {
        if (type == Void.TYPE || type.isPrimitive) return null
        allocateInstance(type)?.let { obj ->
            patchProfileFields(obj, key, uid, allow)
            return obj
        }
        return try {
            val ctor = type.declaredConstructors
                .sortedBy { it.parameterCount }.firstOrNull() ?: return null
            ctor.isAccessible = true
            val args = ctor.parameterTypes.map { t ->
                when {
                    t == String::class.java -> key ?: ""
                    t == Boolean::class.javaPrimitiveType -> allow
                    t == Int::class.javaPrimitiveType -> uid
                    t == Long::class.javaPrimitiveType -> uid.toLong()
                    t.isArray -> java.lang.reflect.Array.newInstance(t.componentType, 0)
                    java.util.List::class.java.isAssignableFrom(t) -> emptyList<Any>()
                    else -> allocateInstance(t)
                }
            }.toTypedArray()
            val obj = ctor.newInstance(*args)
            patchProfileFields(obj, key, uid, allow)
            obj
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 管理器超级用户列表补齐（v0.1.6）：沙盒虚拟 PM 只返回分身，
     * 管理器预期的是完整应用列表；且逐个 loadLabel/loadIcon 时
     * 缺失包会抛异常拖慢/中断加载。hook ApplicationPackageManager
     * 的列表与单查方法，合并宿主维护的分身+宿主应用清单
     * （manager_apps.txt），缺失项构造可用的 ApplicationInfo
     * （名称/uid/sourceDir 齐全，图标可加载不挂起），
     * 并记录各阶段耗时与数量供日志定位卡点。
     */

    /**
     * v0.4.9 超级用户补强：Natives 类名混淆时按名 hook 全落空，
     * 原 JNI getAppProfile 逐个 supercall 挂起=列表一直刷新。
     * dex 全扫描按方法名 getAppProfile/setAppProfile（方法名通常
     * 不混淆，JNI 注册需要）定位并 hook，日志写命中类。
     */
    @Volatile private var profileScanDone = false
    private fun installProfileDexScan(hostCtx: Context, application: Application) {
        if (profileScanDone) return
        profileScanDone = true
        Thread {
            try {
                var hits = 0
                for (name in dexClassNames(application)) {
                    val clazz = loadNoInit(application.classLoader, name) ?: continue
                    for (m in clazz.declaredMethods) {
                        val isGet = m.name.contains("getAppProfile", true) ||
                            m.name.contains("getProfile", true)
                        val isSet = m.name.contains("setAppProfile", true) ||
                            m.name.contains("setProfile", true)
                        if (!isGet && !isSet) continue
                        if (m.returnType.isPrimitive && isGet) continue
                        try {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    try {
                                        if (isSet) {
                                            val profile = param.args?.firstOrNull()
                                            val target = profileFieldString(profile,
                                                "name", "key", "packageName", "pkg")
                                            val allow = profileFieldBoolean(profile,
                                                "allowSu", "allow_su", "allowRoot")
                                            if (!target.isNullOrBlank() && allow != null) {
                                                VsuStore.setSuPolicyFromManager(
                                                    hostCtx, target, allow, application.packageName)
                                            }
                                            param.setResult(when (m.returnType) {
                                                Boolean::class.javaPrimitiveType -> true
                                                Int::class.javaPrimitiveType -> 0
                                                else -> null
                                            })
                                        } else {
                                            val key = param.args?.firstOrNull { it is String } as? String
                                            val uid = (param.args?.firstOrNull { it is Int } as? Int) ?: 0
                                            val allow = key != null &&
                                                (VsuStore.suPolicy(hostCtx, key) == "allow" ||
                                                    VsuStore.isManager(hostCtx, key) ||
                                                    key in KSU_MANAGER_PKGS)
                                            val n = profileQueryCount.incrementAndGet()
                                            if (n == 1 || n % 20 == 0) {
                                                VsuStore.log(hostCtx,
                                                    "管理器报错链路[6] getAppProfile(dex扫描) 第${n}次 key=$key allow=$allow")
                                            }
                                            param.setResult(
                                                buildProfileObject(m.returnType, key, uid, allow))
                                        }
                                    } catch (t: Throwable) {
                                        VsuStore.log(hostCtx, "profile dex hook 失败: ${t.message}")
                                    }
                                }
                            })
                            hits++
                            VsuStore.log(hostCtx,
                                "管理器报错链路[6] dex扫描 profile命中 ${clazz.name}#${m.name}")
                        } catch (_: Throwable) {}
                    }
                }
                VsuStore.log(hostCtx, "管理器报错链路[6] dex扫描完成 profile hook数=$hits")
            } catch (t: Throwable) {
                VsuStore.log(hostCtx, "profile dex扫描失败: ${t.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    @Volatile private var ksuAppListHooked = false

    private fun installKsuAppListHook(hostCtx: Context, application: Application) {
        if (ksuAppListHooked) return
        ksuAppListHooked = true
        try {
            var hookedCount = 0
            var failedCount = 0
            val pmMethods = mutableListOf<java.lang.reflect.Method>()
            for (clsName in listOf(
                "android.app.ApplicationPackageManager",
                "android.content.pm.PackageManager"
            )) {
                try {
                    pmMethods += Class.forName(clsName).declaredMethods
                } catch (_: Throwable) {
                }
            }
            for (m in pmMethods) {
                // 抽象方法无实现可 hook，跳过（具体实现在 APM）
                if (java.lang.reflect.Modifier.isAbstract(m.modifiers)) continue
                val isList = m.name.contains("getInstalledApplications") ||
                    m.name.contains("getInstalledPackages")
                val isQuery = m.name.contains("queryIntentActivities") ||
                    m.name.contains("queryIntentActivityOptions") ||
                    m.name.contains("queryIntentServices") ||
                    m.name.contains("getLauncherActivities")
                val isUidQuery = m.name == "getPackagesForUid" ||
                    m.name == "getNameForUid" 
                val isSingle = m.name.contains("getApplicationInfo") ||
                    m.name.contains("getPackageInfo")
                // 管理器逐个 loadLabel/loadIcon：构造的 ApplicationInfo
                // labelRes=0，默认实现可能抛错/返回包名，拖垮整表
                val isLabel = m.name == "getApplicationLabel"
                val isIcon = m.name == "getApplicationIcon"
                if (!isList && !isSingle && !isQuery && !isUidQuery &&
                    !isLabel && !isIcon) continue
                try {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (isLabel || isIcon) {
                                val arg = param.args?.firstOrNull()
                                val ai = arg as? android.content.pm.ApplicationInfo
                                val pkgName = ai?.packageName ?: arg as? String
                                // 重入保护：clonePackages 内部查 label 时
                                // 不再反查清单，避免递归卡死黑屏
                                val known = if (inClonePkgs.get() == true) null
                                    else clonePackages(hostCtx)
                                        .firstOrNull { it.first == pkgName }
                                if (isLabel) {
                                    val label = ai?.nonLocalizedLabel?.toString()
                                        ?.takeIf { it.isNotBlank() }
                                        ?: known?.second ?: pkgName ?: ""
                                    param.setResult(label)
                                } else {
                                    // 不能回调 PM.getApplicationIcon（会递归进本 hook）
                                    param.setResult(
                                        try {
                                            application.resources.getDrawable(
                                                android.R.drawable.sym_def_app_icon,
                                                null
                                            )
                                        } catch (_: Throwable) {
                                            android.graphics.drawable.ColorDrawable(0)
                                        }
                                    )
                                }
                                return
                            }
                            // v0.1.7：列表查询 before 直接返回分身清单，
                            // 不跑原 PM 查询。旧版 after 合并宿主全部应用
                            // （几百个），管理器逐个 loadIcon/loadLabel +
                            // getAppProfile，沙盒内越查越慢、列表一直刷新。
                            // 管理器在沙盒内只需管理分身，返回分身即可。
                            if (isUidQuery) {
                                val uid = (param.args?.firstOrNull() as? Int) ?: 0
                                val pkgs = clonePackages(hostCtx).map { it.first }
                                param.setResult(
                                    if (m.name == "getNameForUid") {
                                        pkgs.getOrNull((uid % 100000) - 10000)
                                            ?: "u0_a${(uid % 100000) - 10000}"
                                    } else pkgs.toTypedArray()
                                )
                                VsuStore.log(
                                    hostCtx,
                                    "KSU uid 查询 ${m.name} uid=$uid 返回分身=${pkgs.size}"
                                )
                                return
                            }
                            if (!isList && !isQuery) return
                            val t0 = System.currentTimeMillis()
                            try {
                                // v0.3.0：PM 路径同样返回分身+宿主合并
                                // 清单。旧版只返回分身，桌面只有 KSU
                                // 一个分身时被管理器过滤自身成空表，
                                // 与假服务路径同因。
                                val list = if (isQuery) {
                                    buildCloneResolveList(hostCtx, application)
                                } else if (m.name.contains("Packages")) {
                                    buildManagerPackageList(
                                        hostCtx, application,
                                        application.packageName
                                    )
                                } else {
                                    buildManagerPackageList(
                                        hostCtx, application,
                                        application.packageName
                                    ).map {
                                        (it as android.content.pm.PackageInfo)
                                            .applicationInfo
                                    }
                                }
                                param.setResult(list)
                                listQueryCount.incrementAndGet()
                                VsuStore.log(
                                    hostCtx,
                                    "KSU 列表查询 ${m.declaringClass.simpleName}#${m.name}" +
                                        "(${m.parameterTypes.joinToString { it.simpleName }})" +
                                        " args=${param.args?.joinToString()} " +
                                        "返回分身=${list.size} " +
                                        "耗时=${System.currentTimeMillis() - t0}ms"
                                )
                            } catch (t: Throwable) {
                                VsuStore.log(hostCtx, "KSU 列表构建失败 ${m.name}: ${t.message}")
                                param.setResult(emptyList<Any>())
                            }
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (isList || isLabel || isIcon) return
                            try {
                                val target = param.args?.firstOrNull() as? String
                                    ?: return
                                // 管理器借 getApplicationInfo("android") 构造
                                // WebView Zygote 占位行，抛错/空会让整表失败
                                if (target == "android" &&
                                    (param.hasThrowable() || param.getResult() == null)
                                ) {
                                    param.setResult(
                                        buildManagerAppInfo(
                                            hostCtx, application, "android", "Android", 9000
                                        )
                                    )
                                    VsuStore.log(hostCtx, "KSU 单查补齐 android 占位行")
                                    return
                                }
                                val orig = if (param.hasThrowable()) null
                                    else param.getResult()
                                if (orig == null) {
                                    val known = VsuStore.readManagerApps(hostCtx)
                                        .firstOrNull { it.first == target }
                                    if (known != null) {
                                        val ai = buildManagerAppInfo(
                                            hostCtx, application,
                                            known.first, known.second, 0
                                        )
                                        param.setResult(
                                            if (m.name.contains("PackageInfo")) {
                                                android.content.pm.PackageInfo().apply {
                                                    packageName = target
                                                    applicationInfo = ai
                                                }
                                            } else ai
                                        )
                                        VsuStore.log(
                                            hostCtx,
                                            "KSU 单查补齐 ${m.name} $target"
                                        )
                                    }
                                }
                            } catch (t: Throwable) {
                                VsuStore.log(hostCtx, "KSU 单查补齐失败 ${m.name}: ${t.message}")
                            }
                        }
                    })
                    hookedCount++
                } catch (t: Throwable) {
                    failedCount++
                    VsuStore.log(
                        hostCtx,
                        "KSU 列表 hook 失败 ${m.declaringClass.simpleName}#${m.name}: ${t.message}"
                    )
                }
            }
            VsuStore.log(
                hostCtx,
                "KSU 应用列表 hook 已安装 成功=$hookedCount 失败=$failedCount（分身清单快速返回）"
            )
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "KSU 应用列表 hook 失败: ${t.message}")
        }
    }

    /**
     * 分身应用清单（v0.1.8）：以沙盒引擎已安装分身为准
     * （BlackBoxCore.getInstalledApplications，分身进程内可查），
     * 再合并 clones.txt / manager_apps.txt 兜底。管理器识别不到
     * 应用的常见原因是清单文件为空/过期或 ApplicationInfo 字段
     * 不合管理器过滤条件（系统标记、uid 过小、未启用），这里
     * 逐项修正：去掉 FLAG_SYSTEM、uid 落在普通应用区间、
     * enabled=true、名称/sourceDir 齐全。
     */
    @Volatile private var clonePkgsCache: List<Pair<String, String>> = emptyList()
    @Volatile private var clonePkgsCacheAt = 0L

    /**
     * v0.2.6 防递归：clonePackages 内部调 bpm.getApplicationLabel，
     * 会触发本进程 getApplicationLabel hook，hook 里又调
     * clonePackages——缓存为空时无限递归，管理器 Root 模式启动
     * 直接卡死黑屏（干净模式不装此 hook 所以能打开）。重入时
     * 直接返回缓存/空，label hook 重入时用已有字段应答。
     */
    private val inClonePkgs = ThreadLocal.withInitial { false }

    private fun clonePackages(hostCtx: Context): List<Pair<String, String>> {
        if (inClonePkgs.get() == true) return clonePkgsCache
        // label/icon 逐个查询会高频调用，5 秒缓存避免刷日志与变慢
        val now = System.currentTimeMillis()
        if (clonePkgsCache.isNotEmpty() && now - clonePkgsCacheAt < 5000) {
            return clonePkgsCache
        }
        inClonePkgs.set(true)
        try {
            return clonePackagesLocked(hostCtx, now)
        } finally {
            inClonePkgs.set(false)
        }
    }

    private fun clonePackagesLocked(
        hostCtx: Context, now: Long
    ): List<Pair<String, String>> {
        val names = LinkedHashMap<String, String>()
        try {
            val bpm = BlackBoxCore.getPackageManager()
            BlackBoxCore.get().getInstalledApplications(0, 0)?.forEach { ai ->
                val label = try {
                    bpm.getApplicationLabel(ai)?.toString()
                } catch (_: Throwable) { null }
                names[ai.packageName] = label?.takeIf { it.isNotBlank() }
                    ?: ai.nonLocalizedLabel?.toString()?.takeIf { it.isNotBlank() }
                    ?: ai.packageName
            }
        } catch (t: Throwable) {
            VsuStore.log(hostCtx, "KSU 分身清单引擎查询失败: ${t.message}")
        }
        try {
            VsuStore.cloneListFile(hostCtx).readLines()
                .map { it.trim() }.filter { it.isNotBlank() }
                .forEach { if (it !in names) names[it] = it }
        } catch (_: Exception) {
        }
        val engineCount = names.size
        VsuStore.readManagerApps(hostCtx).forEach { (pkg, name) ->
            if (names[pkg] == pkg && name.isNotBlank()) names[pkg] = name
        }
        // 引擎与 clones.txt 都为空时（清单未刷新/进程时序），退回宿主
        // 维护的 manager_apps.txt 全量清单，保证超级用户页有应用可列，
        // 而不是一直刷新/空白。正常情况只列沙盒分身。
        var fallback = false
        if (names.isEmpty()) {
            VsuStore.readManagerApps(hostCtx).forEach { (pkg, name) ->
                names[pkg] = name
            }
            fallback = names.isNotEmpty()
        }
        VsuStore.log(
            hostCtx,
            "KSU 分身清单 引擎=$engineCount 共=${names.size} 兜底宿主清单=$fallback 包=${names.keys}"
        )
        val result = names.entries.map { it.key to it.value }.sortedBy { it.first }
        clonePkgsCache = result
        clonePkgsCacheAt = now
        return result
    }

    /**
     * v0.2.8 KSU 列表证据链：管理器超级用户页过滤自身包名 +
     * 系统应用 + 无 FLAG_HAS_CODE。桌面只有 KernelSU 一个分身时，
     * 只返回分身会被过滤成空表，看起来像「无法读取已安装应用」。
     * 假服务 getPackages 因此返回「沙盒分身 + 宿主已装应用」
     * （manager_apps.txt，宿主刷新时写入），并模拟管理器过滤
     * 记录原始数/过滤后数，日志可确切判断卡在哪一步。
     */
    private fun buildManagerPackageList(
        hostCtx: Context, application: Application, selfPkg: String
    ): List<Any> {
        val merged = LinkedHashMap<String, String>()
        clonePackages(hostCtx).forEach { (pkg, name) -> merged[pkg] = name }
        val cloneCount = merged.size
        VsuStore.readManagerApps(hostCtx).forEach { (pkg, name) ->
            if (pkg !in merged) merged[pkg] = name
        }
        val list = merged.entries.mapIndexed { i, (pkg, name) ->
            val ai = buildManagerAppInfo(hostCtx, application, pkg, name, i)
            android.content.pm.PackageInfo().apply {
                packageName = pkg
                applicationInfo = ai
                versionName = "1.0"
                @Suppress("DEPRECATION") versionCode = 1
                longVersionCode = 1L
                firstInstallTime = System.currentTimeMillis() - 86400000L
                lastUpdateTime = System.currentTimeMillis()
                requestedPermissions = emptyArray()
                requestedPermissionsFlags = IntArray(0)
                permissions = emptyArray()
                activities = emptyArray()
                services = emptyArray()
                receivers = emptyArray()
                providers = emptyArray()
                signatures = emptyArray()
                splitNames = emptyArray()
            }
        }
        // 模拟管理器 v3.3.1 过滤：HAS_CODE、非系统、非自身
        val filtered = list.count { pi ->
            val ai = (pi as android.content.pm.PackageInfo).applicationInfo
            ai != null &&
                (ai.flags and android.content.pm.ApplicationInfo.FLAG_HAS_CODE) != 0 &&
                (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 &&
                pi.packageName != selfPkg
        }
        VsuStore.log(
            hostCtx,
            "管理器报错链路[5] getPackages 原始=${list.size}（分身=$cloneCount " +
                "宿主补齐=${list.size - cloneCount}）模拟管理器过滤后=$filtered " +
                "自身=$selfPkg uid区间=10000..${10000 + list.size - 1}"
        )
        return list
    }

    private fun buildCloneAppList(
        hostCtx: Context, application: Application, packages: Boolean
    ): List<Any> {
        val pkgs = clonePackages(hostCtx)
        return pkgs.mapIndexed { i, (pkg, name) ->
            val ai = buildManagerAppInfo(hostCtx, application, pkg, name, i)
            if (packages) {
                android.content.pm.PackageInfo().apply {
                    packageName = pkg
                    applicationInfo = ai
                    versionName = "1.0"
                    @Suppress("DEPRECATION") versionCode = 1
                    longVersionCode = 1L
                    firstInstallTime = System.currentTimeMillis() - 86400000L
                    lastUpdateTime = System.currentTimeMillis()
                    // 管理器可能遍历这些数组，null 会让列表协程直接死掉
                    requestedPermissions = emptyArray()
                    requestedPermissionsFlags = IntArray(0)
                    permissions = emptyArray()
                    activities = emptyArray()
                    services = emptyArray()
                    receivers = emptyArray()
                    providers = emptyArray()
                    signatures = emptyArray()
                    splitNames = emptyArray()
                }
            } else ai
        }
    }

    /** queryIntentActivities 路径：返回分身的 ResolveInfo 列表。 */
    private fun buildCloneResolveList(
        hostCtx: Context, application: Application
    ): List<Any> = clonePackages(hostCtx).mapIndexed { i, (pkg, name) ->
        val ai = buildManagerAppInfo(hostCtx, application, pkg, name, i)
        android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply {
                packageName = pkg
                this.name = "$pkg.MainActivity"
                applicationInfo = ai
                nonLocalizedLabel = name
                enabled = true
                exported = true
            }
            nonLocalizedLabel = name
        }
    }

    private fun mergeManagerApps(
        hostCtx: Context, application: Application,
        orig: List<*>?, packages: Boolean
    ): List<Any> {
        val result = mutableListOf<Any>()
        val seen = mutableSetOf<String>()
        orig?.forEach { item ->
            val pkg = when (item) {
                is android.content.pm.ApplicationInfo -> item.packageName
                is android.content.pm.PackageInfo -> item.packageName
                else -> null
            }
            if (item != null && pkg != null && seen.add(pkg)) result.add(item)
        }
        val known = VsuStore.readManagerApps(hostCtx)
        known.forEachIndexed { i, (pkg, name) ->
            if (seen.add(pkg)) {
                val ai = buildManagerAppInfo(hostCtx, application, pkg, name, i)
                result.add(
                    if (packages) {
                        android.content.pm.PackageInfo().apply {
                            packageName = pkg
                            applicationInfo = ai
                        }
                    } else ai
                )
            }
        }
        return result
    }

    private fun buildManagerAppInfo(
        hostCtx: Context, application: Application,
        pkg: String, name: String, index: Int
    ): android.content.pm.ApplicationInfo {
        // 分身优先用引擎真实 ApplicationInfo（图标/路径正确），
        // 但复制一份再修正，避免管理器按系统应用/异常 uid 过滤掉
        val base = try {
            BlackBoxCore.getBPackageManager()?.getApplicationInfo(pkg, 0, 0)
        } catch (_: Throwable) { null }
        val ai = if (base != null) android.content.pm.ApplicationInfo(base)
            else android.content.pm.ApplicationInfo()
        ai.packageName = pkg
        ai.nonLocalizedLabel = name
        ai.labelRes = 0
        ai.enabled = true
        if (ai.processName.isNullOrBlank()) ai.processName = pkg
        ai.name = ai.name ?: "$pkg.MainActivity"
        // 管理器过滤：必须带 FLAG_HAS_CODE、不能带 FLAG_SYSTEM
        // （默认不显示系统应用），uid 必须主用户区间且各应用不同
        // （同 uid 会被按 uid 分组折叠成一个）
        ai.flags = (ai.flags or
            android.content.pm.ApplicationInfo.FLAG_HAS_CODE) and
            android.content.pm.ApplicationInfo.FLAG_SYSTEM.inv() and
            android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP.inv()
        ai.uid = 10000 + (index % 9000)
        if (ai.sourceDir.isNullOrBlank()) {
            ai.sourceDir = "/data/app/$pkg/base.apk"
            ai.publicSourceDir = ai.sourceDir
        }
        // 数据目录归属一致：每应用自己的 /data/user/0/<pkg>，
        // 不再全指向宿主目录（交叉验证不一致来源之一）
        if (ai.dataDir.isNullOrBlank() ||
            ai.dataDir == VsuStore.dir(hostCtx).absolutePath) {
            ai.dataDir = "/data/user/0/$pkg"
        }
        if (ai.targetSdkVersion <= 0) ai.targetSdkVersion = 35
        return ai
    }


    // ---------- 混淆无关定位（v0.3.4） ----------
    // 真机管理器类名与开源版对不上（R8 混淆/版本差异）：libsu Shell、
    // KsuCliKt、IKsuInterface、RootService 按名全未找到。改按方法签名/
    // 接口特征扫描 dex 类定位，不依赖类名/方法名。

    /** 枚举分身 classLoader 全部 dex 类名（反射 pathList，失败退回 APK DexFile）。 */
    private fun dexClassNames(application: Application): List<String> {
        val names = LinkedHashSet<String>()
        var cl: ClassLoader? = application.classLoader
        while (cl != null) {
            try {
                val pathListField = cl.javaClass.getDeclaredField("pathList")
                    .apply { isAccessible = true }
                val pathList = pathListField.get(cl)
                val elementsField = pathList.javaClass.getDeclaredField("dexElements")
                    .apply { isAccessible = true }
                val elements = elementsField.get(pathList) as Array<*>
                for (el in elements) {
                    if (el == null) continue
                    val dexFileField = el.javaClass.getDeclaredField("dexFile")
                        .apply { isAccessible = true }
                    val dexFile = dexFileField.get(el) as? dalvik.system.DexFile
                        ?: continue
                    val entries = dexFile.entries()
                    while (entries.hasMoreElements()) names.add(entries.nextElement())
                }
            } catch (_: Throwable) {
            }
            cl = cl.parent
        }
        if (names.isEmpty()) {
            val paths = mutableListOf(application.applicationInfo.sourceDir)
            application.applicationInfo.splitSourceDirs?.let { paths.addAll(it) }
            for (path in paths) {
                try {
                    @Suppress("DEPRECATION")
                    val dex = dalvik.system.DexFile(path)
                    val entries = dex.entries()
                    while (entries.hasMoreElements()) names.add(entries.nextElement())
                    dex.close()
                } catch (_: Throwable) {
                }
            }
        }
        return names.filter {
            !it.startsWith("android.") && !it.startsWith("androidx.") &&
                !it.startsWith("java.") && !it.startsWith("kotlin.") &&
                !it.startsWith("kotlinx.") && !it.startsWith("com.google.")
        }
    }

    private fun loadNoInit(cl: ClassLoader, name: String): Class<*>? =
        try { Class.forName(name, false, cl) } catch (_: Throwable) { null }

    private fun isSliceOrListReturn(m: java.lang.reflect.Method): Boolean =
        m.returnType.name.contains("ParcelableListSlice") ||
            java.util.List::class.java.isAssignableFrom(m.returnType)

    /**
     * IKsuInterface 特征：interface + extends IInterface + 有
     * (int,...)->ParcelableListSlice/List 方法（getPackages）+
     * ()->int[]/List 方法（getUserIds）。AIDL 描述符字符串不被混淆，
     * Stub 静态 String 字段等于描述符时直接命中。
     */
    private fun scanKsuInterface(
        hostCtx: Context, application: Application
    ): Class<*>? {
        val cl = application.classLoader
        val names = dexClassNames(application)
        var best: Class<*>? = null
        var bestScore = 0
        for (name in names) {
            val clazz = loadNoInit(cl, name) ?: continue
            // 描述符命中：类或其嵌套 Stub 有静态 String == AIDL 描述符
            try {
                val holders = listOf(clazz) + clazz.declaredClasses.toList()
                for (h in holders) {
                    for (f in h.declaredFields) {
                        if (f.type != String::class.java ||
                            !java.lang.reflect.Modifier.isStatic(f.modifiers)
                        ) continue
                        f.isAccessible = true
                        val v = try { f.get(null) as? String } catch (_: Throwable) { null }
                        if (v != null && v.endsWith("IKsuInterface")) {
                            val iface = if (clazz.isInterface) clazz
                                else clazz.interfaces.firstOrNull {
                                    android.os.IInterface::class.java.isAssignableFrom(it)
                                } ?: clazz.enclosingClass
                            if (iface != null && iface.isInterface) {
                                VsuStore.log(
                                    hostCtx,
                                    "管理器报错链路[3] dex扫描 描述符命中 iface=${iface.name} holder=${h.name}"
                                )
                                return iface
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (!clazz.isInterface) continue
            if (!android.os.IInterface::class.java.isAssignableFrom(clazz)) continue
            var score = 0
            for (m in clazz.declaredMethods) {
                if (m.parameterCount >= 1 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    isSliceOrListReturn(m)
                ) score += 3
                if (m.parameterCount == 0 &&
                    (m.returnType == IntArray::class.java || isSliceOrListReturn(m))
                ) score += 2
                if (m.name == "getPackages" || m.name == "getUserIds") score += 2
            }
            if (score > bestScore) { bestScore = score; best = clazz }
        }
        VsuStore.log(
            hostCtx,
            "管理器报错链路[3] dex扫描 类数=${names.size} 最佳iface=${best?.name} score=$bestScore"
        )
        return if (bestScore >= 5) best else null
    }

    /**
     * RootService 特征：静态方法参数含 Intent+ServiceConnection
     * （bind/bindOrTask），且有静态 (Context,ServiceConnection) 方法（unbind）。
     */
    private fun scanRootServiceClasses(
        hostCtx: Context, application: Application
    ): List<Class<*>> {
        val cl = application.classLoader
        val out = mutableListOf<Class<*>>()
        for (name in dexClassNames(application)) {
            val clazz = loadNoInit(cl, name) ?: continue
            if (clazz.isInterface || clazz.isEnum) continue
            var bindLike = 0
            var unbindLike = 0
            for (m in clazz.declaredMethods) {
                if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                val pts = m.parameterTypes
                val hasIntent = pts.any { it == android.content.Intent::class.java }
                val hasConn = pts.any {
                    it == android.content.ServiceConnection::class.java
                }
                if (hasIntent && hasConn) bindLike++
                if (!hasIntent && hasConn && pts.size <= 2) unbindLike++
            }
            if (bindLike > 0 && unbindLike > 0) out.add(clazz)
        }
        VsuStore.log(
            hostCtx,
            "管理器报错链路[2] dex扫描 RootService候选=${out.map { it.name }}"
        )
        return out
    }

    /**
     * libsu Shell 特征：无参 boolean（isRoot）+ 无参 int（getStatus）+
     * (String[])->对象（cmd/su 返回 Job）+ 静态返回自身类型（getShell）。
     */
    private fun scanShellClasses(
        hostCtx: Context, application: Application
    ): List<Class<*>> {
        val cl = application.classLoader
        val out = mutableListOf<Class<*>>()
        for (name in dexClassNames(application)) {
            val clazz = loadNoInit(cl, name) ?: continue
            if (clazz.isInterface || clazz.isEnum) continue
            var boolNoArg = 0
            var intNoArg = 0
            var cmdLike = 0
            var selfStatic = 0
            for (m in clazz.declaredMethods) {
                if (m.parameterCount == 0 &&
                    m.returnType == Boolean::class.javaPrimitiveType
                ) boolNoArg++
                if (m.parameterCount == 0 &&
                    m.returnType == Int::class.javaPrimitiveType
                ) intNoArg++
                if (m.parameterCount == 1 &&
                    m.parameterTypes[0] == Array<String>::class.java &&
                    !m.returnType.isPrimitive && m.returnType != String::class.java
                ) cmdLike++
                if (java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                    m.returnType == clazz
                ) selfStatic++
            }
            if (boolNoArg > 0 && intNoArg > 0 && cmdLike > 0 && selfStatic > 0) {
                out.add(clazz)
            }
        }
        VsuStore.log(
            hostCtx,
            "管理器报错链路[1] dex扫描 Shell候选=${out.map { it.name }}"
        )
        return out
    }

    /**
     * RootService / libsu 路径（v0.1.8 补齐此前只有调用没有定义）：
     * 管理器可能经 libsu Shell 判断 root 可用性，hook 其
     * isRoot/rootAvailable 返回 true 并记录实际走的路径；
     * shell 命令本身经虚拟 su/pm 脚本在沙盒内执行。
     */
    private fun installKsuRootServiceHook(hostCtx: Context, application: Application) {
        // 对照 KernelSU v3.3.1 源码：超级用户列表第一道门是
        // SuperUserRepositoryImpl.getAppList() 里 KsuCli.SHELL.isRoot，
        // false 直接 Result.failure("Root access is required")，列表空白。
        // libsu 6.0 Shell.isRoot() = getStatus() >= ROOT_SHELL(1)，
        // rootAvailable() 在 ui.util.KsuCliKt。逐个对齐 hook 并记日志。
        val cl = application.classLoader
        var hooked = 0
        for (clsName in listOf(
            "com.topjohnwu.superuser.Shell",
            "com.topjohnwu.superuser.Shell\$Companion",
            "com.topjohnwu.superuser.internal.MainShell",
            "com.topjohnwu.superuser.internal.ShellImpl",
            "me.weishu.kernelsu.ui.util.KsuCliKt",
            "me.weishu.kernelsu.ui.util.ShellUtilsKt",
            "me.weishu.kernelsu.util.ShellUtilsKt"
        )) {
            val clazz = try { cl.loadClass(clsName) } catch (t: Throwable) {
                VsuStore.log(hostCtx, "管理器报错链路[1] root 路径类未找到 $clsName")
                null
            } ?: continue
            for (m in clazz.declaredMethods) {
                val n = m.name.lowercase()
                val isRootBool = (n == "isroot" || n.contains("rootavailable") ||
                    n == "isrootaccess") &&
                    m.returnType == Boolean::class.javaPrimitiveType
                val isStatus = n == "getstatus" &&
                    m.returnType == Int::class.javaPrimitiveType
                if (!isRootBool && !isStatus) continue
                try {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.setResult(if (isStatus) 1 else true)
                            VsuStore.log(
                                hostCtx,
                                "管理器报错链路[1] root 门控 $clsName#${m.name} -> " +
                                    if (isStatus) "ROOT_SHELL(1)" else "true"
                            )
                        }
                    })
                    hooked++
                    VsuStore.log(hostCtx, "KSU root 门控 hook 已安装 $clsName#${m.name}")
                } catch (t: Throwable) {
                    VsuStore.log(
                        hostCtx,
                        "KSU root 门控 hook 失败 $clsName#${m.name}: ${t.message}"
                    )
                }
            }
        }
        if (hooked == 0) {
            // 类名对不上（混淆）：按 Shell 方法签名组合扫描定位，
            // hook 其无参 boolean（isRoot）与无参 int（getStatus）
            for (clazz in scanShellClasses(hostCtx, application)) {
                for (m in clazz.declaredMethods) {
                    if (m.parameterCount != 0) continue
                    val isBool = m.returnType == Boolean::class.javaPrimitiveType
                    val isInt = m.returnType == Int::class.javaPrimitiveType
                    if (!isBool && !isInt) continue
                    // 只 hook 名字像 root/status 的；全混淆时名字是单字母，
                    // 此时该类已由签名组合确认是 Shell，无参 bool/int 一并给值
                    val n = m.name.lowercase()
                    val nameOk = n.contains("root") || n.contains("status") ||
                        n.length <= 2
                    if (!nameOk) continue
                    try {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                param.setResult(if (isInt) 1 else true)
                                VsuStore.log(
                                    hostCtx,
                                    "管理器报错链路[1] root 门控(扫描) ${clazz.name}#${m.name} -> " +
                                        if (isInt) "ROOT_SHELL(1)" else "true"
                                )
                            }
                        })
                        hooked++
                        VsuStore.log(hostCtx, "KSU root 门控 hook 已安装(扫描) ${clazz.name}#${m.name}")
                    } catch (t: Throwable) {
                        VsuStore.log(hostCtx, "KSU root 门控 hook 失败(扫描) ${clazz.name}#${m.name}: ${t.message}")
                    }
                }
            }
        }
        VsuStore.log(hostCtx, "KSU RootService/libsu hook 已安装 数=$hooked")
    }


    /**
     * 管理器超级用户列表真路径（v0.1.9 调研确认）：不走主进程 PM，
     * 而是 libsu RootService 拉起独立 app_process 运行 KsuService，
     * 经 AIDL IKsuInterface.getPackages/getUserIds 回传。沙盒内该
     * root 进程拉不起来且连接无超时，协程永久挂起=一直刷新。
     * 解法：进程内短路 bindOrTask，直接回调假 Binder，并 hook
     * IKsuInterface.Stub.asInterface 返回假实现，getPackages 返回
     * 沙盒分身清单（ParcelableListSlice），getUserIds 返回 [0]。
     */
    private fun installFakeKsuService(hostCtx: Context, application: Application) {
        val cl = application.classLoader
        // 1) IKsuInterface.Stub.asInterface -> 假实现代理
        var ifaceClass: Class<*>? = null
        for (name in listOf(
            "me.weishu.kernelsu.IKsuInterface",
            "com.rifsxd.ksunext.IKsuInterface"
        )) {
            ifaceClass = try { cl.loadClass(name) } catch (_: Throwable) { null }
            if (ifaceClass != null) break
        }
        if (ifaceClass == null) {
            VsuStore.log(hostCtx, "KSU 假服务：IKsuInterface 按名未找到，dex 扫描定位")
            ifaceClass = scanKsuInterface(hostCtx, application)
        }
        if (ifaceClass == null) {
            VsuStore.log(hostCtx, "KSU 假服务：IKsuInterface 扫描也未找到")
        } else {
            val fakeIface = java.lang.reflect.Proxy.newProxyInstance(
                cl, arrayOf(ifaceClass)
            ) { _, method, args ->
                VsuStore.log(
                    hostCtx,
                    "KSU 假服务调用 ${method.name} 返回类型=${method.returnType.name} " +
                        "args=${args?.joinToString()}"
                )
                when {
                    method.name == "getPackages" ||
                        method.name == "getInstalledPackages" ||
                        (method.parameterCount >= 1 &&
                            method.parameterTypes[0] ==
                                Int::class.javaPrimitiveType &&
                            isSliceOrListReturn(method)) -> {
                        val list = try {
                            buildManagerPackageList(
                                hostCtx, application, application.packageName
                            )
                        } catch (e: Throwable) {
                            VsuStore.log(
                                hostCtx,
                                "管理器报错链路[5] getPackages 构建失败: " +
                                    "${e.javaClass.simpleName}: ${e.message}"
                            )
                            emptyList<Any>()
                        }
                        VsuStore.log(
                            hostCtx,
                            "管理器报错链路[5] 假服务 getPackages 返回=${list.size} " +
                                "类型=${method.returnType.name}"
                        )
                        // 按声明返回类型给值：List 直给，Slice 才包装，
                        // 给错类型会 ClassCast 让列表协程直接死掉
                        if (java.util.List::class.java.isAssignableFrom(method.returnType)) list
                        else makeParcelableListSlice(cl, list)
                    }
                    method.name == "getUserIds" ||
                        (method.parameterCount == 0 &&
                            (method.returnType == IntArray::class.java ||
                                method.returnType == LongArray::class.java)) -> {
                        VsuStore.log(
                            hostCtx,
                            "管理器报错链路[4] 假服务 getUserIds -> [0] " +
                                "返回类型=${method.returnType.name}"
                        )
                        // 按声明类型给值：int[] / List<Integer> / long[]
                        // 给错类型 ClassCast 会杀死列表协程
                        when {
                            method.returnType == IntArray::class.java -> intArrayOf(0)
                            method.returnType == LongArray::class.java -> longArrayOf(0L)
                            java.util.List::class.java
                                .isAssignableFrom(method.returnType) -> listOf(0)
                            else -> intArrayOf(0)
                        }
                    }
                    method.name == "asBinder" ||
                        method.returnType == android.os.IBinder::class.java ->
                        fakeBinder(cl)
                    method.name == "toString" -> "VSuFakeKsuInterface"
                    method.name == "hashCode" -> 0x565355
                    method.name == "equals" -> false
                    else -> defaultReturn(method.returnType)
                }
            }
            fakeIfaceRef = fakeIface
            VsuStore.log(hostCtx, "管理器报错链路[3] 假 IKsuInterface 已构造 iface=${ifaceClass.name}")
            val stubCandidates = mutableListOf<Class<*>>()
            for (stubName in listOf(
                "me.weishu.kernelsu.IKsuInterface\$Stub",
                "com.rifsxd.ksunext.IKsuInterface\$Stub"
            )) {
                try { stubCandidates.add(cl.loadClass(stubName)) } catch (_: Throwable) {}
            }
            if (stubCandidates.isEmpty()) {
                // 混淆：iface 嵌套类里找静态 (IBinder)->iface 的 asInterface
                stubCandidates.addAll(ifaceClass.declaredClasses.toList())
                VsuStore.log(
                    hostCtx,
                    "管理器报错链路[3] Stub 按名未找到，扫嵌套类 ${stubCandidates.map { it.name }}"
                )
            }
            for (stub in stubCandidates) {
                val stubName = stub.name
                for (m in stub.declaredMethods) {
                    val isAsInterface = m.name == "asInterface" ||
                        (java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                            m.parameterCount == 1 &&
                            m.parameterTypes[0] == android.os.IBinder::class.java &&
                            m.returnType == ifaceClass)
                    if (!isAsInterface) continue
                    try {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                param.setResult(fakeIface)
                                VsuStore.log(hostCtx, "管理器报错链路[3] 假服务 asInterface 已短路")
                            }
                        })
                        VsuStore.log(hostCtx, "KSU 假服务 asInterface hook 已安装 $stubName")
                    } catch (t: Throwable) {
                        VsuStore.log(hostCtx, "KSU 假服务 asInterface hook 失败: ${t.message}")
                    }
                }
            }
        }
        // 1b) KsuService 直连路径：部分版本超级用户页直接调
        // KsuService.getPackages()/getUserIds()（companion 静态桥），
        // 不经 bindOrTask，逐个候选类 hook 并记录实际命中
        for (clsName in listOf(
            // v3.3.1 真实位置：me.weishu.kernelsu.ui.KsuService
            "me.weishu.kernelsu.ui.KsuService",
            "me.weishu.kernelsu.ui.KsuService\$Stub",
            "me.weishu.kernelsu.ksu.KsuService",
            "me.weishu.kernelsu.ksu.KsuService\$Companion",
            "me.weishu.kernelsu.KsuService",
            "com.rifsxd.ksunext.ksu.KsuService",
            "com.rifsxd.ksunext.ksu.KsuService\$Companion"
        )) {
            val clazz = try { cl.loadClass(clsName) } catch (_: Throwable) { null }
                ?: continue
            for (m in clazz.declaredMethods) {
                if (m.name != "getPackages" && m.name != "getUserIds") continue
                try {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (m.name == "getUserIds") {
                                VsuStore.log(
                                    hostCtx,
                                    "管理器报错链路[4] KsuService.getUserIds 直连 " +
                                        "返回类型=${m.returnType.name}"
                                )
                                param.setResult(
                                    when {
                                        m.returnType == LongArray::class.java ->
                                            longArrayOf(0L)
                                        java.util.List::class.java
                                            .isAssignableFrom(m.returnType) ->
                                            listOf(0)
                                        else -> intArrayOf(0)
                                    }
                                )
                            } else {
                                val list = buildManagerPackageList(
                                    hostCtx, application, application.packageName
                                )
                                VsuStore.log(
                                    hostCtx,
                                    "管理器报错链路[5] KsuService.getPackages 直连返回=${list.size} " +
                                        "返回类型=${m.returnType.name}"
                                )
                                param.setResult(
                                    if (java.util.List::class.java
                                            .isAssignableFrom(m.returnType)) list
                                    else makeParcelableListSlice(cl, list)
                                )
                            }
                        }
                    })
                    VsuStore.log(hostCtx, "KSU KsuService hook 已安装 $clsName#${m.name}")
                } catch (e: Throwable) {
                    VsuStore.log(hostCtx, "KSU KsuService hook 失败 $clsName#${m.name}: ${e.message}")
                }
            }
        }
        // 2) RootService.bindOrTask -> 直接回调 onServiceConnected，返回 null
        val rootServiceClasses = mutableListOf<Class<*>>()
        for (clsName in listOf(
            "com.topjohnwu.superuser.ipc.RootService",
            "com.topjohnwu.superuser.RootService"
        )) {
            try { rootServiceClasses.add(cl.loadClass(clsName)) } catch (_: Throwable) {}
        }
        if (rootServiceClasses.isEmpty()) {
            VsuStore.log(hostCtx, "管理器报错链路[2] RootService 按名未找到，dex 扫描定位")
            rootServiceClasses.addAll(scanRootServiceClasses(hostCtx, application))
        }
        for (clazz in rootServiceClasses) {
            val clsName = clazz.name
            for (m in clazz.declaredMethods) {
                val pts = m.parameterTypes
                val hasIntent = pts.any { it == android.content.Intent::class.java }
                val hasConn = pts.any {
                    it == android.content.ServiceConnection::class.java
                }
                val isUnbind = m.name == "unbind" || m.name == "stop" ||
                    (java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                        !hasIntent && hasConn && pts.size <= 2)
                if (isUnbind) {
                    // 管理器 getAppList 的 finally 里 RootService.unbind
                    // 假连接：原实现对未注册连接可能抛错，finally 异常
                    // 会把已取到的列表变成 Result.failure。直接短路。
                    try {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                VsuStore.log(
                                    hostCtx,
                                    "KSU RootService.${m.name} 短路（假连接）"
                                )
                                param.setResult(null)
                            }
                        })
                        VsuStore.log(hostCtx, "KSU 假服务 ${m.name} hook 已安装 $clsName")
                    } catch (t: Throwable) {
                        VsuStore.log(hostCtx, "KSU 假服务 ${m.name} hook 失败: ${t.message}")
                    }
                    continue
                }
                val isBind = m.name == "bindOrTask" || m.name == "bind" ||
                    (java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                        hasIntent && hasConn)
                if (!isBind) continue
                try {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            try {
                                val intent = param.args?.firstOrNull {
                                    it is android.content.Intent
                                } as? android.content.Intent
                                val comp = intent?.component
                                // v0.3.0：本 hook 只装在管理器 Root 模式
                                // 进程内，其 RootService 绑定必是
                                // KsuService。旧版 comp 为空/类名不含
                                // KsuService 就放行真绑定，沙盒内 root
                                // 进程拉不起来且无超时，协程永久挂起
                                // = 列表一直刷新/空白。全部短路。
                                VsuStore.log(
                                    hostCtx,
                                    "管理器报错链路[2] RootService.${m.name} 进入 " +
                                        "comp=$comp intent=$intent"
                                )
                                val conn = param.args?.firstOrNull {
                                    it is android.content.ServiceConnection
                                } as? android.content.ServiceConnection
                                VsuStore.log(
                                    hostCtx,
                                    "KSU RootService.${m.name} 拦截 comp=$comp conn=${conn != null}"
                                )
                                if (conn != null) {
                                    val binder = fakeBinder(cl, fakeIfaceRef)
                                    val compName = comp ?: android.content.ComponentName(
                                        application.packageName,
                                        "me.weishu.kernelsu.ui.KsuService"
                                    )
                                    android.os.Handler(
                                        android.os.Looper.getMainLooper()
                                    ).post {
                                        try {
                                            conn.onServiceConnected(compName, binder)
                                            VsuStore.log(
                                                hostCtx,
                                                "管理器报错链路[2] onServiceConnected 已回调"
                                            )
                                        } catch (t: Throwable) {
                                            VsuStore.log(
                                                hostCtx,
                                                "KSU 假服务回调失败: ${t.message}"
                                            )
                                        }
                                    }
                                }
                                // libsu 文档：bindOrTask 返回 null 表示
                                // 绑定立即发生、无需执行 task；管理器
                                // task?.let { shell.execTask(it) } 自然跳过
                                param.setResult(
                                    if (m.returnType ==
                                        Boolean::class.javaPrimitiveType
                                    ) true else null
                                )
                            } catch (t: Throwable) {
                                VsuStore.log(
                                    hostCtx,
                                    "KSU RootService 拦截失败: ${t.message}"
                                )
                            }
                        }
                    })
                    VsuStore.log(hostCtx, "KSU 假服务 bindOrTask hook 已安装 $clsName#${m.name}")
                } catch (t: Throwable) {
                    VsuStore.log(hostCtx, "KSU 假服务 bindOrTask hook 失败: ${t.message}")
                }
            }
        }
    }

    /**
     * 假 IBinder 代理。queryLocalInterface 直接返回假 IKsuInterface：
     * 即使 Stub.asInterface hook 因版本/混淆没装上，asInterface 也会
     * 走 queryLocalInterface 拿到假实现，不生成 Stub.Proxy 去 transact
     * 假 Binder（那条路 Parcel 序列化必然失败/挂起）。
     */
    @Volatile private var fakeIfaceRef: Any? = null

    private fun fakeBinder(
        cl: ClassLoader, iface: Any? = fakeIfaceRef
    ): android.os.IBinder {
        return java.lang.reflect.Proxy.newProxyInstance(
            cl, arrayOf(android.os.IBinder::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "queryLocalInterface" -> iface
                "getInterfaceDescriptor" -> "me.weishu.kernelsu.IKsuInterface"
                "isBinderAlive", "pingBinder" -> true
                "toString" -> "VSuFakeBinder"
                "hashCode" -> 0x565355
                "equals" -> false
                else -> defaultReturn(method.returnType)
            }
        } as android.os.IBinder
    }

    /** rikka ParcelableListSlice(List) 反射构造，失败退回裸 List。 */
    private fun makeParcelableListSlice(cl: ClassLoader, list: List<Any>): Any {
        for (name in listOf(
            "rikka.parcelablelist.ParcelableListSlice",
            "me.weishu.kernelsu.ParcelableListSlice"
        )) {
            try {
                val clazz = cl.loadClass(name)
                val ctor = clazz.declaredConstructors.firstOrNull {
                    it.parameterCount == 1 &&
                        java.util.List::class.java.isAssignableFrom(it.parameterTypes[0])
                } ?: continue
                ctor.isAccessible = true
                return ctor.newInstance(list)
            } catch (_: Throwable) {
            }
        }
        return list
    }

    /** 管理器对 /data/adb/ksud 等文件的存在性检测与 ksud 命令执行重写到虚拟路径。 */
    private fun hookKsuFileAndExec(hostCtx: Context, bin: File, flavor: String = "ksu") {
        try {
            val exists = File::class.java.getDeclaredMethod("exists")
            XposedBridge.hookMethod(exists, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val f = param.thisObject as? File ?: return
                        val path = f.absolutePath
                        if (path.startsWith("/data/adb/")) {
                            // v0.4.9 根因：旧版对 magisk 路径也答 true，
                            // KSU 据此判定与 Magisk 冲突模块全不可用。
                            val own = when (flavor) {
                                "magisk" -> path.contains("magisk")
                                "apatch" -> path.contains("/ap")
                                else -> path.contains("ksud") || path.contains("/ksu")
                            }
                            val other = path.contains("magisk") ||
                                path.contains("/ap") || path.contains("ksud") ||
                                path.contains("/ksu")
                            if (own || path.contains("modules")) {
                                param.setResult(true)
                            } else if (other) {
                                param.setResult(false)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "File.exists hook 失败", t)
        }
        try {
            val start = ProcessBuilder::class.java.getDeclaredMethod("start")
            XposedBridge.hookMethod(start, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val pb = param.thisObject as? ProcessBuilder ?: return
                        val cmd = pb.command().toMutableList()
                        var changed = false
                        for (i in cmd.indices) {
                            // KsuCli 用 nativeLibraryDir/libksud.so 建 root
                            // shell，映射到虚拟 su 才能按 libsu 协议应答
                            if (i == 0 && cmd[i].contains("libksud")) {
                                cmd[i] = File(bin, "su").absolutePath
                                changed = true
                            }
                            if (cmd[i].contains("/data/adb/ksud") || cmd[i] == "ksud") {
                                cmd[i] = File(bin, "ksud").absolutePath
                                changed = true
                            }
                            if (i == 0 && (cmd[i].contains("libmagisk") ||
                                    cmd[i].substringAfterLast('/') == "magisk")
                            ) {
                                cmd[i] = if (flavor == "magisk")
                                    File(bin, "magisk").absolutePath else "/system/bin/false"
                                changed = true
                            }
                            if (i == 0 && cmd[i].substringAfterLast('/') == "apatch") {
                                cmd[i] = if (flavor == "apatch")
                                    File(bin, "apatch").absolutePath else "/system/bin/false"
                                changed = true
                            }
                            // 管理器 shell 常写绝对路径 /system/bin/pm，
                            // 绕过 PATH 里的虚拟脚本，必须映射回沙盒清单
                            val base = cmd[i].substringAfterLast('/')
                            if (i == 0 && base in listOf("pm", "am", "su", "cmd", "dumpsys", "settings") &&
                                cmd[i] != File(bin, base).absolutePath
                            ) {
                                cmd[i] = File(bin, base).absolutePath
                                changed = true
                            }
                        }
                        if (changed) {
                            pb.command(cmd)
                            VsuStore.log(hostCtx, "管理器 shell 命令已映射到虚拟脚本: $cmd")
                        }
                    } catch (_: Throwable) {
                    }
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "ProcessBuilder hook 失败", t)
        }
    }
}
