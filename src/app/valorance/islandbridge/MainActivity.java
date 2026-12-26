package app.valorance.islandbridge;

import android.app.Activity;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {
    private TextView statusView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int testStep = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        IslandBridgeHelper.migrateSettings(this);
        IslandBridgeHelper.ensureChannel(this);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView header = new TextView(this);
        header.setText("IslandBridge");
        header.setTextSize(24);
        root.addView(header);

        TextView sub = new TextView(this);
        sub.setText("Bridges Immich & app progress notifications into HyperOS Dynamic Island (Live Updates).");
        sub.setTextSize(14);
        sub.setPadding(0, dp(4), 0, dp(16));
        root.addView(sub);

        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setPadding(dp(12), dp(12), dp(12), dp(12));
        statusView.setBackgroundColor(Color.parseColor("#223B82F6"));
        root.addView(statusView);

        Switch swImmich = new Switch(this);
        swImmich.setText("Bridge Immich uploads");
        swImmich.setChecked(IslandBridgeHelper.isBridgeImmichEnabled(this));
        swImmich.setPadding(0, dp(16), 0, dp(8));
        swImmich.setOnCheckedChangeListener((b, checked) ->
                saveSetting(IslandBridgeHelper.PREF_BRIDGE_IMMICH,checked));
        root.addView(swImmich);

        Switch swProgress = new Switch(this);
        swProgress.setText("Bridge all progress notifications");
        swProgress.setChecked(IslandBridgeHelper.isBridgeProgressEnabled(this));
        swProgress.setPadding(0, dp(8), 0, dp(8));
        swProgress.setOnCheckedChangeListener((b, checked) ->
                saveSetting(IslandBridgeHelper.PREF_BRIDGE_PROGRESS,checked));
        root.addView(swProgress);

        Switch swAutoResume = new Switch(this);
        swAutoResume.setText("Auto-resume Immich backup on app exit");
        swAutoResume.setChecked(IslandBridgeHelper.prefs(this).getBoolean(IslandBridgeHelper.PREF_AUTO_RESUME_IMMICH,false));
        swAutoResume.setPadding(0, dp(8), 0, dp(16));
        swAutoResume.setOnCheckedChangeListener((b, checked) ->
                saveSetting(IslandBridgeHelper.PREF_AUTO_RESUME_IMMICH,checked));
        root.addView(swAutoResume);

        TextView privacy=new TextView(this);
        privacy.setText("Optional auto-resume uses Usage Access to detect app exits. Resume and kickstart create a temporary empty image entry in Pictures/.IslandBridge and request deletion after half a second.");
        root.addView(privacy);
        Button flow=new Button(this);
        flow.setText("View live upload chart or sample");
        flow.setOnClickListener(v->{
            IslandListenerService service=IslandListenerService.getActiveInstance();
            startActivity(new Intent(this, FlowActivity.class).putExtra("demo",service==null||!service.live()));
        });
        root.addView(flow);

        Button btnKick = new Button(this);
        btnKick.setText("Kickstart Immich Background Sync");
        btnKick.setOnClickListener(v -> IslandBridgeHelper.nudgeImmichMediaObserver(this));
        root.addView(btnKick);

        Button btnTest = new Button(this);
        btnTest.setText("Test Dynamic Island (6s progress)");
        btnTest.setOnClickListener(v -> runTestIsland());
        root.addView(btnTest);

        Button btnListener = new Button(this);
        btnListener.setText("Notification Access Settings");
        btnListener.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        root.addView(btnListener);

        Button btnNotif = new Button(this);
        btnNotif.setText("App Notification / Live Update Settings");
        btnNotif.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(i);
        });
        root.addView(btnNotif);

        setContentView(scroll);
        if(getIntent().getBooleanExtra("sampleChart",false) && savedInstanceState==null) startActivity(new Intent(this,FlowActivity.class).putExtra("demo",true));
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void saveSetting(String key,boolean checked){
        IslandBridgeHelper.prefs(this).edit().putBoolean(key,checked).apply();
        IslandListenerService service=IslandListenerService.getActiveInstance();
        if(service!=null)service.preferencesChanged();
        refreshStatus();
    }

    private void refreshStatus() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        boolean notifOk = nm != null && nm.areNotificationsEnabled();
        boolean promotedOk = nm != null && nm.canPostPromotedNotifications();
        String listeners = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        boolean listenerOk = listeners != null && listeners.contains(getPackageName());

        statusView.setText(
                "Notifications enabled: " + (notifOk ? "YES" : "NO") + "\n" +
                "Live Updates (Dynamic Island): " + (promotedOk ? "YES" : "NO") + "\n" +
                "Notification Listener active: " + (listenerOk ? "YES" : "NO") + "\n" +
                "Auto-chain backlog: " + (IslandBridgeHelper.hasPendingBacklog(this) ? "ACTIVE" : "Idle") + "\n" +
                "Status: " + IslandBridgeHelper.getLastStatus(this)
        );
    }

    private void runTestIsland() {
        handler.removeCallbacksAndMessages(null);
        testStep = 0;
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (testStep > 100) {
                    IslandBridgeHelper.cancelLiveUpdate(MainActivity.this, IslandBridgeHelper.TEST_NOTIF_ID);
                    return;
                }
                IslandBridgeHelper.postLiveUpdate(
                        MainActivity.this,
                        IslandBridgeHelper.TEST_NOTIF_ID,
                        "Immich Backup (Test)",
                        "Uploading photo " + (testStep / 20 + 1) + " of 5 (" + testStep + "%)",
                        testStep + "%",
                        testStep,
                        100,
                        false,
                        pi,
                        null
                );
                testStep += 20;
                handler.postDelayed(this, 1100);
            }
        };
        handler.post(tick);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
