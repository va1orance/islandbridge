package app.valorance.islandbridge;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class IslandListenerService extends NotificationListenerService {
    private static final String TAG = "IslandBridge";
    private static final String IMMICH_PKG = "app.alextran.immich";

    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long WATCH_INTERVAL_MS = 3500L;
    private static final long USAGE_MAX_LOOKBACK_MS = 10 * 60 * 1000L; // 10 min (survives Doze/screen-off)
    private static final long EXIT_NUDGE_DELAY_MS = 3500L;             // beats 173ms BackgroundEngineLock race
    private static final long WAVE_CONTINUE_DELAY_MS = 7000L;          // lets 20m BackgroundWorker tear down cleanly
    private static final long VERIFY_NUDGE_DELAY_MS = 25000L;          // bounded retry if MediaObserver didn't start
    private static final long NUDGE_COOLDOWN_MS = 20000L;
    private static final long ACTIVE_WAVE_MIN_DURATION_MS = 60_000L;   // >= 60s OR >= 1MB means real upload wave
    private static final long ACTIVE_WAVE_MIN_BYTES = 1024L * 1024L;
    private static final long EMPTY_WAVE_MAX_BYTES = 512L * 1024L;
    private static final long CHAIN_CARRYOVER_WINDOW_MS = 180_000L;    // 3 min window to carry total sent across waves
    private static final int MAX_VERIFY_RETRIES = 2;

    private static volatile IslandListenerService activeInstance = null;

    // Packages that HyperOS already handles natively in Dynamic Island or system UI
    private static final Set<String> IGNORED_PACKAGES = new HashSet<>(Arrays.asList(
            "app.valorance.islandbridge",
            "android",
            "com.android.systemui",
            "com.android.incallui",
            "com.android.deskclock",
            "com.spotify.music",
            "com.miui.securitycenter",
            "com.miui.powerkeeper",
            "com.xiaomi.mi_connect_service",
            "com.miui.tsmclient"
    ));

    // Apps whose ongoing notifications should be bridged even if they use text progress (e.g. "3 / 10")
    private static final Set<String> PRIORITY_PACKAGES = new HashSet<>(Arrays.asList(
            IMMICH_PKG,
            "org.nsh07.pomodoro",
            "com.android.soundrecorder",
            "pl.solidexplorer2",
            "com.vivaldi.browser",
            "org.fdroid.fdroid",
            "com.google.android.apps.docs", "com.google.android.apps.youtube.creator",
            "com.shallwaystudio.nodevideo", "com.miui.mediaeditor", "com.miui.gallery",
            "com.photoculler.app", "com.fujifilm.xapp", "com.arashivision.insta360akiko",
            "com.wepaprint.mobile", "com.hp.printercontrol", "at.bitfire.davdroid",
            "org.jellyfin.mobile", "org.videolan.vlc", "com.android.providers.downloads",
            "com.ichi2.anki", "com.android.vending", "com.google.android.youtube",
            "app.mihon"
    ));

    private static final Pattern PCT_PATTERN = Pattern.compile("(\\d{1,3})\\s*%");
    private static final Pattern FRAC_PATTERN = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");

    private final Map<String, Integer> activeBridgedIds = new ConcurrentHashMap<>();
    private final Map<String, Icon> appIconCache = new ConcurrentHashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    // Live upload speed tracking for Immich's indeterminate background notification
    private volatile String activeImmichKey = null;
    private volatile int activeImmichNotifId = 0;
    private volatile int activeImmichUid = -1;
    private volatile String activeImmichBaseTitle = "Immich Backup";
    private volatile String activeImmichBaseText = "Checking for new assets…";
    private volatile PendingIntent activeImmichIntent = null;
    private volatile Icon activeImmichIcon = null;
    private volatile boolean activeImmichHasNumericProgress = false;

    private long activeImmichStartMs = 0L;
    private long lastSampleTimeMs = 0L;
    private long lastUidTx = -1L;
    private long lastTotalTx = -1L;
    private long sessionTxBytes = 0L;
    private long chainedTxBytes = 0L;
    private long lastWaveEndMs = 0L;
    private int chainedWaveCount = 0;
    private double smoothedBps = 0.0;
    private int nextId=10000;
    private boolean polling = false;

    // Immich auto-resume & 20-minute wave chainer state
    private boolean immichInForeground = false;
    private long lastUsageCheckMs = 0L;
    private long lastNudgeMs = 0L;
    private String pendingNudgeReason = null;
    private int verifyRetryCount = 0;
    private boolean watchingUsage = false;
    private boolean systemHooksRegistered = false;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if(Intent.ACTION_SCREEN_ON.equals(action) && live()){
                handler.removeCallbacks(immichPollRunnable);
                handler.post(immichPollRunnable);
            }
            if (Intent.ACTION_SCREEN_OFF.equals(action)
                    || Intent.ACTION_SCREEN_ON.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) {
                checkImmichForegroundTransition();
                if ((Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action))
                        && IslandBridgeHelper.hasPendingBacklog(IslandListenerService.this)
                        && activeImmichKey == null
                        && !immichInForeground
                        && (System.currentTimeMillis() - lastNudgeMs) > 60_000L) {
                    scheduleNudge("screen_wake_backlog", 4000L);
                }
            } else if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                checkImmichForegroundTransition();
                if (IslandBridgeHelper.hasPendingBacklog(IslandListenerService.this)
                        && activeImmichKey == null
                        && !immichInForeground) {
                    scheduleNudge("power_connected", 5000L);
                }
            }
        }
    };

    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override
        public void onAvailable(Network network) {
            handler.post(() -> {
                if (IslandBridgeHelper.hasPendingBacklog(IslandListenerService.this)
                        && activeImmichKey == null
                        && !immichInForeground
                        && (System.currentTimeMillis() - lastNudgeMs) > 30_000L) {
                    scheduleNudge("network_regained", 8000L);
                }
            });
        }
    };

    private final Runnable pendingNudgeRunnable = new Runnable() {
        @Override
        public void run() {
            String reason = pendingNudgeReason != null ? pendingNudgeReason : "auto";
            executeNudgeIfEligible(reason);
        }
    };

    private final Runnable verifyNudgeRunnable = new Runnable() {
        @Override
        public void run() {
            if (!IslandBridgeHelper.isAutoResumeImmichEnabled(IslandListenerService.this)) return;
            checkImmichForegroundTransition();
            if (activeImmichKey != null || immichInForeground) {
                verifyRetryCount = 0;
                return;
            }
            if (!IslandBridgeHelper.hasPendingBacklog(IslandListenerService.this)) return;
            if (verifyRetryCount >= MAX_VERIFY_RETRIES) {
                Log.i(TAG, "Verify nudge reached max retries (" + MAX_VERIFY_RETRIES + "), backing off");
                IslandBridgeHelper.setLastStatus(IslandListenerService.this,
                        "Waiting for next trigger (backed off after " + MAX_VERIFY_RETRIES + " retries)");
                return;
            }
            verifyRetryCount++;
            Log.i(TAG, "Immich did not start after nudge; bounded retry #" + verifyRetryCount);
            executeNudgeIfEligible("verify_retry_" + verifyRetryCount);
        }
    };

    private final Runnable usageWatchRunnable = new Runnable() {
        @Override
        public void run() {
            if (!watchingUsage) return;
            checkImmichForegroundTransition();
            handler.postDelayed(this, getSystemService(android.os.PowerManager.class).isInteractive()?WATCH_INTERVAL_MS:60000L);
        }
    };

    private final Runnable immichPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!polling || activeImmichKey == null || activeImmichHasNumericProgress) {
                polling = false;
                return;
            }
            sampleAndUpdateImmich();
            handler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    public static IslandListenerService getActiveInstance() {
        return activeInstance;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        activeInstance = this;
        IslandBridgeHelper.migrateSettings(this);
        Log.i(TAG, "NotificationListener connected (v3.1.1)");
        IslandBridgeHelper.ensureChannel(this);
        getSystemService(android.app.NotificationManager.class).cancelAll();
        registerSystemHooks();
        startUsageWatcher();
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    onNotificationPosted(sbn);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error scanning active notifications", t);
        }
        // If we rebooted or restarted while a backlog was pending, resume cleanly
        if (activeImmichKey == null && IslandBridgeHelper.hasPendingBacklog(this)) {
            checkImmichForegroundTransition();
            if (!immichInForeground) {
                scheduleNudge("service_reconnected_backlog", 5000L);
            }
        }
    }

    @Override
    public void onListenerDisconnected() {
        if (activeInstance == this) activeInstance = null;
        releaseNotifications();
        unregisterSystemHooks();
        stopUsageWatcher();
        stopImmichPolling();
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        releaseNotifications();
        unregisterSystemHooks();
        stopUsageWatcher();
        stopImmichPolling();
        super.onDestroy();
    }

    private void releaseNotifications(){
        handler.removeCallbacksAndMessages(null);
        for(int id:activeBridgedIds.values())IslandBridgeHelper.cancelLiveUpdate(this,id);
        activeBridgedIds.clear();
        appIconCache.clear();
    }
    void preferencesChanged(){
        stopUsageWatcher();
        stopImmichPolling();
        releaseNotifications();
        if(activeInstance==this)onListenerConnected();
    }
    private void registerSystemHooks() {
        if (systemHooksRegistered) return;
        systemHooksRegistered = true;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            f.addAction(Intent.ACTION_POWER_CONNECTED);
            registerReceiver(systemReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register system receiver", t);
        }
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null) {
                cm.registerDefaultNetworkCallback(networkCallback);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register network callback", t);
        }
    }

    private void unregisterSystemHooks() {
        if (!systemHooksRegistered) return;
        systemHooksRegistered = false;
        try {
            unregisterReceiver(systemReceiver);
        } catch (Throwable ignored) {}
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm != null) {
                cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Throwable ignored) {}
    }

    private void startUsageWatcher() {
        if (watchingUsage || !IslandBridgeHelper.isAutoResumeImmichEnabled(this)) return;
        watchingUsage = true;
        lastUsageCheckMs = System.currentTimeMillis();
        handler.removeCallbacks(usageWatchRunnable);
        handler.postDelayed(usageWatchRunnable, WATCH_INTERVAL_MS);
    }

    private void stopUsageWatcher() {
        watchingUsage = false;
        handler.removeCallbacks(usageWatchRunnable);
        handler.removeCallbacks(pendingNudgeRunnable);
        handler.removeCallbacks(verifyNudgeRunnable);
    }

    private void scheduleNudge(String reason, long delayMs) {
        if (activeInstance!=this || !IslandBridgeHelper.isAutoResumeImmichEnabled(this)) return;
        pendingNudgeReason = reason;
        handler.removeCallbacks(pendingNudgeRunnable);
        handler.postDelayed(pendingNudgeRunnable, delayMs);
        Log.i(TAG, "Scheduled Immich nudge (" + reason + ") in " + delayMs + "ms");
    }

    private void executeNudgeIfEligible(String reason) {
        if (activeInstance!=this || !IslandBridgeHelper.isAutoResumeImmichEnabled(this)) return;
        checkImmichForegroundTransition();
        if (immichInForeground) {
            Log.i(TAG, "Skipping nudge (" + reason + "): Immich is in foreground");
            return;
        }
        if (activeImmichKey != null) {
            Log.i(TAG, "Skipping nudge (" + reason + "): Immich already uploading");
            return;
        }
        if (!isNetworkConnected()) {
            Log.i(TAG, "Deferring nudge (" + reason + "): no network (will resume on reconnect)");
            IslandBridgeHelper.setLastStatus(this, "Paused (offline) • will auto-resume");
            return;
        }
        if (!isBatteryOkForImmich()) {
            Log.i(TAG, "Deferring nudge (" + reason + "): battery <= 15% & unplugged (will resume on charge)");
            IslandBridgeHelper.setLastStatus(this, "Paused (low battery <=15%) • will auto-resume on charge");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastNudgeMs < NUDGE_COOLDOWN_MS) {
            Log.i(TAG, "Skipping nudge (" + reason + "): cooldown active");
            return;
        }
        lastNudgeMs = now;
        boolean ok = IslandBridgeHelper.nudgeImmichMediaObserver(this);
        if (ok) {
            IslandBridgeHelper.setLastStatus(this, "Nudged Immich (" + reason + ")");
            handler.removeCallbacks(verifyNudgeRunnable);
            handler.postDelayed(verifyNudgeRunnable, VERIFY_NUDGE_DELAY_MS);
        }
    }

    private void checkImmichForegroundTransition() {
        if (activeInstance!=this || !IslandBridgeHelper.isAutoResumeImmichEnabled(this)) return;
        try {
            UsageStatsManager usm = getSystemService(UsageStatsManager.class);
            if (usm == null) return;
            long now = System.currentTimeMillis();
            long start = Math.max(now - USAGE_MAX_LOOKBACK_MS, lastUsageCheckMs - 1000L);
            lastUsageCheckMs = now;
            UsageEvents events = usm.queryEvents(start, now);
            if (events == null) return;
            UsageEvents.Event ev = new UsageEvents.Event();
            boolean sawExit = false;
            while (events.hasNextEvent()) {
                events.getNextEvent(ev);
                String pkg = ev.getPackageName();
                int type = ev.getEventType();
                if (IMMICH_PKG.equals(pkg)) {
                    if (type == UsageEvents.Event.ACTIVITY_RESUMED) {
                        immichInForeground = true;
                        sawExit = false;
                        verifyRetryCount = 0;
                        handler.removeCallbacks(pendingNudgeRunnable);
                        handler.removeCallbacks(verifyNudgeRunnable);
                    } else if (type == UsageEvents.Event.ACTIVITY_PAUSED
                            || type == UsageEvents.Event.ACTIVITY_STOPPED) {
                        immichInForeground = false;
                        sawExit = true;
                    }
                } else if (type == UsageEvents.Event.ACTIVITY_RESUMED && immichInForeground) {
                    // Another app came to foreground, confirming Immich exited
                    immichInForeground = false;
                    sawExit = true;
                }
            }
            if (sawExit && !immichInForeground && activeImmichKey == null) {
                verifyRetryCount = 0;
                chainedTxBytes = 0L;
                chainedWaveCount = 0;
                IslandBridgeHelper.setPendingBacklog(this, true);
                scheduleNudge("app_exit", EXIT_NUDGE_DELAY_MS);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Usage watcher error", t);
        }
    }

    private void evaluateImmichWaveCompletion(long durationMs, long waveBytes, boolean wasInForeground) {
        if(!IslandBridgeHelper.isAutoResumeImmichEnabled(this))return;
        if (wasInForeground) {
            Log.i(TAG, "Immich notification removed because user opened Immich");
            IslandBridgeHelper.setLastStatus(this, "Paused (Immich opened)");
            return;
        }
        if (durationMs >= ACTIVE_WAVE_MIN_DURATION_MS || waveBytes >= ACTIVE_WAVE_MIN_BYTES) {
            // Active upload wave ended (e.g. Immich 4.0.1's hard-coded 20-minute limit or network hiccup)
            chainedTxBytes += waveBytes;
            chainedWaveCount++;
            lastWaveEndMs = System.currentTimeMillis();
            verifyRetryCount = 0;
            IslandBridgeHelper.setPendingBacklog(this, true);
            String msg = "Wave #" + chainedWaveCount + " ended ("
                    + (durationMs / 1000L) + "s, " + IslandBridgeHelper.formatBytes(waveBytes)
                    + ") • chaining next wave";

            IslandBridgeHelper.setLastStatus(this, msg);
            scheduleNudge("wave_continue_" + chainedWaveCount, WAVE_CONTINUE_DELAY_MS);
        } else if (waveBytes < EMPTY_WAVE_MAX_BYTES) {
            // Short empty check — backlog is done! Stop chaining cleanly.
            IslandBridgeHelper.setPendingBacklog(this, false);
            chainedTxBytes = 0L;
            chainedWaveCount = 0;
            verifyRetryCount = 0;
            handler.removeCallbacks(pendingNudgeRunnable);
            handler.removeCallbacks(verifyNudgeRunnable);
            String msg = "No activity detected (check in " + (durationMs / 1000L) + "s)";

            IslandBridgeHelper.setLastStatus(this, msg);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if(sbn==null || !android.os.Process.myUserHandle().equals(sbn.getUser()))return;
        try {handleNotification(sbn);}
        catch(RuntimeException malformed){Log.w(TAG,"Skipped invalid notification");}
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String key = sbn.getKey();
        if (key != null && key.equals(activeImmichKey)) {
            long durationMs = activeImmichStartMs > 0L ? (System.currentTimeMillis() - activeImmichStartMs) : 0L;
            long waveBytes = sessionTxBytes;
            stopImmichPolling();
            // Refresh foreground state BEFORE deciding whether to chain the next wave
            checkImmichForegroundTransition();
            evaluateImmichWaveCompletion(durationMs, waveBytes, immichInForeground);
        }
        Integer bridgedId = activeBridgedIds.remove(key);
        if (bridgedId != null) {
            IslandBridgeHelper.cancelLiveUpdate(this, bridgedId);
        }
    }



    private void handleNotification(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (pkg == null || IGNORED_PACKAGES.contains(pkg)) return;


        Notification n = sbn.getNotification();
        if (n == null) return;

        // Skip group summaries and media transport sessions (HyperOS handles media natively)

        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0 || Notification.CATEGORY_TRANSPORT.equals(n.category) || n.extras==null ||
            n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            Notification.CATEGORY_MESSAGE.equals(n.category) || Notification.CATEGORY_CALL.equals(n.category)
            || n.visibility==Notification.VISIBILITY_SECRET || (n.flags & Notification.FLAG_PROMOTED_ONGOING)!=0) {
            if(sbn.getKey().equals(activeImmichKey)) stopImmichPolling();
            Integer stale=activeBridgedIds.remove(sbn.getKey());
            if(stale!=null) IslandBridgeHelper.cancelLiveUpdate(this,stale);
            return;
        }

        Bundle extras = n.extras;
        if (extras == null) return;

        int max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
        int progress = extras.getInt(Notification.EXTRA_PROGRESS, 0);
        boolean indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false);
        boolean hasProgressBar = max > 0 || indeterminate;

        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence subTextCs = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);

        String title = titleCs != null ? titleCs.toString().trim() : "";
        String text = textCs != null ? textCs.toString().trim() : "";
        String subText = subTextCs != null ? subTextCs.toString().trim() : "";
        if(title.length()>140 || text.length()>512 || subText.length()>140)return;
        String combined = (title + " " + text + " " + subText).trim();

        boolean isImmich = IMMICH_PKG.equals(pkg);
        boolean isPriority = PRIORITY_PACKAGES.contains(pkg);
        boolean isOngoing = (n.flags & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE)) != 0;

        boolean activity = isOngoing && (Notification.CATEGORY_NAVIGATION.equals(n.category)
                || "org.nsh07.pomodoro".equals(pkg)
                || "com.android.soundrecorder".equals(pkg) || "com.miui.screenrecorder".equals(pkg)
                || "com.ubercab".equals(pkg) || "com.dd.doordash".equals(pkg)
                || "com.joulespersecond.seattlebusbot".equals(pkg) || "org.sdmts.pronto".equals(pkg));
        boolean shouldBridge = false;
        if (isImmich) {
            shouldBridge = IslandBridgeHelper.isBridgeImmichEnabled(this) && (hasProgressBar || isOngoing);
        } else if ((hasProgressBar || activity) && IslandBridgeHelper.isBridgeProgressEnabled(this)) {
            shouldBridge = true;
        } else if ((isPriority || Notification.CATEGORY_PROGRESS.equals(n.category)) && isOngoing && IslandBridgeHelper.isBridgeProgressEnabled(this)) {
            if (PCT_PATTERN.matcher(combined).find() || FRAC_PATTERN.matcher(combined).find()) {
                shouldBridge = true;
            }
        }

        String key = sbn.getKey();
        if (!shouldBridge) {
            if (key.equals(activeImmichKey)) {
                stopImmichPolling();
            }
            Integer existingId = activeBridgedIds.remove(key);
            if (existingId != null) {
                IslandBridgeHelper.cancelLiveUpdate(this, existingId);
            }
            return;
        }

        // If no numeric progress bar, try parsing "45%" or "3/10" from text
        if (max <= 0 && !activity) {
            Matcher pm = PCT_PATTERN.matcher(combined);
            if (pm.find() && Integer.parseInt(pm.group(1))<=100) {
                try {
                    progress = Integer.parseInt(pm.group(1));
                    max = 100;
                    indeterminate = false;
                } catch (NumberFormatException ignored) {}
            } else {
                Matcher fm = FRAC_PATTERN.matcher(combined);
                if (fm.find()) {
                    try {
                        int a = Integer.parseInt(fm.group(1));
                        int b = Integer.parseInt(fm.group(2));
                        if (b > 0 && a <= b) {
                            progress = a;
                            max = b;
                            indeterminate = false;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
        }

        String appLabel = getAppLabel(pkg);
        String displayTitle = title.isEmpty() ? appLabel : (title.contains(appLabel) ? title : appLabel + ": " + title);
        String displayText = !text.isEmpty() ? text : subText;

        PendingIntent tapIntent = n.contentIntent;
        if(tapIntent==null || !tapIntent.isActivity() || tapIntent.getCreatorUid()!=sbn.getUid())
            tapIntent=getAppLaunchIntent(pkg);
        Icon largeIcon = getAppIcon(pkg);
        if(activeBridgedIds.size()>=32 && !activeBridgedIds.containsKey(key))return;
        int notifId = activeBridgedIds.computeIfAbsent(key,k->nextId++);


        boolean hasNumeric = (max > 0 && !indeterminate);

        if (isImmich && (sbn.getId()==100 || "immich::background_worker::notif".equals(n.getChannelId()))) {
            boolean isNewSession = !key.equals(activeImmichKey);
            activeImmichKey = key;
            activeImmichNotifId = notifId;
            activeImmichUid = sbn.getUid();
            activeImmichBaseTitle = "Immich Backup";
            activeImmichBaseText = displayText.isEmpty() ? "Uploading media" : displayText;
            activeImmichIntent = tapIntent;
            activeImmichIcon = largeIcon;
            preview = null;
            Bitmap picture = n.extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap.class);
            if (picture != null && picture.getByteCount()<=1048576) preview = Icon.createWithBitmap(
                    android.media.ThumbnailUtils.extractThumbnail(picture, 128, 128));
            activeImmichHasNumericProgress = hasNumeric;

            // Cancel any pending nudge retries since Immich is now actively running
            verifyRetryCount = 0;
            handler.removeCallbacks(pendingNudgeRunnable);
            handler.removeCallbacks(verifyNudgeRunnable);

            if (!hasNumeric) {
                if (isNewSession || !polling) {
                    if (lastWaveEndMs <= 0L || (System.currentTimeMillis() - lastWaveEndMs) > CHAIN_CARRYOVER_WINDOW_MS) {
                        chainedTxBytes = 0L;
                        chainedWaveCount = 0;
                    }
                    startImmichPolling();
                }
                if(getSystemService(android.os.PowerManager.class).isInteractive() || history.latest()==0) postImmichLiveStats();
                return;
            } else {
                stopImmichPollingOnly();
            }
        }

        String pillText;
        if (hasNumeric) {
            int pct = (int) Math.round((Math.max(0, Math.min(progress, max)) * 100.0) / max);
            pillText = pct + "%";
        } else if (isImmich) {
            pillText = "Syncing";
        } else {
            Matcher clock=Pattern.compile("(?<![0-9])[0-9]{1,2}:[0-5][0-9](?![0-9])").matcher(combined);
            pillText = activity && clock.find() ? clock.group() : appLabel.length() > 7 ? appLabel.substring(0, 7) : appLabel;
        }

        IslandBridgeHelper.postLiveUpdate(
                this,
                notifId,
                displayTitle,
                displayText,
                pillText,
                progress,
                max,
                !hasNumeric,
                tapIntent,
                largeIcon
        );
    }

    final UploadHistory history = new UploadHistory();
    private boolean estimated;
    private Icon preview;

    private void startImmichPolling() {
        handler.removeCallbacks(immichPollRunnable);
        long now = System.currentTimeMillis();
        activeImmichStartMs = now;
        history.clear();
        lastSampleTimeMs = android.os.SystemClock.elapsedRealtime();
        lastUidTx = activeImmichUid > 0 ? TrafficStats.getUidTxBytes(activeImmichUid) : TrafficStats.UNSUPPORTED;
        lastTotalTx = TrafficStats.getTotalTxBytes();
        sessionTxBytes = 0L;
        smoothedBps = 0.0;
        polling = true;
        handler.postDelayed(immichPollRunnable, getSystemService(android.os.PowerManager.class).isInteractive()?POLL_INTERVAL_MS:12000L);
    }

    private void stopImmichPollingOnly() {
        polling = false;
        handler.removeCallbacks(immichPollRunnable);
    }

    private void stopImmichPolling() {
        polling = false;
        handler.removeCallbacks(immichPollRunnable);
        activeImmichKey = null;
        activeImmichIntent=null; activeImmichIcon=null; activeImmichBaseText="";
        preview = null;
        history.clear();
        activeImmichStartMs = 0L;
        sessionTxBytes = 0L;
        smoothedBps = 0.0;
    }

    private void sampleAndUpdateImmich() {
        long now = android.os.SystemClock.elapsedRealtime();
        long dtMs = Math.max(500L, now - lastSampleTimeMs);
        lastSampleTimeMs = now;

        long delta = -1L;
        if (activeImmichUid > 0 && lastUidTx >= 0) {
            long curUidTx = TrafficStats.getUidTxBytes(activeImmichUid);
            if (curUidTx >= lastUidTx) {
                delta = curUidTx - lastUidTx;
                lastUidTx = curUidTx;
            }
        }
        // Fallback to total device TX if per-UID TrafficStats is restricted on this Android version
        long curTotalTx = TrafficStats.getTotalTxBytes();
        estimated = delta < 0;
        if (estimated && lastTotalTx >= 0 && curTotalTx >= lastTotalTx) {
            long totalDelta = curTotalTx - lastTotalTx;
            if (totalDelta > 0) {
                // TrafficStats.getTotalTxBytes() double-counts VPN traffic (tun/wg + wlan/rmnet)
                delta = isVpnActive() ? (totalDelta / 2L) : totalDelta;
            }
        }
        if (curTotalTx >= 0) {
            lastTotalTx = curTotalTx;
        }

        if (delta < 0) delta = 0L;
        sessionTxBytes += delta;
        if (IslandBridgeHelper.isAutoResumeImmichEnabled(this) && sessionTxBytes >= ACTIVE_WAVE_MIN_BYTES && !IslandBridgeHelper.hasPendingBacklog(this)) {
            IslandBridgeHelper.setPendingBacklog(this, true);
        }
        double instantBps = (delta * 1000.0) / dtMs;
        if (dtMs > 16000) history.clear();
        history.add(instantBps);
        smoothedBps = (smoothedBps <= 0.0) ? instantBps : (0.55 * instantBps + 0.45 * smoothedBps);

        if(getSystemService(android.os.PowerManager.class).isInteractive() || history.latest()==0) postImmichLiveStats();
    }

    boolean live(){return polling && activeImmichKey!=null;}
    Icon art(){return preview!=null?preview:activeImmichIcon;}
    String rate(){return (estimated?"≈ ":"")+String.format(Locale.US,smoothedBps>=1048576?"%.2f MB/s":"%.0f KB/s",smoothedBps/(smoothedBps>=1048576?1048576:1024));}
    String summary(){return (estimated?"Device estimate • ":"Sent • ")+IslandBridgeHelper.formatBytes(chainedTxBytes+sessionTxBytes);}
    void openUpload(){
        try { if(activeImmichIntent!=null) activeImmichIntent.send(); }
        catch(PendingIntent.CanceledException ignored){}
    }

    private void postImmichLiveStats() {
        if (activeImmichKey == null) return;

        long totalDisplayBytes = chainedTxBytes + sessionTxBytes;
        String pillText;
        String detailText;

        if (smoothedBps >= 1024 * 1024) {
            pillText = String.format(Locale.US, "%.1fMB/s", smoothedBps / (1024.0 * 1024.0));
        } else if (smoothedBps >= 50 * 1024) {
            pillText = String.format(Locale.US, "%dKB/s", Math.round(smoothedBps / 1024.0));
        } else if (totalDisplayBytes >= 1024L * 1024L) {
            pillText = IslandBridgeHelper.formatPillBytes(totalDisplayBytes);
        } else {
            pillText = "Syncing";
        }

        if (totalDisplayBytes >= 100 * 1024 || smoothedBps >= 50 * 1024) {
            String speedStr = smoothedBps >= 1024 * 1024
                    ? String.format(Locale.US, "%.1f MB/s", smoothedBps / (1024.0 * 1024.0))
                    : String.format(Locale.US, "%d KB/s", Math.round(smoothedBps / 1024.0));
            detailText = (estimated ? "Device ≈ " : "Upload ") + speedStr + " • " + IslandBridgeHelper.formatBytes(totalDisplayBytes) + " sent";
        } else {
            detailText = activeImmichBaseText;
        }

        Icon chart = history.tile();
        PendingIntent flow = PendingIntent.getActivity(this, 48,
                new android.content.Intent(this, FlowActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        IslandBridgeHelper.postLiveUpdate(
                this,
                activeImmichNotifId,
                activeImmichBaseTitle,
                detailText,
                chart==null ? pillText : "↑",
                0,
                0,
                true,
                flow,
                chart != null ? chart : activeImmichIcon, chart
        );
    }

    private boolean isBatteryOkForImmich() {
        try {
            Intent batt = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt == null) return true;
            int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
            if (charging) return true;
            int level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, 100);
            int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int pct = scale > 0 ? (level * 100) / scale : 100;
            return pct > 15;
        } catch (Throwable ignored) {}
        return true;
    }

    private boolean isNetworkConnected() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return true;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(active);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {}
        return true;
    }

    private boolean isVpnActive() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(net);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private PendingIntent getAppLaunchIntent(String pkg) {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                return PendingIntent.getActivity(
                        this,
                        pkg.hashCode(),
                        launch,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                );
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private Icon getAppIcon(String pkg) {
        Icon cached = appIconCache.get(pkg);
        if (cached != null) return cached;
        try {
            Drawable d = getPackageManager().getApplicationIcon(pkg);
            if (d != null) {
                int size = 96;
                Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                d.setBounds(0, 0, size, size);
                d.draw(canvas);
                Icon icon = Icon.createWithBitmap(bmp);
                if(appIconCache.size()>=32)appIconCache.clear();
                appIconCache.put(pkg, icon);
                return icon;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String getAppLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) return label.toString();
        } catch (Throwable ignored) {}
        return pkg;
    }
}
