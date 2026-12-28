package top.niunaijun.blackbox.core;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * 进程早期日志：Application 创建/Provider 安装之前 VSu 注入还没跑，
 * MT 类应用在此阶段静默死亡时靠这里把每一步写进 MikuSu 日志文件。
 */
public final class EarlyLog {
    private EarlyLog() {}

    public static synchronized void log(String message) {
        try {
            Log.i("MikuSu-Early", message);
            Context ctx = BlackBoxCore.getContext();
            if (ctx == null) return;
            File dir = new File(ctx.getFilesDir(), "vsu");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "vsu.log");
            if (f.exists() && f.length() > 512 * 1024) {
                try (FileWriter w = new FileWriter(f, false)) { w.write(""); }
            }
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(ts + " " + message + "\n");
            }
        } catch (Throwable ignored) {
        }
    }
}
