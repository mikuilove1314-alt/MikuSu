package top.niunaijun.blackboxa.view.launcher

import android.content.Context
import top.niunaijun.blackbox.utils.NotificationIcons

/**
 * v0.3.6: the user asked to delete the notification outright. Running a
 * sandbox app no longer posts or updates any notification; both entry
 * points only purge the old MikuSu notifications/channels.
 */
object SandboxSessionNotifier {

    fun show(context: Context, appLabel: String) {
        try {
            NotificationIcons.purgeAll(context)
        } catch (t: Throwable) {
        }
    }

    fun cancel(context: Context) {
        try {
            NotificationIcons.purgeAll(context)
        } catch (t: Throwable) {
        }
    }
}
