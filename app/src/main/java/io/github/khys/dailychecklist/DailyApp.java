package io.github.khys.dailychecklist;

import android.app.Application;

/** Installs crash recording. The record is sent automatically on the
 * next launch (kind=crash, see MainActivity); a manual report is sent
 * only from the diagnostics card button. */
public class DailyApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            ReportLog.recordCrash(this, thread, error);
            if (previous != null) previous.uncaughtException(thread, error);
        });
        ReportLog.log(this, "app start");
    }
}
