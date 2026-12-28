package top.niunaijun.blackboxa.vsu

import android.app.Activity
import android.os.Bundle
import java.io.File
import top.niunaijun.blackbox.BlackBoxCore

/**
 * 管理器分身的管理操作执行端：由虚拟 shell 的 pm/am 脚本通过 am start 拉起，
 * 在宿主进程执行对其他分身的管理（force-stop/clear/enable/disable/launch/uninstall），
 * 结果写回轮询文件。仅管理器模式分身与 KSU 管理器可调用，仅沙盒内有效。
 */
class VsuMgmtActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val op = intent.getStringExtra("op") ?: ""
        val pkg = intent.getStringExtra("pkg") ?: ""
        val from = intent.getStringExtra("from") ?: ""
        val token = intent.getStringExtra("token") ?: ""
        Thread {
            var result = "Success"
            try {
                // 仅管理器模式 + Root 模式分身可管理其他应用；
                // 干净模式（哪怕是 KSU 管理器包名）不给任何 root 能力
                val allowed = VsuStore.isManager(this, from) &&
                    VsuStore.mode(this, from) == VsuStore.MODE_ROOT
                if (!allowed) {
                    result = "Failure [VSu: 仅管理器模式分身可管理其他应用]"
                } else if (pkg.isBlank()) {
                    result = "Failure [VSu: 缺少包名]"
                } else {
                    val core = BlackBoxCore.get()
                    when (op) {
                        // 授权以管理器为准：管理器内开关 root 经 ksud profile
                        // 命令同步到 VSu su 策略，su 脚本按策略放行/拒绝。
                        "su-allow" -> {
                            VsuStore.setSuPolicyFromManager(this, pkg, true, from)
                            VsuStore.syncToClone(this, pkg, null)
                        }
                        "su-deny" -> {
                            VsuStore.setSuPolicyFromManager(this, pkg, false, from)
                            VsuStore.syncToClone(this, pkg, null)
                        }
                        "su-ask" -> {
                            VsuStore.setSuPolicy(this, pkg, "ask", "manager")
                            VsuStore.syncToClone(this, pkg, null)
                        }
                        "force-stop" -> core.stopPackage(pkg, 0)
                        "clear" -> core.clearPackage(pkg, 0)
                        "launch" -> if (!core.launchApk(pkg, 0))
                            result = "Failure [VSu: 启动失败]"
                        "enable" -> VsuStore.setDisabled(this, pkg, false)
                        "disable" -> {
                            VsuStore.setDisabled(this, pkg, true)
                            core.stopPackage(pkg, 0)
                        }
                        "uninstall" -> core.uninstallPackageAsUser(pkg, 0)
                        else -> result = "Failure [VSu: 不支持的操作 $op]"
                    }
                }
                VsuStore.log(this, "管理器操作 from=$from op=$op pkg=$pkg -> $result")
            } catch (e: Exception) {
                result = "Failure [VSu: ${e.message}]"
                VsuStore.log(this, "管理器操作失败 from=$from op=$op pkg=$pkg: ${e.message}")
            }
            try {
                if (token.isNotBlank()) {
                    File(VsuStore.suReqDir(this), "$token.result").writeText(result + "\n")
                }
            } catch (_: Exception) {
            }
            runOnUiThread { finish() }
        }.start()
    }
}
