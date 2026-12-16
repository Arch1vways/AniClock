package dev.aniclock;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.format.DateFormat;
import android.util.Log;
import android.widget.RemoteViews;
import java.util.Calendar;

/**
 * Home screen AppWidget mirroring the lock screen AniClock appearance (animated or static style,
 * 12h/24h format, optional seconds, size, spacing and recolor tint).
 *
 * <p>In animated mode (without seconds) a launcher-hosted {@code ViewFlipper} plays a 16-frame
 * 200 ms pixel-art loop served lazily by {@link WidgetFrameProvider}, so animation runs smoothly
 * with zero per-frame app wakeups and pauses automatically when the screen turns off.
 */
public final class AniClockWidgetProvider extends AppWidgetProvider {
    static final String ACTION_TICK = "dev.aniclock.WIDGET_TICK";
    static final int ANIM_FRAMES = 16;
    static final int ANIM_INTERVAL_MS = 200;

    private static final String TAG = "AniClockWidget";
    private static final long SCREEN_OFF_BACKUP_MS = 15L * 60_000L;
    private static final int DEFAULT_WIDTH_DP = 320;
    private static final int DEFAULT_HEIGHT_DP = 140;
    private static final int MAX_CANVAS_W = 1200;
    private static final int MAX_CANVAS_H = 640;

    private static final int[] FRAME_IDS = {
            R.id.frame_0, R.id.frame_1, R.id.frame_2, R.id.frame_3,
            R.id.frame_4, R.id.frame_5, R.id.frame_6, R.id.frame_7,
            R.id.frame_8, R.id.frame_9, R.id.frame_10, R.id.frame_11,
            R.id.frame_12, R.id.frame_13, R.id.frame_14, R.id.frame_15
    };

    private static final Object LOCK = new Object();
    private static boolean runtimeRegistered;
    private static HandlerThread secondThread;
    private static Handler secondHandler;
    private static Runnable secondTask;

    private static final BroadcastReceiver RUNTIME_RECEIVER = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                stopSecondTicker();
                Context app = context.getApplicationContext();
                if (hasWidgets(app)) {
                    scheduleBackupAlarm(app);
                }
            } else if (Intent.ACTION_TIME_TICK.equals(action)
                    || Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) {
                updateAll(context);
            }
        }
    };

    @Override public void onEnabled(Context context) {
        super.onEnabled(context);
        updateAll(context);
    }

    @Override public void onUpdate(Context context, AppWidgetManager mgr, int[] appWidgetIds) {
        updateIds(context, mgr, appWidgetIds);
    }

    @Override public void onAppWidgetOptionsChanged(Context context, AppWidgetManager mgr,
                                                    int appWidgetId, Bundle newOptions) {
        updateIds(context, mgr, new int[]{appWidgetId});
    }

    @Override public void onDeleted(Context context, int[] appWidgetIds) {
        super.onDeleted(context, appWidgetIds);
        Context app = context.getApplicationContext();
        if (!hasWidgets(app)) stopAll(app);
    }

    @Override public void onDisabled(Context context) {
        super.onDisabled(context);
        stopAll(context.getApplicationContext());
    }

    @Override public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (intent == null) return;
        String action = intent.getAction();
        if (ACTION_TICK.equals(action)
                || Intent.ACTION_TIME_CHANGED.equals(action)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                || Intent.ACTION_DATE_CHANGED.equals(action)
                || Intent.ACTION_LOCALE_CHANGED.equals(action)
                || Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            updateAll(context);
        }
    }

    /** Called by {@link SettingsRepository} whenever the user changes any AniClock setting. */
    static void notifyConfigChanged(Context context) {
        Context app = context.getApplicationContext();
        if (hasWidgets(app)) updateAll(app);
    }

    static void updateAll(Context context) {
        Context app = context.getApplicationContext();
        AppWidgetManager mgr = AppWidgetManager.getInstance(app);
        if (mgr == null) return;
        int[] ids = mgr.getAppWidgetIds(component(app));
        if (ids == null || ids.length == 0) {
            stopAll(app);
            return;
        }
        updateIds(app, mgr, ids);
    }

    private static void updateIds(Context context, AppWidgetManager mgr, int[] ids) {
        if (ids == null || ids.length == 0 || mgr == null) return;
        Context app = context.getApplicationContext();
        Config cfg = SettingsRepository.loadConfig(app);
        String timeText = formatNow(app, cfg);
        PendingIntent clickIntent = openAppPendingIntent(app);

        for (int id : ids) {
            try {
                int[] size = canvasSizeFor(app, mgr.getAppWidgetOptions(id));
                RemoteViews rv = buildRemoteViews(app, cfg, timeText, size[0], size[1], clickIntent);
                mgr.updateAppWidget(id, rv);
            } catch (Throwable t) {
                Log.w(TAG, "update widget " + id, t);
            }
        }
        ensureRuntimeReceiver(app);
        scheduleNext(app, cfg);
    }

    static RemoteViews buildRemoteViews(Context context, Config cfg, String timeText,
                                        int widthPx, int heightPx, PendingIntent clickIntent) {
        RemoteViews rv;
        if (cfg.style == Config.STYLE_ANIMATED && !cfg.seconds) {
            rv = new RemoteViews(context.getPackageName(), R.layout.aniclock_widget_animated);
            for (int i = 0; i < ANIM_FRAMES; i++) {
                rv.setImageViewUri(FRAME_IDS[i],
                        WidgetFrameProvider.buildUri(timeText, cfg, widthPx, heightPx, i * ANIM_INTERVAL_MS));
            }
        } else if (cfg.seconds) {
            rv = new RemoteViews(context.getPackageName(), R.layout.aniclock_widget_static);
            int phaseMs = cfg.style == Config.STYLE_ANIMATED
                    ? (int) ((SystemClock.uptimeMillis() / ANIM_INTERVAL_MS) * ANIM_INTERVAL_MS % 60_000L) : 0;
            rv.setImageViewUri(R.id.widget_image,
                    WidgetFrameProvider.buildUri(timeText, cfg, widthPx, heightPx, phaseMs));
        } else {
            rv = new RemoteViews(context.getPackageName(), R.layout.aniclock_widget_static);
            rv.setImageViewUri(R.id.widget_image,
                    WidgetFrameProvider.buildUri(timeText, cfg, widthPx, heightPx, 0));
        }
        if (clickIntent != null) {
            rv.setOnClickPendingIntent(R.id.widget_root, clickIntent);
        }
        rv.setContentDescription(R.id.widget_root, timeText);
        return rv;
    }

    static String formatNow(Context context, Config cfg) {
        boolean use24 = cfg.format == Config.FORMAT_24H
                || (cfg.format == Config.FORMAT_SYSTEM && DateFormat.is24HourFormat(context));
        Calendar now = Calendar.getInstance();
        return Digits.timeText(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE),
                now.get(Calendar.SECOND), use24, cfg.seconds);
    }

    static int[] canvasSizeFor(Context context, Bundle options) {
        int wDp = DEFAULT_WIDTH_DP;
        int hDp = DEFAULT_HEIGHT_DP;
        if (options != null) {
            boolean landscape = context.getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            int minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
            int maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0);
            int minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
            int maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
            int candW = landscape ? (maxW > 0 ? maxW : minW) : (minW > 0 ? minW : maxW);
            int candH = landscape ? (minH > 0 ? minH : maxH) : (maxH > 0 ? maxH : minH);
            if (candW > 0) wDp = candW;
            if (candH > 0) hDp = candH;
        }
        float density = context.getResources().getDisplayMetrics().density;
        float rawW = Math.max(WidgetRenderer.MIN_WIDTH, wDp * density);
        float rawH = Math.max(WidgetRenderer.MIN_HEIGHT, hDp * density);
        float downscale = Math.min(1f, Math.min(MAX_CANVAS_W / rawW, MAX_CANVAS_H / rawH));
        int wPx = Math.max(WidgetRenderer.MIN_WIDTH, Math.round(rawW * downscale));
        int hPx = Math.max(WidgetRenderer.MIN_HEIGHT, Math.round(rawH * downscale));
        return new int[]{wPx, hPx};
    }

    private static PendingIntent openAppPendingIntent(Context context) {
        Intent i = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(context, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent tickPendingIntent(Context context) {
        Intent i = new Intent(context, AniClockWidgetProvider.class).setAction(ACTION_TICK);
        return PendingIntent.getBroadcast(context, 1, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static ComponentName component(Context context) {
        return new ComponentName(context, AniClockWidgetProvider.class);
    }

    static boolean hasWidgets(Context context) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(context);
        if (mgr == null) return false;
        int[] ids = mgr.getAppWidgetIds(component(context));
        return ids != null && ids.length > 0;
    }

    private static boolean isInteractive(Context context) {
        PowerManager pm = context.getSystemService(PowerManager.class);
        return pm == null || pm.isInteractive();
    }

    private static void scheduleNext(Context app, Config cfg) {
        if (!hasWidgets(app)) {
            stopAll(app);
            return;
        }
        if (!isInteractive(app)) {
            stopSecondTicker();
            scheduleBackupAlarm(app);
            return;
        }
        long now = System.currentTimeMillis();
        long nextMinute = ((now / 60_000L) + 1L) * 60_000L + 50L;
        scheduleAlarmAt(app, nextMinute);
        if (cfg.seconds) startSecondTicker(app);
        else stopSecondTicker();
    }

    private static void scheduleBackupAlarm(Context app) {
        scheduleAlarmAt(app, System.currentTimeMillis() + SCREEN_OFF_BACKUP_MS);
    }

    private static void scheduleAlarmAt(Context app, long triggerAtMs) {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        if (am == null) return;
        PendingIntent pi = tickPendingIntent(app);
        try {
            if (am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC, triggerAtMs, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC, triggerAtMs, pi);
            }
        } catch (SecurityException se) {
            am.setAndAllowWhileIdle(AlarmManager.RTC, triggerAtMs, pi);
        } catch (Throwable t) {
            Log.w(TAG, "schedule alarm", t);
        }
    }

    private static void cancelAlarm(Context app) {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        if (am == null) return;
        try {
            am.cancel(tickPendingIntent(app));
        } catch (Throwable ignored) { }
    }

    private static void startSecondTicker(final Context app) {
        synchronized (LOCK) {
            if (secondThread == null || !secondThread.isAlive()) {
                secondThread = new HandlerThread("AniClock-widget-sec");
                secondThread.setDaemon(true);
                secondThread.start();
                secondHandler = new Handler(secondThread.getLooper());
            }
            if (secondTask != null) secondHandler.removeCallbacks(secondTask);
            secondTask = () -> {
                if (!hasWidgets(app) || !isInteractive(app)) {
                    stopSecondTicker();
                    return;
                }
                Config cfg = SettingsRepository.loadConfig(app);
                if (!cfg.seconds) {
                    stopSecondTicker();
                    return;
                }
                updateAll(app);
            };
            long delay = 1000L - (System.currentTimeMillis() % 1000L) + 15L;
            secondHandler.postDelayed(secondTask, delay);
        }
    }

    private static void stopSecondTicker() {
        synchronized (LOCK) {
            if (secondHandler != null && secondTask != null) {
                secondHandler.removeCallbacks(secondTask);
            }
            secondTask = null;
        }
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    private static void ensureRuntimeReceiver(Context app) {
        synchronized (LOCK) {
            if (runtimeRegistered) return;
            try {
                IntentFilter f = new IntentFilter();
                f.addAction(Intent.ACTION_TIME_TICK);
                f.addAction(Intent.ACTION_SCREEN_ON);
                f.addAction(Intent.ACTION_SCREEN_OFF);
                f.addAction(Intent.ACTION_USER_PRESENT);
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(RUNTIME_RECEIVER, f, Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(RUNTIME_RECEIVER, f);
                }
                runtimeRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "register runtime receiver", t);
            }
        }
    }

    private static void stopAll(Context app) {
        cancelAlarm(app);
        stopSecondTicker();
        synchronized (LOCK) {
            if (runtimeRegistered) {
                runtimeRegistered = false;
                try {
                    app.unregisterReceiver(RUNTIME_RECEIVER);
                } catch (Throwable ignored) { }
            }
        }
    }
}
