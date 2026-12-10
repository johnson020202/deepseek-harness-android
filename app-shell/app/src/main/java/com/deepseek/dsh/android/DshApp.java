package com.deepseek.dsh.android;

import android.app.Application;
import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 进程级入口：保存上下文，并把未捕获异常落到 files/crash.log，方便真机排错。 */
public final class DshApp extends Application {
    private static volatile Context context;

    static Context get() { return context; }

    @Override public void onCreate() {
        super.onCreate();
        context = getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                File log = new File(getFilesDir(), "crash.log");
                StringWriter writer = new StringWriter();
                throwable.printStackTrace(new PrintWriter(writer));
                try (FileWriter out = new FileWriter(log, true)) {
                    out.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
                    out.write("  " + thread.getName() + "\n");
                    out.write(writer.toString());
                    out.write("\n\n");
                }
            } catch (Throwable ignored) {}
            if (previous != null) previous.uncaughtException(thread, throwable);
        });
    }
}
