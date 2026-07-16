package com.statusled.island;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public final class StatusService extends Service implements StatusHttpServer.Listener {
    // 服务是手机端的协调层：本地 HTTP 与云端轮询只负责收消息，所有 UI 更新都汇到
    // apply()，以确保悬浮窗和前台通知始终反映同一个 StatusState。
    static final String ACTION_START = "com.statusled.island.START";
    static final String ACTION_STOP = "com.statusled.island.STOP";
    static final String ACTION_PREVIEW = "com.statusled.island.PREVIEW";
    static final String PREFS = "status_island";
    static final String PREF_PORT = "port";
    static final String PREF_TOKEN = "token";
    static final String PREF_CLOUD_URL = "cloud_url";
    static final int DEFAULT_PORT = 17321;
    static final String DEFAULT_TOKEN = "codex";

    private static final int NOTIFICATION_ID = 4217;
    private static final String CHANNEL_ID = "codex_status_connection";

    private final Handler main = new Handler(Looper.getMainLooper());
    private OverlayController overlay;
    private StatusHttpServer server;
    private CloudStatusPoller cloudPoller;
    private StatusState current = StatusState.from("idle", "");

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        overlay = new OverlayController(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // 前台服务让 Android 知道这是用户可见的持续连接，降低后台限制将本地 HTTP
        // 服务或云端轮询提前回收的概率。
        startForeground(NOTIFICATION_ID, notification("正在启动状态接收服务", Color.rgb(34, 197, 94)));
        restartServer();
        restartCloudPoller();

        if (ACTION_PREVIEW.equals(action)) {
            apply(StatusState.from("working", "状态岛预览：Codex 正在运行工具、检查文件并执行测试"));
        } else {
            apply(current);
        }
        return START_STICKY;
    }

    private void restartServer() {
        // 设置改动后重建监听器，避免端口/口令与界面保存值不一致。
        if (server != null) server.stop();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int port = prefs.getInt(PREF_PORT, DEFAULT_PORT);
        String token = prefs.getString(PREF_TOKEN, DEFAULT_TOKEN);
        server = new StatusHttpServer(port, token == null ? DEFAULT_TOKEN : token, this);
        server.start();
    }

    private void restartCloudPoller() {
        // 云端是本地 HTTP 的补充通道：有地址才启动，从而保持纯局域网部署无需外网。
        if (cloudPoller != null) cloudPoller.stop();
        cloudPoller = null;

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String url = prefs.getString(PREF_CLOUD_URL, "");
        String token = prefs.getString(PREF_TOKEN, DEFAULT_TOKEN);
        if (url == null || url.trim().isEmpty()) return;

        cloudPoller = new CloudStatusPoller(url.trim(), token == null ? DEFAULT_TOKEN : token,
                new CloudStatusPoller.Listener() {
                    @Override public void onCloudStatus(StatusState state) {
                        main.post(() -> apply(state));
                    }

                    @Override public void onCloudError(String message) {
                        main.post(() -> {
                            NotificationManager manager = getSystemService(NotificationManager.class);
                            manager.notify(NOTIFICATION_ID, notification(message, Color.rgb(251, 146, 60)));
                        });
                    }
                });
        cloudPoller.start();
    }

    @Override public void onStatus(StatusState state) {
        main.post(() -> apply(state));
    }

    @Override public void onServerError(String message) {
        main.post(() -> {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.notify(NOTIFICATION_ID, notification(message, Color.rgb(239, 68, 68)));
        });
    }

    private void apply(StatusState state) {
        // 网络线程不能直接操作 WindowManager；无论状态来自 LAN 还是 Cloudflare，
        // 都经 main Handler 回到主线程后调用这里。
        current = state;
        overlay.update(state);
        NotificationManager manager = getSystemService(NotificationManager.class);
        String suffix = overlay.canShow() ? state.label : "请授予“显示在其他应用上层”权限";
        manager.notify(NOTIFICATION_ID, notification(suffix, state.color));
    }

    private Notification notification(String content, int color) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(com.statusled.island.R.drawable.ic_launcher)
                .setContentTitle("Codex 状态岛正在运行")
                .setContentText(content)
                .setColor(color)
                .setOngoing(true)
                .setContentIntent(pending)
                .build();
    }

    private void createChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Codex 状态连接", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("保持电脑与状态岛之间的局域网连接");
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public void onDestroy() {
        if (server != null) server.stop();
        if (cloudPoller != null) cloudPoller.stop();
        server = null;
        if (overlay != null) overlay.destroy();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
