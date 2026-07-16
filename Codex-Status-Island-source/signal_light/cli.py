"""Command line interface for AI agent signal lights."""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path
from typing import Sequence

from signal_light.agent_signals import SIGNALS, AgentSignal, Frame
from signal_light.hardware import LightMapping, MobileStatusClient, SignalLight, SignalLightError
from signal_light.runtime import (
    IDLE_SLEEP_SIGNAL,
    SESSION_END_NOTICE_SIGNAL,
    apply_session_signal,
    apply_signal,
    clear_session_state,
    read_session_snapshot,
    run_worker,
)


HOOK_CONTROL_SIGNALS = {"turn_end"}


class DryRunLight:
    def write(self, *, green: bool = False, yellow: bool = False, red: bool = False) -> None:
        print(f"green={int(green)} yellow={int(yellow)} red={int(red)}")

    def write_brightness(self, *, green: float = 0.0, yellow: float = 0.0, red: float = 0.0) -> None:
        print(f"green={green:.2f} yellow={yellow:.2f} red={red:.2f}")

    def off(self) -> None:
        self.write()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="signal-light",
        description="Play AI agent status patterns on a red/yellow/green traffic signal model.",
    )
    subparsers = parser.add_subparsers(dest="command")

    play = subparsers.add_parser("play", help="play one lamp-language signal")
    play.add_argument("signal", choices=sorted(SIGNALS), help="signal name")
    play.add_argument("--dry-run", action="store_true", help="print GPIO states instead of touching hardware")
    play.add_argument("--speed", type=float, default=1.0, help="delay multiplier; lower is faster")
    play.add_argument("--quiet", action="store_true", help="suppress non-error output")
    _add_transport_options(play)

    subparsers.add_parser("list", help="list available lamp-language signals")
    subparsers.add_parser("status", help="show aggregated Codex session signal state")

    install_hooks = subparsers.add_parser("install-hooks", help="install or repair local agent hooks")
    install_hooks.add_argument(
        "--agent",
        action="append",
        dest="agents",
        help="agent to install: codex or claude-code; can be passed more than once",
    )
    install_hooks.add_argument("--all", action="store_true", help="install or repair all supported agents")
    install_hooks.add_argument("-y", "--yes", action="store_true", help="accept the suggested selection")
    install_hooks.add_argument("--dry-run", action="store_true", help="show planned changes without writing files")

    configure_mobile = subparsers.add_parser("configure-mobile", help="save Android display addresses for hooks")
    configure_mobile.add_argument("--urls", required=True, help="comma-separated Android URLs")
    configure_mobile.add_argument("--token", required=True, help="shared token from the Android apps")

    hook = subparsers.add_parser("codex-hook", help="read a Codex hook event and play the matching signal")
    hook.add_argument("event", nargs="?", help="Codex hook event name, for example Stop or PermissionRequest")
    hook.add_argument("--event", dest="event_option", help="Codex hook event name")
    hook.add_argument("--dry-run", action="store_true", help="print GPIO states instead of touching hardware")

    cc_hook = subparsers.add_parser("claude-code-hook", help="read a Claude Code hook event and play the matching signal")
    cc_hook.add_argument("event", nargs="?", help="Claude Code hook event name, for example Stop or PreToolUse")
    cc_hook.add_argument("--event", dest="event_option", help="Claude Code hook event name")
    cc_hook.add_argument("--dry-run", action="store_true", help="print GPIO states instead of touching hardware")

    worker = subparsers.add_parser("worker", help=argparse.SUPPRESS)
    worker.add_argument(
        "signal",
        choices=sorted(
            {
                *(name for name, signal in SIGNALS.items() if signal.repeat),
                SESSION_END_NOTICE_SIGNAL,
                IDLE_SLEEP_SIGNAL,
            }
        ),
    )
    worker.add_argument("--owner-token", help=argparse.SUPPRESS)
    worker.add_argument("--speed", type=float, default=1.0)

    test = subparsers.add_parser("test", help="run a quick red/yellow/green hardware test")
    test.add_argument("--dry-run", action="store_true", help="print GPIO states instead of touching hardware")
    _add_transport_options(test)

    return parser


def main(argv: Sequence[str] | None = None) -> int:
    # CLI 只负责把不同入口汇入同一套 runtime：Hook、手工播放和硬件测试
    # 最终都会复用信号/会话状态逻辑，避免各入口各自维护一份状态机。
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.command == "list":
        return list_signals()
    if args.command == "play":
        _apply_transport_options(args)
        return play_signal(args.signal, dry_run=args.dry_run, speed=args.speed, quiet=args.quiet)
    if args.command == "install-hooks":
        from signal_light.hook_installer import run_install_wizard

        try:
            return run_install_wizard(
                selected_agents=args.agents,
                all_agents=args.all,
                yes=args.yes,
                dry_run=args.dry_run,
            )
        except ValueError as exc:
            print(str(exc), file=sys.stderr)
            return 2
    if args.command == "configure-mobile":
        return configure_mobile(args.urls, args.token)
    if args.command == "codex-hook":
        event = args.event_option or args.event
        from signal_light.codex_hook import choose_signal, read_codex_hook_input, session_key

        hook_argv = ["signal-light", "--event", event] if event else ["signal-light"]
        hook_input = read_codex_hook_input(hook_argv, sys.stdin.read(), os.environ)
        # Hook 输入的格式可能随 Codex 版本变化；适配器负责容错解析并归一化为
        # 项目内部信号名，CLI 不直接依赖某一种 JSON 字段结构。
        signal = choose_signal(hook_input)
        key = session_key(hook_input, os.environ)
        return play_hook_signal(signal, session_key=key, dry_run=args.dry_run, quiet=True)
    if args.command == "claude-code-hook":
        event = args.event_option or args.event
        from signal_light.claude_code_hook import choose_signal as cc_choose_signal
        from signal_light.claude_code_hook import read_hook_input, session_key as cc_session_key

        hook_argv = ["signal-light", "--event", event] if event else ["signal-light"]
        hook_input = read_hook_input(hook_argv, sys.stdin.read())
        signal = cc_choose_signal(hook_input)
        key = cc_session_key(hook_input, os.environ)
        return play_hook_signal(signal, session_key=key, dry_run=args.dry_run, quiet=True)
    if args.command == "status":
        print(json.dumps(read_session_snapshot(), ensure_ascii=False, indent=2))
        return 0
    if args.command == "test":
        _apply_transport_options(args)
        return run_test(dry_run=args.dry_run)
    if args.command == "worker":
        return run_worker(args.signal, speed=args.speed)

    parser.print_help()
    return 2


def _add_transport_options(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--backend",
        choices=("http", "serial", "ble", "mobile"),
        help="display backend; use mobile for one or more Android devices",
    )
    parser.add_argument("--http-url", help="ESP32-C3 base URL, for example http://192.168.4.1")
    parser.add_argument("--serial-port", help="ESP32-C3 serial port, for example COM5 or /dev/ttyACM0")
    parser.add_argument("--serial-baud", type=int, help="ESP32-C3 serial baud rate")
    parser.add_argument("--ble-name", help="ESP32-C3 BLE device name; defaults to rgb-c3")
    parser.add_argument("--ble-address", help="ESP32-C3 BLE address; skips name scanning when provided")
    parser.add_argument(
        "--mobile-urls",
        help="comma-separated Android URLs, for example http://192.168.1.20:17321,http://192.168.1.21:17321",
    )
    parser.add_argument("--mobile-token", help="shared token configured in the Android app")


def _apply_transport_options(args: argparse.Namespace) -> None:
    updates = {
        "SIGNAL_LIGHT_BACKEND": getattr(args, "backend", None),
        "SIGNAL_LIGHT_HTTP_URL": getattr(args, "http_url", None),
        "SIGNAL_LIGHT_SERIAL_PORT": getattr(args, "serial_port", None),
        "SIGNAL_LIGHT_SERIAL_BAUD": getattr(args, "serial_baud", None),
        "SIGNAL_LIGHT_BLE_NAME": getattr(args, "ble_name", None),
        "SIGNAL_LIGHT_BLE_ADDRESS": getattr(args, "ble_address", None),
        "SIGNAL_LIGHT_MOBILE_URLS": getattr(args, "mobile_urls", None),
        "SIGNAL_LIGHT_MOBILE_TOKEN": getattr(args, "mobile_token", None),
    }
    for key, value in updates.items():
        if value is not None:
            os.environ[key] = str(value)


def list_signals() -> int:
    print("Signal language:")
    for signal in SIGNALS.values():
        print(f"- {signal.name}: {signal.summary} {signal.attention}")
    return 0


def play_signal(signal_name: str, *, dry_run: bool = False, speed: float = 1.0, quiet: bool = False) -> int:
    signal = SIGNALS.get(signal_name)
    if signal is None:
        if not quiet:
            print(f"Unknown signal: {signal_name}", file=sys.stderr)
        return 2

    if not quiet:
        print(f"Playing {signal.name}: {signal.summary}")

    try:
        if dry_run:
            if signal.repeat:
                _preview_repeating_signal(signal, speed=speed)
            else:
                signal.play(DryRunLight(), speed=speed)
        else:
            if signal.name in {"idle", "off"}:
                clear_session_state()
            apply_signal(signal, speed=speed)
    except SignalLightError as exc:
        if not quiet:
            print(str(exc), file=sys.stderr)
        return 1

    return 0


def play_hook_signal(
    signal_name: str,
    *,
    session_key: str,
    dry_run: bool = False,
    speed: float = 1.0,
    quiet: bool = False,
) -> int:
    signal = SIGNALS.get(signal_name)
    if signal is None and signal_name not in HOOK_CONTROL_SIGNALS:
        if not quiet:
            print(f"Unknown signal: {signal_name}", file=sys.stderr)
        return 2

    if dry_run:
        if not quiet:
            print(f"Session {session_key}: {signal_name}")
        if signal is None:
            return 0
        if signal.repeat:
            _preview_repeating_signal(signal, speed=speed)
        else:
            signal.play(DryRunLight(), speed=speed)
        return 0

    try:
        # Hook 不能直接覆盖全局灯光：并发的 Codex 会话会通过 session_key 汇总，
        # 再由 runtime 选择当前最需要用户注意的那个状态。
        aggregate = apply_session_signal(session_key, signal_name, speed=speed)
    except SignalLightError as exc:
        if not quiet:
            print(str(exc), file=sys.stderr)
        return 1

    if not quiet:
        print(f"Session {session_key}: {signal_name}; aggregate={aggregate}")
    return 0


def _preview_repeating_signal(signal: AgentSignal, *, speed: float) -> None:
    signal.play(DryRunLight(), speed=speed, cycles=2)


def run_test(*, dry_run: bool = False) -> int:
    test_signal = AgentSignal(
        name="test",
        summary="red/yellow/green wiring test",
        attention="",
        frames=(
            Frame(red=True, seconds=0.35),
            Frame(yellow=True, seconds=0.35),
            Frame(green=True, seconds=0.35),
            Frame(red=True, yellow=True, green=True, seconds=0.35),
        ),
        loops=2,
    )

    try:
        if dry_run:
            test_signal.play(DryRunLight())
        else:
            mapping = LightMapping.from_env(os.environ)
            if mapping.backend in {"mobile", "android"}:
                client = MobileStatusClient(mapping)
                for state in ("thinking", "working", "permission", "blocked", "session_done", "idle"):
                    client.send(state, message=f"连接测试 · {state}")
                    time.sleep(0.7)
            else:
                with SignalLight(mapping) as light:
                    test_signal.play(light)
    except SignalLightError as exc:
        print(str(exc), file=sys.stderr)
        return 1

    return 0


def configure_mobile(urls: str, token: str) -> int:
    # 将连接信息保存到用户目录，而非仓库配置；这样 Hook 是独立进程时也能自动
    # 读取同一份手机/云端地址和口令。
    mapping = LightMapping.from_env(
        {
            "SIGNAL_LIGHT_BACKEND": "mobile",
            "SIGNAL_LIGHT_MOBILE_URLS": urls,
            "SIGNAL_LIGHT_MOBILE_TOKEN": token,
        }
    )
    if not mapping.mobile_urls:
        print("At least one mobile URL is required.", file=sys.stderr)
        return 2
    if len(token.strip()) < 4:
        print("Mobile token must contain at least 4 characters.", file=sys.stderr)
        return 2

    path = Path(os.environ.get("SIGNAL_LIGHT_CONFIG", "~/.statusled.json")).expanduser()
    existing: dict[str, object] = {}
    try:
        parsed = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(parsed, dict):
            existing = parsed
    except (FileNotFoundError, OSError, json.JSONDecodeError):
        pass
    existing.update(
        {
            "SIGNAL_LIGHT_BACKEND": "mobile",
            "SIGNAL_LIGHT_MOBILE_URLS": ",".join(mapping.mobile_urls),
            "SIGNAL_LIGHT_MOBILE_TOKEN": token.strip(),
        }
    )
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(existing, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Saved mobile display configuration: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
