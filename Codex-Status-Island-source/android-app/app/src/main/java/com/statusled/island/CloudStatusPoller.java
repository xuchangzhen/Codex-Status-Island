package com.statusled.island;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Reads the current status from the user's Cloudflare Worker. */
final class CloudStatusPoller {
    interface Listener {
        void onCloudStatus(StatusState state);
        void onCloudError(String message);
    }

    private static final long POLL_SECONDS = 3L;

    private final String baseUrl;
    private final String token;
    private final Listener listener;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean stopped;
    private String lastSignature;
    private String lastError;

    CloudStatusPoller(String baseUrl, String token, Listener listener) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.token = token;
        this.listener = listener;
    }

    void start() {
        executor.scheduleWithFixedDelay(this::poll, 0L, POLL_SECONDS, TimeUnit.SECONDS);
    }

    void stop() {
        stopped = true;
        executor.shutdownNow();
    }

    private void poll() {
        if (stopped) return;
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(baseUrl + "/api/status").openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("X-StatusLed-Token", token);
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IllegalStateException("HTTP " + code);
            }
            JSONObject payload = new JSONObject(readAll(connection.getInputStream()));
            StatusState state = StatusState.from(payload.optString("status", "idle"), payload.optString("message", ""));
            String signature = state.name + "\\u0000" + state.detail;
            if (!signature.equals(lastSignature)) {
                lastSignature = signature;
                listener.onCloudStatus(state);
            }
            lastError = null;
        } catch (Exception error) {
            String message = "Cloudflare 云端连接失败：" + error.getMessage();
            if (!message.equals(lastError)) {
                lastError = message;
                listener.onCloudError(message);
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String readAll(InputStream input) throws Exception {
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) builder.append(line);
        }
        return builder.toString();
    }
}
