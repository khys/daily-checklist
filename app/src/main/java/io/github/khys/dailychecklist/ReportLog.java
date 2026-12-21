package io.github.khys.dailychecklist;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** On-device event/crash log plus the report text sent to Firestore
 * (v1.8, unified report spec 2026-12-20; previously a share sheet).
 * The report never contains list names, task names, the sync file
 * name/path, or file contents. A manual report is sent only when the
 * user taps the report button; a recorded crash is sent automatically
 * on the next launch (kind=crash). A failed send keeps the exact body
 * as pending so the retry button resends the same text. */
public final class ReportLog {
    private static final String EVENTS = "events.log";
    private static final String CRASH = "crash.log";
    private static final String PENDING = "pending-report.txt";
    private static final int MAX_EVENT_LINES = 200;
    private static final int MAX_CRASH_CHARS = 32 * 1024;

    private ReportLog() {}

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN)
                .format(new Date());
    }

    public static synchronized void log(Context ctx, String event) {
        try {
            String text = read(ctx, EVENTS) + stamp() + " " + event + "\n";
            String[] lines = text.split("\n");
            if (lines.length > MAX_EVENT_LINES) {
                StringBuilder sb = new StringBuilder();
                for (int i = lines.length - MAX_EVENT_LINES; i < lines.length; i++) {
                    sb.append(lines[i]).append('\n');
                }
                text = sb.toString();
            }
            write(ctx, EVENTS, text);
        } catch (Exception ignored) {
            // Logging must never break the app.
        }
    }

    public static synchronized void recordCrash(Context ctx, Thread thread,
                                                Throwable error) {
        try {
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            String text = read(ctx, CRASH)
                    + "---- " + stamp() + " thread=" + thread.getName() + "\n"
                    + sw + "\n";
            if (text.length() > MAX_CRASH_CHARS) {
                text = text.substring(text.length() - MAX_CRASH_CHARS);
            }
            write(ctx, CRASH, text);
        } catch (Exception ignored) {
        }
    }

    /** Unsent crash record text ("" when none). */
    public static synchronized String crashText(Context ctx) {
        return read(ctx, CRASH);
    }

    public static synchronized boolean hasCrash(Context ctx) {
        return !read(ctx, CRASH).isEmpty();
    }

    /** After a report containing {@code sentCrash} was delivered, drop
     * exactly that prefix from the crash record. A crash appended after
     * the body was built stays unsent. */
    public static synchronized void removeCrashPrefix(Context ctx,
                                                      String sentCrash) {
        if (sentCrash == null || sentCrash.isEmpty()) return;
        try {
            String current = read(ctx, CRASH);
            if (current.startsWith(sentCrash)) {
                write(ctx, CRASH, current.substring(sentCrash.length()));
            }
        } catch (Exception ignored) {
        }
    }

    /** Body of a failed send, kept verbatim for the retry button. */
    public static synchronized void savePending(Context ctx, String body) {
        try {
            write(ctx, PENDING, body == null ? "" : body);
        } catch (Exception ignored) {
        }
    }

    public static synchronized String pendingBody(Context ctx) {
        return read(ctx, PENDING);
    }

    public static synchronized void clearPending(Context ctx) {
        try {
            write(ctx, PENDING, "");
        } catch (Exception ignored) {
        }
    }

    private static String read(Context ctx, String name) {
        File f = new File(ctx.getFilesDir(), name);
        if (!f.exists()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 256 * 1024)];
            int n = in.read(buf);
            return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static void write(Context ctx, String name, String text)
            throws Exception {
        try (FileOutputStream out =
                     new FileOutputStream(new File(ctx.getFilesDir(), name))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** syncLine must already be sanitized by the caller: configured or
     * not, plus last sync time/result only — never a file name or path. */
    public static String buildReport(Context ctx, SyncLogic.Data data,
                                     String syncLine) {
        StringBuilder sb = new StringBuilder();
        sb.append("デイリーチェックリスト レポート\n");
        try {
            PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28
                    ? pi.getLongVersionCode() : pi.versionCode;
            sb.append("version: ").append(pi.versionName)
              .append(" (").append(code).append(")\n");
        } catch (Exception ignored) {
        }
        sb.append("package: ").append(ctx.getPackageName()).append('\n');
        sb.append("device: ").append(Build.MANUFACTURER).append(' ')
          .append(Build.MODEL).append('\n');
        sb.append("android: ").append(Build.VERSION.RELEASE)
          .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        if (data != null) {
            int tasks = 0, auto = 0, manual = 0;
            for (SyncLogic.ListData l : data.lists) {
                tasks += l.tasks.size();
                if ("manual".equals(l.mode)) manual++; else auto++;
            }
            sb.append("lists: ").append(data.lists.size())
              .append(" (auto ").append(auto)
              .append(", manual ").append(manual).append(")")
              .append(" tasks: ").append(tasks).append('\n');
        }
        sb.append("sync: ").append(syncLine).append('\n');
        String crash = read(ctx, CRASH);
        sb.append("\n[crash]\n").append(crash.isEmpty() ? "(none)\n" : crash);
        String events = read(ctx, EVENTS);
        sb.append("\n[events]\n").append(events.isEmpty() ? "(none)\n" : events);
        return sb.toString();
    }
}
