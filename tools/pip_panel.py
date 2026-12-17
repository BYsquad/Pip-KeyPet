
#!/usr/bin/env python3
"""Pip PWA, authenticated single-board USB gateway and push sender."""
import argparse
import base64
from functools import lru_cache
from collections import deque
from contextlib import closing
import hashlib
import hmac
import io
from http import HTTPStatus
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import queue
import re
import secrets
import sqlite3
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import parse_qs, urlsplit
from urllib.request import Request, urlopen
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]
DOCS = ROOT / "docs"
RELEASE_REPO = "BYsquad/Pip-KeyPet"
USB_ASSETS = {"keypet-c-usb.zip"}
USB_PARTS = (
    (0, "bootloader/bootloader.bin", 0x8000),
    (0x8000, "partition_table/partition-table.bin", 0x1000),
    (0xF000, "ota_data_initial.bin", 0x2000),
    (0x20000, "keypet.bin", 4 * 1024 * 1024),
)

def github_bytes(url, maximum):
    with urlopen(Request(url, headers={"User-Agent": "Pip-KeyPet USB gateway"}), timeout=15) as response:
        data = response.read(maximum + 1)
    if len(data) > maximum:
        raise ValueError("Файл с GitHub больше допустимого")
    return data


def github_firmware(tag, name):
    if not isinstance(tag, str) or not isinstance(name, str):
        raise ValueError("Выберите USB-архив C-прошивки из релиза Pip")
    return cached_github_firmware(tag, name)


@lru_cache(maxsize=3)
def cached_github_firmware(tag, name):
    if (len(tag) > 64 or
            not re.fullmatch(r"v?[0-9]+(?:[.][0-9]+){1,2}(?:-[a-zA-Z0-9.]+)?", tag)
            or name not in USB_ASSETS):
        raise ValueError("Выберите USB-архив C-прошивки из релиза Pip")
    release = json.loads(github_bytes(f"https://api.github.com/repos/{RELEASE_REPO}/releases/tags/{tag}", 512 * 1024))
    asset = next((item for item in release["assets"] if item["name"] == name and item["state"] == "uploaded"), None)
    if release.get("draft") or asset is None or not 0 < asset["size"] <= 5 * 1024 * 1024:
        raise ValueError("Подходящий архив в релизе отсутствует")
    data = github_bytes(f"https://github.com/{RELEASE_REPO}/releases/download/{tag}/{name}", asset["size"])
    digest = asset.get("digest")
    if len(data) != asset["size"] or digest and digest != "sha256:" + hashlib.sha256(data).hexdigest():
        raise ValueError("Файл с GitHub не совпал с описанием релиза")
    with ZipFile(io.BytesIO(data)) as archive:
        parts = []
        for address, path, limit in USB_PARTS:
            entry = archive.getinfo(path)
            if not 0 < entry.file_size <= limit:
                raise ValueError("Неподходящий размер части прошивки")
            part = archive.read(entry)
            if address == 0x20000 and (len(part) < 1024 or part[0] != 0xE9 or part[12:14] != bytes((9, 0)) or part[80:87] != b"keypet\0"):
                raise ValueError("Архив не содержит образ Pip для ESP32-S3")
            parts.append({"address": address, "data": base64.b64encode(part).decode("ascii")})
    return parts

WEB_PUSH_HOSTS = {
    "fcm.googleapis.com", "android.googleapis.com", "updates.push.services.mozilla.com",
    "web.push.apple.com", "web.push.microsoft.com",
}
EVENT_TEXT = {
    "battery-low": "Пипу пора на зарядку.",
    "battery-full": "Пип полностью зарядился.",
    "offline": "USB-шлюз потерял связь с Пипом.",
    "firmware": "Прошивка записана. Пип перезагружается.",
    "test": "Тестовое уведомление от панели Пипа.",
}


def valid_endpoint(value):
    if not isinstance(value, str) or not 1 <= len(value) <= 2048:
        return False
    try:
        url = urlsplit(value)
        host = url.hostname or ""
        return (url.scheme == "https" and url.port in (None, 443) and not url.username
                and not url.password and not url.fragment and
                (host in WEB_PUSH_HOSTS or host.endswith((".push.apple.com", ".notify.windows.com"))))
    except ValueError:
        return False


def subscription(data, removing=False):
    if not isinstance(data, dict):
        raise ValueError("Неверная подписка")
    kind, value = data.get("kind"), data.get("value")
    if kind == "android":
        if not isinstance(value, str) or not 24 <= len(value) <= 4096 or not value.isascii() or any(c.isspace() for c in value):
            raise ValueError("Неверный FCM-токен")
        return kind, value, value
    if kind == "web":
        endpoint = value if removing else (value.get("endpoint") if isinstance(value, dict) else None)
        if not valid_endpoint(endpoint):
            raise ValueError("Неизвестный Web Push провайдер")
        if not removing:
            keys = value.get("keys")
            if not isinstance(keys, dict) or set(keys) != {"auth", "p256dh"}:
                raise ValueError("Не хватает ключей Web Push")
            for key, size in (("auth", 16), ("p256dh", 65)):
                raw = keys[key]
                if not isinstance(raw, str) or len(raw) > 100:
                    raise ValueError("Неверный ключ Web Push")
                try:
                    decoded = base64.b64decode(raw + "=" * (-len(raw) % 4), altchars=b"-_", validate=True)
                except ValueError:
                    raise ValueError("Неверный ключ Web Push") from None
                if len(decoded) != size:
                    raise ValueError("Неверная длина ключа Web Push")
            value = {"endpoint": endpoint, "keys": keys}
        return kind, endpoint, value
    raise ValueError("Неизвестный тип подписки")


class Push:
    def __init__(self, path):
        self.path = path
        self.vapid = os.getenv("PIP_VAPID_PUBLIC", "")
        self.private = os.getenv("PIP_VAPID_PRIVATE", "")
        self.subject = os.getenv("PIP_VAPID_SUBJECT", "")
        if any((self.vapid, self.private, self.subject)) and not all((self.vapid, self.private, self.subject)):
            raise ValueError("Нужны PIP_VAPID_PUBLIC, PIP_VAPID_PRIVATE и PIP_VAPID_SUBJECT")
        if self.vapid:
            __import__('pywebpush')
        self.firebase = None
        client_file = os.getenv("PIP_FIREBASE_CLIENT")
        if client_file:
            import firebase_admin
            from firebase_admin import messaging
            client = json.loads(Path(client_file).read_text(encoding="utf-8-sig"))
            info = client["project_info"]
            app = next(item for item in client["client"] if item["client_info"]["android_client_info"]["package_name"] == "com.keypet.pip")
            self.firebase = {
                "projectId": info["project_id"], "senderId": info["project_number"],
                "appId": app["client_info"]["mobilesdk_app_id"], "apiKey": app["api_key"][0]["current_key"],
            }
            firebase_admin.initialize_app(options={"projectId": self.firebase["projectId"]})
            self.fcm = messaging
        path.parent.mkdir(parents=True, exist_ok=True)
        if not path.exists():
            fd = os.open(path, os.O_CREAT | os.O_WRONLY, 0o600)
            os.close(fd)
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS subscriptions(kind TEXT, id TEXT, body TEXT, PRIMARY KEY(kind,id))")
        self.jobs = queue.Queue(maxsize=32)
        threading.Thread(target=self.worker, daemon=True).start()

    def change(self, data, removing=False):
        kind, key, value = subscription(data, removing)
        if not removing and not (self.vapid if kind == "web" else self.firebase):
            raise ValueError("Этот push-канал не настроен на шлюзе")
        with closing(sqlite3.connect(self.path)) as db, db:
            if removing:
                db.execute("DELETE FROM subscriptions WHERE kind=? AND id=?", (kind, key))
            else:
                db.execute("BEGIN IMMEDIATE")
                if db.execute("SELECT COUNT(*) FROM subscriptions").fetchone()[0] >= 100 and not db.execute(
                    "SELECT 1 FROM subscriptions WHERE kind=? AND id=?", (kind, key)
                ).fetchone():
                    raise ValueError("Достигнут лимит подписок")
                db.execute("INSERT OR REPLACE INTO subscriptions VALUES(?,?,?)", (kind, key, json.dumps(value)))

    def emit(self, kind):
        try:
            self.jobs.put_nowait(kind)
        except queue.Full:
            return False
        return True

    def worker(self):
        while True:
            event = self.jobs.get()
            message = {"kind": event, "body": EVENT_TEXT[event]}
            try:
                with closing(sqlite3.connect(self.path)) as db, db:
                    rows = db.execute("SELECT kind, id, body FROM subscriptions").fetchall()
                for kind, key, raw in rows:
                    try:
                        value = json.loads(raw)
                        if kind == "web" and self.vapid:
                            from pywebpush import webpush
                            from requests import Session

                            class PushSession(Session):
                                def post(self, url, **kwargs):
                                    return super().post(url, **kwargs, allow_redirects=False)

                            with PushSession() as session:
                                webpush(subscription_info=value, data=json.dumps(message, ensure_ascii=False),
                                        vapid_private_key=self.private, vapid_claims={"sub": self.subject},
                                        ttl=240, timeout=8, requests_session=session)
                        if kind == "android" and self.firebase:
                            self.fcm.send(self.fcm.Message(token=value,
                                notification=self.fcm.Notification(title="Пип", body=message["body"]), data=message,
                                android=self.fcm.AndroidConfig(priority="high",
                                    notification=self.fcm.AndroidNotification(channel_id="pip_alerts", tag=event))))
                    except Exception as error:
                        response = getattr(error, "response", None)
                        if (getattr(response, "status_code", None) in (404, 410)
                                or error.__class__.__name__ == "UnregisteredError"):
                            self.change({"kind": kind, "value": key}, True)
                        else:
                            print("push:", type(error).__name__, file=sys.stderr)
            except Exception as error:
                print("push worker:", type(error).__name__, file=sys.stderr)


class Battery:
    def __init__(self):
        self.low = None
        self.full = False

    def observe(self, percent, charging):
        if not 0 <= percent <= 100:
            return None
        low = not charging and percent <= 15
        full = charging and percent >= 100
        event = "battery-low" if low and not self.low else "battery-full" if full and not self.full else None
        if not low and (charging or percent >= 20):
            self.low = False
        elif low:
            self.low = True
        if full or not charging or percent < 95:
            self.full = full
        return event


class Board:
    def __init__(self, port, push, enabled=True):
        self.port = port
        self.push = push
        self.socket = None
        self.lock = threading.RLock()
        self.ring = deque(maxlen=5000)
        self.latest = {}
        self.sequence = 0
        self.session = secrets.token_hex(8)
        self.battery = Battery()
        self.offline_pending = False
        self.last = 0.0
        self.online = False
        self.flash = {"running": False, "result": None}
        if enabled:
            try:
                import serial
                from serial.tools.list_ports import comports
            except ModuleNotFoundError:
                if port:
                    raise
                print("USB-шлюз: установите зависимости tools/pip-panel-requirements.txt. Прямой USB в PWA доступен.", file=sys.stderr)
                return
            self.serial = serial
            self.list_ports = comports
            threading.Thread(target=self.reader, daemon=True).start()

    def detect(self):
        if self.port:
            return self.port
        ports = [port.device for port in self.list_ports() if (port.vid, port.pid) == (0x303A, 0x1001)]
        return ports[0] if len(ports) == 1 else None

    def reset_session(self):
        with self.lock:
            self.online = False
            self.latest.clear()
            self.ring.clear()
            self.session = secrets.token_hex(8)
            self.sequence = 0
            self.battery = Battery()

    def send(self, command, session=None):
        if not isinstance(command, str) or not command or any(c in command for c in "\x00\r\n"):
            raise ValueError("Неверная команда")
        data = (command + "\n").encode()
        if len(data) > 280:
            raise ValueError("Команда длиннее 280 байт")
        with self.lock:
            if session != self.session:
                raise RuntimeError("Устройство сменилось, дождитесь новых настроек")
            if self.socket is None or self.flash["running"]:
                raise RuntimeError("Пип не подключён к шлюзу")
            self.socket.write(data)

    def publish(self, line):
        with self.lock:
            self.sequence += 1
            self.ring.append((self.sequence, line))
            tag = line[:2]
            if tag in {"@S", "@C", "@N", "@T"}:
                self.latest[tag] = line
            if tag == "@K":
                self.latest[line.split(" ", 2)[1]] = line
        if tag == "@S":
            try:
                status = json.loads(line[3:])
                percent = int(status["bat"])
                charging = bool(status["ch"])
            except (ValueError, KeyError, TypeError):
                return
            with self.lock:
                self.last = time.monotonic()
                self.online = True
                self.offline_pending = False
                event = self.battery.observe(percent, charging)
            if event:
                self.push.emit(event)

    def events(self, cursor, session=None):
        with self.lock:
            if session is not None and session != self.session:
                cursor = 0
            if not cursor or cursor > self.sequence or (self.ring and cursor < self.ring[0][0] - 1):
                lines = [line for key, line in self.latest.items() if key != "@T"]
                if "@T" in self.latest:
                    lines.append(self.latest["@T"])
            else:
                lines = [line for seq, line in self.ring if seq > cursor]
            return {"session": self.session, "cursor": self.sequence, "connected": self.online, "lines": lines}

    def check_offline(self):
        with self.lock:
            if (self.online or self.offline_pending) and time.monotonic() - self.last > 12:
                self.offline_pending = False
                self.online = False
                if not self.flash["running"]:
                    self.push.emit("offline")

    def reader(self):
        while True:
            port = self.detect()
            with self.lock:
                flashing = self.flash.get("writing", False)
            if not port or flashing:
                self.check_offline()
                time.sleep(1)
                continue
            link = self.serial.Serial(port=None, baudrate=115200, timeout=0.4, write_timeout=1)
            link.port = port
            link.dtr = link.rts = False
            try:
                with self.lock:
                    if self.flash.get("writing"):
                        continue
                    link.open()
                    self.reset_session()
                    self.socket = link
                    link.write(b"names\ntune\nconfig\n")
                buffer = bytearray()
                while not self.flash.get("writing"):
                    buffer.extend(link.read(4096))
                    while (end := buffer.find(b"\n")) >= 0:
                        if 2 < end <= 16_384 and buffer[:1] == b"@":
                            self.publish(buffer[:end].decode("utf-8", "replace").rstrip("\r"))
                        del buffer[:end+1]
                    if len(buffer) > 16_384:
                        buffer.clear()
                    self.check_offline()
            except (OSError, ValueError):
                self.check_offline()
            finally:
                with self.lock:
                    if self.socket is link:
                        self.socket = None
                        if not self.flash.get("writing"):
                            self.offline_pending |= self.online
                            self.reset_session()
                    link.close()
            time.sleep(1)

    def start_flash(self, release=None, session=None):
        if not hasattr(self, "serial"):
            raise RuntimeError("USB-шлюз выключен")
        port = self.detect()
        if not port:
            raise RuntimeError("Подключите один Пип по USB")
        with self.lock:
            if self.flash["running"]:
                raise RuntimeError("Запись уже идёт")
            if session != self.session:
                raise RuntimeError("Устройство сменилось")
            self.flash = {"running": True, "result": None}
        threading.Thread(target=self.write_flash, args=(port, release, session), daemon=True).start()

    def write_flash(self, port, release, session):
        result = "error"
        message = None
        writing = False
        try:
            if release:
                parts = github_firmware(*release)
            else:
                raw = (DOCS / "firmware/firmware.js").read_text(encoding="utf-8")
                parts = json.loads(raw.split("window.PIP_FIRMWARE = ", 1)[1].strip().rstrip(";"))["parts"]
            with self.lock:
                if session != self.session or self.detect() != port:
                    raise RuntimeError("Устройство сменилось")
                if self.socket:
                    try:
                        self.socket.write(b"update\n")
                    except OSError:
                        pass
                writing = True
                self.flash["writing"] = True
            time.sleep(0.7)
            with self.lock:
                if self.socket:
                    self.socket.close()
                    self.socket = None
            with tempfile.TemporaryDirectory(prefix="pip-write-") as directory:
                args = [sys.executable, "-m", "esptool", "--chip", "esp32s3", "--port", port, "--baud", "460800",
                        "--before", "default-reset", "--after", "hard-reset", "write-flash"]
                addresses = {0, 0x8000, 0xF000, 0x20000}
                for index, part in enumerate(parts):
                    address = part["address"]
                    if address not in addresses:
                        raise ValueError("Unexpected firmware address")
                    addresses.remove(address)
                    path = Path(directory) / f"{index}.bin"
                    path.write_bytes(base64.b64decode(part["data"], validate=True))
                    args.extend((hex(address), str(path)))
                if addresses:
                    raise ValueError("Incomplete firmware bundle")
                subprocess.run(args, check=True, timeout=150)
            result = "ok"
            self.push.emit("firmware")
        except Exception as error:
            if release and not writing:
                message = f"Не удалось загрузить прошивку с GitHub: {error}"
            print("flash:", type(error).__name__, file=sys.stderr)
        finally:
            with self.lock:
                if writing:
                    self.reset_session()
                self.flash = {"running": False, "result": result, "error": message}


class Handler(SimpleHTTPRequestHandler):
    extensions_map = {**SimpleHTTPRequestHandler.extensions_map, ".webmanifest": "application/manifest+json"}

    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(DOCS), **kwargs)

    def log_message(self, fmt, *args):
        pass

    def reply(self, body, status=HTTPStatus.OK):
        data = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(data)

    def authorized(self):
        supplied = self.headers.get("Authorization", "").encode()
        return hmac.compare_digest(supplied, b"Bearer " + self.server.token.encode())

    def do_HEAD(self):
        path = urlsplit(self.path).path
        if not self.public_file(path):
            return self.send_error(HTTPStatus.NOT_FOUND)
        return super().do_HEAD()

    def public_file(self, path):
        file = Path(self.translate_path(path)).resolve()
        return file.is_relative_to(DOCS) and (file.is_file() or (file / "index.html").is_file())

    def do_GET(self):
        route = urlsplit(self.path)
        if route.path == "/api/release-firmware":
            fields = parse_qs(route.query)
            if not fields:
                return self.reply({"available": True})
            try:
                return self.reply({"parts": github_firmware(fields.get("tag", [None])[0], fields.get("asset", [None])[0])})
            except (BadZipFile, ValueError, KeyError, OSError) as error:
                return self.reply({"error": str(error)}, HTTPStatus.BAD_GATEWAY)
        if route.path.startswith("/api/"):
            if not self.authorized():
                return self.reply({"error": "Введите ключ USB-шлюза"}, HTTPStatus.UNAUTHORIZED)
            board, push = self.server.board, self.server.push
            if route.path == "/api/config":
                return self.reply({"vapid": push.vapid, "firebase": push.firebase})
            if route.path == "/api/events":
                after = parse_qs(route.query).get("after", ["0"])[0]
                return self.reply(board.events(int(after) if after.isascii() and after.isdecimal() and len(after) < 20 else 0,
                                               parse_qs(route.query).get("session", [None])[0]))
            if route.path == "/api/flash":
                return self.reply(board.flash)
            return self.reply({"error": "Не найдено"}, HTTPStatus.NOT_FOUND)
        if not self.public_file(route.path):
            return self.send_error(HTTPStatus.NOT_FOUND)
        return super().do_GET()

    def do_POST(self):
        if not self.authorized():
            return self.reply({"error": "Введите ключ USB-шлюза"}, HTTPStatus.UNAUTHORIZED)
        try:
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length <= 8192 or self.headers.get_content_type() != "application/json":
                raise ValueError("Ожидался JSON до 8192 байт")
            data = json.loads(self.rfile.read(length))
            if not isinstance(data, dict):
                raise ValueError("Ожидался JSON-объект")
            board, push = self.server.board, self.server.push
            if self.path == "/api/command":
                board.send(data.get("command"), data.get("session"))
            elif self.path in {"/api/subscribe", "/api/unsubscribe"}:
                push.change(data, self.path == "/api/unsubscribe")
            elif self.path == "/api/test":
                with self.server.test_lock:
                    if time.monotonic() - self.server.last_test < 10:
                        return self.reply({"error": "Повторите через 10 секунд"}, HTTPStatus.TOO_MANY_REQUESTS)
                    self.server.last_test = time.monotonic()
                if not push.emit("test"):
                    raise RuntimeError("Очередь push занята")
            elif self.path == "/api/flash":
                if data.get("confirm") is not True:
                    raise ValueError("Подтвердите обновление")
                tag, asset = data.get("tag"), data.get("asset")
                board.start_flash((tag, asset) if tag is not None or asset is not None else None, data.get("session"))
            else:
                return self.reply({"error": "Не найдено"}, HTTPStatus.NOT_FOUND)
            return self.reply({"ok": True})
        except (ValueError, TypeError) as error:
            return self.reply({"error": str(error)}, HTTPStatus.BAD_REQUEST)
        except (OSError, RuntimeError) as error:
            return self.reply({"error": str(error)}, HTTPStatus.SERVICE_UNAVAILABLE)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--http-port", type=int, default=8765)
    parser.add_argument("--serial-port")
    parser.add_argument("--cert")
    parser.add_argument("--key")
    parser.add_argument("--no-usb", action="store_true")
    parser.add_argument("--open", action="store_true")
    args = parser.parse_args()
    if bool(args.cert) != bool(args.key) or (args.host not in ("127.0.0.1", "localhost") and not args.cert):
        parser.error("Для доступа по сети требуются --cert и --key с доверенным сертификатом HTTPS")
    configured = os.getenv("PIP_PANEL_TOKEN")
    token = configured or secrets.token_urlsafe(27)
    if len(token) < 24 or not token.isascii():
        parser.error("PIP_PANEL_TOKEN должен быть случайным ASCII ключом длиной от 24 символов")
    if not configured and args.host not in ("127.0.0.1", "localhost"):
        parser.error("Для доступа по сети задайте постоянный PIP_PANEL_TOKEN")
    server = ThreadingHTTPServer((args.host, args.http_port), Handler)
    server.token = token
    server.test_lock = threading.Lock()
    server.last_test = float("-inf")
    server.push = Push(Path(os.getenv("PIP_PANEL_DB", str(Path.home() / ".pip-panel" / "push.sqlite3"))))
    server.board = Board(args.serial_port, server.push, not args.no_usb)
    if args.cert:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(args.cert, args.key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
    homepage = f"{'https' if args.cert else 'http'}://{args.host}:{args.http_port}/"
    print(f"Pip: {homepage}", flush=True)
    if not configured:
        print(f"Ключ USB-шлюза: {token}", flush=True)
    if args.open:
        import webbrowser
        webbrowser.open(homepage)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
