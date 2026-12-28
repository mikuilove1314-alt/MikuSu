package top.niunaijun.blackbox.utils;

import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import java.util.List;

/**
 * v0.3.7: MikuSu posts no notification at all, ever.
 *
 * <p>The user asked to eradicate the notification outright. No MikuSu
 * service is a foreground service any more (Daemon /
 * Proxy / VPN are plain background services kept alive by binding and
 * START_STICKY), so nothing here builds or posts a notification and no
 * channel is ever created. The only job left is cleanup: cancel every
 * leftover MikuSu notification and delete every leftover MikuSu channel
 * (including the v0.3.6 silent {@code mikusu_silent_v4} channel and the
 * v0.3.5 "MikuSu \u6b63\u5728\u8fd0\u884c" channel).
 *
 * <p>Clone apps keep their own notifications: their channels carry the
 * {@code @black-} suffix added by BNotificationManagerService, and those
 * channels / active notifications are left untouched.
 */
public final class NotificationIcons {
    private NotificationIcons() {}

    /** Leftover silent channel from v0.3.6; deleted, never recreated. */
    public static final String CHANNEL_ID = "mikusu_silent_v4";
    public static final String CHANNEL_NAME = "MikuSu";
    /** "MKSU" \u2014 id used by every MikuSu keep-alive notification so far. */
    public static final int NOTIFICATION_ID = 0x4D4B5355;
    public static final String TITLE = "";
    public static final String DEFAULT_TEXT = "";

    private static boolean isCloneChannel(String id) {
        return id != null && (id.contains("@black-") || id.contains("@black-group-"));
    }

    private static String[] oldChannelIds(Context context) {
        String pkg = context.getPackageName();
        return new String[]{
                CHANNEL_ID,
                "blackbox_daemon_channel",
                "mikusu_daemon_channel_v2",
                "mikusu_running_v3",
                "blackbox_main",
                "blackbox_background",
                
                pkg + ".mikusu_proxy_v2",
                pkg + ".blackbox_core",
                "BlackBoxVPN",
                "sandbox_session",
                "mikusu_session_v2",
        };
    }

    private static int[] oldNotificationIds(Context context) {
        return new int[]{
                NOTIFICATION_ID,
                context.getPackageName().hashCode(), // daemon + proxy
                0x5653,
                0x5A4D,                              // sandbox session
                1001,                                // VPN
                9999,                                // log upload
        };
    }

    /**
     * Cancel every MikuSu notification and delete every MikuSu channel.
     * Clone-app channels (``@black-`` suffix) are preserved. Safe to call
     * from every process start; creates nothing.
     */
    public static void purgeAll(Context context) {
        try {
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            for (int id : oldNotificationIds(context)) {
                try { nm.cancel(id); } catch (Throwable ignored) {}
            }
            // Any other active notification not belonging to a clone app
            // is a leftover of ours: cancel it too.
            try {
                StatusBarNotification[] active = nm.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) {
                        String channelId = null;
                        try {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                                    && sbn.getNotification() != null) {
                                channelId = sbn.getNotification().getChannelId();
                            }
                        } catch (Throwable ignored) {}
                        if (!isCloneChannel(channelId)) {
                            try { nm.cancel(sbn.getTag(), sbn.getId()); }
                            catch (Throwable ignored) {}
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                for (String old : oldChannelIds(context)) {
                    try { nm.deleteNotificationChannel(old); } catch (Throwable ignored) {}
                }
                try {
                    List<NotificationChannel> channels = nm.getNotificationChannels();
                    if (channels != null) {
                        for (NotificationChannel channel : channels) {
                            if (!isCloneChannel(channel.getId())) {
                                try { nm.deleteNotificationChannel(channel.getId()); }
                                catch (Throwable ignored) {}
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                try {
                    List<NotificationChannelGroup> groups = nm.getNotificationChannelGroups();
                    if (groups != null) {
                        for (NotificationChannelGroup group : groups) {
                            if (!isCloneChannel(group.getId())) {
                                try { nm.deleteNotificationChannelGroup(group.getId()); }
                                catch (Throwable ignored) {}
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    /** Kept for call-site compatibility; now only purges, creates nothing. */
    public static void ensureChannel(Context context) {
        purgeAll(context);
    }
}
