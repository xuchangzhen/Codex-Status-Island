"""Hardware and transport adapters for the traffic signal model."""

from __future__ import annotations

import asyncio
import json
import os
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Mapping, Protocol
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


ESP32_UART_RX_UUID = "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"


@dataclass(frozen=True)
class LightMapping:
    """ESP32-C3 transport settings for a signal light."""

    backend: str = "http"
    http_url: str = "http://192.168.4.1"
    serial_port: str | None = None
    serial_baud: int = 115200
    ble_name: str = "rgb-c3"
    ble_address: str | None = None
    esp32_brightness: float = 1.0
    esp32_color_order: str = "rbg"
    max_duty: int = 1023
    request_timeout: float = 2.0
    mobile_urls: tuple[str, ...] = ()
    mobile_token: str = "codex"

    @classmethod
    def from_env(cls, environ: Mapping[str, str]) -> "LightMapping":
        # 环境变量适合一次性覆盖，持久化配置适合 Hook 子进程继承；先合并两者，
        # 再生成不可变映射，使后续传输层不关心配置来源。
        values: Mapping[str, str] = _with_user_config(environ)
        backend = (
            values.get("SIGNAL_LIGHT_BACKEND")
            or values.get("SIGNAL_LIGHT_TRANSPORT")
            or _infer_backend(values)
        )
        http_url = (
            values.get("SIGNAL_LIGHT_HTTP_URL")
            or values.get("SIGNAL_LIGHT_ESP32_URL")
            or "http://192.168.4.1"
        )
        mobile_urls = _csv_urls(values.get("SIGNAL_LIGHT_MOBILE_URLS", ""))
        return cls(
            backend=backend.strip().lower(),
            http_url=http_url.strip().rstrip("/") or "http://192.168.4.1",
            serial_port=_optional_env(values, "SIGNAL_LIGHT_SERIAL_PORT"),
            serial_baud=_int_env(values, "SIGNAL_LIGHT_SERIAL_BAUD", 115200),
            ble_name=values.get("SIGNAL_LIGHT_BLE_NAME", "rgb-c3").strip() or "rgb-c3",
            ble_address=_optional_env(values, "SIGNAL_LIGHT_BLE_ADDRESS"),
            esp32_brightness=_float_env(values, "SIGNAL_LIGHT_ESP32_BRIGHTNESS", 1.0),
            esp32_color_order=_color_order_env(values, "SIGNAL_LIGHT_ESP32_COLOR_ORDER", "rbg"),
            max_duty=_int_env(values, "SIGNAL_LIGHT_MAX_DUTY", 1023),
            request_timeout=_float_env(values, "SIGNAL_LIGHT_TIMEOUT", 2.0),
            mobile_urls=mobile_urls,
            mobile_token=values.get("SIGNAL_LIGHT_MOBILE_TOKEN", "codex").strip() or "codex",
        )


class SignalLightError(RuntimeError):
    """Raised when the signal light hardware cannot be controlled."""


class MobileStatusClient:
    """将语义状态推送给一个或多个 Android 本地服务或 Cloudflare 中继。"""

    def __init__(self, mapping: LightMapping) -> None:
        self.mapping = mapping

    def send(self, status: str, *, message: str = "") -> None:
        if not self.mapping.mobile_urls:
            raise SignalLightError(
                "SIGNAL_LIGHT_MOBILE_URLS is required when SIGNAL_LIGHT_BACKEND=mobile."
            )

        body = json.dumps(
            {
                "status": status,
                "message": message,
                "source": "Codex",
                "updated_at": int(time.time()),
            },
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        failures: list[str] = []
        successes = 0
        # 同一事件可扇出到手机、平板或 Worker。只要有一个端点成功就算成功，避免
        # 某台休眠设备阻断其余在线设备的状态更新。
        for base_url in self.mapping.mobile_urls:
            request = Request(
                base_url.rstrip("/") + "/api/status",
                data=body,
                headers={
                    "Content-Type": "application/json; charset=utf-8",
                    "X-StatusLed-Token": self.mapping.mobile_token,
                },
                method="POST",
            )
            try:
                with urlopen(request, timeout=self.mapping.request_timeout) as response:
                    payload = response.read().decode("utf-8", errors="replace")
                _raise_for_mobile_response(payload)
                successes += 1
            except HTTPError as exc:
                failures.append(f"{base_url}: {exc}")
            except (URLError, OSError, SignalLightError) as exc:
                # 部分 Python TLS 环境与 Worker 的 HTTPS 握手不兼容；仅 HTTPS 失败
                # 时改用系统 curl，局域网 HTTP 仍保留原始错误以便排查。
                if base_url.startswith("https://"):
                    try:
                        _post_mobile_with_curl(
                            base_url.rstrip("/") + "/api/status",
                            body,
                            self.mapping.mobile_token,
                        )
                        successes += 1
                        continue
                    except SignalLightError as curl_exc:
                        failures.append(f"{base_url}: {exc}; curl fallback: {curl_exc}")
                        continue
                failures.append(f"{base_url}: {exc}")

        # A sleeping/offline tablet must not prevent an online phone from updating.
        if successes == 0:
            raise SignalLightError("No mobile display accepted the status: " + "; ".join(failures))



def _post_mobile_with_curl(url: str, body: bytes, token: str) -> None:
    import subprocess
    try:
        result = subprocess.run(
            [
                "curl", "--fail", "--silent", "--show-error",
                "--connect-timeout", "8", "--max-time", "15",
                "-X", "POST", url,
                "-H", "Content-Type: application/json; charset=utf-8",
                "-H", f"X-StatusLed-Token: {token}",
                "--data-binary", "@-",
            ],
            input=body,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=True,
            timeout=20,
        )
    except FileNotFoundError as exc:
        raise SignalLightError("系统未找到 curl") from exc
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
        error = getattr(exc, "stderr", b"") or b""
        if isinstance(error, bytes):
            error = error.decode("utf-8", errors="replace")
        raise SignalLightError(str(error).strip() or "curl 请求失败") from exc
    _raise_for_mobile_response(result.stdout.decode("utf-8", errors="replace"))


class _Driver(Protocol):
    def connect(self) -> None:
        ...

    def close(self) -> None:
        ...

    def write(self, *, green: bool = False, yellow: bool = False, red: bool = False) -> None:
        ...

    def write_brightness(self, *, green: float = 0.0, yellow: float = 0.0, red: float = 0.0) -> None:
        ...

    def off(self) -> None:
        ...


class SignalLight:
    """LightWriter-compatible facade for ESP32-C3 backends."""

    def __init__(self, mapping: LightMapping | None = None) -> None:
        self.mapping = mapping or LightMapping()
        self._driver: _Driver | None = None

    def __enter__(self) -> "SignalLight":
        self.connect()
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def connect(self) -> None:
        if self._driver is not None:
            return
        self._driver = _build_driver(self.mapping)
        self._driver.connect()

    def close(self) -> None:
        if self._driver is None:
            return
        self._driver.close()
        self._driver = None

    def off(self) -> None:
        self.write(green=False, yellow=False, red=False)

    def write(self, *, green: bool = False, yellow: bool = False, red: bool = False) -> None:
        if self._driver is None:
            self.connect()
        assert self._driver is not None
        self._driver.write(green=green, yellow=yellow, red=red)

    def write_brightness(self, *, green: float = 0.0, yellow: float = 0.0, red: float = 0.0) -> None:
        if self._driver is None:
            self.connect()
        assert self._driver is not None
        self._driver.write_brightness(green=green, yellow=yellow, red=red)


class _ESP32CommandDriver:
    def __init__(self, mapping: LightMapping) -> None:
        self.mapping = mapping

    def connect(self) -> None:
        return

    def close(self) -> None:
        return

    def off(self) -> None:
        self.write()

    def write(self, *, green: bool = False, yellow: bool = False, red: bool = False) -> None:
        self.write_brightness(
            green=1.0 if green else 0.0,
            yellow=1.0 if yellow else 0.0,
            red=1.0 if red else 0.0,
        )

    def write_brightness(self, *, green: float = 0.0, yellow: float = 0.0, red: float = 0.0) -> None:
        color = _traffic_to_rgb(
            green=green,
            yellow=yellow,
            red=red,
            max_duty=self.mapping.max_duty,
            master_brightness=self.mapping.esp32_brightness,
            color_order=self.mapping.esp32_color_order,
        )
        power = any(value > 0 for value in color)
        command = {
            "cmd": "set",
            "power": power,
            "color": color,
            "blink_hz": 0,
            "brightness": 1.0,
        }
        self._send(command)

    def _send(self, command: dict[str, object]) -> None:
        raise NotImplementedError


class _HTTPESP32Driver(_ESP32CommandDriver):
    def _send(self, command: dict[str, object]) -> None:
        body = json.dumps(command, separators=(",", ":")).encode("utf-8")
        request = Request(
            self.mapping.http_url + "/api/control",
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urlopen(request, timeout=self.mapping.request_timeout) as response:
                payload = response.read().decode("utf-8", errors="replace")
        except HTTPError as exc:
            raise SignalLightError(f"ESP32-C3 HTTP request failed: HTTP {exc.code}") from exc
        except URLError as exc:
            raise SignalLightError(f"ESP32-C3 HTTP request failed: {exc.reason}") from exc
        _raise_for_esp32_response(payload)


class _SerialESP32Driver(_ESP32CommandDriver):
    def __init__(self, mapping: LightMapping) -> None:
        super().__init__(mapping)
        self._serial = None

    def connect(self) -> None:
        if self._serial is not None:
            return
        if not self.mapping.serial_port:
            raise SignalLightError("SIGNAL_LIGHT_SERIAL_PORT is required when SIGNAL_LIGHT_BACKEND=serial.")
        try:
            import serial
        except ImportError as exc:
            raise SignalLightError("pyserial is not installed. Install pc-esp32-signal-light[serial].") from exc

        try:
            self._serial = serial.Serial(
                self.mapping.serial_port,
                self.mapping.serial_baud,
                timeout=self.mapping.request_timeout,
                write_timeout=self.mapping.request_timeout,
            )
        except Exception as exc:
            raise SignalLightError(f"Failed to open serial port {self.mapping.serial_port}: {exc}") from exc

    def close(self) -> None:
        if self._serial is None:
            return
        self._serial.close()
        self._serial = None

    def _send(self, command: dict[str, object]) -> None:
        if self._serial is None:
            self.connect()
        assert self._serial is not None
        line = json.dumps(command, separators=(",", ":")).encode("utf-8") + b"\n"
        try:
            self._serial.write(line)
            self._serial.flush()
            response = self._read_response()
        except Exception as exc:
            raise SignalLightError(f"ESP32-C3 serial write failed: {exc}") from exc
        if response:
            _raise_for_esp32_response(response)

    def _read_response(self) -> str:
        assert self._serial is not None
        deadline = time.monotonic() + self.mapping.request_timeout
        while time.monotonic() < deadline:
            line = self._serial.readline()
            if not line:
                continue
            text = line.decode("utf-8", errors="replace").strip()
            if text.startswith("{"):
                return text
        return ""


class _BLEESP32Driver(_ESP32CommandDriver):
    def __init__(self, mapping: LightMapping) -> None:
        super().__init__(mapping)
        self._loop: asyncio.AbstractEventLoop | None = None
        self._client = None

    def connect(self) -> None:
        if self._client is not None:
            return
        try:
            from bleak import BleakClient, BleakScanner
        except ImportError as exc:
            raise SignalLightError("bleak is not installed. Install pc-esp32-signal-light[ble].") from exc

        self._loop = asyncio.new_event_loop()
        try:
            address = self.mapping.ble_address
            if not address:
                address = self._loop.run_until_complete(_find_ble_address(BleakScanner, self.mapping.ble_name))
            client = BleakClient(address, timeout=self.mapping.request_timeout)
            self._loop.run_until_complete(client.connect())
        except Exception as exc:
            self.close()
            raise SignalLightError(f"Failed to connect BLE device {self.mapping.ble_name}: {exc}") from exc
        self._client = client

    def close(self) -> None:
        if self._loop is None:
            return
        try:
            if self._client is not None:
                self._loop.run_until_complete(self._client.disconnect())
        finally:
            self._client = None
            self._loop.close()
            self._loop = None

    def _send(self, command: dict[str, object]) -> None:
        if self._client is None:
            self.connect()
        assert self._client is not None
        assert self._loop is not None
        payload = json.dumps(command, separators=(",", ":")).encode("utf-8")
        try:
            self._loop.run_until_complete(
                self._client.write_gatt_char(ESP32_UART_RX_UUID, payload, response=True)
            )
        except Exception as exc:
            raise SignalLightError(f"ESP32-C3 BLE write failed: {exc}") from exc


async def _find_ble_address(scanner_cls: object, name: str) -> str:
    devices = await scanner_cls.discover(timeout=5.0)
    for device in devices:
        if getattr(device, "name", None) == name:
            return str(device.address)
    raise SignalLightError(f"BLE device named {name!r} was not found.")


def _build_driver(mapping: LightMapping) -> _Driver:
    if mapping.backend in {"http", "esp32-http"}:
        return _HTTPESP32Driver(mapping)
    if mapping.backend in {"serial", "uart", "esp32-serial"}:
        return _SerialESP32Driver(mapping)
    if mapping.backend in {"ble", "esp32-ble"}:
        return _BLEESP32Driver(mapping)
    raise SignalLightError("Unsupported SIGNAL_LIGHT_BACKEND. Use http, serial, or ble.")


def _traffic_to_rgb(
    *,
    green: float,
    yellow: float,
    red: float,
    max_duty: int,
    master_brightness: float,
    color_order: str = "rbg",
) -> list[int]:
    # 黄灯由红、绿两路同时点亮；color_order 可适配不同 RGB 灯带的实际接线顺序，
    # 因而上层信号语言始终使用交通灯语义，无需理解硬件通道。
    master = _clamp_float(master_brightness)
    red_level = max(_clamp_float(red), _clamp_float(yellow)) * master
    green_level = max(_clamp_float(green), _clamp_float(yellow)) * master
    blue_level = 0.0
    levels = {"r": red_level, "g": green_level, "b": blue_level}
    return [int(round(levels[channel] * max_duty)) for channel in color_order]


def _raise_for_esp32_response(payload: str) -> None:
    if not payload.strip():
        return
    try:
        parsed = json.loads(payload)
    except json.JSONDecodeError:
        return
    if isinstance(parsed, dict) and parsed.get("ok") is False:
        raise SignalLightError(f"ESP32-C3 rejected command: {parsed.get('error', parsed)}")


def _raise_for_mobile_response(payload: str) -> None:
    if not payload.strip():
        return
    try:
        parsed = json.loads(payload)
    except json.JSONDecodeError as exc:
        raise SignalLightError("mobile display returned invalid JSON") from exc
    if not isinstance(parsed, dict) or parsed.get("ok") is not True:
        detail = parsed.get("error", parsed) if isinstance(parsed, dict) else parsed
        raise SignalLightError(f"mobile display rejected status: {detail}")


def _infer_backend(environ: Mapping[str, str]) -> str:
    if environ.get("SIGNAL_LIGHT_MOBILE_URLS"):
        return "mobile"
    if environ.get("SIGNAL_LIGHT_HTTP_URL") or environ.get("SIGNAL_LIGHT_ESP32_URL"):
        return "http"
    if environ.get("SIGNAL_LIGHT_SERIAL_PORT"):
        return "serial"
    if environ.get("SIGNAL_LIGHT_BLE_ADDRESS") or environ.get("SIGNAL_LIGHT_BLE_NAME"):
        return "ble"
    return "http"


def _csv_urls(value: str) -> tuple[str, ...]:
    urls = []
    for item in value.split(","):
        url = item.strip().rstrip("/")
        if url:
            urls.append(url if "://" in url else "http://" + url)
    return tuple(dict.fromkeys(urls))


def _with_user_config(environ: Mapping[str, str]) -> Mapping[str, str]:
    # 测试/调用方传入显式映射时必须保持可预测；常规 CLI 和 Hook 传入 os.environ，
    # 才叠加用户目录中的持久化配置。
    if environ is not os.environ:
        return environ
    path = Path(environ.get("SIGNAL_LIGHT_CONFIG", "~/.statusled.json")).expanduser()
    try:
        parsed = json.loads(path.read_text(encoding="utf-8"))
    except (FileNotFoundError, OSError, json.JSONDecodeError):
        parsed = {}
    merged = {str(key): str(value) for key, value in parsed.items()} if isinstance(parsed, dict) else {}
    merged.update(environ)
    return merged


def _optional_env(environ: Mapping[str, str], key: str) -> str | None:
    value = environ.get(key)
    if value is None:
        return None
    stripped = value.strip()
    return stripped or None


def _int_env(environ: Mapping[str, str], key: str, default: int) -> int:
    try:
        return int(environ.get(key, str(default)))
    except ValueError:
        return default


def _float_env(environ: Mapping[str, str], key: str, default: float) -> float:
    try:
        return float(environ.get(key, str(default)))
    except ValueError:
        return default


def _color_order_env(environ: Mapping[str, str], key: str, default: str) -> str:
    value = environ.get(key, default).strip().lower()
    if sorted(value) != ["b", "g", "r"]:
        return default
    return value


def _clamp_float(value: float) -> float:
    return max(0.0, min(1.0, float(value)))
