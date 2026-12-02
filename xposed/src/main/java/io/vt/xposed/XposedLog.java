package io.vt.xposed;

import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/** In-process log sink shared by the container and Xposed modules. */
public final class XposedLog {
    private static final String TAG = "VT-Xposed";
    private static final int MAX_ENTRIES = 800;
    private static final Deque<String> RING = new ArrayDeque<>();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static final Object FILE_LOCK = new Object();
    private static volatile File logFile;
    private static BufferedWriter writer;
    private static File writerFile;

    private XposedLog() {
    }

    public static void init(File dir) {
        if (dir != null && !dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        synchronized (FILE_LOCK) {
            closeWriterLocked();
            logFile = dir == null ? null : new File(dir, "xposed.log");
        }
    }

    public static void log(String message) {
        String line = TIME.format(new Date()) + "  " + message;
        Log.i(TAG, message);
        synchronized (RING) {
            RING.addLast(line);
            while (RING.size() > MAX_ENTRIES) {
                RING.removeFirst();
            }
        }
        File file = logFile;
        if (file != null) {
            writeToFile(file, line);
        }
    }

    private static void writeToFile(File file, String line) {
        synchronized (FILE_LOCK) {
            try {
                if (file.length() > 4L * 1024 * 1024) {
                    closeWriterLocked();
                    File old = new File(file.getParentFile(), "xposed.log.1");
                    if (old.exists() && !old.delete()) {
                        // Keep writing to the current file rather than losing the new entry.
                    }
                    //noinspection ResultOfMethodCallIgnored
                    file.renameTo(old);
                }
                // 启动期日志很多，逐条 open/close 会成为主线程负担；保持一个
                // 打开中的 writer，每行 flush 以保留崩溃现场。
                if (writer == null || !file.equals(writerFile)) {
                    closeWriterLocked();
                    writerFile = file;
                    writer = new BufferedWriter(new FileWriter(file, true));
                }
                writer.write(line);
                writer.write('\n');
                writer.flush();
            } catch (IOException ignored) {
                closeWriterLocked();
            }
        }
    }

    private static void closeWriterLocked() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
            }
            writer = null;
            writerFile = null;
        }
    }

    public static void log(Throwable throwable) {
        if (throwable == null) {
            return;
        }
        log(Log.getStackTraceString(throwable));
    }

    public static List<String> recent(int limit) {
        synchronized (RING) {
            List<String> all = new ArrayList<>(RING);
            if (limit <= 0 || all.size() <= limit) {
                return all;
            }
            return new ArrayList<>(all.subList(all.size() - limit, all.size()));
        }
    }

    public static File getLogFile() {
        return logFile;
    }
}
