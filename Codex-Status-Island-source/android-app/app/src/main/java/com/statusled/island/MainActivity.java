package com.statusled.island;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public final class MainActivity extends Activity {
    private EditText portInput;
    private EditText tokenInput;
    private EditText cloudUrlInput;
    private TextView addressText;
    private TextView permissionText;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildContent());
        loadSettings();
        requestNotificationsIfNeeded();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private View buildContent() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(245, 247, 250));

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(24), dp(28), dp(24), dp(32));
        scroll.addView(page);

        TextView eyebrow = text("STATUSLED · SOFTWARE EDITION", 12, Color.rgb(22, 163, 74));
        eyebrow.setLetterSpacing(0.08f);
        page.addView(eyebrow);

        TextView title = text("Codex 状态岛", 30, Color.rgb(17, 24, 39));
        title.setPadding(0, dp(8), 0, dp(4));
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        page.addView(title);

        TextView intro = text("让努比亚手机或平板用自动收起的顶部小胶囊显示 Codex 状态；状态变化时展开提醒，随后自动缩回。", 15, Color.rgb(75, 85, 99));
        intro.setLineSpacing(dp(3), 1f);
        page.addView(intro);

        permissionText = cardText();
        LinearLayout.LayoutParams cardMargin = matchWrap();
        cardMargin.topMargin = dp(22);
        page.addView(permissionText, cardMargin);

        TextView portLabel = fieldLabel("监听端口");
        page.addView(portLabel, top(dp(22)));
        portInput = new EditText(this);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setTextSize(16);
        portInput.setSingleLine(true);
        portInput.setBackgroundResource(R.drawable.field_bg);
        page.addView(portInput, top(dp(7)));

        TextView tokenLabel = fieldLabel("连接口令（两台设备请设成相同）");
        page.addView(tokenLabel, top(dp(18)));
        tokenInput = new EditText(this);
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        tokenInput.setTextSize(16);
        tokenInput.setSingleLine(true);
        tokenInput.setBackgroundResource(R.drawable.field_bg);
        page.addView(tokenInput, top(dp(7)));

        TextView cloudUrlLabel = fieldLabel("Cloudflare 云端地址（可选）");
        page.addView(cloudUrlLabel, top(dp(18)));
        cloudUrlInput = new EditText(this);
        cloudUrlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        cloudUrlInput.setTextSize(16);
        cloudUrlInput.setSingleLine(true);
        cloudUrlInput.setHint("https://你的-worker.workers.dev");
        cloudUrlInput.setBackgroundResource(R.drawable.field_bg);
        page.addView(cloudUrlInput, top(dp(7)));

        Button overlayButton = button("1. 授予悬浮窗权限", false);
        overlayButton.setOnClickListener(view -> openOverlayPermission());
        page.addView(overlayButton, top(dp(22)));

        Button startButton = button("2. 启动状态岛", true);
        startButton.setOnClickListener(view -> startIsland(false));
        page.addView(startButton, top(dp(10)));

        Button previewButton = button("预览跑马灯", false);
        previewButton.setOnClickListener(view -> startIsland(true));
        page.addView(previewButton, top(dp(10)));

        Button stopButton = button("停止服务", false);
        stopButton.setOnClickListener(view -> {
            Intent intent = new Intent(this, StatusService.class).setAction(StatusService.ACTION_STOP);
            startService(intent);
            Toast.makeText(this, "状态岛已停止", Toast.LENGTH_SHORT).show();
        });
        page.addView(stopButton, top(dp(10)));

        Button batteryButton = button("允许后台运行（推荐）", false);
        batteryButton.setOnClickListener(view -> requestBatteryExemption());
        page.addView(batteryButton, top(dp(10)));

        TextView connectionTitle = fieldLabel("电脑端连接地址");
        page.addView(connectionTitle, top(dp(24)));
        addressText = cardText();
        page.addView(addressText, top(dp(8)));

        TextView tip = text("使用提示：小胶囊两侧颜色代表当前状态；状态变化时会在通知栏下方短暂展开并自动收回。轻点可展开或收回，也可以拖动位置。手机、平板和电脑必须处于同一局域网。", 13, Color.rgb(107, 114, 128));
        tip.setLineSpacing(dp(3), 1f);
        page.addView(tip, top(dp(18)));
        return scroll;
    }

    private void loadSettings() {
        SharedPreferences prefs = getSharedPreferences(StatusService.PREFS, MODE_PRIVATE);
        portInput.setText(String.valueOf(prefs.getInt(StatusService.PREF_PORT, StatusService.DEFAULT_PORT)));
        tokenInput.setText(prefs.getString(StatusService.PREF_TOKEN, StatusService.DEFAULT_TOKEN));
        cloudUrlInput.setText(prefs.getString(StatusService.PREF_CLOUD_URL, ""));
    }

    private boolean saveSettings() {
        int port;
        try {
            port = Integer.parseInt(portInput.getText().toString().trim());
        } catch (NumberFormatException error) {
            port = -1;
        }
        String token = tokenInput.getText().toString().trim();
        String cloudUrl = cloudUrlInput.getText().toString().trim();
        if (port < 1024 || port > 65535) {
            Toast.makeText(this, "端口必须在 1024～65535 之间", Toast.LENGTH_LONG).show();
            return false;
        }
        if (token.length() < 4 || token.length() > 64) {
            Toast.makeText(this, "连接口令请设置为 4～64 个字符", Toast.LENGTH_LONG).show();
            return false;
        }
        if (!cloudUrl.isEmpty() && !(cloudUrl.startsWith("https://") || cloudUrl.startsWith("http://"))) {
            Toast.makeText(this, "Cloudflare 地址必须以 https:// 或 http:// 开头", Toast.LENGTH_LONG).show();
            return false;
        }
        getSharedPreferences(StatusService.PREFS, MODE_PRIVATE).edit()
                .putInt(StatusService.PREF_PORT, port)
                .putString(StatusService.PREF_TOKEN, token)
                .putString(StatusService.PREF_CLOUD_URL, cloudUrl.replaceAll("/+$", ""))
                .apply();
        return true;
    }

    private void startIsland(boolean preview) {
        if (!saveSettings()) return;
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show();
            openOverlayPermission();
            return;
        }
        Intent intent = new Intent(this, StatusService.class)
                .setAction(preview ? StatusService.ACTION_PREVIEW : StatusService.ACTION_START);
        startForegroundService(intent);
        Toast.makeText(this, preview ? "预览已显示" : "状态岛已启动", Toast.LENGTH_SHORT).show();
    }

    private void openOverlayPermission() {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
        startActivity(intent);
    }

    private void requestBatteryExemption() {
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (power.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "已经允许后台运行", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception error) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 42);
        }
    }

    private void refreshStatus() {
        boolean granted = Settings.canDrawOverlays(this);
        permissionText.setText(granted ? "✓ 悬浮窗权限已授予" : "! 还需要授予“显示在其他应用上层”权限");
        permissionText.setTextColor(granted ? Color.rgb(22, 163, 74) : Color.rgb(194, 65, 12));

        int port;
        try { port = Integer.parseInt(portInput.getText().toString()); }
        catch (Exception ignored) { port = StatusService.DEFAULT_PORT; }
        List<String> addresses = NetworkInfo.ipv4Addresses();
        if (addresses.isEmpty()) {
            addressText.setText("尚未获取局域网地址，请连接 Wi-Fi 后重试");
        } else {
            StringBuilder builder = new StringBuilder();
            for (String address : addresses) builder.append("http://").append(address).append(':').append(port).append('\n');
            builder.append("\n把手机和平板显示的地址用英文逗号连接，填入电脑端 SIGNAL_LIGHT_MOBILE_URLS。");
            addressText.setText(builder.toString().trim());
        }
    }

    private TextView text(String value, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        return view;
    }

    private TextView fieldLabel(String value) {
        TextView view = text(value, 14, Color.rgb(55, 65, 81));
        view.setTypeface(null, android.graphics.Typeface.BOLD);
        return view;
    }

    private TextView cardText() {
        TextView view = text("", 14, Color.rgb(31, 41, 55));
        view.setBackgroundResource(R.drawable.field_bg);
        view.setLineSpacing(dp(2), 1f);
        return view;
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(15);
        button.setAllCaps(false);
        button.setTextColor(primary ? Color.WHITE : Color.rgb(31, 41, 55));
        button.setGravity(Gravity.CENTER);
        button.setBackgroundResource(primary ? R.drawable.button_primary : R.drawable.button_secondary);
        button.setMinHeight(dp(50));
        return button;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams top(int margin) {
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = margin;
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
