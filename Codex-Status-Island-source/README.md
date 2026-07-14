# Codex Status Island（StatusLed 软件版）

这个分支把 [cx4/StatusLed](https://github.com/cx4/StatusLed) 的实体 `ESP32-C3 + RGB LED` 改造成纯软件方案：电脑端通过 Codex Hooks 获取状态，并把状态同时发送到努比亚手机和努比亚平板；Android 端使用会自动收起的顶部小胶囊、状态色、脉冲动画和跑马灯显示。

顶部胶囊平时包住前置摄像头，左右状态灯直接显示当前 Codex 状态色，并在工作时呼吸；Codex 状态变化时，短胶囊会滑到通知栏下方展开，只显示必要的简短状态。普通状态约 4 秒后收回，等待授权或任务阻塞约 6.5 秒后收回。轻点收起的胶囊可临时展开，轻点展开的胶囊可立即收回。

## 它能显示什么

| Codex 状态 | 状态岛效果 | 含义 |
| --- | --- | --- |
| `idle` | 绿色常亮 | 空闲、等待任务 |
| `thinking` | 紫色柔和脉冲 | 正在思考或规划 |
| `working` | 绿色脉冲 | 正在读写文件、运行命令或测试 |
| `permission` | 黄色快速闪烁 | 等待你在电脑上授权 |
| `attention` | 橙色闪烁 | 等待你阅读或继续回复 |
| `blocked` | 红色快速闪烁 | 失败、阻塞、需要介入 |
| `session_done` | 蓝色提醒 | 当前任务完成 |
| `off` | 隐藏 | 服务或显示已关闭 |

多会话仍沿用原项目的聚合优先级：`blocked > permission > attention > working > idle`。

## 工程结构

```text
android-app/        原生 Android APK（同一份 APK 安装到手机和平板）
signal_light/       电脑端 Python 状态桥与 Codex Hook
tests/              状态映射、聚合和多设备广播测试
```

Android 最低版本为 Android 8.0（API 26），因此覆盖努比亚 Z40S Pro 和努比亚平板 Pro 的常见系统版本。应用只使用 Android 系统 API，不依赖云服务，也不需要把 Codex 内容上传到互联网。

## 第一步：生成并安装 APK

用 Android Studio 打开 `android-app` 文件夹，等待 Gradle 同步完成，然后选择：

```text
Build → Build Bundle(s) / APK(s) → Build APK(s)
```

生成位置：

```text
android-app/app/build/outputs/apk/debug/app-debug.apk
```

把同一个 `app-debug.apk` 分别安装到手机和平板。项目也包含 `.github/workflows/build-android.yml`，推送到你自己的 GitHub 仓库后可在 Actions 里下载构建出的 APK。

## 第二步：配置两台努比亚设备

在手机和平板上分别操作：

1. 打开“Codex 状态岛”。
2. 点“授予悬浮窗权限”，允许“显示在其他应用上层”。
3. 两台设备的监听端口都保持 `17321`。
4. 两台设备设置同一个连接口令，例如 `codex2026`。
5. 点“启动状态岛”，再点“预览跑马灯”检查自动展开与收起效果。
6. 点“允许后台运行”，并在努比亚系统管家中允许自启动、关闭该应用的省电限制。
7. 记下两台设备页面显示的局域网地址，例如：

```text
手机：http://192.168.1.20:17321
平板：http://192.168.1.21:17321
```

电脑、手机和平板必须连接同一个局域网。胶囊可以拖动；收起时轻点会展开，展开后轻点会立即收回。

## 第三步：安装电脑端状态桥

需要 Python 3.11 或更高版本。

### Windows PowerShell

```powershell
cd StatusLed-Mobile
py -3.11 -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -e .

signal-light configure-mobile `
  --urls "http://192.168.1.20:17321,http://192.168.1.21:17321" `
  --token "codex2026"

signal-light test
signal-light install-hooks --agent codex -y
```

### macOS / Linux

```bash
cd StatusLed-Mobile
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -e .

signal-light configure-mobile \
  --urls "http://192.168.1.20:17321,http://192.168.1.21:17321" \
  --token "codex2026"

signal-light test
signal-light install-hooks --agent codex -y
```

`configure-mobile` 会把地址和口令持久化到用户目录下的 `.statusled.json`，因此重启 Codex 后无需重新设置环境变量。

## 第四步：让 Codex 信任 Hook

重启 Codex，然后在 Codex CLI 中运行 `/hooks`：

1. 找到新加入的 `signal_light.codex_hook` 命令。
2. 检查命令路径属于刚才创建的虚拟环境。
3. 选择信任并启用。

Codex 会为 `SessionStart`、`UserPromptSubmit`、`PreToolUse`、`PostToolUse`、`PermissionRequest` 和 `Stop` 触发状态更新。

## 快速验证与排错

查看电脑端聚合状态：

```bash
signal-light status
```

手动显示某个状态：

```bash
signal-light play working
signal-light play permission
signal-light play blocked
```

检查手机服务是否能访问（把地址换成实际 IP）：

```bash
curl http://192.168.1.20:17321/api/health
```

如果只有一台设备在线，另一台离线不会阻止在线设备更新。若两台都收不到：

- 确认三台设备在同一 Wi-Fi/LAN，且不是开启了“客户端隔离”的访客网络。
- 确认 Android 页面中的服务已经启动，端口和口令一致。
- 确认 Windows 防火墙/VPN 没有阻断局域网访问。
- 努比亚系统中允许悬浮窗、自启动和后台运行。
- 设备 IP 变化后，重新运行 `signal-light configure-mobile` 更新地址。

## 通信协议

电脑端向每台 Android 设备发送：

```http
POST /api/status
X-StatusLed-Token: codex2026
Content-Type: application/json

{"status":"working","message":"Agent 正在运行测试","source":"Codex"}
```

服务只监听局域网 HTTP，并使用共享口令验证状态写入。不要把端口转发到公网；如果需要跨网络使用，建议通过自己的 VPN/Tailscale 网络连接，而不是暴露该 HTTP 端口。

## 保留的原项目能力

ESP32 的 `http`、`serial` 和 `ble` 后端仍保留；默认的软件版配置使用新加入的 `mobile` 后端。项目继续使用 Apache-2.0 许可证。
