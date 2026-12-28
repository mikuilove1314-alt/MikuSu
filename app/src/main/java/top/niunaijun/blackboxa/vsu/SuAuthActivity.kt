package top.niunaijun.blackboxa.vsu

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/** 虚拟 su 授权弹窗：由 su 脚本通过 am start 拉起，结果写回轮询文件。 */
class SuAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pkg = intent.getStringExtra("pkg") ?: "unknown"
        val token = intent.getStringExtra("token") ?: ""
        val cmd = intent.getStringExtra("cmd") ?: ""
        val appName = try {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        } catch (_: Exception) { pkg }

        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(dp(28), dp(28), dp(28), dp(28))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1C1F26"))
                cornerRadius = dp(20).toFloat()
            }
            setPadding(dp(24), dp(24), dp(24), dp(20))
        }
        card.addView(TextView(this).apply {
            text = "超级用户请求"
            textSize = 20f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = "「$appName」正在请求虚拟 Root 权限（仅沙盒内有效）\n包名：$pkg" +
                if (cmd.isNotBlank()) "\n命令：$cmd" else ""
            textSize = 14f
            setTextColor(Color.parseColor("#B8BDC9"))
            setPadding(0, dp(12), 0, dp(20))
        })

        fun finishWith(result: String, remember: Boolean) {
            if (remember) {
                VsuStore.setSuPolicy(this, pkg, if (result == "allow") "allow" else "deny")
                VsuStore.syncToClone(this, pkg, null)
            }
            try {
                File(VsuStore.suReqDir(this), "$token.result").writeText(result)
            } catch (_: Exception) {
            }
            VsuStore.log(this, "su 授权 $pkg -> $result${if (remember) "（记住）" else ""}")
            finish()
        }

        fun btn(text: String, bg: String, fg: String, action: () -> Unit) = Button(this).apply {
            this.text = text
            setTextColor(Color.parseColor(fg))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bg)); cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { bottomMargin = dp(10) }
            setOnClickListener { action() }
        }

        card.addView(btn("允许并记住", "#3DDC84", "#0B1F14") { finishWith("allow", true) })
        card.addView(btn("仅本次允许", "#2A2F3A", "#FFFFFF") { finishWith("allow", false) })
        card.addView(btn("拒绝并记住", "#2A2F3A", "#FF8A80") { finishWith("deny", true) })
        card.addView(btn("仅本次拒绝", "#2A2F3A", "#B8BDC9") { finishWith("deny", false) })

        root.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        setContentView(root)
    }
}
