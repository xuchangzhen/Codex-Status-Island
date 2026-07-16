const ALLOWED_STATUSES = new Set([
  // 与 Python/Android 共用的状态协议白名单。Worker 只做中继与持久化，不解释 UI。
  "idle", "session_start", "thinking", "working", "tool_done",
  "permission", "attention", "blocked", "done", "session_done",
  "turn_end", "off", "session_end",
]);

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/api/health" && request.method === "GET") {
      return json({ ok: true, service: "Codex Status Island Cloud Relay" });
    }
    if (url.pathname !== "/api/status" || !["GET", "POST"].includes(request.method)) {
      return json({ ok: false, error: "not found" }, 404);
    }
    if (!validToken(request, env.STATUSLED_TOKEN)) {
      return json({ ok: false, error: "invalid token" }, 401);
    }

    // 手机轮询 GET 读取最新快照；电脑 POST 覆盖同一条记录。单行快照而非事件历史
    // 既足够恢复当前状态，也避免把提示词、源码或回复存入云端。
    if (request.method === "GET") {
      const current = await env.STATUS_DB
        .prepare("SELECT status, message, source, updated_at FROM status_state WHERE id = 1")
        .first();
      return json(current || {
        status: "idle",
        message: "等待 Codex 状态更新",
        source: "Cloudflare",
        updated_at: 0,
      });
    }

    // 写入前限制状态和值长度，使公开 HTTP 入口保持固定、可预期的数据形状。
    const input = await request.json();
    const status = String(input.status || "attention").trim().toLowerCase();
    if (!ALLOWED_STATUSES.has(status)) {
      return json({ ok: false, error: "unsupported status" }, 400);
    }
    const message = String(input.message || "").trim().slice(0, 1000);
    const source = String(input.source || "Codex").trim().slice(0, 80);
    const updatedAt = Date.now();
    await env.STATUS_DB.prepare(
      "INSERT INTO status_state (id, status, message, source, updated_at) VALUES (1, ?, ?, ?, ?) " +
      "ON CONFLICT(id) DO UPDATE SET status = excluded.status, message = excluded.message, " +
      "source = excluded.source, updated_at = excluded.updated_at"
    ).bind(status, message, source, updatedAt).run();
    return json({ ok: true, status, updated_at: updatedAt });
  },
};

function validToken(request, configuredToken) {
  // Worker 与 Android 本地服务使用相同的请求头约定，Python 客户端可只实现一次认证。
  const supplied = request.headers.get("X-StatusLed-Token") || "";
  return Boolean(configuredToken) && supplied === configuredToken;
}

function json(body, status = 200) {
  // 禁止缓存很关键：轮询必须看到最新状态，而不是 CDN 返回的旧快照。
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
