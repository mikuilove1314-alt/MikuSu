package top.niunaijun.blackbox.core.system;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.util.Log;

/**
 * v0.3.7: plain background service, never a foreground service.
 *
 * <p>The user asked to eradicate the keep-alive notification, so this
 * service no longer calls {@code startForeground} and posts nothing.
 * The {@code :black} server process is kept alive instead by
 * START_STICKY plus a long-lived binding held by every MikuSu process
 * ({@link #bindKeepAlive(Context)}); a bound service raises the process
 * importance while any client process is alive. Trade-off: without a
 * foreground service the system may kill the process sooner under
 * memory pressure / aggressive OEM battery management; START_STICKY and
 * the next app/clone launch bring it back.
 */
public class DaemonService extends Service {
    public static final String TAG = "DaemonService";
    public static final String OLD_CHANNEL_ID = "blackbox_daemon_channel";

    private final IBinder binder = new Binder();

    private static ServiceConnection keepAliveConnection;
    private static boolean keepAliveBound;

    /** Hold a binding to the daemon so its process stays important. */
    public static synchronized void bindKeepAlive(Context context) {
        if (context == null || keepAliveBound) return;
        try {
            Context app = context.getApplicationContext();
            if (keepAliveConnection == null) {
                keepAliveConnection = new ServiceConnection() {
                    @Override
                    public void onServiceConnected(ComponentName name, IBinder service) {
                        Log.d(TAG, "keep-alive bound");
                    }

                    @Override
                    public void onServiceDisconnected(ComponentName name) {
                        synchronized (DaemonService.class) {
                            keepAliveBound = false;
                        }
                        Log.w(TAG, "keep-alive disconnected");
                    }
                };
            }
            Intent intent = new Intent(app, DaemonService.class);
            keepAliveBound = app.bindService(intent, keepAliveConnection,
                    Context.BIND_AUTO_CREATE);
            Log.d(TAG, "bindKeepAlive -> " + keepAliveBound);
        } catch (Throwable t) {
            keepAliveBound = false;
            Log.w(TAG, "bindKeepAlive failed: " + t.getMessage());
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "DaemonService onCreate (background, no notification)");
        top.niunaijun.blackbox.utils.NotificationIcons.purgeAll(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "DaemonService onStartCommand");
        try {
            Intent innerIntent = new Intent(this, DaemonInnerService.class);
            startService(innerIntent);
        } catch (Throwable t) {
            // Background-start restrictions may reject the inner start;
            // the outer sticky service + binding already keep :black up.
            Log.w(TAG, "inner service start skipped: " + t.getMessage());
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "DaemonService onDestroy");
        super.onDestroy();
    }

    public static class DaemonInnerService extends Service {
        private final IBinder binder = new Binder();

        @Override
        public void onCreate() {
            Log.i(TAG, "DaemonInnerService -> onCreate");
            super.onCreate();
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            Log.i(TAG, "DaemonInnerService -> onStartCommand");
            stopSelf();
            return START_NOT_STICKY;
        }

        @Override
        public IBinder onBind(Intent intent) {
            return binder;
        }

        @Override
        public void onDestroy() {
            Log.i(TAG, "DaemonInnerService -> onDestroy");
            super.onDestroy();
        }
    }
}
