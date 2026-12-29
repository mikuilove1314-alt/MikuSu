package top.niunaijun.blackboxa.vsu

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackboxa.app.AppManager

/**
 * MikuSu 自有主界面：首页 / 分身 / 模块 / 超级用户 / 设置。
 * 引擎能力复用 BlackBoxCore（克隆、启动、卸载）。
 */
class VsuMainActivity : AppCompatActivity() {

    companion object {
        // v0.1.8 Miuix 风格（参考 compose-miuix-ui/miuix，Apache-2.0；
        // 本应用为 Views 架构，按 HyperOS 设计语言自研实现）：
        // 浅灰底、白卡片大圆角、Miuix 蓝主色
        val BG = Color.parseColor("#F2F3F5")
        val CARD = Color.parseColor("#FFFFFF")
        val CARD2 = Color.parseColor("#F0F1F4")
        val BORDER = Color.parseColor("#E7E9EE")
        val TEXT = Color.parseColor("#191919")
        val SUB = Color.parseColor("#8A8A8E")
        val ACCENT = Color.parseColor("#3482FF")
        val WARN = Color.parseColor("#D97706")
        val DANGER = Color.parseColor("#DC2626")
        const val REQ_XP_IMPORT = 1001
        const val REQ_APK_IMPORT = 1003
        const val REQ_WALLPAPER = 1005
        /** 常见管理器包名：克隆管理器入口优先展示并标注。 */
        val KNOWN_MANAGERS = mapOf(
            "me.weishu.kernelsu" to "KernelSU",
            "com.rifsxd.ksunext" to "KernelSU Next",
            "me.weishu.kernelsu.next" to "KernelSU Next",
            "com.sukisu.ultra" to "SukiSU",
            "com.topjohnwu.magisk" to "Magisk",
            "me.bmax.apatch" to "APatch",
            "org.lsposed.manager" to "LSPosed"
        )
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var wallpaperBox: FrameLayout
    private lateinit var wallpaperImage: ImageView
    private lateinit var wallpaperScrim: View
    private lateinit var pageBox: FrameLayout
    private lateinit var pageStrip: LinearLayout
    private lateinit var desktopBox: FrameLayout
    private lateinit var subPageBox: FrameLayout
    private lateinit var navBox: LiquidGlassNav
    private val pageHolders = mutableListOf<FrameLayout>()
    private val pageStale = BooleanArray(5) { true }
    private var navBlurRunning = false
    private var navBackdropBmp: android.graphics.Bitmap? = null
    private var inDesktop = true
    // 侧边栏展开状态跨桌面重建保持，避免加载刷新时闪回收起
    private var sideBarExpanded = false
    private var sideBarExpandedAt = 0L
    // 侧边栏直达页面（add/clones/modules）：独立页面、无导航栏，返回回桌面
    private var directPage: String? = null
    private var wallpaperBmp: Bitmap? = null
    private var wallpaperStamp = 0L
    private var wallpaperDark = false
    private var currentTab = 0
    private val tabNames = listOf("首页", "分身", "模块", "超级用户", "设置")
    private val tabIcons = listOf("⌂", "▦", "⬢", "#", "⚙")

    data class CloneApp(val name: String, val pkg: String, val icon: Drawable?, val userId: Int = 0) {
        val key: String get() = "$pkg@$userId"
        val displayName: String get() = if (userId == 0) name else "$name·分身${userId + 1}"
    }
    data class HostApp(val name: String, val pkg: String, val icon: Drawable?, val sourceDir: String, val cloned: Boolean)

    private var clones: List<CloneApp> = emptyList()
    private var hostApps: List<HostApp> = emptyList()
    private var xpModules: List<XpModule> = emptyList()
    private var cloneAsManager = false
    private var desktopPageIndex = 0
    private var desktopSlideDir = 0
    // v0.2.8 加载卡片弹窗：进入桌面/分身/添加时列表未就绪先转圈，
    // 加载完成变「加载完成」短暂显示后消失
    private var appsLoaded = false
    private var loadingOverlay: FrameLayout? = null
    private var loadingText: TextView? = null
    private var loadingSpinner: ProgressBar? = null
    // 自动激活测试结果：null=测试中 true=已激活 false=失败
    private var activationOk: Boolean? = null

    fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /**
     * v0.2.4：彻底去阴影。真机反馈卡片背后仍有方块阴影——outlineProvider
     * 在部分 ROM 上会按矩形投射阴影。卡片只保留圆角浅描边：
     * elevation=0、无 outline、无 clip，阴影无从产生。
     */
    private fun View.roundOutline(radiusDp: Int) {
        elevation = 0f
        translationZ = 0f
        stateListAnimator = null
        clipToOutline = false
        outlineProvider = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.navigationBarColor = BG
        applySystemBars(desktop = true)
        io.execute { try { VsuInjector.ensureBinaries(this) } catch (_: Exception) {} }
        // v0.4.8 分身消息通知转发需要通知权限（仅分身消息，无保活通知）
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2001)
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(BG)
            // 导航指示器按压放大要凸出导航条边界，根布局不裁剪子 View
            clipChildren = false
            clipToPadding = false
        }
        // v0.3.5: 自定义壁纸背景层垫在所有页面之下，桌面与带导航栏的
        // 管理界面/直达页共用；无壁纸时就是原来的浅灰底。
        wallpaperBox = FrameLayout(this).apply { setBackgroundColor(BG) }
        wallpaperImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        wallpaperBox.addView(wallpaperImage, FrameLayout.LayoutParams(-1, -1))
        wallpaperScrim = View(this).apply { visibility = View.GONE }
        wallpaperBox.addView(wallpaperScrim, FrameLayout.LayoutParams(-1, -1))
        root.addView(wallpaperBox, FrameLayout.LayoutParams(-1, -1))
        pageBox = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            // 条带平移时邻页在自身 bounds 之外，禁止裁剪子页
            clipChildren = false
            clipToPadding = false
        }
        root.addView(pageBox, FrameLayout.LayoutParams(-1, -1))
        // 五页横向条带并排（ViewPager 式）：拖动/弹簧时整条平移，
        // 新旧页并排滑动，永不叠加残影。页面内容按需重建（stale 标记）。
        pageStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            // 关键修复：strip 宽度只有一屏时，clipChildren 会把
            // x>=一屏宽的 holder（除首页外所有页）全部裁掉导致空白页
            clipChildren = false
            clipToPadding = false
        }
        val pageW = resources.displayMetrics.widthPixels
        repeat(tabNames.size) {
            val holder = FrameLayout(this).apply {
                setBackgroundColor(Color.TRANSPARENT)
            }
            pageHolders.add(holder)
            pageStrip.addView(holder, LinearLayout.LayoutParams(pageW, -1))
        }
        pageBox.addView(pageStrip, FrameLayout.LayoutParams(pageW * tabNames.size, -1))
        desktopBox = FrameLayout(this)
        pageBox.addView(desktopBox, FrameLayout.LayoutParams(-1, -1))
        subPageBox = FrameLayout(this).apply { visibility = View.GONE }
        pageBox.addView(subPageBox, FrameLayout.LayoutParams(-1, -1))
        pageBox.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = r - l
            if (w > 0) {
                pageHolders.forEach {
                    if (it.layoutParams.width != w) {
                        it.layoutParams = LinearLayout.LayoutParams(w, -1)
                    }
                }
                if (pageStrip.layoutParams.width != w * tabNames.size) {
                    pageStrip.layoutParams =
                        FrameLayout.LayoutParams(w * tabNames.size, -1)
                }
                pageStrip.translationX = -navBox.position * w
            }
        }
        // 液态玻璃导航：移植 Kyant0/AndroidLiquidGlass LiquidBottomTabs
        // （Apache-2.0，见 LiquidGlassNav.kt 出处注释）
        navBox = LiquidGlassNav(
            this, tabNames, tabIcons,
            onPosition = { pos -> onNavPosition(pos) },
            onTargetPage = { idx -> ensurePage(idx) },
            onSettled = { idx ->
                currentTab = idx
                ensurePage(idx)
            }
        ).apply { visibility = View.GONE }
        root.addView(navBox, FrameLayout.LayoutParams(-1, dp(64)).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(18); rightMargin = dp(18); bottomMargin = dp(18)
        })
        startNavBackdropLoop()
        // 加载卡片弹窗覆盖层（最上层）
        loadingOverlay = buildLoadingOverlay()
        root.addView(loadingOverlay, FrameLayout.LayoutParams(-1, -1))
        updateWallpaperBackdrop()
        // 冷启动第一帧就是桌面
        showDesktop()
        setContentView(root)
        showLoadingCard()
        refreshAll {
            if (inDesktop) showDesktop()
            handleNotifyIntent(intent)
            // 每次打开应用加载时自动激活测试（替代手动虚拟终端按钮）
            autoActivationTest { finishLoadingCard() }
        }
    }

    /**
     * 自动激活测试：加载完成后跑虚拟 su -c id，uid=0 判定已激活。
     * 成功显示已激活；失败显示激活失败并提示重启应用重新激活。
     */
    private fun autoActivationTest(done: () -> Unit) {
        io.execute {
            var ok = false
            var out = ""
            try {
                val bin = VsuInjector.ensureBinaries(this)
                val policyFile = File(VsuStore.dir(this), "su_policy.txt")
                val existing = if (policyFile.exists()) policyFile.readText() else ""
                if (!existing.contains("vsu.terminal=allow")) {
                    policyFile.appendText("vsu.terminal=allow\n")
                }
                val pb = ProcessBuilder(
                    File(bin, "su").absolutePath, "-c", "id; whoami"
                ).redirectErrorStream(true)
                pb.environment()["PATH"] = "${bin.absolutePath}:/system/bin:/system/xbin"
                pb.environment()["VSU_PKG"] = "vsu.terminal"
                pb.environment()["VSU_BIN"] = bin.absolutePath
                pb.environment()["VSU_SU_POLICY"] = policyFile.absolutePath
                pb.environment()["VSU_SU_REQ"] = VsuStore.suReqDir(this).absolutePath
                pb.environment()["VSU_ROOT_HOME"] = VsuStore.rootHome(this).absolutePath
                pb.environment()["VSU_ACTIVATION"] = VsuStore.activationMode(this)
                val proc = pb.start()
                out = proc.inputStream.bufferedReader().readText()
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
                ok = out.contains("uid=0")
            } catch (e: Exception) {
                out = "执行失败: ${e.message}"
            }
            activationOk = ok
            VsuStore.log(
                this,
                "自动激活测试 ${if (ok) "已激活" else "激活失败"}: ${out.take(200)}"
            )
            ui.post {
                pageStale.fill(true)
                if (inDesktop) showDesktop()
                done()
                if (!ok) {
                    vsuSheet(
                        "激活失败",
                        "虚拟 Root 自动激活测试未通过。请重启应用重新激活；" +
                            "若多次失败，把日志页的 管理器报错链路日志回传排查。",
                        buttons = listOf(Triple("知道了", true) {})
                    )
                }
            }
        }
    }

    /** 导航位置（连续页码）变化：整条页面跟随平移，邻页预建。 */
    private fun onNavPosition(pos: Float) {
        if (inDesktop || pageBox.width <= 0) return
        pageStrip.translationX = -pos * pageBox.width
        val lo = kotlin.math.floor(pos).toInt().coerceIn(0, tabNames.size - 1)
        val hi = kotlin.math.ceil(pos).toInt().coerceIn(0, tabNames.size - 1)
        ensurePage(lo)
        if (hi != lo) ensurePage(hi)
        refreshNavBackdrop()
    }

    /** 页面内容过期才重建；重建只替换该页 holder 内容，不叠加。 */
    private fun ensurePage(i: Int) {
        if (!pageStale[i]) return
        pageStale[i] = false
        val page = when (i) {
            0 -> homePage()
            1 -> clonesPage()
            2 -> modulesPage()
            3 -> superuserPage()
            else -> settingsPage()
        }
        page.alpha = 1f
        page.translationX = 0f; page.translationY = 0f
        page.scaleX = 1f; page.scaleY = 1f
        val holder = pageHolders[i]
        holder.removeAllViews()
        holder.addView(page, FrameLayout.LayoutParams(-1, -1))
    }

    /**
     * 子页面覆盖层。direct=true 为 侧边栏直达页面（添加/分身/模块）：
     * 不显示导航栏，返回键/返回按钮回桌面；否则为管理界面子页
     * 导航栏保留。
     */
    private fun showSubPage(view: View, direct: Boolean = false) {
        inDesktop = false
        updateWallpaperBackdrop()
        applySystemBars(desktop = false)
        desktopBox.visibility = View.GONE
        pageStrip.visibility = View.GONE
        subPageBox.removeAllViews()
        subPageBox.addView(view, FrameLayout.LayoutParams(-1, -1))
        subPageBox.visibility = View.VISIBLE
        navBox.visibility = if (direct) View.GONE else View.VISIBLE
        if (!direct) navBox.post { refreshNavBackdrop() }
    }

    /** 侧边栏直达分身/模块页：独立页面，不进带导航栏的管理界面。 */
    private fun showDirect(kind: String) {
        if (!appsLoaded) {
            showLoadingCard()
            refreshAll {
                showDirect(kind)
                finishLoadingCard()
            }
            return
        }
        directPage = kind
        val page = when (kind) {
            "modules" -> modulesPage(direct = true)
            else -> clonesPage(direct = true)
        }
        showSubPage(page, direct = true)
    }

    /** 刷新后回到当前上下文：桌面回桌面、直达页回直达页、否则管理页签。 */
    private fun refreshToTab(i: Int) {
        when {
            inDesktop -> showDesktop()
            directPage != null -> showDirect(if (i == 2) "modules" else "clones")
            else -> showTab(i)
        }
    }

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    /**
     * 状态栏沉浸（v0.2.7）：桌面时壁纸延伸到状态栏下方、状态栏透明，
     * 图标明暗按壁纸亮度适配，不再顶部白条；管理/直达页面恢复
     * 浅灰状态栏 + 深色图标。
     */
    /**
     * v0.3.5: 把自定义壁纸同步到根背景层（桌面+管理界面共用）。
     * 管理界面加一层浅色蒙版保证卡片/文字可读，桌面不加（桌面页
     * 自带壁纸图层与明暗文字适配）。
     */
    private fun updateWallpaperBackdrop() {
        if (!::wallpaperBox.isInitialized) return
        val bmp = if (VsuStore.hasWallpaper(this)) loadWallpaperBitmap() else null
        if (bmp != null) {
            wallpaperImage.setImageBitmap(bmp)
            wallpaperImage.visibility = View.VISIBLE
            wallpaperScrim.setBackgroundColor(
                if (wallpaperDark) Color.argb(96, 10, 12, 20)
                else Color.argb(72, 242, 243, 245)
            )
            wallpaperScrim.visibility = if (inDesktop) View.GONE else View.VISIBLE
        } else {
            wallpaperImage.setImageBitmap(null)
            wallpaperImage.visibility = View.GONE
            wallpaperScrim.visibility = View.GONE
        }
    }

    @Suppress("DEPRECATION")
    private fun applySystemBars(desktop: Boolean) {
        // 管理界面有自定义壁纸时同样沉浸：壁纸延伸到状态栏下方
        val immersive = desktop || VsuStore.hasWallpaper(this)
        if (immersive) {
            if (VsuStore.hasWallpaper(this)) loadWallpaperBitmap()
            window.statusBarColor = Color.TRANSPARENT
            var flags = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            if (!wallpaperDark) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            window.decorView.systemUiVisibility = flags
        } else {
            window.statusBarColor = BG
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    /**
     * 真实毛玻璃 backdrop：截取导航条下方页面内容（0.5 倍）交给
     * LiquidGlassNav 做 vibrancy+blur+lens 折射（上游算法）。
     */
    private fun refreshNavBackdrop() {
        if (!::navBox.isInitialized || navBox.visibility != View.VISIBLE) return
        if (navBox.width <= 0 || pageBox.width <= 0) return
        try {
            val scale = 0.5f
            val bw = (navBox.width * scale).toInt().coerceAtLeast(1)
            val bh = (navBox.height * scale).toInt().coerceAtLeast(1)
            var bmp = navBackdropBmp
            if (bmp == null || bmp.width != bw || bmp.height != bh) {
                bmp?.recycle()
                bmp = android.graphics.Bitmap.createBitmap(
                    bw, bh, android.graphics.Bitmap.Config.ARGB_8888
                )
                navBackdropBmp = bmp
            }
            val canvas = android.graphics.Canvas(bmp)
            canvas.drawColor(BG)
            // 只光栅化导航条区域，避免整页绘制开销
            canvas.clipRect(0, 0, bw, bh)
            canvas.scale(scale, scale)
            canvas.translate(-navBox.left.toFloat(), -navBox.top.toFloat())
            if (::wallpaperBox.isInitialized) wallpaperBox.draw(canvas)
            pageBox.draw(canvas)
            navBox.setBackdrop(bmp)
        } catch (_: Exception) {
        }
    }

    /**
     * 实时 backdrop：每帧（vsync）采样导航条下方内容，滚动/滑页时
     * 模糊与当前屏幕一致，不再 700ms 轮询残留旧文字。
     * 导航不可见时跳过采样，仅保留帧回调。
     */
    private fun startNavBackdropLoop() {
        if (navBlurRunning) return
        navBlurRunning = true
        val choreographer = android.view.Choreographer.getInstance()
        choreographer.postFrameCallback(object :
            android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNs: Long) {
                if (::navBox.isInitialized &&
                    navBox.visibility == View.VISIBLE
                ) {
                    refreshNavBackdrop()
                }
                choreographer.postFrameCallback(this)
            }
        })
    }

    /** 手机桌面首屏：分身图标网格 + 设置 + 添加，点设置进管理界面。 */
    private fun showDesktop() {
        cloneAsManager = false
        directPage = null
        inDesktop = true
        updateWallpaperBackdrop()
        applySystemBars(desktop = true)
        navBox.visibility = View.GONE
        pageStrip.visibility = View.GONE
        subPageBox.visibility = View.GONE
        subPageBox.removeAllViews()
        desktopBox.removeAllViews()
        val pageView = desktopPage()
        desktopBox.addView(pageView, FrameLayout.LayoutParams(-1, -1))
        desktopBox.visibility = View.VISIBLE
        if (desktopSlideDir != 0) {
            val dir = desktopSlideDir; desktopSlideDir = 0
            pageView.translationX = dir * resources.displayMetrics.widthPixels * 0.35f
            pageView.alpha = 0.4f
            pageView.animate().translationX(0f).alpha(1f).setDuration(240)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    /**
     * 手机桌面（v0.2.6 仿系统桌面布局）：壁纸渐变 + 时钟小部件 +
     * 4 列图标网格（长按拖动排列、长按不拖出菜单）+ 页指示 +
     * 侧边栏（设置/添加/分身/模块）。图标顺序拖动后持久化。
     */
    private fun desktopPage(): View {
        val customWallpaper = VsuStore.hasWallpaper(this)
        val bmp = if (customWallpaper) loadWallpaperBitmap() else null
        // 壁纸明暗决定桌面文字/状态栏图标颜色
        val dark = bmp != null && wallpaperDark
        val fg = if (dark) Color.WHITE else TEXT
        val fgSub = if (dark) Color.argb(220, 255, 255, 255) else SUB
        // v0.4.6：侧边栏把手可拖到任意一边（左/右/上/下）任意位置，持久化
        val (sideEdge, sideFrac) = VsuStore.sideHandlePos(this)
        val sideHorizontal = sideEdge == "top" || sideEdge == "bottom"
        val root = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            if (bmp == null) {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(
                        Color.parseColor("#DCE9FF"),
                        Color.parseColor("#F2F3F5"),
                        Color.parseColor("#FDE3EE")
                    )
                )
            }
            // 长按桌面空白处换壁纸（系统桌面习惯）
            isLongClickable = true
            setOnLongClickListener { wallpaperMenu(); true }
        }
        if (bmp != null) {
            root.addView(ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }, FrameLayout.LayoutParams(-1, -1))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            // 壁纸延伸到状态栏下方，内容避开状态栏高度
            setPadding(
                if (sideEdge == "left") dp(54) else dp(18),
                statusBarHeight() + dp(18),
                if (sideEdge == "right") dp(54) else dp(18), dp(8)
            )
        }
        // 时钟小部件（系统桌面风格：大时间 + 日期星期 + 状态行）
        val now = java.util.Calendar.getInstance()
        val week = arrayOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")
        col.addView(TextView(this).apply {
            text = String.format(
                "%02d:%02d",
                now.get(java.util.Calendar.HOUR_OF_DAY),
                now.get(java.util.Calendar.MINUTE)
            )
            textSize = 56f; setTextColor(fg); typeface = Typeface.DEFAULT_BOLD
            letterSpacing = -0.02f
            if (dark) setShadowLayer(6f, 0f, 2f, Color.argb(120, 0, 0, 0))
        })
        col.addView(TextView(this).apply {
            text = "${now.get(java.util.Calendar.MONTH) + 1}月" +
                "${now.get(java.util.Calendar.DAY_OF_MONTH)}日 " +
                week[now.get(java.util.Calendar.DAY_OF_WEEK) - 1]
            textSize = 13f; setTextColor(fgSub); setPadding(dp(2), 0, 0, dp(14))
            if (dark) setShadowLayer(4f, 0f, 1f, Color.argb(120, 0, 0, 0))
        })
        // 图标网格：槽位布局，长按拖动到任意格位（含空格）持久化
        val slots = VsuStore.desktopSlots(this).toMutableMap()
        for (clone in clones) {
            if (slots[clone.key] == null && clone.userId == 0) {
                slots.remove(clone.pkg)?.let { slots[clone.key] = it }
            }
        }
        val used = slots.values.toMutableSet()
        var nextFree = 0
        for (clone in clones) {
            val cur = slots[clone.key]
            if (cur == null || cur < 0 || clones.count { slots[it.key] == cur } > 1) {
                while (nextFree in used) nextFree++
                slots[clone.key] = nextFree
                used.add(nextFree)
            }
        }
        val pageSize = 20
        // v0.4.6 多页面：一页 20 个放满自动多一页，左滑进右边新页；
        // 页数随分身/槽位增长，圆点同步（至少 2 页可滑）
        val maxSlot = slots.values.maxOrNull() ?: -1
        val lastPage = if (maxSlot < 0) 0 else maxSlot / pageSize
        val lastPageFull = clones.count { (slots[it.key] ?: 0) / pageSize == lastPage } >= pageSize
        val pageCount = maxOf(2, lastPage + 1 + if (lastPageFull) 1 else 0)
        if (desktopPageIndex >= pageCount) desktopPageIndex = pageCount - 1
        val page = desktopPageIndex
        val grid = DesktopGridView(this, cols = 4, rows = 5) { newSlots ->
            val merged = slots.toMutableMap()
            for ((k, v) in newSlots) merged[k] = page * pageSize + v
            VsuStore.setDesktopSlots(this, merged)
            toast("桌面顺序已保存")
        }
        // v0.4.7 分页优化：只换网格图标+圆点，不整页重建（不重解壁纸/时钟/边栏），
        // 图标视图按 key 缓存复用，跟手滑出后平滑滑入，不硬切不卡
        val iconCache = mutableMapOf<String, View>()
        fun itemsFor(pg: Int) = clones.filter { (slots[it.key] ?: 0) / pageSize == pg }.map { clone ->
            DesktopGridView.Item(
                key = clone.key,
                slot = (slots[clone.key] ?: 0) % pageSize,
                view = iconCache.getOrPut(clone.key) {
                    desktopIcon(
                        clone.displayName, clone.icon, null,
                        manager = VsuStore.isManager(this, clone.pkg),
                        labelColor = fg,
                        onClick = {}, onLong = null
                    )
                },
                onClick = { launchClone(clone) },
                onMenu = { cloneMenu(clone) }
            )
        }
        var dotsRef: LinearLayout? = null
        fun refreshDots() {
            val d = dotsRef ?: return
            for (i in 0 until d.childCount) {
                (d.getChildAt(i) as? TextView)?.text =
                    if (i == desktopPageIndex) "●" else "○"
            }
        }
        fun switchPage(target: Int) {
            if (target == desktopPageIndex || target !in 0 until pageCount) {
                grid.animate().translationX(0f).setDuration(200)
                    .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
                return
            }
            val dir = if (target > desktopPageIndex) 1 else -1
            desktopPageIndex = target
            refreshDots()
            val w = if (grid.width > 0) grid.width.toFloat()
                else resources.displayMetrics.widthPixels.toFloat()
            grid.animate().cancel()
            // 从当前跟手位置继续滑出，再换图标从另一侧滑入
            grid.animate().translationX(-dir * w * 0.55f).alpha(0.25f)
                .setDuration(150)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    runCatching { grid.setItems(itemsFor(target)) }
                    grid.translationX = dir * w * 0.55f
                    grid.animate().translationX(0f).alpha(1f).setDuration(260)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }.start()
        }
        grid.onSwipePage = { dir -> switchPage(desktopPageIndex + dir) }
        grid.setItems(itemsFor(page))
        // 网格占满中间区域，页指示固定在底部不漂移
        col.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        if (clones.isEmpty() || !customWallpaper) {
            // 底部提示：原来那种灰色小字，不要蓝色条（太碍眼）
            col.addView(TextView(this).apply {
                text = "点击边栏进入设置 / 添加应用 · 拖动边栏可换位置"
                textSize = 12f; setTextColor(fgSub)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(6), dp(16), dp(10))
            })
            if (clones.isNotEmpty()) {
                col.addView(TextView(this).apply {
                    text = "长按图标拖动排列 · 长按不拖打开菜单 · 长按空白处换壁纸"
                    textSize = 11f; setTextColor(fgSub); gravity = Gravity.CENTER
                    setPadding(0, 0, 0, dp(6))
                })
            }
        }
        // 侧边液态玻璃小横条（v0.2.8）：屏幕右缘竖着的把手，
        // 点按或向左滑展开设置/添加/分身/模块，点空白收起。
        // 不占底部空间、不遮挡桌面图标。
        // v0.4.8：7 个入口（设置/添加/分身/模块+一键冻结/杀进程/重启），
        // 网格排布避免面板超出屏幕：竖边 2 列、横边 4 列
        val sidePanel = GridLayout(this).apply {
            columnCount = if (sideHorizontal) 4 else 2
            alignmentMode = GridLayout.ALIGN_BOUNDS
            // 白色液态玻璃：半透明白渐变 + 灰色描边包裹 + 大圆角（不用蓝色）
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.argb(110, 255, 255, 255),
                    Color.argb(80, 245, 245, 245),
                    Color.argb(120, 255, 255, 255)
                )
            ).apply {
                cornerRadius = dp(30).toFloat()
                setStroke(dp(1), Color.argb(190, 128, 128, 128))
            }
            elevation = dp(14).toFloat()
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                outlineAmbientShadowColor = Color.rgb(120, 120, 120)
                outlineSpotShadowColor = Color.rgb(120, 120, 120)
            }
            setPadding(dp(10), dp(14), dp(10), dp(14))
            visibility = if (sideBarExpanded) View.VISIBLE else View.GONE
            alpha = if (sideBarExpanded) 1f else 0f
        }
        // 四图标统一尺寸（54dp 瓷砖 + 同字号字形 + 固定高标签），
        // 不再齿轮巨大、文字被遮挡一半
        fun sideIcon(name: String, glyph: String, onClick: () -> Unit): View {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener { sideBarExpanded = false; onClick() }
                layoutParams = GridLayout.LayoutParams().apply { width = dp(68); height = dp(80) }
            }
            val tile = FrameLayout(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        Color.argb(110, 255, 255, 255),
                        Color.argb(70, 245, 245, 245)
                    )
                ).apply {
                    cornerRadius = dp(17).toFloat()
                    setStroke(dp(1), Color.argb(170, 140, 140, 140))
                }
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
            }
            if (glyph == "GEAR") {
                // 齿轮内缩绘制，与其他字形同视觉尺寸
                tile.addView(GearView(this, Color.rgb(60, 60, 60)), FrameLayout.LayoutParams(
                    dp(34), dp(34), Gravity.CENTER))
            } else {
                tile.addView(TextView(this).apply {
                    text = glyph; textSize = 27f; gravity = Gravity.CENTER
                    includeFontPadding = false
                    setTextColor(Color.rgb(60, 60, 60))
                }, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            }
            box.addView(tile)
            box.addView(TextView(this).apply {
                text = name; textSize = 12f; setTextColor(TEXT)
                gravity = Gravity.CENTER; maxLines = 1
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(-1, dp(20)).apply {
                    topMargin = dp(4)
                }
            })
            return box
        }
        sidePanel.addView(sideIcon("设置", "GEAR") { showTab(4) })
        sidePanel.addView(sideIcon("添加", "＋") { showAddPage(false, direct = true) })
        sidePanel.addView(sideIcon("分身", "▦") { showDirect("clones") })
        sidePanel.addView(sideIcon("模块", "⬢") { showDirect("modules") })
        sidePanel.addView(sideIcon("一键冻结", "❄") { freezeAllClones() })
        sidePanel.addView(sideIcon("杀进程", "⏹") { killAllClones() })
        sidePanel.addView(sideIcon("一键重启", "↻") { restartRunningClones() })
        // 侧边小横条把手：细一点、短一点，透明液态玻璃 + 灰色描边包裹
        val sideHandle = TextView(this).apply {
            text = when (sideEdge) {
                "left" -> "›"; "top" -> "⌄"; "bottom" -> "⌃"; else -> "‹"
            }
            textSize = 18f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(Color.argb(210, 90, 90, 90))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.argb(70, 255, 255, 255),
                    Color.argb(110, 255, 255, 255),
                    Color.argb(70, 245, 245, 245)
                )
            ).apply {
                cornerRadius = dp(11).toFloat()
                setStroke(dp(1), Color.argb(190, 128, 128, 128))
            }
            elevation = dp(4).toFloat()
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                outlineAmbientShadowColor = Color.rgb(120, 120, 120)
                outlineSpotShadowColor = Color.rgb(120, 120, 120)
            }
            isClickable = true
            contentDescription = "展开侧边栏，拖动可换位置"
        }
        if (sideBarExpanded) sideHandle.visibility = View.GONE
        var sideExpanded = sideBarExpanded
        var sideAnimGen = 0
        fun setSideExpanded(expand: Boolean) {
            if (sideExpanded == expand) return
            sideExpanded = expand
            sideBarExpanded = expand
            if (expand) sideBarExpandedAt = System.currentTimeMillis()
            val gen = ++sideAnimGen
            sidePanel.animate().cancel()
            sideHandle.animate().cancel()
            val offX = when (sideEdge) { "left" -> -dp(110).toFloat(); "right" -> dp(110).toFloat(); else -> 0f }
            val offY = when (sideEdge) { "top" -> -dp(110).toFloat(); "bottom" -> dp(110).toFloat(); else -> 0f }
            if (expand) {
                sidePanel.visibility = View.VISIBLE
                sidePanel.translationX = offX; sidePanel.translationY = offY
                sidePanel.alpha = 0f
                sidePanel.animate().translationX(0f).translationY(0f).alpha(1f)
                    .setDuration(380)
                    .setInterpolator(
                        android.view.animation.OvershootInterpolator(0.9f)
                    ).start()
                for (i in 0 until sidePanel.childCount) {
                    val child = sidePanel.getChildAt(i)
                    child.alpha = 0f
                    child.translationX = offX * 0.25f; child.translationY = offY * 0.25f
                    child.animate().alpha(1f).translationX(0f).translationY(0f)
                        .setStartDelay(40L + i * 45L)
                        .setDuration(300)
                        .setInterpolator(
                            android.view.animation.DecelerateInterpolator()
                        ).start()
                }
                sideHandle.animate().alpha(0f).setDuration(160)
                    .withEndAction { if (gen == sideAnimGen && sideExpanded) sideHandle.visibility = View.GONE }
                    .start()
            } else {
                sidePanel.animate().translationX(offX).translationY(offY).alpha(0f)
                    .setDuration(280)
                    .setInterpolator(
                        android.view.animation.AccelerateInterpolator()
                    )
                    .withEndAction { if (gen == sideAnimGen && !sideExpanded) sidePanel.visibility = View.GONE }
                    .start()
                sideHandle.visibility = View.VISIBLE
                sideHandle.alpha = 0f
                sideHandle.animate().alpha(1f)
                    .setStartDelay(80).setDuration(260).start()
            }
        }
        // 点按展开；拖动把手到任意位置松手吸附最近一边并持久化
        var handleDownX = 0f; var handleDownY = 0f
        var handleDragging = false
        sideHandle.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    handleDownX = ev.rawX; handleDownY = ev.rawY
                    handleDragging = false
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - handleDownX; val dy = ev.rawY - handleDownY
                    if (!handleDragging && kotlin.math.hypot(dx, dy) > dp(14)) {
                        handleDragging = true
                        runCatching { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }
                    }
                    if (handleDragging) { v.translationX = dx; v.translationY = dy }
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (!handleDragging) {
                        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) setSideExpanded(true)
                    } else {
                        val dm = resources.displayMetrics
                        val cx = ev.rawX; val cy = ev.rawY
                        val dists = listOf(
                            "left" to cx, "right" to (dm.widthPixels - cx),
                            "top" to cy, "bottom" to (dm.heightPixels - cy)
                        )
                        val edge = dists.minByOrNull { it.second }!!.first
                        val frac = if (edge == "left" || edge == "right")
                            cy / dm.heightPixels else cx / dm.widthPixels
                        runCatching {
                            VsuStore.setSideHandlePos(this, edge, frac)
                            VsuStore.log(this, "侧边栏把手移到 $edge frac=$frac")
                        }
                        toast("边栏已移到${when (edge) { "left" -> "左边"; "right" -> "右边"; "top" -> "上边"; else -> "下边" }}")
                        // v0.4.7：触摸派发中直接重建桌面会移除正被触摸的把手导致闪退，
                        // 改 post 到下一帧再重建，并捕获异常只写日志
                        v.translationX = 0f; v.translationY = 0f
                        v.post {
                            runCatching { showDesktop() }
                                .onFailure { VsuStore.log(this, "侧边栏重建失败 ${it.message}") }
                        }
                    }
                    handleDragging = false
                    true
                }
                else -> false
            }
        }
        sidePanel.isClickable = true
        sidePanel.setOnClickListener {
            // 展开同一次点按的抬手事件可能落到面板上，忽略避免闪回收起；
            // 展开保持稳定，之后手动点面板空白才收起
            if (System.currentTimeMillis() - sideBarExpandedAt > 800) {
                setSideExpanded(false)
            }
        }
        // 点击桌面空白明确收起侧边栏（点图标不误收：网格只在无图标槽位回调）
        grid.onBlankTap = {
            if (sideExpanded &&
                System.currentTimeMillis() - sideBarExpandedAt > 800
            ) setSideExpanded(false)
        }
        root.isClickable = true
        root.setOnClickListener {
            if (sideExpanded &&
                System.currentTimeMillis() - sideBarExpandedAt > 800
            ) setSideExpanded(false)
        }
        // 页指示圆点：固定最底部居中，可点按切换分页（v0.4.5）
        val dots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        }
        for (i in 0 until pageCount) {
            dots.addView(TextView(this).apply {
                text = if (i == page) "●" else "○"
                textSize = 10f; setTextColor(fgSub); gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                isClickable = true
                contentDescription = "桌面第${i + 1}页"
                setOnClickListener { switchPage(i) }
            })
        }
        dotsRef = dots
        col.addView(dots)
        root.addView(col, FrameLayout.LayoutParams(-1, -1))
        // 侧边把手与展开面板覆盖在桌面之上、右缘偏上
        // （bottomMargin 使 CENTER_VERTICAL 整体上移约 72dp，
        // 不再太靠近屏幕中间；把手与面板同偏移保持中心对齐）
        val dm = resources.displayMetrics
        val panelLong = if (sideHorizontal) dp(292) else dp(352); val panelShort = dp(92)
        root.addView(sidePanel, FrameLayout.LayoutParams(-2, -2).apply {
            when (sideEdge) {
                "left" -> { gravity = Gravity.START or Gravity.TOP; leftMargin = dp(10)
                    topMargin = (sideFrac * dm.heightPixels - panelLong / 2).toInt()
                        .coerceIn(dp(40), (dm.heightPixels - panelLong - dp(20)).coerceAtLeast(dp(40))) }
                "top" -> { gravity = Gravity.TOP or Gravity.START; topMargin = statusBarHeight() + dp(8)
                    leftMargin = (sideFrac * dm.widthPixels - panelLong / 2).toInt()
                        .coerceIn(dp(8), (dm.widthPixels - panelLong - dp(8)).coerceAtLeast(dp(8))) }
                "bottom" -> { gravity = Gravity.BOTTOM or Gravity.START; bottomMargin = dp(28)
                    leftMargin = (sideFrac * dm.widthPixels - panelLong / 2).toInt()
                        .coerceIn(dp(8), (dm.widthPixels - panelLong - dp(8)).coerceAtLeast(dp(8))) }
                else -> { gravity = Gravity.END or Gravity.TOP; rightMargin = dp(10)
                    topMargin = (sideFrac * dm.heightPixels - panelLong / 2).toInt()
                        .coerceIn(dp(40), (dm.heightPixels - panelLong - dp(20)).coerceAtLeast(dp(40))) }
            }
        })
        root.addView(sideHandle, FrameLayout.LayoutParams(
            if (sideHorizontal) dp(96) else dp(22),
            if (sideHorizontal) dp(22) else dp(96)
        ).apply {
            when (sideEdge) {
                "left" -> { gravity = Gravity.START or Gravity.TOP; leftMargin = dp(4)
                    topMargin = (sideFrac * dm.heightPixels - dp(48)).toInt().coerceAtLeast(dp(40)) }
                "top" -> { gravity = Gravity.TOP or Gravity.START; topMargin = statusBarHeight() + dp(4)
                    leftMargin = (sideFrac * dm.widthPixels - dp(48)).toInt().coerceAtLeast(dp(8)) }
                "bottom" -> { gravity = Gravity.BOTTOM or Gravity.START; bottomMargin = dp(10)
                    leftMargin = (sideFrac * dm.widthPixels - dp(48)).toInt().coerceAtLeast(dp(8)) }
                else -> { gravity = Gravity.END or Gravity.TOP; rightMargin = dp(4)
                    topMargin = (sideFrac * dm.heightPixels - dp(48)).toInt().coerceAtLeast(dp(40)) }
            }
        })
        // 触摸热区加大到约 54x208dp（桌面右侧已预留边距，不挡右列图标）
        root.post {
            val r = android.graphics.Rect()
            sideHandle.getHitRect(r)
            r.left -= dp(28); r.right += dp(28); r.top -= dp(28); r.bottom += dp(28)
            root.touchDelegate = android.view.TouchDelegate(r, sideHandle)
        }
        return root
    }

    /** 读取自定义壁纸并按亮度判定明暗（缓存按文件时间戳失效）。 */
    private fun loadWallpaperBitmap(): Bitmap? {
        val f = VsuStore.wallpaperFile(this)
        if (!f.exists()) { wallpaperBmp = null; return null }
        if (wallpaperBmp != null && wallpaperStamp == f.lastModified()) {
            return wallpaperBmp
        }
        val bmp = try { BitmapFactory.decodeFile(f.absolutePath) }
            catch (_: Exception) { null } ?: return null
        wallpaperBmp = bmp
        wallpaperStamp = f.lastModified()
        // 采样平均亮度决定文字/状态栏图标明暗
        var sum = 0L; var n = 0
        val stepX = (bmp.width / 16).coerceAtLeast(1)
        val stepY = (bmp.height / 16).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                sum += (Color.red(c) * 299 + Color.green(c) * 587 +
                    Color.blue(c) * 114) / 1000
                n++; x += stepX
            }
            y += stepY
        }
        wallpaperDark = n > 0 && sum / n < 128
        return bmp
    }

    private fun wallpaperMenu() {
        val buttons = mutableListOf<Triple<String, Boolean, () -> Unit>>()
        buttons.add(Triple("选择壁纸", true) { pickWallpaper() })
        if (VsuStore.hasWallpaper(this)) {
            buttons.add(Triple("恢复默认壁纸", false) {
                VsuStore.clearWallpaper(this)
                wallpaperBmp = null; wallpaperDark = false
                toast("已恢复默认壁纸")
                showDesktop()
            })
        }
        buttons.add(Triple("取消", false) {})
        vsuSheet("桌面壁纸", "选择图片作为桌面壁纸；设置后拖动提示文字自动隐藏（拖动功能保留）。",
            buttons = buttons)
    }

    private fun pickWallpaper() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        startActivityForResult(intent, REQ_WALLPAPER)
    }

    /** 导入壁纸：中心裁剪到屏幕比例、缩放后存入沙盒，持久化。 */
    private fun importWallpaper(uri: Uri) {
        toast("正在设置壁纸…")
        io.execute {
            var ok = false
            try {
                val src = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it)
                }
                if (src != null) {
                    val sw = resources.displayMetrics.widthPixels
                    val sh = resources.displayMetrics.heightPixels
                    val scale = maxOf(
                        sw.toFloat() / src.width, sh.toFloat() / src.height
                    )
                    val cw = (sw / scale).toInt().coerceIn(1, src.width)
                    val ch = (sh / scale).toInt().coerceIn(1, src.height)
                    val cropped = Bitmap.createBitmap(
                        src, (src.width - cw) / 2, (src.height - ch) / 2, cw, ch
                    )
                    val outW = minOf(sw, 1440)
                    val outH = (outW.toFloat() * sh / sw).toInt()
                    val scaled = Bitmap.createScaledBitmap(cropped, outW, outH, true)
                    VsuStore.wallpaperFile(this).outputStream().use {
                        scaled.compress(Bitmap.CompressFormat.JPEG, 90, it)
                    }
                    ok = VsuStore.hasWallpaper(this)
                }
            } catch (e: Exception) {
                VsuStore.log(this, "壁纸设置失败: ${e.message}")
            }
            ui.post {
                wallpaperBmp = null
                toast(if (ok) "壁纸已设置" else "壁纸设置失败")
                if (ok) showDesktop()
            }
        }
    }

    private fun desktopIcon(
        name: String, icon: Drawable?, glyph: String?, manager: Boolean,
        labelColor: Int = TEXT,
        onClick: () -> Unit, onLong: (() -> Unit)?
    ): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
        val tile = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(230, 255, 255, 255),
                    Color.argb(170, 255, 255, 255)
                )
            ).apply {
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(200, 255, 255, 255))
            }
            elevation = 0f
            roundOutline(18)
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(60))
        }
        if (icon != null) {
            tile.addView(ImageView(this).apply {
                setImageDrawable(icon)
                setPadding(dp(7), dp(7), dp(7), dp(7))
            }, FrameLayout.LayoutParams(-1, -1))
        } else if (glyph == "GEAR") {
            // 标准齿轮（自绘：8 齿 + 圆环 + 中心孔），不用靶子式字形
            tile.addView(GearView(this), FrameLayout.LayoutParams(-1, -1))
        } else {
            tile.addView(TextView(this).apply {
                text = glyph ?: "▦"; textSize = 26f; gravity = Gravity.CENTER
                setTextColor(ACCENT)
            }, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        }
        if (manager) {
            tile.addView(TextView(this).apply {
                text = "管"; textSize = 10f; setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(ACCENT); cornerRadius = dp(8).toFloat()
                }
                setPadding(dp(4), dp(1), dp(4), dp(1))
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        }
        box.addView(tile)
        box.addView(TextView(this).apply {
            text = name; textSize = 12f; setTextColor(labelColor)
            gravity = Gravity.CENTER; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(2), dp(6), dp(2), 0)
        })
        return box
    }

    override fun onResume() {
        super.onResume()
        if (::pageBox.isInitialized) refreshAll { if (inDesktop) showDesktop() else if (directPage != null) showDirect(directPage!!) else showTab(currentTab, animate = false) }
    }

    /** 从启动器再次进入 VSu：默认回桌面模式（最近任务恢复则保持上次状态）。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::pageBox.isInitialized) refreshAll { showDesktop(); handleNotifyIntent(intent) }
    }

    /** v0.4.8 点击分身消息通知：打开对应分身。 */
    private fun handleNotifyIntent(intent: Intent?) {
        val pkg = intent?.getStringExtra("vsu_launch_pkg") ?: return
        val userId = intent.getIntExtra("vsu_launch_user", 0)
        intent.removeExtra("vsu_launch_pkg")
        val clone = clones.firstOrNull { it.pkg == pkg && it.userId == userId }
            ?: clones.firstOrNull { it.pkg == pkg } ?: return
        VsuStore.log(this, "通知点击打开分身 ${clone.key}")
        launchClone(clone)
    }

    /**
     * 切到管理页：条带平滑滑过去（导航弹簧驱动位置，页面整条平移）。
     * animate=false 时直接定位（刷新/恢复），不产生过渡残影。
     */
    private fun showTab(i: Int, animate: Boolean = true) {
        cloneAsManager = false
        directPage = null
        inDesktop = false
        updateWallpaperBackdrop()
        applySystemBars(desktop = false)
        currentTab = i
        desktopBox.visibility = View.GONE
        subPageBox.visibility = View.GONE
        subPageBox.removeAllViews()
        pageStrip.visibility = View.VISIBLE
        navBox.visibility = View.VISIBLE
        ensurePage(i)
        if (animate) {
            navBox.animateTo(i)
        } else {
            navBox.snapTo(i)
            if (pageBox.width > 0) {
                pageStrip.translationX = -i * pageBox.width.toFloat()
            }
        }
        navBox.post { refreshNavBackdrop() }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!inDesktop) refreshAll { showDesktop() } else super.onBackPressed()
    }

    /** 卡片式加载弹窗：旋转小圆圈 + 「正在加载」，完成变「加载完成」。 */
    private fun buildLoadingOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(70, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), BORDER)
            }
            elevation = dp(8).toFloat()
            setPadding(dp(34), dp(26), dp(34), dp(24))
        }
        loadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        card.addView(loadingSpinner)
        loadingText = TextView(this).apply {
            text = "正在加载"
            textSize = 16f; setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        card.addView(loadingText)
        overlay.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        return overlay
    }

    private fun showLoadingCard() {
        val overlay = loadingOverlay ?: return
        loadingSpinner?.visibility = View.VISIBLE
        loadingText?.text = "正在加载"
        overlay.alpha = 0f
        overlay.visibility = View.VISIBLE
        overlay.animate().alpha(1f).setDuration(180).start()
    }

    private fun finishLoadingCard() {
        val overlay = loadingOverlay ?: return
        if (overlay.visibility != View.VISIBLE) return
        loadingSpinner?.visibility = View.GONE
        loadingText?.text = when (activationOk) {
            true -> "加载完成 · 已激活"
            false -> "加载完成 · 激活失败，请重启应用重新激活"
            null -> "加载完成"
        }
        loadingText?.setPadding(0, 0, 0, 0)
        ui.postDelayed({
            overlay.animate().alpha(0f).setDuration(240)
                .withEndAction {
                    overlay.visibility = View.GONE
                    loadingText?.setPadding(0, dp(14), 0, 0)
                }.start()
        }, 650)
    }

    // ---------- 数据 ----------
    private fun refreshAll(done: () -> Unit) {
        io.execute {
            clones = loadClones()
            // v0.2.6：清理已删除分身残留的管理器/模式标志，
            // 重新普通添加不继承旧管理器身份
            VsuStore.migrateManagerFlags(this, clones.map { it.pkg }.toSet())
            VsuStore.migrateWebViewResidue(this)
            hostApps = loadHostApps()
            xpModules = XpScanner.scan(this)
            // 宿主把模块 APK 复制进沙盒共享目录，分身进程靠副本加载
            // （分身内 PackageManager 查不到宿主已装模块）
            for (mod in xpModules) {
                VsuStore.ensureModuleCopy(
                    this, mod.packageName,
                    listOf(mod.sourceDir) + mod.splitSourceDirs
                )
                // 模块配置（规则/开关）同步进镜像，注入进程才读得到
                VsuStore.syncModuleConfig(this, mod.packageName)
            }
            // 管理器超级用户列表清单：分身在前，宿主应用随后
            VsuStore.writeManagerAppList(
                this,
                clones.map { it.pkg to it.name } + hostApps.map { it.pkg to it.name }
            )
            ui.post {
                appsLoaded = true
                pageStale.fill(true)
                done()
            }
        }
    }

    private fun loadClones(): List<CloneApp> = try {
        val core = BlackBoxCore.get()
        val userIds = try {
            core.users.map { it.id }.ifEmpty { listOf(0) }
        } catch (_: Exception) { listOf(0) }
        userIds.flatMap { uid ->
            (core.getInstalledApplications(0, uid) ?: emptyList()).map { ai ->
                CloneApp(
                    name = try {
                        BlackBoxCore.getPackageManager().getApplicationLabel(ai).toString()
                    } catch (_: Exception) { ai.packageName },
                    pkg = ai.packageName,
                    icon = try {
                        BlackBoxCore.getPackageManager().getApplicationIcon(ai)
                    } catch (_: Exception) { null },
                    userId = uid
                )
            }
        }.sortedWith(compareBy({ it.name.lowercase() }, { it.userId })).also { list ->
            VsuStore.writeCloneList(this, list.map { it.pkg }.distinct())
        }
    } catch (e: Exception) {
        VsuStore.log(this, "加载分身列表失败: ${e.message}")
        emptyList()
    }

    private fun loadHostApps(): List<HostApp> = try {
        val pm = packageManager
        val core = BlackBoxCore.get()
        pm.getInstalledApplications(0)
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .filter { it.packageName != packageName }
            .map { ai ->
                HostApp(
                    name = try { pm.getApplicationLabel(ai).toString() } catch (_: Exception) { ai.packageName },
                    pkg = ai.packageName,
                    icon = try { pm.getApplicationIcon(ai) } catch (_: Exception) { null },
                    sourceDir = ai.sourceDir,
                    cloned = try { core.isInstalled(ai.packageName, 0) } catch (_: Exception) { false }
                )
            }.sortedBy { it.name.lowercase() }
    } catch (e: Exception) {
        VsuStore.log(this, "加载本机应用失败: ${e.message}")
        emptyList()
    }

    private fun syncClone(pkg: String) {
        try {
            VsuStore.syncToClone(this, pkg, BEnvironment.getDataDir(pkg, 0))
        } catch (_: Exception) {
            VsuStore.syncToClone(this, pkg, null)
        }
    }

    /**
     * v0.2.4：改模式/管理器/模块作用域后自动停掉分身进程（不清数据），
     * 下次启动注入器读最新配置重新注入。旧行为是分身进程常驻、
     * Application.onCreate 不重跑，用户以为必须清数据才生效。
     */
    private fun restartClone(pkg: String) {
        syncClone(pkg)
        io.execute {
            try { BlackBoxCore.get().stopPackage(pkg, 0) } catch (_: Exception) {}
            VsuStore.log(this, "配置变更已重启分身进程（数据保留） $pkg")
        }
    }

    private fun restartAllClones() = clones.forEach { restartClone(it.pkg) }

    // ---------- 通用 UI 组件 ----------
    private fun scrollPage(
        title: String, subtitle: String? = null, direct: Boolean = false
    ): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 直达页面无导航栏，底部留白收窄；管理页给玻璃导航留位。
            // 有壁纸时状态栏沉浸，顶部避开状态栏高度。
            val topPad = dp(20) +
                if (VsuStore.hasWallpaper(this@VsuMainActivity)) statusBarHeight() else 0
            setPadding(dp(18), topPad, dp(18), if (direct) dp(36) else dp(110))
        }
        val darkWallpaper = VsuStore.hasWallpaper(this) &&
            loadWallpaperBitmap() != null && wallpaperDark
        col.addView(TextView(this).apply {
            text = title; textSize = 30f
            setTextColor(if (darkWallpaper) Color.WHITE else TEXT)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = -0.01f
            if (darkWallpaper) setShadowLayer(6f, 0f, 2f, Color.argb(140, 0, 0, 0))
        })
        // v0.3.4: 大标题下方小字副标题已删除，只留大标题（subtitle 参数保留兼容调用方，不再显示）
        scroll.addView(col)
        return scroll to col
    }

    /** Miuix 卡片背景：白底 + 1dp 浅描边，无 elevation 硬阴影（边缘不再发方）。 */
    private fun cardBg(radiusDp: Int) = GradientDrawable().apply {
        // 有自定义壁纸时卡片半透明白，透出壁纸又保证文字可读
        setColor(
            if (VsuStore.hasWallpaper(this@VsuMainActivity))
                Color.argb(216, 255, 255, 255) else CARD
        )
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1).coerceAtLeast(1), BORDER)
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBg(24)
        elevation = 0f
        roundOutline(24)
        setPadding(dp(20), dp(18), dp(20), dp(18))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
    }

    private fun cardTitle(t: String) = TextView(this).apply {
        text = t; textSize = 17f; setTextColor(TEXT); typeface = Typeface.DEFAULT_BOLD
    }

    private fun subText(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(SUB); setPadding(0, dp(6), 0, 0)
    }

    private fun actionButton(
        text: String, primary: Boolean = false,
        textSizeSp: Float = 15f, onClick: () -> Unit
    ) =
        Button(this).apply {
            this.text = text
            // 不强制全大写：链接等长文本按原文小写显示，更短不易换行截断
            isAllCaps = false
            textSize = textSizeSp
            includeFontPadding = true
            setLineSpacing(0f, 1.15f)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minHeight = dp(50)
            setTextColor(if (primary) Color.WHITE else TEXT)
            background = GradientDrawable().apply {
                setColor(
                    if (primary) ACCENT
                    else if (VsuStore.hasWallpaper(this@VsuMainActivity))
                        Color.argb(200, 240, 241, 244) else CARD2
                )
                cornerRadius = dp(16).toFloat()
            }
            // 高度自适应内容：长文本换行时按钮变高完整显示，不再固定 50dp 截掉半行
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
            elevation = 0f; stateListAnimator = null
            setOnClickListener { onClick() }
        }

    private fun appRow(
        name: String, pkg: String, icon: Drawable?, badge: String? = null,
        badgeColor: Int = ACCENT, onClick: () -> Unit, onLong: (() -> Unit)? = null
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(20)
            elevation = 0f
            roundOutline(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
            isClickable = true
            setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
        row.addView(ImageView(this).apply {
            if (icon != null) setImageDrawable(icon)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) }
        }
        texts.addView(TextView(this).apply {
            text = name; textSize = 15f; setTextColor(TEXT); maxLines = 1
        })
        texts.addView(TextView(this).apply {
            text = pkg; textSize = 12f; setTextColor(SUB); maxLines = 1
        })
        row.addView(texts)
        if (badge != null) row.addView(TextView(this).apply {
            text = badge; textSize = 11f; setTextColor(badgeColor)
            background = GradientDrawable().apply {
                setColor(CARD2); cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
        })
        return row
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()


    // ---------- Miuix 圆润卡片弹窗（替代系统方框 AlertDialog） ----------
    /**
     * 统一弹窗：透明窗口 + 大圆角白卡片（28dp）+ 柔和圆角阴影，
     * 选项为浅灰圆角行，按钮为圆角胶囊。全应用弹窗都走这里。
     */
    private fun vsuSheet(
        title: String,
        message: String? = null,
        items: List<String>? = null,
        checked: BooleanArray? = null,
        multiChoice: Boolean = false,
        singleChecked: Int = -1,
        customView: View? = null,
        buttons: List<Triple<String, Boolean, () -> Unit>> = emptyList(),
        onItem: ((Int, Boolean) -> Unit)? = null
    ) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val cardBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(CARD); cornerRadius = dp(28).toFloat()
            }
            elevation = 0f // 弹窗同样去阴影，避免方块影
            roundOutline(28)
            setPadding(dp(22), dp(22), dp(22), dp(18))
        }
        cardBox.addView(TextView(this).apply {
            text = title; textSize = 19f; setTextColor(TEXT)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (message != null) cardBox.addView(TextView(this).apply {
            text = message; textSize = 14f; setTextColor(SUB)
            setPadding(0, dp(8), 0, dp(4))
            setLineSpacing(0f, 1.25f)
        })
        if (customView != null) cardBox.addView(customView)
        if (items != null) {
            val listScroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(10)
                }
            }
            val listCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            items.forEachIndexed { i, label ->
                val isChecked = checked?.getOrNull(i) == true || i == singleChecked
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(if (isChecked) Color.parseColor("#E8F0FF") else CARD2)
                        cornerRadius = dp(16).toFloat()
                    }
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = dp(8)
                    }
                    isClickable = true
                }
                row.addView(TextView(this).apply {
                    text = label; textSize = 15f; setTextColor(TEXT)
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                if (multiChoice || singleChecked >= 0) {
                    row.addView(TextView(this).apply {
                        text = if (isChecked) "●" else "○"
                        textSize = 16f
                        setTextColor(if (isChecked) ACCENT else SUB)
                    })
                }
                row.setOnClickListener {
                    if (multiChoice && checked != null) {
                        checked[i] = !checked[i]
                        onItem?.invoke(i, checked[i])
                        dialog.dismiss()
                        // 多选点选后重开刷新勾选态（保持弹窗上下文）
                        vsuSheet(title, message, items, checked, true,
                            -1, null, buttons, onItem)
                    } else {
                        dialog.dismiss()
                        onItem?.invoke(i, true)
                    }
                }
                listCol.addView(row)
            }
            listScroll.addView(listCol)
            // 选项多时限高滚动，避免弹窗顶满屏幕
            if (items.size > 6) {
                listScroll.layoutParams = LinearLayout.LayoutParams(-1, dp(420))
                    .apply { topMargin = dp(10) }
            }
            cardBox.addView(listScroll)
        }
        if (buttons.isNotEmpty()) {
            // 三个及以上按钮或长文案时竖排全宽，避免横排挤压换行
            val vertical = buttons.size >= 3 || buttons.any { it.first.length > 5 }
            val btnRow = LinearLayout(this).apply {
                orientation = if (vertical) LinearLayout.VERTICAL
                else LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(16)
                }
            }
            // 竖排时主按钮放最上，取消放最下
            val ordered = if (vertical)
                buttons.sortedByDescending { it.second } else buttons
            ordered.forEachIndexed { i, (label, primary, action) ->
                btnRow.addView(Button(this).apply {
                    text = label
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    textSize = 15f
                    setTextColor(if (primary) Color.WHITE else TEXT)
                    background = GradientDrawable().apply {
                        setColor(if (primary) ACCENT else CARD2)
                        cornerRadius = dp(16).toFloat()
                    }
                    elevation = 0f; stateListAnimator = null
                    layoutParams = if (vertical) {
                        LinearLayout.LayoutParams(-1, dp(48)).apply {
                            if (i > 0) topMargin = dp(10)
                        }
                    } else {
                        LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                            if (i > 0) leftMargin = dp(10)
                        }
                    }
                    setOnClickListener { dialog.dismiss(); action() }
                })
            }
            cardBox.addView(btnRow)
        }
        val outer = FrameLayout(this).apply {
            setPadding(dp(20), dp(24), dp(20), dp(24))
            addView(cardBox, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        dialog.setContentView(outer)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(-1, -2)
            setDimAmount(0.35f)
        }
        dialog.show()
    }

    /** 完整错误对话框：可复制，便于回传排查（Toast 会截断长错误）。 */
    private fun errorDialog(title: String, msg: String, showLog: Boolean = false) {
        val tv = TextView(this).apply {
            text = msg; textSize = 13f; setTextIsSelectable(true)
            setPadding(48, 32, 48, 16)
        }
        vsuSheet(
            title,
            customView = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(320))
                addView(tv)
            },
            buttons = listOfNotNull(
                Triple("关闭", false) {},
                if (showLog) Triple("查看日志", false) { showLogPage("崩溃") } else null,
                Triple("复制错误", true) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("MikuSu error", msg))
                    toast("复制成功")
                }
            )
        )
    }

    private fun confirm(title: String, msg: String, ok: () -> Unit) {
        vsuSheet(
            title, msg,
            buttons = listOf(
                Triple("取消", false) {},
                Triple("确定", true) { ok() }
            )
        )
    }

    // ---------- 首页 ----------
    private fun homePage(): View {
        val (scroll, col) = scrollPage("MikuSu", "Virtual SU · 沙盒分身 + 虚拟 Root")
        val status = card()
        status.addView(TextView(this).apply {
            text = when (activationOk) {
                true -> "● 虚拟 Root 已激活 · ${activationLabel()} 模式（仅沙盒内）"
                false -> "● 激活失败 · 请重启应用重新激活"
                null -> "● 正在自动激活测试…"
            }
            textSize = 17f
            setTextColor(if (activationOk == false) DANGER else ACCENT)
            typeface = Typeface.DEFAULT_BOLD
        })
        status.addView(subText(
            "已克隆 ${clones.size} 个应用，虚拟 Root 仅在沙盒内有效。"
        ))
        col.addView(status)


        val quick = card()
        quick.addView(cardTitle("快速开始"))
        quick.addView(subText("添加分身后，长按可切换模式。"))
        quick.addView(actionButton("添加分身应用", primary = true) { showTab(1) })
        col.addView(quick)

        val info = card()
        info.addView(cardTitle("环境"))
        info.addView(subText(
            "设备：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n" +
                "系统：Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n" +
                "内核：${System.getProperty("os.version") ?: "未知"}"
        ))
        col.addView(info)
        return scroll
    }

    // ---------- 分身页 ----------
    private fun clonesPage(direct: Boolean = false): View {
        val (scroll, col) = scrollPage("分身", "点击启动 · 长按管理模式与模块", direct)
        if (direct) col.addView(actionButton("← 返回桌面") { refreshAll { showDesktop() } })
        col.addView(actionButton("＋ 添加应用", primary = true) { showAddPage(false, direct) })
        col.addView(actionButton("克隆管理器（自动获得 Root 并管理其他应用）") {
            showAddPage(true, direct)
        })
        col.addView(actionButton("从 APK 文件导入") { pickFile(REQ_APK_IMPORT) })
        if (clones.isEmpty()) {
            val empty = card()
            empty.addView(cardTitle("还没有分身"))
            empty.addView(subText("点上方添加应用即可克隆。"))
            col.addView(empty)
        }
        for (clone in clones) {
            val mode = VsuStore.mode(this, clone.pkg)
            val xpCount = VsuStore.xpModulesForClone(this, clone.pkg).size
            val badge = buildString {
                if (VsuStore.isManager(this@VsuMainActivity, clone.pkg)) append("管理器 · ")
                append(if (mode == VsuStore.MODE_ROOT) "Root" else "干净")
                if (xpCount > 0) append(" · XP×$xpCount")
            }
            col.addView(appRow(
                clone.displayName, clone.pkg, clone.icon, badge,
                if (mode == VsuStore.MODE_ROOT) WARN else SUB,
                onClick = { launchClone(clone) },
                onLong = { cloneMenu(clone) }
            ))
        }
        return scroll
    }

    /** asManager=true 为独立「克隆管理器」入口：选应用即按管理器模式克隆。 */
    private fun showAddPage(asManager: Boolean = false, direct: Boolean = false) {
        if (!appsLoaded) {
            showLoadingCard()
            refreshAll {
                showAddPage(asManager, direct)
                finishLoadingCard()
            }
            return
        }
        cloneAsManager = asManager
        if (direct) directPage = "add"
        val (scroll, col) = if (asManager) {
            scrollPage(
                "克隆管理器",
                "选择管理器应用克隆，自动获得虚拟 Root 并可管理其他分身",
                direct
            )
        } else {
            scrollPage("添加应用", "选择本机应用克隆进沙盒", direct)
        }
        if (direct) {
            col.addView(actionButton("← 返回桌面") { refreshAll { showDesktop() } })
        } else {
            col.addView(actionButton("← 返回分身列表") { showTab(1) })
        }
        if (asManager) {
            val mgrCard = card()
            mgrCard.addView(cardTitle("管理器模式"))
            mgrCard.addView(subText(
                "点下方管理器应用即可克隆，自动获得 Root。"
            ))
            col.addView(mgrCard)
        }
        val search = EditText(this).apply {
            hint = "搜索应用名或包名"
            setTextColor(TEXT); setHintTextColor(SUB)
            background = GradientDrawable().apply {
                setColor(CARD); cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) }
        }
        col.addView(search)
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox)

        fun render(filter: String) {
            listBox.removeAllViews()
            val items = hostApps.filter {
                filter.isBlank() || it.name.contains(filter, true) || it.pkg.contains(filter, true)
            }.let { list ->
                if (asManager) list.sortedByDescending { it.pkg in KNOWN_MANAGERS }
                else list
            }
            if (items.isEmpty()) listBox.addView(subText("没有匹配的应用"))
            for (app in items) {
                listBox.addView(appRow(
                    app.name, app.pkg, app.icon,
                    when {
                        app.cloned -> "再克隆一个"
                        asManager && app.pkg in KNOWN_MANAGERS ->
                            "管理器 · ${KNOWN_MANAGERS[app.pkg]}"
                        asManager -> "克隆管理器"
                        else -> "克隆"
                    },
                    if (app.cloned) SUB else ACCENT,
                    onClick = {
                        if (app.cloned && asManager) {
                            // v0.2.5：管理器此前已普通克隆（干净模式）时，
                            // 从克隆管理器入口点它应直接转管理器模式并打开，
                            // 旧行为只提示「已经克隆过了」，用户以为克隆了
                            // 管理器却打不开/不激活。
                            toast("已转为管理器模式，正在启动 ${app.name}…")
                            io.execute {
                                applyManagerMode(app.pkg, true)
                                syncClone(app.pkg)
                                try { BlackBoxCore.get().stopPackage(app.pkg, 0) } catch (_: Exception) {}
                                Thread.sleep(300)
                                val ok = try { BlackBoxCore.get().launchApk(app.pkg, 0) } catch (e: Exception) {
                                    VsuStore.log(this, "管理器启动失败 ${app.pkg}: ${e.message}"); false
                                }
                                VsuStore.log(this, "克隆管理器(已克隆转模式) ${app.pkg} 启动=$ok")
                                ui.post {
                                    if (!ok) toast("启动失败，查看设置页日志")
                                    refreshAll { refreshToTab(1) }
                                }
                            }
                        } else cloneApp(app)
                    }
                ))
            }
        }
        render("")
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { render(s?.toString() ?: "") }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        showSubPage(scroll, direct)
    }

    /**
     * v0.4.6：克隆成功后等引擎列表出现新分身（安装刚完成时列表可能
     * 还是旧的，旧行为桌面不显示、退出重进才有），给它分配桌面槽位
     * 并跳到所在页，回桌面即时可见。须在 io 线程调用。
     */
    private fun awaitCloneOnDesktop(pkg: String, userId: Int) {
        var list = loadClones()
        var tries = 0
        while (list.none { it.pkg == pkg && it.userId == userId } && tries < 12) {
            Thread.sleep(250)
            list = loadClones(); tries++
        }
        clones = list
        val key = "$pkg@$userId"
        val slots = VsuStore.desktopSlots(this).toMutableMap()
        if (slots[key] == null) {
            val used = slots.values.toSet()
            var free = 0
            while (free in used) free++
            slots[key] = free
            VsuStore.setDesktopSlots(this, slots)
        }
        desktopPageIndex = (slots[key] ?: 0) / 20
        VsuStore.log(this, "克隆后桌面定位 $key 槽位=${slots[key]} 页=${desktopPageIndex + 1} 列表含=${list.any { it.key == key }}")
    }

    private fun cloneApp(app: HostApp) {
        val asManager = cloneAsManager
        cloneAsManager = false
        toast("正在克隆 ${app.name}…")
        io.execute {
            var err: String? = null
            val core = BlackBoxCore.get()
            var targetUser = 0
            while (try { core.isInstalled(app.pkg, targetUser) } catch (_: Exception) { false }) {
                targetUser++
            }
            try { core.createUser(targetUser) } catch (_: Exception) {}
            val result = try {
                // 注意：String 重载参数是包名（引擎内部查 sourceDir 并以
                // installBySystem 安装，含 splitSourceDirs）；传路径会
                // NameNotFound。v0.1 误传 sourceDir 导致克隆必失败。
                if (targetUser == 0) VsuStore.clearWebViewData(this, app.pkg)
                core.installPackageAsUser(app.pkg, targetUser)
            } catch (e: Exception) {
                err = android.util.Log.getStackTraceString(e)
                VsuStore.log(this, "克隆失败 ${app.pkg}: $err")
                null
            }
            if (result?.success == true) {
                if (asManager) {
                    applyManagerMode(app.pkg, true)
                    syncClone(app.pkg)
                    // 克隆管理器成功后直接打开，验证 Root 模式激活
                    Thread.sleep(300)
                    val ok = try { BlackBoxCore.get().launchApk(app.pkg, 0) } catch (e: Exception) {
                        VsuStore.log(this, "管理器启动失败 ${app.pkg}: ${e.message}"); false
                    }
                    VsuStore.log(this, "克隆管理器 ${app.pkg} 启动=$ok")
                } else {
                    // 普通添加就是普通分身：干净模式、非管理器，
                    // 不按包名自动判定（KSU 也不例外）
                    VsuStore.setManager(this, app.pkg, false)
                    VsuStore.setMode(this, app.pkg, VsuStore.MODE_CLEAN)
                    syncClone(app.pkg)
                }
            }
            if (result?.success == true && !asManager) awaitCloneOnDesktop(app.pkg, targetUser)
            if (result?.success != true && err == null) err = result?.msg ?: "未知错误"
            VsuStore.log(this, "克隆 ${app.pkg} -> ${result?.success} ${result?.msg ?: ""}")
            ui.post {
                if (result?.success == true) {
                    toast("克隆成功")
                    // 即时回桌面显示新分身，不用退出重进
                    pageStale.fill(true)
                    if (asManager) refreshAll { refreshToTab(1) } else showDesktop()
                } else {
                    refreshAll { refreshToTab(1) }
                    errorDialog("克隆失败：${app.name}",
                        "包名：${app.pkg}\n错误：$err\n\n完整日志在设置页「MikuSu 日志」，可一并回传。")
                }
            }
        }
    }

    private fun launchClone(clone: CloneApp) {
        if (VsuStore.isDisabled(this, clone.pkg)) {
            toast("该分身已被管理器禁用，长按菜单可重新启用")
            return
        }
        if (VsuStore.isFrozen(this, clone.key)) {
            toast("该分身已冻结，长按菜单可解冻")
            return
        }
        // MT 管理器等文件管理器需要所有文件访问，MikuSu 未获授权时
        // 分身内存储检查会失败/闪退，先引导授权（可继续启动）。
        if (clone.pkg in HARD_CLONE_APPS &&
            android.os.Build.VERSION.SDK_INT >= 30 &&
            !android.os.Environment.isExternalStorageManager()
        ) {
            vsuSheet(
                "${clone.name} 需要存储权限",
                "文件管理器分身需要 MikuSu 获得「所有文件访问」权限，" +
                    "否则可能打不开或看不到文件。授权后重新启动分身。",
                buttons = listOf(
                    Triple("继续启动", false) { doLaunchClone(clone) },
                    Triple("去授权", true) {
                        try {
                            startActivity(Intent(
                                android.provider.Settings
                                    .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            ))
                        } catch (_: Exception) {
                            try {
                                startActivity(Intent(
                                    android.provider.Settings
                                        .ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                                ))
                            } catch (_: Exception) { toast("请在系统设置里给 MikuSu 开所有文件访问") }
                        }
                    }
                )
            )
            return
        }
        doLaunchClone(clone)
    }

    private fun doLaunchClone(clone: CloneApp) {
        syncClone(clone.pkg)
        toast("正在启动 ${clone.name}…")
        io.execute {
            ensureNativeLibs(clone.pkg)
            // v0.3.7: log offset taken before launch, so the heartbeat /
            // injection evidence written during launch is in the tail.
            val logBefore = VsuStore.readLog(this).length
            var ok = try {
                BlackBoxCore.get().launchApk(clone.pkg, clone.userId)
            } catch (e: Exception) {
                VsuStore.log(this, "启动失败 ${clone.pkg}: ${e.message}")
                false
            }
            if (!ok) {
                // 进程残留/刚被 stopPackage 时 launchIntent 可能为空：
                // 停进程后重试一次，并把原因写进日志便于定位。
                val installed = try { BlackBoxCore.get().isInstalled(clone.pkg, clone.userId) } catch (_: Exception) { false }
                val intent = try {
                    BlackBoxCore.getBPackageManager().getLaunchIntentForPackage(clone.pkg, clone.userId)
                } catch (_: Exception) { null }
                VsuStore.log(this, "启动重试 ${clone.pkg} 已安装=$installed launchIntent=${intent != null} 管理器=${VsuStore.isManager(this, clone.pkg)} 模式=${VsuStore.mode(this, clone.pkg)}")
                try { BlackBoxCore.get().stopPackage(clone.pkg, clone.userId) } catch (_: Exception) {}
                Thread.sleep(400)
                ok = try { BlackBoxCore.get().launchApk(clone.pkg, clone.userId) } catch (e: Exception) {
                    VsuStore.log(this, "启动重试失败 ${clone.pkg}: ${e.message}"); false
                }
            }
            VsuStore.log(this, "启动分身 ${clone.pkg} -> $ok")
            if (ok) {
                // v0.3.7 启动监测误报修复：launchApk 返回 true 后轮询
                // 心跳/注入证据。心跳（或注入完成/分身启动）出现即证明
                // 应用起来过，之后进程不在了只算用户正常退出，不记
                // 崩溃、不弹窗（Via 等正常应用退出后
                // 曾被误报静默退出）。只有无心跳、无注入证据且进程
                // 快速死亡（MT 类注入前被杀）才报静默退出；有崩溃
                // 记录才报闪退；超时仍存活视为启动成功。
                var crashed = false
                var heartbeat = false
                var started = false
                var alive = true
                val deadline = System.currentTimeMillis() + 7000
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(500)
                    val tail = VsuStore.readLog(this).let {
                        if (it.length > logBefore) it.substring(logBefore)
                        else it.takeLast(4000)
                    }
                    crashed = tail.contains("分身崩溃 ${clone.pkg}")
                    heartbeat = tail.contains("分身存活心跳 ${clone.pkg}")
                    started = heartbeat ||
                        tail.contains("注入完成 ${clone.pkg}") ||
                        tail.contains("分身启动 ${clone.pkg}")
                    alive = try {
                        BlackBoxCore.isRunningApplication(clone.pkg, clone.userId)
                    } catch (_: Exception) { true }
                    if (crashed || heartbeat) break
                    if (!alive && !started) {
                        // 再等一轮确认不是进程刚拉起的瞬时状态
                        Thread.sleep(1000)
                        alive = try {
                            BlackBoxCore.isRunningApplication(clone.pkg, clone.userId)
                        } catch (_: Exception) { true }
                        val tail2 = VsuStore.readLog(this).let {
                            if (it.length > logBefore) it.substring(logBefore)
                            else it.takeLast(4000)
                        }
                        crashed = tail2.contains("分身崩溃 ${clone.pkg}")
                        heartbeat = tail2.contains("分身存活心跳 ${clone.pkg}")
                        started = heartbeat ||
                            tail2.contains("注入完成 ${clone.pkg}") ||
                            tail2.contains("分身启动 ${clone.pkg}")
                        break
                    }
                }
                // v0.4.0 彻底降误报：只要心跳/注入/存活任一证据出现
                // 即启动成功，之后任何退出/崩溃记录都不再报错；
                // 只有零证据且进程已死才报静默退出，宁可不报。
                val successEvidence = heartbeat || started || alive
                if (successEvidence) crashed = false
                val silentExit = !successEvidence && !alive
                VsuStore.log(this, "启动监测 ${clone.pkg} 崩溃记录=$crashed 心跳=$heartbeat 进程存活=$alive" +
                    when {
                        crashed -> " 结论=启动后崩溃"
                        silentExit -> " 结论=静默退出(native/加固壳杀进程或Application未起来)"
                        heartbeat -> " 结论=启动成功(心跳已确认，后续退出为正常退出)"
                        started -> " 结论=启动成功(注入已完成，后续退出为正常退出)"
                        alive -> " 结论=启动成功(进程存活)"
                        else -> " 结论=已退出(无崩溃记录)"
                    })
                // v0.4.5 误报彻底解决：只有真闪退（有崩溃记录且从未
                // 成功起来过）才弹窗；正常打开用完退出、静默退出只写
                // 日志，绝不弹窗报错。
                if (crashed && !successEvidence) {
                    ui.post {
                        errorDialog(
                            "启动后闪退：${clone.name}",
                            "分身进程启动后闪退，崩溃栈已写入日志。" +
                                "\n\n可尝试：给 MikuSu 开「所有文件访问」权限；" +
                                "切换 Root 模式后重启分身；清除分身数据后重试。" +
                                "\n点「查看日志」直达崩溃记录，截图回传即可定位。",
                            showLog = true
                        )
                    }
                }
            } else {
                ui.post {
                    if (clone.pkg in HARD_CLONE_APPS) {
                        errorDialog(
                            "启动失败：${clone.name}",
                            "该应用带签名校验/加固壳（如 MT 管理器），" +
                                "在免 root 沙盒内可能检测到虚拟环境而拒绝启动，" +
                                "这是应用自身的限制。\n\n" +
                                "可尝试：给 MikuSu 开「所有文件访问」；" +
                                "切换 Root 模式后重启分身；" +
                                "或改用其他文件管理器克隆使用。\n" +
                                "点「查看日志」直达崩溃记录，可回传定位。",
                            showLog = true
                        )
                    } else toast("启动失败，查看设置页日志")
                }
            }
        }
    }

    /** 已知带签名校验/加固壳、沙盒内可能拒绝启动的应用。 */
    private val HARD_CLONE_APPS = setOf(
        "bin.mt.plus", "bin.mt.plus.canary", "bin.mt.signature",
        "com.ss.android.ugc.aweme"
    )

    /**
     * 启动前把宿主 APK（base+splits）里的 arm64 native 库提取到
     * 分身 lib 目录。MT 管理器等文件管理器重度依赖 native 库，
     * split 里的 .so 没提取时启动即崩/黑屏。
     */
    private fun ensureNativeLibs(pkg: String) {
        try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            val apks = listOfNotNull(info.sourceDir) +
                (info.splitSourceDirs?.toList() ?: emptyList())
            val libDir = BEnvironment.getAppLibDir(pkg).apply { mkdirs() }
            // 先扫 ABI：无 arm64 库时兜底提取 armeabi-v7a（32 位应用），
            // 并带上 lib 目录下的非 .so 辅助可执行文件。
            val abis = mutableSetOf<String>()
            for (apk in apks) {
                java.util.zip.ZipFile(apk).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val n = entries.nextElement().name
                        if (n.startsWith("lib/")) {
                            n.split("/").getOrNull(1)?.let { abis.add(it) }
                        }
                    }
                }
            }
            val abi = when {
                "arm64-v8a" in abis -> "arm64-v8a"
                "armeabi-v7a" in abis -> "armeabi-v7a"
                else -> abis.firstOrNull()
            }
            VsuStore.log(this, "native 库扫描 $pkg splits=${apks.size} ABI=$abis 选用=$abi")
            if (abi == null) return
            var copied = 0
            var total = 0
            for (apk in apks) {
                java.util.zip.ZipFile(apk).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (!e.name.startsWith("lib/$abi/") || e.isDirectory) continue
                        total++
                        val out = File(libDir, e.name.substringAfterLast('/'))
                        if (out.exists() && out.length() == e.size) continue
                        zip.getInputStream(e).use { input ->
                            out.outputStream().use { input.copyTo(it) }
                        }
                        out.setExecutable(true, false)
                        out.setReadable(true, false)
                        copied++
                    }
                }
            }
            if (total > 0) VsuStore.log(
                this, "native 库预提取 $pkg 共 $total 个，新提取 $copied 个 -> ${libDir.absolutePath}"
            )
        } catch (e: Exception) {
            VsuStore.log(this, "native 库预提取失败 $pkg: ${e.message}")
        }
    }

    // ---- v0.4.8 分身进程操作：冻结/杀进程/重启（单个与一键全部） ----
    private fun runningClones(): List<CloneApp> = clones.filter {
        try { BlackBoxCore.isRunningApplication(it.pkg, it.userId) } catch (_: Exception) { false }
    }

    private fun stopClone(clone: CloneApp) {
        try { BlackBoxCore.get().stopPackage(clone.pkg, clone.userId) } catch (_: Exception) {}
    }

    private fun killSingleClone(clone: CloneApp) {
        io.execute { stopClone(clone); VsuStore.log(this, "杀死进程 ${clone.key}") }
        toast("已杀死 ${clone.displayName} 进程")
    }

    private fun setCloneFrozen(clone: CloneApp, freeze: Boolean) {
        VsuStore.setFrozen(this, clone.key, freeze)
        if (freeze) io.execute { stopClone(clone) }
        VsuStore.log(this, "${if (freeze) "冻结" else "解冻"}分身 ${clone.key}")
        toast(if (freeze) "已冻结 ${clone.displayName}（长按可解冻）" else "已解冻 ${clone.displayName}")
        refreshAll { if (inDesktop) showDesktop() }
    }

    private fun restartSingleClone(clone: CloneApp) {
        if (VsuStore.isFrozen(this, clone.key)) { toast("该分身已冻结，先解冻再重启"); return }
        toast("正在重启 ${clone.displayName}…")
        io.execute {
            stopClone(clone); Thread.sleep(500)
            ui.post { launchClone(clone) }
        }
    }

    private fun freezeAllClones() {
        val targets = clones.filter { !VsuStore.isFrozen(this, it.key) }
        if (targets.isEmpty()) { toast("没有可冻结的分身"); return }
        targets.forEach { VsuStore.setFrozen(this, it.key, true) }
        io.execute { targets.forEach { stopClone(it) } }
        VsuStore.log(this, "一键冻结 ${targets.size} 个分身")
        toast("已一键冻结 ${targets.size} 个分身（长按单个可解冻）")
        refreshAll { if (inDesktop) showDesktop() }
    }

    private fun killAllClones() {
        io.execute {
            val running = runningClones()
            running.forEach { stopClone(it) }
            VsuStore.log(this, "一键杀进程 ${running.size} 个运行中分身")
            ui.post { toast(if (running.isEmpty()) "没有运行中的分身" else "已杀死 ${running.size} 个分身进程") }
        }
    }

    private fun restartRunningClones() {
        io.execute {
            val running = runningClones().filter { !VsuStore.isFrozen(this, it.key) }
            if (running.isEmpty()) { ui.post { toast("没有运行中的分身可重启") }; return@execute }
            running.forEach { stopClone(it) }
            Thread.sleep(600)
            VsuStore.log(this, "一键重启 ${running.size} 个运行中分身")
            ui.post {
                toast("正在重启 ${running.size} 个分身…")
                running.forEach { launchClone(it) }
            }
        }
    }

    private fun cloneMenu(clone: CloneApp) {
        val mode = VsuStore.mode(this, clone.pkg)
        val frozen = VsuStore.isFrozen(this, clone.key)
        val items = arrayOf(
            "启动分身",
            "重启分身",
            "杀死进程",
            if (frozen) "解冻分身" else "冻结分身",
            if (mode == VsuStore.MODE_ROOT) "切换为干净模式" else "切换为 Root 模式（暴露虚拟 su）",
            if (VsuStore.isManager(this, clone.pkg)) "关闭管理器模式" else "开启管理器模式（克隆管理器）",
            "XP 模块启用管理",
            "su 授权策略（当前：${suPolicyText(clone.pkg)}）",
            "清除分身数据",
            "删除分身",
            "应用信息"
        )
        vsuSheet(clone.name, items = items.toList()) { which, _ ->
                when (which) {
                    0 -> launchClone(clone)
                    1 -> restartSingleClone(clone)
                    2 -> killSingleClone(clone)
                    3 -> setCloneFrozen(clone, !frozen)
                    4 -> {
                        val newMode = if (mode == VsuStore.MODE_ROOT)
                            VsuStore.MODE_CLEAN else VsuStore.MODE_ROOT
                        VsuStore.setMode(this, clone.pkg, newMode)
                        if (newMode == VsuStore.MODE_ROOT &&
                            VsuStore.suPolicy(this, clone.pkg) == "ask"
                        ) {
                            VsuStore.setSuPolicy(this, clone.pkg, "allow")
                        }
                        restartClone(clone.pkg)
                        toast(if (newMode == VsuStore.MODE_ROOT)
                            "已切换 Root 模式，分身已自动重启（数据保留）" else "已切换干净模式，分身已自动重启（数据保留）")
                        refreshAll { refreshToTab(1) }
                    }
                    5 -> {
                        val on = !VsuStore.isManager(this, clone.pkg)
                        io.execute { applyManagerMode(clone.pkg, on); restartClone(clone.pkg) }
                        toast(if (on) "已开启管理器模式，分身已自动重启（数据保留）" else "已关闭管理器模式，分身已自动重启（数据保留）")
                        refreshAll { refreshToTab(1) }
                    }
                    6 -> xpEnableDialog(clone)
                    7 -> suPolicyDialog(clone)
                    8 -> confirm("清除数据", "清除「${clone.name}」分身的全部数据？") {
                        io.execute {
                            try { BlackBoxCore.get().clearPackage(clone.pkg, clone.userId) } catch (_: Exception) {}
                            VsuStore.clearWebViewData(this, clone.pkg)
                            ui.post { toast("已清除") }
                        }
                    }
                    9 -> confirm("删除分身", "删除「${clone.name}」分身及其数据？") {
                        io.execute {
                            try { BlackBoxCore.get().uninstallPackageAsUser(clone.pkg, clone.userId) } catch (_: Exception) {}
                            if (clones.none { it.pkg == clone.pkg && it.userId != clone.userId }) {
                                VsuStore.clearWebViewData(this, clone.pkg)
                                VsuStore.clearCloneConfig(this, clone.pkg)
                            }
                            VsuStore.log(this, "删除分身 ${clone.key}")
                            ui.post { refreshAll { refreshToTab(1) } }
                        }
                    }
                    10 -> vsuSheet(
                        clone.name,
                        "包名：${clone.pkg}\n模式：${if (mode == VsuStore.MODE_ROOT) "Root" else "干净"}\n" +
                            "su 策略：${suPolicyText(clone.pkg)}\n" +
                            "XP 模块：${VsuStore.xpEnabled(this, clone.pkg).joinToString().ifBlank { "无" }}",
                        buttons = listOf(Triple("确定", true) {})
                    )
                }
        }
    }

    /** 管理器模式：Root 模式 + su 默认允许。XP 作用域不自动包含，手动勾选才注入。 */
    private fun applyManagerMode(pkg: String, on: Boolean) {
        VsuStore.setManager(this, pkg, on)
        if (on) {
            // 管理器分身不能被禁用状态拦住打不开
            VsuStore.setDisabled(this, pkg, false)
            VsuStore.setMode(this, pkg, VsuStore.MODE_ROOT)
            VsuStore.setSuPolicy(this, pkg, "allow")
            // v0.1.5：模块作用域完全手动勾选，管理器分身不自动进任何作用域
        }
        VsuStore.log(this, "管理器模式 $pkg -> $on")
    }

    private fun suPolicyText(pkg: String) = when (VsuStore.suPolicy(this, pkg)) {
        "allow" -> "始终允许"
        "deny" -> "始终拒绝"
        else -> "每次询问"
    }

    private fun activationLabel() =
        if (VsuStore.activationMode(this) == VsuStore.ACT_GKI) "GKI" else "LKM"

    /** 激活模式选择卡：LKM / GKI，默认 LKM，切换后重启管理器分身生效。 */
    private fun activationCard(): LinearLayout {
        val card = card()
        card.addView(cardTitle("激活模式 · 当前 ${activationLabel()}"))
        card.addView(subText(
            "切换后重启管理器分身生效。"
        ))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        for ((label, mode) in listOf(
            "LKM 模式" to VsuStore.ACT_LKM, "GKI 模式" to VsuStore.ACT_GKI
        )) {
            val selected = VsuStore.activationMode(this) == mode
            row.addView(Button(this).apply {
                text = if (selected) "● $label" else label
                setTextColor(if (selected) Color.WHITE else TEXT)
                background = GradientDrawable().apply {
                    setColor(if (selected) ACCENT else CARD2)
                    cornerRadius = dp(12).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                    if (mode == VsuStore.ACT_GKI) leftMargin = dp(10)
                }
                setOnClickListener {
                    VsuStore.setActivationMode(this@VsuMainActivity, mode)
                    restartAllClones()
                    toast("已切换为 $label，管理器分身已自动重启（数据保留）")
                    refreshAll { showTab(currentTab) }
                }
            })
        }
        card.addView(row)
        return card
    }

    private fun suPolicyDialog(clone: CloneApp) {
        val options = arrayOf("每次询问", "始终允许", "始终拒绝")
        val values = arrayOf("ask", "allow", "deny")
        val current = values.indexOf(VsuStore.suPolicy(this, clone.pkg)).coerceAtLeast(0)
        vsuSheet(
            "su 授权策略 · ${clone.name}",
            items = options.toList(), singleChecked = current
        ) { which, _ ->
            VsuStore.setSuPolicy(this, clone.pkg, values[which])
            syncClone(clone.pkg)
            toast("已设置为${options[which]}")
        }
    }

    private fun xpEnableDialog(clone: CloneApp) {
        val enabled = VsuStore.xpModulesForClone(this, clone.pkg)
        val names = mutableListOf<String>()
        val pkgs = mutableListOf<String>()
        for (m in xpModules) {
            names.add("${m.name}（${m.packageName}）")
            pkgs.add(m.packageName)
        }
        val checked = pkgs.map { enabled.contains(it) }.toBooleanArray()
        vsuSheet(
            "为「${clone.name}」启用 XP 模块",
            items = names, checked = checked, multiChoice = true,
            buttons = listOf(
                Triple("取消", false) {},
                Triple("保存", true) {
                    val selected = pkgs.filterIndexed { i, _ -> checked[i] }.toSet()
                    VsuStore.setXpEnabled(this, clone.pkg, selected)
                    restartClone(clone.pkg)
                    toast("已保存，分身已自动重启（数据保留，无需清数据）")
                    refreshAll { refreshToTab(1) }
                }
            )
        ) { _, _ -> }
    }

    // ---------- 模块页（仅 XP 模块） ----------
    private fun modulesPage(direct: Boolean = false): View {
        val (scroll, col) = scrollPage("模块", "XP 模块 · 点击模块设置作用域", direct)
        if (direct) col.addView(actionButton("← 返回桌面") { refreshAll { showDesktop() } })
        val xpCard = card()
        xpCard.addView(cardTitle("XP 模块（自动识别 ${xpModules.size} 个）"))
        xpCard.addView(subText("点击模块，勾选要注入的分身。"))
        xpCard.addView(actionButton("同步模块配置（规则/开关）", primary = true) {
            toast("正在同步模块配置…")
            io.execute {
                val lines = xpModules.map { mod ->
                    "${mod.name}：${VsuStore.syncModuleConfig(this, mod.packageName)}"
                }
                ui.post {
                    vsuSheet(
                        "模块配置同步结果",
                        if (lines.isEmpty()) "没有识别到 XP 模块"
                        else lines.joinToString("\n\n") +
                            "\n\n同步后自动重启目标分身生效（数据保留）。未同步到的模块，" +
                            "请先把它克隆进沙盒并在沙盒内设置规则。",
                        buttons = listOf(Triple("知道了", true) {})
                    )
                }
            }
        })
        xpCard.addView(actionButton("导入模块 APK") { pickFile(REQ_XP_IMPORT) })
        xpCard.addView(actionButton("重置全部作用域（清空手动勾选）") {
            confirm("重置作用域", "清空全部模块的作用域勾选？之后需重新手动勾选。") {
                VsuStore.resetAllXpScopes(this)
                restartAllClones()
                toast("作用域已全部重置，分身已自动重启（数据保留）")
                refreshAll { refreshToTab(2) }
            }
        })
        col.addView(xpCard)

        // 日志改单独页面全屏查看，不再嵌在模块页底部
        val logCard = card()
        logCard.addView(cardTitle("日志"))
        logCard.addView(subText("在日志页查看，可筛选和复制。"))
        logCard.addView(actionButton("打开日志页") { showLogPage("XP") })
        col.addView(logCard)

        if (xpModules.isEmpty()) {
            val empty = card()
            empty.addView(subText("本机未识别到 XP 模块，可手动导入模块 APK。"))
            col.addView(empty)
        }
        for (mod in xpModules) {
            val scope = effectiveScope(mod.packageName, mod.scope)
            val declared = if (mod.scope.isEmpty()) "未声明推荐作用域"
            else "推荐作用域：${mod.scope.joinToString()}"
            col.addView(appRow(
                mod.name,
                "${mod.packageName} · v${mod.version} · $declared",
                mod.icon,
                "作用域 ${scope.size}",
                if (scope.isEmpty()) SUB else ACCENT,
                onClick = { scopeDialog(mod.name, mod.packageName, mod.scope) }
            ))
        }
        return scroll
    }

    /** 模块当前生效作用域：仅用户手动勾选，未设置默认为空（推荐作用域仅供参考）。 */
    private fun effectiveScope(modulePkg: String, declared: List<String>): Set<String> {
        val user = VsuStore.xpScope(this, modulePkg) ?: emptySet()
        val clonePkgs = clones.map { it.pkg }.toSet()
        return user.intersect(clonePkgs)
    }

    /** 作用域选择：勾选哪些分身注入该模块，持久化到 scope.<modulePkg>。 */
    private fun scopeDialog(moduleName: String, modulePkg: String, declared: List<String>) {
        if (clones.isEmpty()) {
            toast("还没有分身，先去「分身」页克隆应用")
            return
        }
        val current = effectiveScope(modulePkg, declared)
        val names = clones.map { "${it.name}（${it.pkg}）" }
        val checked = clones.map { it.pkg in current }.toBooleanArray()
        vsuSheet(
            "作用域 · $moduleName",
            "勾选要注入的分身后保存。模块规则需先克隆模块进沙盒设置，再回模块页同步配置。",
            items = names, checked = checked, multiChoice = true,
            buttons = listOf(
                Triple("取消", false) {},
                Triple("克隆模块", false) {
                    val host = hostApps.firstOrNull { it.pkg == modulePkg }
                    when {
                        clones.any { it.pkg == modulePkg } ->
                            toast("模块已在沙盒里，去分身页打开它设置规则，再回模块页同步配置")
                        host != null -> { cloneAsManager = false; cloneApp(host) }
                        else -> toast("本机未找到该模块应用，无法克隆")
                    }
                },
                Triple("保存", true) {
                val selected = clones.filterIndexed { i, _ -> checked[i] }
                    .map { it.pkg }.toSet()
                VsuStore.setXpScope(this, modulePkg, selected)
                xpModules.firstOrNull { it.packageName == modulePkg }?.let { mod ->
                    io.execute {
                        VsuStore.ensureModuleCopy(
                            this, mod.packageName,
                            listOf(mod.sourceDir) + mod.splitSourceDirs
                        )
                    }
                }
                restartAllClones()
                VsuStore.log(this, "XP 作用域 $modulePkg -> $selected")
                    toast("作用域已保存，分身已自动重启（数据保留，无需清数据）")
                    refreshAll { refreshToTab(2) }
                }
            )
        ) { _, _ -> }
    }

    // ---------- 独立日志页 ----------
    /**
     * 日志单独页面全屏查看：筛选 全部/KSU/XP/分身，管理器报错链路行置顶，
     * 可复制/清空/刷新。不再嵌在模块页底部被配置同步刷屏淹没。
     */
    private fun showLogPage(filter: String) {
        val (scroll, col) = scrollPage(
            "日志", "管理器报错编号行置顶；停在哪步卡在哪步", direct = true
        )
        col.addView(actionButton("← 返回") {
            if (directPage != null) showDirect(directPage!!)
            else showTab(currentTab, animate = false)
        })
        val filters = listOf("全部", "崩溃", "管理器报错", "XP", "分身")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        for (f in filters) {
            row.addView(Button(this).apply {
                text = f; textSize = 12f
                maxLines = 1; isSingleLine = true
                ellipsize = null; includeFontPadding = false
                minWidth = 0; minimumWidth = 0
                setPadding(dp(2), 0, dp(2), 0)
                setTextColor(if (f == filter) Color.WHITE else TEXT)
                background = GradientDrawable().apply {
                    setColor(if (f == filter) ACCENT else CARD2)
                    cornerRadius = dp(14).toFloat()
                }
                elevation = 0f; stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(
                    0, dp(42), if (f == "管理器报错") 1.7f else 1f
                ).apply {
                    if (f != filters.first()) leftMargin = dp(8)
                }
                setOnClickListener { showLogPage(f) }
            })
        }
        col.addView(row)
        val all = VsuStore.readLog(this).lines().filter { it.isNotBlank() }
        val ksuLines = all.filter { it.contains("管理器报错链路") || it.contains("KSU链路") }
        val crashLines = all.filter {
            it.contains("分身崩溃") || it.contains("启动失败") ||
                it.contains("启动后闪退") || it.contains("注入失败") ||
                // v0.3.7: only failed launch-monitor conclusions count
                // as crashes; 启动成功/正常退出 lines stay out.
                (it.contains("启动监测") &&
                    (it.contains("结论=静默退出") || it.contains("结论=启动后崩溃")))
        }
        val shown = when (filter) {
            "崩溃" -> crashLines
            "管理器报错" -> all.filter { it.contains("管理器报错") || it.contains("KSU") }
            "XP" -> all.filter {
                it.contains("XP") || it.contains("hook", true) || it.contains("模块")
            }
            "分身" -> all.filter {
                it.contains("分身") || it.contains("注入") || it.contains("克隆")
            }
            else -> all
        }
        if (filter == "全部" && crashLines.isNotEmpty()) {
            val crashCard = card()
            crashCard.addView(TextView(this).apply {
                text = "⚠ 崩溃记录（置顶，点上方「崩溃」筛选）"
                textSize = 15f; setTextColor(DANGER)
                typeface = Typeface.DEFAULT_BOLD
            })
            crashCard.addView(TextView(this).apply {
                text = crashLines.takeLast(20).joinToString("\n")
                textSize = 11f; setTextColor(TEXT); setTextIsSelectable(true)
                setPadding(0, dp(8), 0, 0)
            })
            crashCard.setOnClickListener { showLogPage("崩溃") }
            col.addView(crashCard)
        }
        if (filter == "全部" && ksuLines.isNotEmpty()) {
            val ksuCard = card()
            ksuCard.addView(cardTitle("管理器报错（置顶）"))
            ksuCard.addView(TextView(this).apply {
                text = ksuLines.takeLast(40).joinToString("\n")
                textSize = 11f; setTextColor(TEXT); setTextIsSelectable(true)
                setPadding(0, dp(8), 0, 0)
            })
            col.addView(ksuCard)
        }
        val logCard = card()
        logCard.addView(cardTitle("$filter 日志（${shown.size} 行）"))
        logCard.addView(TextView(this).apply {
            text = if (shown.isEmpty()) "暂无日志"
                else shown.takeLast(300).joinToString("\n")
            textSize = 11f; setTextColor(TEXT); setTextIsSelectable(true)
            setPadding(0, dp(8), 0, 0)
        })
        col.addView(logCard)
        col.addView(actionButton("复制当前筛选日志") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(
                ClipData.newPlainText("MikuSu log", shown.joinToString("\n"))
            )
            toast("复制成功")
        })
        col.addView(actionButton("刷新") { showLogPage(filter) })
        col.addView(actionButton("清空日志") {
            confirm("清空日志", "清空全部 MikuSu 日志？") {
                io.execute { VsuStore.clearLog(this) }
                ui.postDelayed({ showLogPage(filter) }, 200)
            }
        })
        showSubPage(scroll, direct = true)
    }

    // ---------- 超级用户页 ----------
    private fun superuserPage(): View {
        val (scroll, col) = scrollPage("超级用户", "虚拟 Root 授权管理（仅沙盒内）")
        val status = card()
        status.addView(TextView(this).apply {
            text = when (activationOk) {
                true -> "● 虚拟 Root 已激活 · ${activationLabel()} 模式（仅沙盒内）"
                false -> "● 激活失败 · 请重启应用重新激活"
                null -> "● 正在自动激活测试…"
            }
            textSize = 16f
            setTextColor(if (activationOk == false) DANGER else ACCENT)
            typeface = Typeface.DEFAULT_BOLD
        })
        status.addView(subText(
            "Root 模式分身可执行虚拟 su。"
        ))
        col.addView(status)
        col.addView(activationCard())


        val authCard = card()
        authCard.addView(cardTitle("Root 授权 · 以管理器为准"))
        authCard.addView(subText(
            "与克隆管理器双向同步。"
        ))
        col.addView(authCard)
        if (clones.isEmpty()) {
            val empty = card()
            empty.addView(subText("还没有分身，先去「分身」页克隆应用。"))
            col.addView(empty)
        }
        for (clone in clones) {
            val mode = VsuStore.mode(this, clone.pkg)
            val src = when (VsuStore.suPolicySource(this, clone.pkg)) {
                "manager" -> " · 管理器授权"
                "vsu" -> " · MikuSu 设置"
                else -> ""
            }
            col.addView(appRow(
                clone.name,
                "${clone.pkg} · ${if (mode == VsuStore.MODE_ROOT) "Root 模式" else "干净模式"}$src",
                clone.icon, suPolicyText(clone.pkg),
                when (VsuStore.suPolicy(this, clone.pkg)) {
                    "allow" -> ACCENT; "deny" -> DANGER; else -> WARN
                },
                onClick = { suPolicyDialog(clone) }
            ))
        }
        return scroll
    }

    // ---------- 开关行 ----------
    private fun switchRow(
        title: String, subtitle: String, checked: Boolean,
        onChange: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(20)
            elevation = 0f
            roundOutline(20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title; textSize = 15f; setTextColor(TEXT); maxLines = 1
        })
        texts.addView(TextView(this).apply {
            text = subtitle; textSize = 12f; setTextColor(SUB)
        })
        row.addView(texts)
        row.addView(Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        })
        return row
    }

    // ---------- 设置页 ----------
    private fun settingsPage(): View {
        val (scroll, col) = scrollPage("设置")
        val desktop = card()
        desktop.addView(cardTitle("桌面模式"))
        desktop.addView(subText("默认进入桌面模式。"))
        desktop.addView(actionButton("返回桌面模式", primary = true) {
            refreshAll { showDesktop() }
        })
        desktop.addView(actionButton("自定义壁纸") { pickWallpaper() })
        if (VsuStore.hasWallpaper(this)) {
            desktop.addView(actionButton("恢复默认壁纸") {
                VsuStore.clearWallpaper(this)
                wallpaperBmp = null; wallpaperDark = false
                toast("已恢复默认壁纸")
                updateWallpaperBackdrop()
                pageStale.fill(true); ensurePage(4)
            })
        }
        col.addView(desktop)

        val about = card()
        about.addView(cardTitle("关于 MikuSu"))
        about.addView(subText(
            "MikuSu 0.3.9\n沙盒分身、XP 模块与虚拟 su。"
        ))
        col.addView(about)
        col.addView(activationCard())

        val engine = card()
        engine.addView(cardTitle("沙盒设置"))
        engine.addView(subText("修改后重启生效。"))
        val loader = try { AppManager.mBlackBoxLoader } catch (_: Exception) { null }
        if (loader == null) {
            engine.addView(subText("沙盒引擎未初始化，设置暂不可用。"))
        } else {
            fun settingSwitch(
                title: String, subtitle: String,
                get: () -> Boolean, set: (Boolean) -> Unit
            ): View = switchRow(title, subtitle, try { get() } catch (_: Exception) { false }) { v ->
                try { set(v) } catch (_: Exception) {}
                VsuStore.log(this, "设置 $title -> $v")
                toast("已保存，重启 MikuSu 后生效")
            }.apply {
                background = GradientDrawable().apply {
                    setColor(CARD2); cornerRadius = dp(14).toFloat()
                }
            }
            engine.addView(settingSwitch(
                "隐藏 Root 痕迹", "隐藏 su 等特征",
                { loader.hideRoot() }, { loader.invalidHideRoot(it) }
            ))
            engine.addView(settingSwitch(
                "守护进程保活", "减少分身被回收",
                { loader.daemonEnable() }, { loader.invalidDaemonEnable(it) }
            ))
            engine.addView(settingSwitch(
                "分身走 VPN 网络", "流量经 VPN",
                { loader.useVpnNetwork() }, { loader.invalidUseVpnNetwork(it) }
            ))
            engine.addView(settingSwitch(
                "允许分身截图", "忽略防截图标记",
                { loader.disableFlagSecure() }, { loader.invalidDisableFlagSecure(it) }
            ))
            engine.addView(settingSwitch(
                "关闭引擎日志", "减少日志输出",
                { loader.noLog() }, { loader.invalidNoLog(it) }
            ))
        }
        col.addView(engine)

        val logCard = card()
        logCard.addView(cardTitle("运行日志"))
        logCard.addView(actionButton("打开日志页") { showLogPage("全部") })
        col.addView(logCard)

        val limits = card()
        limits.addView(cardTitle("已知限制"))
        limits.addView(subText(
            "虚拟 Root 仅在沙盒内有效，不能真刷写。\n" +
                "部分强检测应用可能无法运行。"
        ))
        col.addView(limits)

        val openSource = card()
        openSource.addView(cardTitle("开源声明"))
        openSource.addView(subText("MikuSu 为开源项目，源码地址："))
        openSource.addView(actionButton(
            "github.com/mikuilove1314-alt/MikuSu", textSizeSp = 14f
        ) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://github.com/mikuilove1314-alt/MikuSu")))
            } catch (_: Exception) {
                toast("无法打开链接")
            }
        })
        col.addView(openSource)
        return scroll
    }

    // ---------- 文件导入 ----------
    private fun pickFile(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, requestCode)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            REQ_XP_IMPORT -> importXpApk(uri)
            REQ_APK_IMPORT -> importCloneApk(uri)
            REQ_WALLPAPER -> importWallpaper(uri)
        }
    }

    private fun copyUriTo(uri: Uri, dest: File): Boolean = try {
        contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { input.copyTo(it) }
        }
        dest.exists() && dest.length() > 0
    } catch (e: Exception) {
        VsuStore.log(this, "文件复制失败: ${e.message}")
        false
    }

    private fun importXpApk(uri: Uri) {
        toast("正在导入模块…")
        io.execute {
            val tmp = File(cacheDir, "xp_import_${System.currentTimeMillis()}.apk")
            var ok = false
            var msg = ""
            if (copyUriTo(uri, tmp)) {
                val pi = packageManager.getPackageArchiveInfo(
                    tmp.absolutePath, android.content.pm.PackageManager.GET_META_DATA
                )
                if (pi != null) {
                    val dest = File(VsuStore.xpImportDir(this), "${pi.packageName}.apk")
                    tmp.copyTo(dest, overwrite = true)
                    ok = true
                    msg = "模块已导入：${pi.packageName}"
                    VsuStore.log(this, "导入 XP 模块 ${pi.packageName}")
                } else msg = "无法解析该 APK"
            } else msg = "文件读取失败"
            tmp.delete()
            ui.post {
                toast(msg)
                if (ok) refreshAll { refreshToTab(2) }
            }
        }
    }

    private fun importCloneApk(uri: Uri) {
        toast("正在导入并克隆…")
        io.execute {
            val tmp = File(cacheDir, "clone_import_${System.currentTimeMillis()}.apk")
            var msg = "导入失败"
            if (copyUriTo(uri, tmp)) {
                val result = try {
                    BlackBoxCore.get().installPackageAsUser(tmp, 0) // File 重载=按存储文件安装；String 重载是包名
                } catch (e: Exception) {
                    VsuStore.log(this, "APK 导入克隆失败: ${e.message}")
                    null
                }
                if (result?.success == true) {
                    syncClone(result.packageName)
                    awaitCloneOnDesktop(result.packageName, 0)
                    msg = "克隆成功：${result.packageName}"
                } else msg = "克隆失败：${result?.msg ?: "未知错误"}"
            }
            tmp.delete()
            ui.post {
                if (msg.startsWith("克隆失败") || msg == "导入失败") {
                    refreshAll { refreshToTab(1) }
                    errorDialog("导入克隆失败", "$msg\n\n完整日志在设置页「MikuSu 日志」，可一并回传。")
                } else {
                    toast(msg)
                    pageStale.fill(true)
                    showDesktop()
                }
            }
        }
    }

    /** 标准设置齿轮：8 个齿 + 圆环 + 中心孔，ACCENT 色描边填充。 */
    private inner class GearView(ctx: android.content.Context, gearColor: Int = ACCENT) : View(ctx) {
        private val paint = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = gearColor
            style = android.graphics.Paint.Style.FILL
        }
        private val holePaint = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.FILL
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f * 0.62f
            // 8 个齿
            val toothW = r * 0.34f
            val toothH = r * 0.42f
            for (i in 0 until 8) {
                canvas.save()
                canvas.rotate(i * 45f, cx, cy)
                canvas.drawRoundRect(
                    cx - toothW / 2, cy - r - toothH * 0.55f,
                    cx + toothW / 2, cy - r + toothH * 0.45f,
                    toothW * 0.35f, toothW * 0.35f, paint
                )
                canvas.restore()
            }
            canvas.drawCircle(cx, cy, r, paint)
            canvas.drawCircle(cx, cy, r * 0.42f, holePaint)
        }
    }
}
