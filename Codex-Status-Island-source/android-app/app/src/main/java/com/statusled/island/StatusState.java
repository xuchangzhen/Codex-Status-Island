package com.statusled.island;

import android.graphics.Color;

final class StatusState {
    // 这是传输协议与 UI 的边界：Python/Worker 传字符串，手机其余模块只处理这个
    // 已规范化的模型，因此颜色、文案、可见性与脉冲规则始终成套变化。
    final String name;
    final String label;
    final String detail;
    final int color;
    final boolean pulse;
    final boolean visible;

    private StatusState(String name, String label, String detail, int color, boolean pulse, boolean visible) {
        this.name = name;
        this.label = label;
        this.detail = detail;
        this.color = color;
        this.pulse = pulse;
        this.visible = visible;
    }

    static StatusState from(String raw, String incomingMessage) {
        // 同义状态在这里归并，既兼容 Hook 的细粒度事件，也让 OverlayController 只需
        // 识别少量稳定的视觉状态。
        String state = raw == null ? "attention" : raw.trim().toLowerCase();
        StatusState result;
        switch (state) {
            case "idle":
            case "session_start":
                result = new StatusState("idle", "Codex · 空闲", "Codex 已连接，正在等待新任务", Color.rgb(53, 42, 212), false, true);
                break;
            case "thinking":
                result = new StatusState("thinking", "Codex · 正在思考", "已收到任务，正在分析和规划", Color.rgb(168, 85, 247), true, true);
                break;
            case "working":
            case "tool_done":
                result = new StatusState("working", "Codex · 正在工作", "正在读写文件、运行命令或测试", Color.rgb(34, 197, 94), true, true);
                break;
            case "permission":
                result = new StatusState("permission", "Codex · 等待授权", "请回到电脑处理 Codex 的授权请求", Color.rgb(250, 204, 21), true, true);
                break;
            case "blocked":
                result = new StatusState("blocked", "Codex · 遇到阻塞", "任务失败或无法继续，需要你处理", Color.rgb(239, 68, 68), true, true);
                break;
            case "done":
            case "session_done":
            case "turn_end":
                result = new StatusState("done", "Codex · 任务完成", "最终答复已生成，可以回到电脑查看", Color.rgb(56, 189, 248), true, true);
                break;
            case "off":
            case "session_end":
                result = new StatusState("off", "Codex · 已关闭", "状态岛已隐藏", Color.DKGRAY, false, false);
                break;
            case "attention":
            default:
                result = new StatusState("attention", "Codex · 需要查看", "请回到电脑阅读结果或继续回复", Color.rgb(251, 146, 60), true, true);
                break;
        }

        // 远端 message 是可选的说明文字；非空时只替换详情，不改变状态对应的视觉语义。
        String message = incomingMessage == null ? "" : incomingMessage.trim();
        if (message.isEmpty()) return result;
        return new StatusState(result.name, result.label, message, result.color, result.pulse, result.visible);
    }
}
