package com.statusled.island;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class StatusHttpServer {
    // 极简本地 HTTP 接收器：Python 端只需 POST 一个状态 JSON，解析与视觉映射则交给
    // StatusState/StatusService，网络协议不会渗透到 OverlayController。
    interface Listener {
        void onStatus(StatusState state);
        void onServerError(String message);
    }

    private final int port;
    private final String token;
    private final Listener listener;
    private final ExecutorService clients = Executors.newCachedThreadPool();
    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    StatusHttpServer(int port, String token, Listener listener) {
        this.port = port;
        this.token = token;
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "status-island-http");
        acceptThread.start();
    }

    void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        clients.shutdownNow();
    }

    private void acceptLoop() {
        // accept 线程只接连接；每个客户端交给线程池，避免慢请求阻塞后续状态更新。
        try (ServerSocket socket = new ServerSocket(port)) {
            serverSocket = socket;
            while (running) {
                Socket client = socket.accept();
                clients.submit(() -> handle(client));
            }
        } catch (IOException error) {
            if (running) listener.onServerError("无法监听端口 " + port + "：" + error.getMessage());
        } finally {
            running = false;
        }
    }

    private void handle(Socket socket) {
        try (Socket client = socket;
             BufferedInputStream input = new BufferedInputStream(client.getInputStream());
             BufferedOutputStream output = new BufferedOutputStream(client.getOutputStream())) {
            client.setSoTimeout(4000);
            String requestLine = readLine(input);
            if (requestLine == null) return;
            String[] request = requestLine.split(" ");
            if (request.length < 2) {
                respond(output, 400, "{\"ok\":false,\"error\":\"bad request\"}");
                return;
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(input)) != null && !line.isEmpty()) {
                int separator = line.indexOf(':');
                if (separator > 0) {
                    headers.put(line.substring(0, separator).trim().toLowerCase(Locale.ROOT), line.substring(separator + 1).trim());
                }
            }

            String method = request[0];
            String path = request[1];
            if ("GET".equals(method) && "/api/health".equals(path)) {
                respond(output, 200, "{\"ok\":true,\"service\":\"Codex Status Island\"}");
                return;
            }
            if (!"POST".equals(method) || !"/api/status".equals(path)) {
                respond(output, 404, "{\"ok\":false,\"error\":\"not found\"}");
                return;
            }
            // 局域网端口仍需共享口令，避免同网段任意设备改变状态岛。
            if (!validToken(headers.get("x-statusled-token"))) {
                respond(output, 401, "{\"ok\":false,\"error\":\"invalid token\"}");
                return;
            }

            int length;
            try {
                length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (NumberFormatException error) {
                length = -1;
            }
            if (length < 1 || length > 16_384) {
                respond(output, 413, "{\"ok\":false,\"error\":\"invalid body size\"}");
                return;
            }
            byte[] body = new byte[length];
            int offset = 0;
            while (offset < length) {
                int count = input.read(body, offset, length - offset);
                if (count < 0) break;
                offset += count;
            }
            if (offset != length) {
                respond(output, 400, "{\"ok\":false,\"error\":\"incomplete body\"}");
                return;
            }

            JSONObject json = new JSONObject(new String(body, StandardCharsets.UTF_8));
            // 将外部字符串收敛为受控的显示模型；未知状态也会落入 attention，防止
            // 不完整请求直接影响 OverlayController 的内部状态。
            StatusState state = StatusState.from(json.optString("status", "attention"), json.optString("message", ""));
            listener.onStatus(state);
            respond(output, 200, "{\"ok\":true,\"status\":\"" + state.name + "\"}");
        } catch (Exception ignored) {
            // A malformed LAN request must never stop the foreground service.
        }
    }

    private boolean validToken(String supplied) {
        if (supplied == null) return false;
        // 使用常量时间比较，避免令牌逐字符比较泄露匹配前缀的时序信息。
        return MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static String readLine(BufferedInputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') break;
            if (value != '\r') line.write(value);
            if (line.size() > 8192) throw new IOException("header too large");
        }
        if (value == -1 && line.size() == 0) return null;
        return new String(line.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void respond(BufferedOutputStream output, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized" : status == 404 ? "Not Found" : "Bad Request";
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + bytes.length + "\r\n" +
                "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(bytes);
        output.flush();
    }
}
