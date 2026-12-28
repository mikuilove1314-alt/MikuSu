package top.niunaijun.blackboxa.vsu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.drawable.GradientDrawable
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.graphics.Outline
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

/*
 * Liquid glass bottom tabs, ported to Android Views from
 * Kyant0/AndroidLiquidGlass (https://github.com/Kyant0/AndroidLiquidGlass),
 * Apache License 2.0. Ported pieces:
 *  - LiquidBottomTabs layout/effect parameters (64dp capsule, 4dp padding,
 *    56dp indicator, container #FAFAFA @ 0.4, accent #0088FF)
 *  - backdrop effects chain: vibrancy (saturation 1.5) -> blur 3dp ->
 *    lens refraction 24dp/24dp; indicator lens 10dp/14dp * pressProgress
 *    with chromatic aberration (dispersion shader below)
 *  - RoundedRect refraction / dispersion / highlight AGSL shaders
 *    (internal/Shaders.kt of the upstream project, Apache-2.0)
 *  - DampedDragAnimation spring specs (value spring stiffness 1000,
 *    press 1000, scaleX 0.6/250, scaleY 0.7/250, pressed scale 78/56,
 *    velocity deformation) and InteractiveHighlight radial shader
 * The upstream is Jetpack Compose; this is a Views re-implementation of
 * the same algorithms so it can run inside VSu's existing UI.
 */

/** AGSL rounded-rect SDF, from upstream Shaders.kt (Apache-2.0). */
private const val ROUNDED_RECT_SDF = """
float radiusAt(float2 centeredCoord, float4 radii) {
    if (centeredCoord.x >= 0.0) {
        if (centeredCoord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (centeredCoord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}
float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}
float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}
"""

/** Upstream RoundedRectRefractionShaderString (Apache-2.0). */
private const val REFRACTION_SHADER = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
$ROUNDED_RECT_SDF
float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    return content.eval(refractedCoord);
}
"""

/** Upstream RoundedRectRefractionWithDispersionShaderString (Apache-2.0). */
private const val DISPERSION_SHADER = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;
$ROUNDED_RECT_SDF
float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;
    half4 color = half4(0.0);
    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;
    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;
    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;
    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;
    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;
    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;
    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;
    return color;
}
"""

/** Upstream DefaultHighlightShaderString (Apache-2.0). */
private const val HIGHLIGHT_SHADER = """
uniform float2 size;
uniform float4 cornerRadii;
layout(color) uniform half4 color;
uniform float angle;
uniform float falloff;
$ROUNDED_RECT_SDF
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
    float2 normal = float2(cos(angle), sin(angle));
    float d = dot(grad, normal);
    float intensity = pow(abs(d), falloff);
    return color * intensity;
}
"""

/** Upstream InteractiveHighlight radial shader (Apache-2.0). */
private const val INTERACTIVE_HIGHLIGHT_SHADER = """
uniform float2 size;
layout(color) uniform half4 color;
uniform float radius;
uniform float2 position;
half4 main(float2 coord) {
    float dist = distance(coord, position);
    float intensity = smoothstep(radius, radius * 0.5, dist);
    return color * intensity;
}
"""

/**
 * Spring integrator matching Compose spring(dampingRatio, stiffness)
 * semantics used by upstream DampedDragAnimation.
 */
class SpringFloat(
    var value: Float,
    private val dampingRatio: Float,
    private val stiffness: Float,
    private val onUpdate: (Float) -> Unit
) {
    var target: Float = value
        private set
    private var velocity = 0f
    private var running = false
    private var lastFrameNs = 0L
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNs: Long) {
            if (!running) return
            val dt = if (lastFrameNs == 0L) 1f / 60f
            else ((frameTimeNs - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.05f)
            lastFrameNs = frameTimeNs
            // Semi-implicit Euler, sub-stepped for stiff springs (1000).
            val steps = 4
            val h = dt / steps
            val damping = 2f * dampingRatio * sqrt(stiffness)
            repeat(steps) {
                val accel = -stiffness * (value - target) - damping * velocity
                velocity += accel * h
                value += velocity * h
            }
            if (abs(value - target) < 0.0005f && abs(velocity) < 0.005f) {
                value = target
                velocity = 0f
                running = false
                onUpdate(value)
                return
            }
            onUpdate(value)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun animateTo(newTarget: Float) {
        target = newTarget
        if (!running) {
            running = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun snapTo(newValue: Float) {
        value = newValue
        target = newValue
        velocity = 0f
        running = false
        onUpdate(value)
    }

    fun cancel() {
        running = false
    }
}

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

/**
 * Views port of upstream LiquidBottomTabs.
 *
 * @param onPosition continuous tab position (0..tabs-1) while dragging /
 *   springing; the host slides pages in lock-step.
 * @param onTargetPage rounded destination page changed (pre-build it).
 * @param onSettled final selected index after release / tap animation starts.
 */
class LiquidGlassNav(
    context: Context,
    private val labels: List<String>,
    private val icons: List<String>,
    private val onPosition: (Float) -> Unit,
    private val onTargetPage: (Int) -> Unit,
    private val onSettled: (Int) -> Unit
) : FrameLayout(context) {

    private fun dp(v: Float) = v * resources.displayMetrics.density
    private val tabsCount = labels.size

    // Upstream DampedDragAnimation springs.
    private val valueSpring = SpringFloat(0f, 1f, 1000f) { layoutIndicator() }
    private val pressSpring = SpringFloat(0f, 1f, 1000f) { applyPress() }
    private val scaleXSpring = SpringFloat(1f, 0.6f, 250f) { applyIndicatorScale() }
    private val scaleYSpring = SpringFloat(1f, 0.7f, 250f) { applyIndicatorScale() }
    private val velocitySpring = SpringFloat(0f, 0.5f, 300f) { applyIndicatorScale() }
    private val panelSpring = SpringFloat(0f, 1f, 300f) { applyPanelOffset() }
    private val highlightSpring = SpringFloat(0f, 0.5f, 300f) { highlightView.invalidate() }

    private var targetValue = 0f
    private var selectedIndex = 0
    private var dragging = false
    private var downX = 0f
    private var lastX = 0f
    private var lastValue = 0f
    private var lastValueTimeMs = 0L
    private var panelAccum = 0f

    private val backdropImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
    }
    private val containerOverlay = View(context).apply {
        // Upstream containerColor: #FAFAFA @ 0.4 (light theme)，
        // 另加清晰的玻璃边缘描边（用户反馈边缘要看得见）。
        background = GradientDrawable().apply {
            setColor(Color.argb(102, 250, 250, 250))
            cornerRadius = dp(32f)
            setStroke(dp(1f).toInt().coerceAtLeast(1), Color.argb(190, 255, 255, 255))
        }
    }
    /** 指示器玻璃边缘描边，随指示器一起放大凸出。 */
    private val indicatorBorder = View(context).apply {
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(28f)
            setStroke(dp(1.2f).toInt().coerceAtLeast(1), Color.argb(220, 255, 255, 255))
        }
    }
    private val highlightView = HighlightView(context)
    private val indicatorBackdrop = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        imageAlpha = 190
    }
    private val indicatorSurface = View(context)
    private val indicatorHighlight = HighlightView(context)
    private val indicator = FrameLayout(context)
    private val itemsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt())
    }
    private val iconViews = mutableListOf<TextView>()
    private val labelViews = mutableListOf<TextView>()

    private var backdropShader: RuntimeShader? = null
    private var indicatorShader: RuntimeShader? = null

    val position: Float get() = valueSpring.value
    val selected: Int get() = selectedIndex

    init {
        // 不裁剪自身：指示器按压放大（78/56）要凸出导航条上下边界，
        // 玻璃胶囊形状改由 backdrop/overlay/highlight 各自 clipToOutline。
        clipChildren = false
        clipToPadding = false
        clipToOutline = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) {
                o.setRoundRect(0, 0, v.width, v.height, v.height / 2f)
            }
        }
        elevation = dp(4f)
        val capsuleClip = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) {
                o.setRoundRect(0, 0, v.width, v.height, v.height / 2f)
            }
        }
        listOf(backdropImage, containerOverlay, highlightView).forEach {
            it.clipToOutline = true
            it.outlineProvider = capsuleClip
        }
        addView(backdropImage, LayoutParams(-1, -1))
        addView(containerOverlay, LayoutParams(-1, -1))
        // Indicator: combined backdrop slice + surface tint + highlight,
        // clipped to capsule, upstream height 56dp inside 64dp bar.
        indicator.apply {
            // backdrop 捕获为空时的兜底色，避免纯白块
            setBackgroundColor(Color.argb(140, 238, 241, 245))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, v.height / 2f)
                }
            }
            addView(indicatorBackdrop, LayoutParams(-1, -1))
            addView(indicatorSurface, LayoutParams(-1, -1))
            addView(indicatorHighlight, LayoutParams(-1, -1))
            addView(indicatorBorder, LayoutParams(-1, -1))
        }
        addView(indicator, LayoutParams(dp(64f).toInt(), dp(56f).toInt()).apply {
            gravity = Gravity.CENTER_VERTICAL
            leftMargin = dp(4f).toInt()
        })
        labels.forEachIndexed { i, label ->
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val icon = TextView(context).apply {
                text = icons[i]; textSize = 20f; gravity = Gravity.CENTER
                includeFontPadding = false
            }
            val text = TextView(context).apply {
                this.text = label; textSize = 11f; gravity = Gravity.CENTER
                includeFontPadding = false
            }
            iconViews.add(icon)
            labelViews.add(text)
            item.addView(icon)
            item.addView(text)
            itemsRow.addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
        addView(highlightView, LayoutParams(-1, -1))
        // 图标/文字永远在玻璃指示器与高光之上，按压放大不糊住图标
        itemsRow.translationZ = dp(24f)
        addView(itemsRow, LayoutParams(-1, -1))
        isClickable = true
    }

    private fun tabWidth(): Float =
        if (width <= 0) 0f else (width - dp(8f)) / tabsCount

    fun setBackdrop(bitmap: Bitmap) {
        backdropImage.setImageBitmap(bitmap)
        indicatorBackdrop.setImageBitmap(bitmap)
        // 宿主复用同一 Bitmap 每帧重绘，必须强制刷新
        backdropImage.invalidate()
        indicatorBackdrop.invalidate()
        layoutIndicatorBackdrop()
    }

    /** Snap without animation (desktop return / refresh). */
    fun snapTo(index: Int) {
        selectedIndex = index
        targetValue = index.toFloat()
        valueSpring.snapTo(index.toFloat())
        layoutIndicator()
    }

    /** Upstream animateToValue: press pulse + value spring + release. */
    fun animateTo(index: Int) {
        selectedIndex = index
        targetValue = index.toFloat()
        onTargetPage(index)
        press()
        valueSpring.animateTo(index.toFloat())
        velocitySpring.animateTo(0f)
        release()
    }

    private fun press() {
        // Upstream pressedScale = 78/56.
        pressSpring.animateTo(1f)
        highlightSpring.animateTo(1f)
        scaleXSpring.animateTo(78f / 56f)
        scaleYSpring.animateTo(78f / 56f)
    }

    private fun release() {
        pressSpring.animateTo(0f)
        highlightSpring.animateTo(0f)
        scaleXSpring.animateTo(1f)
        scaleYSpring.animateTo(1f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val tw = tabWidth()
        if (tw > 0) {
            indicator.layoutParams = LayoutParams(tw.toInt(), dp(56f).toInt()).apply {
                gravity = Gravity.CENTER_VERTICAL
                leftMargin = dp(4f).toInt()
            }
        }
        applyBackdropEffects()
        layoutIndicator()
    }

    /**
     * Backdrop chain, upstream order: vibrancy() -> blur(8dp) ->
     * lens(24dp, 24dp). RenderEffect chain applies inner first.
     */
    private fun applyBackdropEffects() {
        if (Build.VERSION.SDK_INT < 31 || width <= 0) return
        val vibrancy = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
        )
        val blur = RenderEffect.createBlurEffect(
            dp(3f), dp(3f), Shader.TileMode.CLAMP
        )
        var effect = RenderEffect.createChainEffect(blur, vibrancy)
        if (Build.VERSION.SDK_INT >= 33) {
            val shader = backdropShader ?: RuntimeShader(REFRACTION_SHADER)
                .also { backdropShader = it }
            val radius = height / 2f
            shader.setFloatUniform("size", width.toFloat(), height.toFloat())
            shader.setFloatUniform("offset", 0f, 0f)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("refractionHeight", dp(24f))
            shader.setFloatUniform("refractionAmount", -dp(24f))
            shader.setFloatUniform("depthEffect", 0f)
            effect = RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(shader, "content"), effect
            )
        }
        backdropImage.setRenderEffect(effect)
        applyIndicatorEffect()
    }

    /**
     * Indicator lens: 与导航条一致的 vibrancy+blur 打底（否则指示器是
     * 未模糊的原始浅色背景，按下像一块纯白），再叠 10dp/14dp *
     * pressProgress 折射。v0.2.3 起不用色散 shader（边缘彩虹被用户
     * 明确嫌弃），改纯折射，玻璃感保留、无彩虹。
     */
    private fun applyIndicatorEffect() {
        if (Build.VERSION.SDK_INT < 31 || indicator.width <= 0) return
        val vibrancy = RenderEffect.createColorFilterEffect(
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
        )
        val blur = RenderEffect.createBlurEffect(
            dp(3f), dp(3f), Shader.TileMode.CLAMP
        )
        var effect = RenderEffect.createChainEffect(blur, vibrancy)
        val p = pressSpring.value.coerceIn(0f, 1f)
        if (Build.VERSION.SDK_INT >= 33 && p > 0.01f) {
            val shader = indicatorShader ?: RuntimeShader(REFRACTION_SHADER)
                .also { indicatorShader = it }
            val radius = indicator.height / 2f
            shader.setFloatUniform(
                "size", indicator.width.toFloat(), indicator.height.toFloat()
            )
            shader.setFloatUniform("offset", 0f, 0f)
            shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            shader.setFloatUniform("refractionHeight", dp(10f) * p)
            shader.setFloatUniform("refractionAmount", -dp(14f) * p)
            shader.setFloatUniform("depthEffect", 0f)
            effect = RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(shader, "content"), effect
            )
        }
        indicatorBackdrop.setRenderEffect(effect)
    }

    private fun layoutIndicatorBackdrop() {
        if (width <= 0) return
        // Backdrop slice aligned with the bar: full-bar sized image shifted
        // so the part under the indicator matches the bar backdrop.
        indicatorBackdrop.layoutParams =
            LayoutParams(width, height).apply {
                leftMargin = -(dp(4f) + valueSpring.value * tabWidth()).toInt()
                topMargin = -dp(4f).toInt()
            }
    }

    private fun layoutIndicator() {
        val tw = tabWidth()
        if (tw <= 0) return
        indicator.translationX = valueSpring.value * tw
        layoutIndicatorBackdrop()
        // Velocity estimate for upstream deformation.
        val now = System.currentTimeMillis()
        if (lastValueTimeMs > 0 && now > lastValueTimeMs) {
            val vel = (valueSpring.value - lastValue) /
                ((now - lastValueTimeMs) / 1000f) / (tabsCount - 1)
            velocitySpring.animateTo(vel)
        }
        lastValue = valueSpring.value
        lastValueTimeMs = now
        updateTabStyles()
        onPosition(valueSpring.value)
        highlightView.invalidate()
    }

    private fun applyPress() {
        val p = pressSpring.value.coerceIn(0f, 1f)
        // Upstream container layerBlock scale.
        val scale = if (width > 0) lerp(1f, 1f + dp(16f) / width, p) else 1f
        scaleX = scale
        scaleY = scale
        // Upstream indicator surface: black 0.1 * (1-p) + black 0.03 * p.
        val alpha = (0.1f * (1f - p) + 0.03f * p) * 255f
        indicatorSurface.setBackgroundColor(Color.argb(alpha.toInt(), 0, 0, 0))
        indicator.elevation = 0f // 图标文字必须在指示器之上，不能用 elevation 抬升盖住
        indicatorHighlight.alpha = p
        applyIndicatorEffect()
        updateTabStyles()
    }

    private fun applyIndicatorScale() {
        // Upstream layerBlock velocity deformation.
        val velocity = velocitySpring.value / 10f
        var sx = scaleXSpring.value
        var sy = scaleYSpring.value
        sx /= 1f - (velocity * 0.75f).coerceIn(-0.2f, 0.2f)
        sy *= 1f - (velocity * 0.25f).coerceIn(-0.2f, 0.2f)
        indicator.scaleX = sx
        indicator.scaleY = sy
    }

    private fun applyPanelOffset() {
        // Upstream panelOffset: 4dp * sign(fraction) * EaseOut(|fraction|).
        if (width <= 0) return
        val fraction = (panelSpring.value / width).coerceIn(-1f, 1f)
        val eased = 1f - (1f - abs(fraction)) * (1f - abs(fraction))
        translationX = dp(4f) * fraction.sign * eased
    }

    private fun updateTabStyles() {
        val p = pressSpring.value.coerceIn(0f, 1f)
        for (i in 0 until tabsCount) {
            val proximity = (1f - abs(valueSpring.value - i)).coerceIn(0f, 1f)
            val color = blendColor(
                Color.parseColor("#8A8A8E"), Color.parseColor("#0088FF"), proximity
            )
            iconViews[i].setTextColor(color)
            labelViews[i].setTextColor(color)
            // Upstream LocalLiquidBottomTabScale: lerp(1, 1.2, pressProgress)
            // applied to the active tab content.
            val s = lerp(1f, 1.2f, p * proximity)
            iconViews[i].scaleX = s; iconViews[i].scaleY = s
            labelViews[i].scaleX = s; labelViews[i].scaleY = s
        }
    }

    private fun blendColor(from: Int, to: Int, t: Float): Int {
        fun ch(a: Int, b: Int) = (a + (b - a) * t).roundToInt()
        return Color.rgb(
            ch(Color.red(from), Color.red(to)),
            ch(Color.green(from), Color.green(to)),
            ch(Color.blue(from), Color.blue(to))
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val tw = tabWidth()
        if (tw <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                downX = event.x
                lastX = event.x
                panelAccum = 0f
                parent?.requestDisallowInterceptTouchEvent(true)
                press()
                // Jump target to touched tab; value spring damps toward it.
                targetValue = ((event.x - dp(4f)) / tw - 0.5f)
                    .coerceIn(0f, (tabsCount - 1).toFloat())
                valueSpring.animateTo(targetValue)
                onTargetPage(targetValue.roundToInt().coerceIn(0, tabsCount - 1))
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dx = event.x - lastX
                lastX = event.x
                targetValue = (targetValue + dx / tw)
                    .coerceIn(0f, (tabsCount - 1).toFloat())
                valueSpring.animateTo(targetValue)
                panelAccum += dx
                panelSpring.snapTo(panelAccum)
                onTargetPage(targetValue.roundToInt().coerceIn(0, tabsCount - 1))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                // Upstream onDragStopped: round target, spring to it,
                // panel offset springs back (stiffness 300).
                val index = targetValue.roundToInt().coerceIn(0, tabsCount - 1)
                selectedIndex = index
                targetValue = index.toFloat()
                valueSpring.animateTo(targetValue)
                panelSpring.animateTo(0f)
                release()
                onSettled(index)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        listOf(
            valueSpring, pressSpring, scaleXSpring, scaleYSpring,
            velocitySpring, panelSpring, highlightSpring
        ).forEach { it.cancel() }
    }

    /** Default highlight (45deg, falloff 1) + interactive radial highlight. */
    private inner class HighlightView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
        private var highlightShader: RuntimeShader? = null
        private var radialShader: RuntimeShader? = null

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width <= 0 || height <= 0) return
            val radius = height / 2f
            val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
            if (Build.VERSION.SDK_INT >= 33) {
                // Glass edge highlight, upstream Highlight.Default.
                val hs = highlightShader ?: RuntimeShader(HIGHLIGHT_SHADER)
                    .also { highlightShader = it }
                hs.setFloatUniform("size", width.toFloat(), height.toFloat())
                hs.setFloatUniform("cornerRadii", radius, radius, radius, radius)
                hs.setColorUniform("color", Color.argb(160, 255, 255, 255))
                hs.setFloatUniform("angle", (45.0 * Math.PI / 180.0).toFloat())
                hs.setFloatUniform("falloff", 2f)
                paint.shader = hs
                // 只描玻璃边缘高光：整面 ADD 叠加会把浅色背景冲成纯白；
                // 边缘要清晰可见（用户反馈），描边加粗提亮
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1.5f)
                val inset = paint.strokeWidth / 2f
                canvas.drawRoundRect(
                    RectF(inset, inset, width - inset, height - inset),
                    radius, radius, paint
                )
                paint.style = Paint.Style.FILL
                // Interactive highlight following the indicator (press).
                val p = highlightSpring.value.coerceIn(0f, 1f)
                if (p > 0f && this@HighlightView === highlightView) {
                    paint.shader = null
                    paint.color = Color.argb((0.03f * p * 255).toInt(), 255, 255, 255)
                    canvas.drawRoundRect(rect, radius, radius, paint)
                    val rs = radialShader
                        ?: RuntimeShader(INTERACTIVE_HIGHLIGHT_SHADER)
                            .also { radialShader = it }
                    rs.setFloatUniform("size", width.toFloat(), height.toFloat())
                    rs.setColorUniform(
                        "color",
                        Color.argb((0.06f * p * 255).toInt(), 255, 255, 255)
                    )
                    rs.setFloatUniform("radius", height * 1.5f)
                    val cx = dp(4f) + (valueSpring.value + 0.5f) * tabWidth()
                    rs.setFloatUniform(
                        "position",
                        cx.coerceIn(0f, width.toFloat()), height / 2f
                    )
                    paint.shader = rs
                    canvas.drawRoundRect(rect, radius, radius, paint)
                    paint.shader = null
                }
            } else {
                // Fallback: plain white edge highlight.
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1f)
                paint.color = Color.argb(140, 255, 255, 255)
                canvas.drawRoundRect(rect, radius, radius, paint)
                paint.style = Paint.Style.FILL
            }
        }
    }
}
