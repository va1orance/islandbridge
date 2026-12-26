package app.valorance.islandbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;

import java.util.Locale;

public final class IslandBridgeHelper {
    public static final String CHANNEL_ID = "island_live_updates_v2";
    public static final String PREFS_NAME = "island_bridge_prefs";
    public static final String PREF_BRIDGE_PROGRESS = "bridge_progress";
    public static final String PREF_BRIDGE_IMMICH = "bridge_immich";
    public static final String PREF_AUTO_RESUME_IMMICH = "auto_resume_immich";
    public static final String PREF_PENDING_BACKLOG = "immich_pending_backlog";
    public static final String PREF_LAST_STATUS = "immich_last_status";
    public static final int TEST_NOTIF_ID = 900001;

    private IslandBridgeHelper() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isBridgeProgressEnabled(Context ctx) {
        return prefs(ctx).getBoolean(PREF_BRIDGE_PROGRESS, true);
    }

    public static boolean isBridgeImmichEnabled(Context ctx) {
        return prefs(ctx).getBoolean(PREF_BRIDGE_IMMICH, true);
    }

    static void migrateSettings(Context ctx) {
        SharedPreferences p=prefs(ctx);
        if(!p.contains(PREF_AUTO_RESUME_IMMICH)){
            // Preserve the previous default for existing installs only.
            boolean existing=p.contains(PREF_LAST_STATUS)||p.contains(PREF_PENDING_BACKLOG);
            p.edit().putBoolean(PREF_AUTO_RESUME_IMMICH,existing).apply();
        }
    }
    public static boolean isAutoResumeImmichEnabled(Context ctx) {
        return isBridgeImmichEnabled(ctx) && prefs(ctx).getBoolean(PREF_AUTO_RESUME_IMMICH, false);
    }

    public static boolean hasPendingBacklog(Context ctx) {
        return prefs(ctx).getBoolean(PREF_PENDING_BACKLOG, false);
    }

    public static void setPendingBacklog(Context ctx, boolean pending) {
        prefs(ctx).edit().putBoolean(PREF_PENDING_BACKLOG, pending).apply();
    }

    public static String getLastStatus(Context ctx) {
        return prefs(ctx).getString(PREF_LAST_STATUS, "Idle");
    }

    public static void setLastStatus(Context ctx, String status) {
        prefs(ctx).edit().putString(PREF_LAST_STATUS, status).apply();
    }

    /**
     * Nudges Immich's MediaObserver (which watches MediaStore.Images.Media) to start BackgroundWorker.
     * Fixes both Immich 4.0.1's 173ms BackgroundEngineLock unlock race on app exit AND
     * Immich 4.0.1's hard-coded 20-minute max duration per BackgroundWorker run.
     * Inserts a 0-byte placeholder row in Pictures/.IslandBridge/ (never DCIM/Camera) and deletes it 500ms later.
     */
    public static boolean nudgeImmichMediaObserver(Context ctx) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME,
                    "island_nudge_" + System.currentTimeMillis() + ".png");
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/.IslandBridge/");
            Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        cr.delete(uri, null, null);
                    } catch (Throwable ignored) {}
                }, 500L);

                return true;
            }
            Log.w("IslandBridge", "MediaStore insert returned null");
            return false;
        } catch (Throwable t) {
            Log.w("IslandBridge", "Failed to nudge Immich MediaObserver", t);
            return false;
        }
    }

    public static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        } else if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        } else {
            return String.format(Locale.US, "%d KB", Math.round(bytes / 1024.0));
        }
    }

    public static String formatPillBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1fGB", bytes / (1024.0 * 1024.0 * 1024.0));
        } else if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%dMB", Math.round(bytes / (1024.0 * 1024.0)));
        }
        return "Syncing";
    }

    public static void ensureChannel(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        try {
            nm.deleteNotificationChannel("island_live_updates");
        } catch (Throwable ignored) {}
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "Dynamic Island Live Updates",
                NotificationManager.IMPORTANCE_HIGH
        );
        ch.setDescription("Bridges app progress notifications into HyperOS Dynamic Island");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.enableLights(false);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    public static void postLiveUpdate(
            Context ctx,
            int notifId,
            String title,
            String text,
            String shortPillText,
            int progress,
            int max,
            boolean indeterminate,
            PendingIntent contentIntent,
            Icon largeIcon
    ) {
        postLiveUpdate(ctx, notifId, title, text, shortPillText, progress, max,
                indeterminate, contentIntent, largeIcon, null);
    }

    public static void postLiveUpdate(
            Context ctx,
            int notifId,
            String title,
            String text,
            String shortPillText,
            int progress,
            int max,
            boolean indeterminate,
            PendingIntent contentIntent,
            Icon largeIcon, Icon chart
    ) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        if(!nm.areNotificationsEnabled())return;
        android.os.Bundle extras = new android.os.Bundle();
        extras.putBoolean("android.requestPromotedOngoing", true);

        Notification.Builder builder = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_island)
                .setContentTitle(title != null ? title : "Progress")
                .setContentText(text != null ? text : "")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setColor(Color.parseColor("#3B82F6"))
                .addExtras(extras);

        if (chart != null) builder.setSmallIcon(chart);
        if (shortPillText != null && !shortPillText.isEmpty()) {
            builder.setShortCriticalText(shortPillText);
        }

        if (contentIntent != null) {
            builder.setContentIntent(contentIntent);
        }
        if (largeIcon != null) {
            builder.setLargeIcon(largeIcon);
        }

        // Android 16+ ProgressStyle for Live Updates / HyperOS Super Island
        Notification.ProgressStyle style = new Notification.ProgressStyle();
        if (indeterminate || max <= 0) {
            style.setProgressIndeterminate(true);
            builder.setProgress(0, 0, true);
        } else {
            int clampedMax = Math.max(1, max);
            int clampedProg = Math.max(0, Math.min(progress, clampedMax));
            int pct = (int) Math.round((clampedProg * 100.0) / clampedMax);
            style.setProgress(pct);
            style.addProgressSegment(
                    new Notification.ProgressStyle.Segment(100)
                            .setColor(Color.parseColor("#3B82F6"))
            );
            builder.setProgress(clampedMax, clampedProg, false);
        }
        builder.setStyle(style);

        try {nm.notify(notifId, builder.build());} catch(RuntimeException ignored){Log.w("IslandBridge","Notification rejected");}
    }

    public static void cancelLiveUpdate(Context ctx, int notifId) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(notifId);
        }
    }
}
