package top.niunaijun.blackbox.core;

import android.util.Log;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

public class CrashHandler implements Thread.UncaughtExceptionHandler {
    private final Thread.UncaughtExceptionHandler mDefaultHandler;
    private static volatile boolean installed;
    private static final ThreadLocal<Boolean> handling = new ThreadLocal<>();

    public static synchronized void create() {
        if (installed) return;
        installed = true;
        new CrashHandler();
    }

    public CrashHandler() {
        mDefaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(this);
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        if (Boolean.TRUE.equals(handling.get())) {
            if (mDefaultHandler != null) mDefaultHandler.uncaughtException(t, e);
            return;
        }
        handling.set(Boolean.TRUE);
        try {
            String pkg = null;
            try { pkg = BActivityThread.getAppPackageName(); } catch (Throwable ignored) {}
            if (pkg == null) pkg = "unknown";
            String stack = Log.getStackTraceString(e);
            if (stack.length() > 1500) stack = stack.substring(0, 1500);
            EarlyLog.log("分身崩溃 " + pkg + " 线程=" + t.getName() + " "
                    + e.getClass().getName() + ": " + e.getMessage() + "\n" + stack);
        } catch (Throwable ignored) {
        } finally {
            handling.remove();
        }
        try {
            if (BlackBoxCore.get().getExceptionHandler() != null) {
                BlackBoxCore.get().getExceptionHandler().uncaughtException(t, e);
            }
        } catch (Throwable ignored) {
        }
        if (mDefaultHandler != null) mDefaultHandler.uncaughtException(t, e);
    }
}
