package top.niunaijun.blackboxa.vsu

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs

/**
 * 手机桌面图标网格（v0.2.7 重做）：4 列 × 多行槽位布局。
 *
 * v0.2.6 拖动没效果的根因：
 * 1. 目标槽位被 clamp 到已有图标数内，单图标时 target 恒为 0，
 *    松手必然弹回原位，看起来「拖不动」；
 * 2. 长按判定前只要手指移动超过阈值就取消长按，用户按住就拖时
 *    拖动永远不触发。
 *
 * 现在每个图标占一个固定槽位（可留空位），长按抬起后拖到任意
 * 槽位（空格直接落位、占用则交换并动画让位），松手落位并回调
 * 持久化槽位。长按前移动不取消判定（桌面无滚动冲突）。
 * 长按不拖松手出菜单，点击启动，互不冲突。
 */
class DesktopGridView(
    ctx: Context,
    private val cols: Int = 4,
    private val rows: Int = 5,
    private val onSlotsChanged: (Map<String, Int>) -> Unit
) : ViewGroup(ctx) {

    class Item(
        val key: String,
        val view: View,
        var slot: Int,
        val onClick: () -> Unit,
        val onMenu: (() -> Unit)?
    )

    private val items = mutableListOf<Item>()
    private val density = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private var dragItem: Item? = null
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var longPressed = false
    private var moved = false
    private var swiping = false
    private var downItem: Item? = null
    private val handler = Handler(Looper.getMainLooper())
    private var longPressRunnable: Runnable? = null
    /** 点击桌面空白（无图标槽位）回调：用于明确收起侧边栏。 */
    var onBlankTap: (() -> Unit)? = null
    /** 水平滑动翻页回调：-1 上一页，+1 下一页（v0.4.5 桌面分页）。 */
    var onSwipePage: ((Int) -> Unit)? = null

    init {
        // 拖动时图标可越出网格边界，不被父级裁剪
        clipChildren = false
        clipToPadding = false
    }

    fun setItems(list: List<Item>) {
        items.clear(); items.addAll(list)
        removeAllViews()
        for (item in items) addView(item.view)
        requestLayout()
    }

    private fun cellW(): Int = if (width > 0) width / cols else dp(84)
    private fun cellH(): Int =
        if (height > 0) height / rows else dp(96)
    private fun slotX(slot: Int) = (slot % cols) * cellW()
    private fun slotY(slot: Int) = (slot / cols) * cellH()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val h = if (hMode == MeasureSpec.UNSPECIFIED) rows * dp(96) else hSize
        val cw = if (w > 0) w / cols else dp(84)
        val ch = if (h > 0) h / rows else dp(96)
        for (item in items) {
            item.view.measure(
                MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY)
            )
        }
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (item in items) {
            if (item === dragItem) continue
            val x = slotX(item.slot); val y = slotY(item.slot)
            item.view.layout(x, y, x + cellW(), y + cellH())
            item.view.translationX = 0f
            item.view.translationY = 0f
        }
    }

    /** 触点所在槽位（不 clamp 到图标数，空格也是合法落点）。 */
    private fun slotAt(x: Float, y: Float): Int {
        val col = (x / cellW()).toInt().coerceIn(0, cols - 1)
        val row = (y / cellH()).toInt().coerceIn(0, rows - 1)
        return row * cols + col
    }

    private fun itemAtSlot(slot: Int): Item? = items.firstOrNull { it.slot == slot }

    /** 其他图标动画让位到各自槽位。 */
    private fun animateOthers() {
        for (item in items) {
            if (item === dragItem) continue
            val targetX = slotX(item.slot) - item.view.left
            val targetY = slotY(item.slot) - item.view.top
            item.view.animate()
                .translationX(targetX.toFloat())
                .translationY(targetY.toFloat())
                .setDuration(180)
                .start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // 网格统一处理触摸（点击/长按菜单/拖动），子图标不抢事件
        return true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y; lastX = ev.x; lastY = ev.y
                moved = false; longPressed = false; swiping = false
                translationX = 0f
                downItem = itemAtSlot(slotAt(ev.x, ev.y))
                parent?.requestDisallowInterceptTouchEvent(true)
                longPressRunnable?.let { handler.removeCallbacks(it) }
                val item = downItem ?: return true
                val r = Runnable {
                    longPressed = true
                    dragItem = item
                    item.view.bringToFront()
                    item.view.animate().scaleX(1.15f).scaleY(1.15f)
                        .setDuration(150).start()
                    performHapticFeedback(
                        android.view.HapticFeedbackConstants.LONG_PRESS
                    )
                }
                longPressRunnable = r
                handler.postDelayed(r, 320)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX; val dy = ev.y - downY
                if (abs(dx) > dp(8) || abs(dy) > dp(8)) {
                    // v0.2.7：长按判定前移动不取消——桌面没有滚动冲突，
                    // 按住就拖也能在长按触发后直接跟手
                    moved = true
                }
                // v0.4.6：横向滑动优先翻页——长按触发前横移超阈值就取消
                // 长按判定并进入翻页跟手，旧逻辑滑动稍慢就被长按拖动吞掉，
                // 桌面页切不过去。图标上起手滑动同样翻页。
                if (!longPressed && !swiping &&
                    abs(dx) > dp(18) && abs(dx) > abs(dy) * 1.4f
                ) {
                    swiping = true
                    longPressRunnable?.let { handler.removeCallbacks(it) }
                }
                if (swiping) {
                    translationX = dx.coerceIn(-width * 0.6f, width * 0.6f)
                    lastX = ev.x; lastY = ev.y
                    return true
                }
                val item = dragItem
                if (longPressed && item != null) {
                    val dv = item.view
                    dv.translationX += ev.x - lastX
                    dv.translationY += ev.y - lastY
                    val centerX = dv.left + dv.translationX + cellW() / 2f
                    val centerY = dv.top + dv.translationY + cellH() / 2f
                    val target = slotAt(centerX, centerY)
                    if (target != item.slot) {
                        val other = itemAtSlot(target)
                        val from = item.slot
                        item.slot = target
                        // 目标被占用则交换，空格直接落位
                        other?.slot = from
                        animateOthers()
                    }
                }
                lastX = ev.x; lastY = ev.y
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                longPressRunnable?.let { handler.removeCallbacks(it) }
                if (swiping) {
                    swiping = false
                    val dx = ev.x - downX
                    if (ev.actionMasked == MotionEvent.ACTION_UP && abs(dx) > dp(48)) {
                        // 翻页：回调重建桌面到目标页（带滑入动画）
                        onSwipePage?.invoke(if (dx < 0) 1 else -1)
                    } else {
                        animate().translationX(0f).setDuration(180).start()
                    }
                    downItem = null
                    return true
                }
                val item = downItem
                val drag = dragItem
                if (longPressed && drag != null && item != null) {
                    val dv = drag.view
                    val tx = slotX(drag.slot) - dv.left
                    val ty = slotY(drag.slot) - dv.top
                    dv.animate()
                        .translationX(tx.toFloat()).translationY(ty.toFloat())
                        .scaleX(1f).scaleY(1f)
                        .setDuration(200)
                        .withEndAction {
                            dragItem = null
                            requestLayout()
                        }
                        .start()
                    if (moved) {
                        onSlotsChanged(items.associate { it.key to it.slot })
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        // 长按未拖动：出菜单
                        item.onMenu?.invoke()
                    }
                } else if (ev.actionMasked == MotionEvent.ACTION_UP &&
                    abs(ev.x - downX) > dp(56) && abs(ev.x - downX) > abs(ev.y - downY) * 1.5f
                ) {
                    // 水平滑动翻页（圆点之外的主要切换方式）
                    onSwipePage?.invoke(if (ev.x < downX) 1 else -1)
                } else if (!moved && ev.actionMasked == MotionEvent.ACTION_UP) {
                    if (item != null) item.onClick.invoke()
                    else onBlankTap?.invoke()
                }
                downItem = null
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}
