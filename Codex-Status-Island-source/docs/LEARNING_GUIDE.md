# Codex Status Island 学习指南

本项目将 Codex 的运行过程转换为状态链路：Hook 收到事件，Python 端归一化并聚合，随后把语义状态推给手机本地服务或 Cloudflare Worker；Android 再把状态渲染为灵动岛。

```text
Codex Hook
  -> signal_light.codex_hook（事件/载荷 -> 灯语）
  -> signal_light.runtime（按会话聚合）
  -> signal_light.hardware.MobileStatusClient（POST /api/status）
  -> Android StatusHttpServer / Cloudflare Worker
  -> StatusService -> StatusState -> OverlayController
```

## Python Hook 如何接收 Codex 状态

Hook 安装后会调用 `signal-light codex-hook`。`signal_light/codex_hook.py` 从命令行事件名、标准输入 JSON 载荷和环境变量容错读取信息。它优先采用载荷中的 `signal` / `status`，否则将 `SessionStart`、`PreToolUse`、`PermissionRequest`、`Stop` 等 Codex 事件映射为项目内部状态，例如 `thinking`、`working`、`permission`、`turn_end`。

适配层隔离了 Codex 的外部协议：即使 payload 字段变化，通常也只需调整 `codex_hook.py`，而不必修改 Android UI 或硬件驱动。它还从 `session_id`、`conversation_id`、环境变量或工作目录生成 `session_key`，供下一层区分并发任务。

## `runtime.py` 如何聚合多个 Codex 会话

`signal_light/runtime.py` 将每个会话的最新状态存入状态目录的 `sessions.json`。每次 Hook 到达时，`apply_session_signal()` 在文件锁内清理超时会话、更新当前会话、计算总状态并写回文件；这避免多个独立 Hook 进程同时写入时互相覆盖。

聚合不是“最新事件胜出”，而是按用户介入紧急度选择：`blocked` 最高，其次是 `permission`、其他提醒、`working`，最后是 `idle`。因此一个会话等待授权时，不会被另一会话的普通工作状态遮掉。会话结束会删除记录；若没有更高优先级状态，短暂显示 `session_done` 后再恢复剩余会话的聚合结果。TTL 会清理异常退出后遗留的会话。

手机后端只需接收语义状态；实体 ESP32 灯的重复闪烁则由独立 worker 进程持续播放，以免 Hook 命令退出后动画停止。`hardware.py` 将同一语义状态送往 mobile、HTTP、串口或 BLE 等传输实现。

## 手机端 HTTP 服务如何接收状态

前台服务 `StatusService` 启动 `StatusHttpServer`，默认监听 `17321` 端口。Python 的 `MobileStatusClient` 向每个配置地址发送：

```http
POST /api/status
X-StatusLed-Token: <共享口令>
Content-Type: application/json

{"status":"working","message":"...","source":"Codex"}
```

`StatusHttpServer` 在独立 accept 线程接入连接，并把单个请求交给线程池处理。它检查路径、请求体大小和共享口令后，将 JSON 交给 `StatusState.from()` 规范化；再通过 listener 回调 `StatusService`。Service 使用主线程 Handler 调用 `apply()`，因为 `WindowManager` 的悬浮窗更新必须在主线程完成。

## `OverlayController` 如何显示灵动岛

`StatusState` 是显示模型，包含状态名、文案、颜色、是否脉冲和是否可见。`OverlayController.update()` 只消费这个模型：不可见状态会移除悬浮窗；有显示权限时则创建或复用 `WindowManager` 中的胶囊视图。

状态变化会短暂展开显示文字，随后收起为相机大小的胶囊。`setExpanded()` 在既有 `LayoutParams` 上切换布局，`animateLayout()` 同步插值宽、高和纵向位置。收起状态额外使用透明点击层扩大命中区域；展开时移除它，避免遮挡文字。拖动与点击通过移动阈值区分。位置、大小、动画和点击范围均由相关常量控制，学习或排查时可阅读，但不应在无明确 UI 需求时改动。

## Cloudflare Worker 如何实现非同局域网查看状态

电脑将 Worker URL 配置为 mobile 地址后，`MobileStatusClient` 同样向 Worker 的 `POST /api/status` 发送状态。Worker 验证 `X-StatusLed-Token`，并把**仅最新的一条**状态写入 D1 表 `status_state` 的固定 `id = 1` 行。

手机配置 Cloudflare 地址后，`CloudStatusPoller` 定期 `GET /api/status` 读取快照，再通过 `StatusService` 的同一条 `apply()` 流程更新悬浮窗。云端不保存事件历史、提示词、源码或 Codex 回复；它只是让电脑和手机不在同一局域网时仍能共享当前状态。`Cache-Control: no-store` 防止轮询读到缓存的旧状态。

## 常用调试命令

以下命令在仓库根目录执行；将地址和口令替换为实际配置。

```bash
# 查看可用状态灯语与当前聚合会话状态
signal-light list
signal-light status

# 不连接硬件，预览 Hook 的事件映射和状态处理
printf '{"session_id":"learn-demo"}' | signal-light codex-hook --event PreToolUse --dry-run
printf '{"session_id":"learn-demo"}' | signal-light codex-hook --event PermissionRequest --dry-run

# 配置 Android 本地服务，随后运行连通性测试
signal-light configure-mobile --urls "http://192.168.1.20:17321" --token "你的口令"
signal-light test

# 检查 Android 本地服务健康状态和手工推送一条状态
curl http://192.168.1.20:17321/api/health
curl -X POST http://192.168.1.20:17321/api/status \
  -H 'Content-Type: application/json' \
  -H 'X-StatusLed-Token: 你的口令' \
  --data '{"status":"working","message":"手工调试","source":"curl"}'

# 查看/调试当前项目的实体灯后台 worker（macOS/Linux）
cat /private/tmp/signal-light/worker.json 2>/dev/null || cat /tmp/signal-light/worker.json
tail -n 100 /private/tmp/signal-light/worker.log 2>/dev/null || tail -n 100 /tmp/signal-light/worker.log

# 验证本次文本改动没有空白错误
git diff --check
```

使用 Cloudflare 时，将本地 Android 地址替换为 Worker 地址（例如 `https://<worker>.workers.dev`），然后用相同的 `curl` 请求测试 `POST /api/status`；手机侧轮询会读取 `GET /api/status` 的最新快照。
