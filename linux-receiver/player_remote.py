#!/usr/bin/python3
"""Player Remote receiver for Linux: takes commands from the phone and presses the matching keys.

Same protocol and pages as the Windows receiver (../pc-receiver):
  TCP 8765   web remote for iPhone / any browser
  TCP 8766   Android app over Wi-Fi, one command per line
  UDP 8767   answers "BTREMOTE?" so the Android app can find this PC
  Bluetooth  Android app over RFCOMM, through BlueZ

Commands (numbers are HID usage codes):  "K <modifiers> <key>"  and  "M <media key>"
Keys go through /dev/uinput (a virtual keyboard), so this works on X11 and Wayland.
"""
import argparse
import fcntl
import hmac
import json
import os
import re
import secrets
import signal
import socket
import socketserver
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import gi
from gi.repository import Gio, GLib

APP = "Player Remote"
WEB_PORT, LINE_PORT, DISCOVERY_PORT = 8765, 8766, 8767
SERVICE_UUID = "6b9f1a2e-4c3d-4e8a-9b7c-2f5d8e1a0c47"  # must match Remote.RECEIVER_UUID in the Android app
CONNECT_URL = f"http://127.0.0.1:{WEB_PORT}/connect"
PC_NAME = socket.gethostname()

HERE = os.path.dirname(os.path.realpath(__file__))
WEB_DIR = os.path.join(HERE, "web")  # installed; in the repo the pages are shared with the Windows receiver
if not os.path.isdir(WEB_DIR):
    WEB_DIR = os.path.join(HERE, "../pc-receiver/web")
ICON = os.path.join(HERE, "player-remote.svg")
CONFIG_DIR = os.path.join(GLib.get_user_config_dir(), "player-remote")
AUTOSTART = os.path.join(GLib.get_user_config_dir(), "autostart", "player-remote.desktop")


def log(text):
    print(text, file=sys.stderr, flush=True)


def clean(text, limit=32):
    text = "".join(c for c in text if c.isprintable()).strip()
    return text if len(text) <= limit else text[:limit - 1] + "…"


# ---- Settings: pairing code and the web remote's key overrides ------------------------

class Settings:
    ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # no 0/O, 1/I

    def __init__(self):
        self.path = os.path.join(CONFIG_DIR, "settings.json")
        self.lock = threading.Lock()
        self.token, self.keys = "", {}
        try:
            with open(self.path, encoding="utf-8") as f:
                data = json.load(f)
            self.token, self.keys = str(data["token"]), dict(data["keys"])
        except (OSError, ValueError, KeyError, TypeError):
            pass
        if len(self.token) != 8:
            self.new_token()

    def new_token(self):
        with self.lock:
            self.token = "".join(secrets.choice(self.ALPHABET) for _ in range(8))
            self._save()

    def check(self, candidate):
        c = re.sub(r"[\s-]", "", candidate or "").upper()
        return hmac.compare_digest(c.encode(), self.token.encode())

    def set_key(self, key, text):
        """text None removes the override (back to the default)."""
        with self.lock:
            keys = dict(self.keys)
            if text is None:
                keys.pop(key, None)
            else:
                keys[key] = text
            self.keys = keys
            self._save()

    def _save(self):
        try:
            os.makedirs(CONFIG_DIR, mode=0o700, exist_ok=True)
            tmp = self.path + ".tmp"
            with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
                json.dump({"token": self.token, "keys": self.keys}, f)
            os.replace(tmp, self.path)
        except OSError as e:
            log(f"Couldn't save settings: {e}")


class Guard:
    """Counts wrong pairing codes per address: 10 wrong codes block it for a minute."""

    def __init__(self):
        self.lock = threading.Lock()
        self.failures, self.blocked = {}, {}

    def is_blocked(self, ip):
        with self.lock:
            return self.blocked.get(ip, 0) > time.monotonic()

    def failed(self, ip):
        with self.lock:
            n = self.failures.get(ip, 0) + 1
            if n >= 10:
                self.blocked[ip] = time.monotonic() + 60
                n = 0
                log(f"Too many wrong codes from {ip}, blocking for a minute")
            self.failures[ip] = n


# ---- Virtual keyboard -----------------------------------------------------------------

class Keyboard:
    PATH = "/dev/uinput"
    EV_SYN, EV_KEY = 0, 1
    UI_SET_EVBIT, UI_SET_KEYBIT, UI_DEV_SETUP, UI_DEV_CREATE = 0x40045564, 0x40045565, 0x405C5503, 0x5501

    MODS = ((1, 29), (2, 42), (4, 56))  # Ctrl, Shift, Alt
    # HID usage -> Linux key code
    KEYS = dict(zip(range(0x04, 0x1E), (30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,      # A-M
                                        49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44)))     # N-Z
    KEYS.update(zip(range(0x1E, 0x28), range(2, 12)))                                             # 1-9, 0
    KEYS.update(zip(range(0x3A, 0x46), (*range(59, 69), 87, 88)))                                 # F1-F12
    KEYS.update({0x28: 28, 0x29: 1, 0x2A: 14, 0x2B: 15, 0x2C: 57,                                 # Enter Esc Backspace Tab Space
                 0x2D: 12, 0x2E: 13, 0x2F: 26, 0x30: 27, 0x31: 43, 0x33: 39, 0x34: 40, 0x35: 41,  # - = [ ] \ ; ' `
                 0x36: 51, 0x37: 52, 0x38: 53,                                                    # , . /
                 0x49: 110, 0x4A: 102, 0x4B: 104, 0x4C: 111, 0x4D: 107, 0x4E: 109,                # Ins Home PgUp Del End PgDn
                 0x4F: 106, 0x50: 105, 0x51: 108, 0x52: 103})                                     # Right Left Down Up
    MEDIA = {0xCD: 164, 0xB5: 163, 0xB6: 165, 0xB7: 166, 0xE2: 113, 0xE9: 115, 0xEA: 114}

    def __init__(self):
        self.lock = threading.Lock()
        self.fd = None

    def open(self):
        """True if keys can be pressed right now."""
        # Access follows whoever is logged in at the screen. Re-checking it means that after
        # "switch user", this user's phone can't type into the other user's session.
        if not os.access(self.PATH, os.W_OK):
            if self.fd is not None:
                os.close(self.fd)
                self.fd = None
            return False
        if self.fd is None:
            fd = os.open(self.PATH, os.O_WRONLY | os.O_CLOEXEC)
            try:
                fcntl.ioctl(fd, self.UI_SET_EVBIT, self.EV_KEY)
                for code in (*self.KEYS.values(), *self.MEDIA.values(), *(c for _, c in self.MODS)):
                    fcntl.ioctl(fd, self.UI_SET_KEYBIT, code)
                # struct uinput_setup: bus (virtual), vendor, product, version, name, ff_effects_max
                fcntl.ioctl(fd, self.UI_DEV_SETUP, struct.pack("HHHH80sI", 6, 1, 1, 1, APP.encode(), 0))
                fcntl.ioctl(fd, self.UI_DEV_CREATE)
            except OSError:
                os.close(fd)
                raise
            self.fd = fd
            time.sleep(0.3)  # the desktop needs a moment to notice a new keyboard
        return True

    def ready(self):
        with self.lock:
            try:
                return self.open()
            except OSError as e:
                log(f"Virtual keyboard: {e}")
                return False

    def _emit(self, codes, down):
        for code in codes:
            os.write(self.fd, struct.pack("llHHi", 0, 0, self.EV_KEY, code, down))
        os.write(self.fd, struct.pack("llHHi", 0, 0, self.EV_SYN, 0, 0))

    def execute(self, line):
        """Runs one "K mods usage" or "M usage" line; anything else is ignored."""
        m = re.fullmatch(r"(?:K (\d{1,3})|M) (\d{1,4})", line.strip(), re.ASCII)
        if not m:
            return
        mods, usage = m.group(1), int(m.group(2))
        code = (self.MEDIA if mods is None else self.KEYS).get(usage)
        if code is None:
            return
        held = [c for bit, c in self.MODS if int(mods or 0) & bit]
        with self.lock:
            try:
                if not self.open():
                    log("Key ignored: no access to " + self.PATH)
                    return
                if held:
                    self._emit(held, 1)
                self._emit([code], 1)
                time.sleep(0.01)
                self._emit([code], 0)
                if held:
                    self._emit(held[::-1], 0)
            except OSError as e:
                log(f"Virtual keyboard: {e}")


# ---- Connected phones -----------------------------------------------------------------

class Hub:
    """Names of connected phones, for the tray menu and notifications."""

    def __init__(self):
        self.links, self.lock = {}, threading.Lock()
        self.on_change = lambda: None

    def status(self):
        with self.lock:
            return "Connected: " + ", ".join(self.links.values()) if self.links else "Waiting for phone…"

    def set(self, link, label):
        with self.lock:
            if label is None:
                self.links.pop(link, None)
            else:
                self.links[link] = label
        GLib.idle_add(lambda: self.on_change() and False)


def notify(text):
    log(text)

    def send():
        try:
            Gio.bus_get_sync(Gio.BusType.SESSION).call(
                "org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications", "Notify",
                GLib.Variant("(susssasa{sv}i)", (APP, 0, ICON, APP, GLib.markup_escape_text(text), [], {}, 5000)),
                None, Gio.DBusCallFlags.NONE, 3000, None, None)
        except GLib.Error:
            pass  # no desktop session
        return False
    GLib.idle_add(send)


settings, guard, keyboard, hub = None, Guard(), Keyboard(), Hub()


def serve_lines(stream, fallback, kind):
    """Runs a phone's command lines until it disconnects."""
    link, named = object(), False
    hub.set(link, f"{clean(fallback)} ({kind})")
    try:
        while True:
            raw = stream.readline(1024)
            if not raw.endswith(b"\n"):
                return  # disconnected, or a line no real app would send
            line = raw.decode("utf-8", "replace").strip()
            if line.startswith("NAME "):
                label = f"{clean(line[5:]) or clean(fallback)} ({kind})"
                hub.set(link, label)
                if not named:
                    notify("Connected: " + label)
                named = True
            elif line != "PING":
                keyboard.execute(line)
    except OSError:
        pass
    finally:
        hub.set(link, None)


# ---- Wi-Fi ----------------------------------------------------------------------------

class LineHandler(socketserver.StreamRequestHandler):
    """Android app: "HELLO <code>", then command lines."""
    timeout = 5

    def handle(self):
        ip = self.client_address[0]
        try:
            hello = self.rfile.readline(256).decode("utf-8", "replace").strip()
            if not hello:
                return
            if guard.is_blocked(ip) or not hello.startswith("HELLO ") or not settings.check(hello[6:]):
                guard.failed(ip)
                self.wfile.write(b"DENIED\n")
                return
            self.wfile.write(f"OK {PC_NAME}\n".encode())
        except OSError:
            return
        self.connection.settimeout(45)  # the app pings every 15 s; silence means it's gone
        serve_lines(self.rfile, ip, "Wi-Fi")


class LineServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = daemon_threads = True


class DiscoveryHandler(socketserver.BaseRequestHandler):
    def handle(self):
        data, sock = self.request
        if data.strip() == b"BTREMOTE?":
            sock.sendto(f"BTREMOTE 1 {LINE_PORT} {WEB_PORT} {PC_NAME}".encode(), self.client_address)


def lan_addresses():
    """IPv4 addresses phones can reach: real network cards first, no Docker or VM bridges."""
    def ip(*args):
        try:
            return json.loads(subprocess.run(["ip", "-j", "-4", *args], capture_output=True, timeout=5).stdout or "[]")
        except (OSError, ValueError, subprocess.SubprocessError):
            return []
    default = {r.get("dev") for r in ip("route", "show", "default")}
    found = []
    for dev in ip("addr", "show", "up"):
        name = dev.get("ifname", "")
        physical = os.path.exists(f"/sys/class/net/{name}/device")
        if physical or name in default:
            found += [(not physical, name not in default, a["local"]) for a in dev.get("addr_info", []) if a.get("scope") == "global"]
    return [f[2] for f in sorted(found)]


def opened_by_this_user(port):
    """Whether the local connection coming from this port belongs to our user (other accounts can reach localhost too)."""
    uids = set()
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            with open(table) as f:
                rows = [line.split() for line in f][1:]
        except OSError:
            continue
        uids |= {int(r[7]) for r in rows if int(r[1].split(":")[1], 16) == port and int(r[2].split(":")[1], 16) == WEB_PORT}
    return uids == {os.getuid()}


class WebHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version, sys_version = "PlayerRemote", ""
    timeout = 60
    disable_nagle_algorithm = True
    greeted = set()

    def log_message(self, *args):
        pass

    def reply(self, status, body=b"", content_type="text/plain; charset=utf-8"):
        body = body.encode() if isinstance(body, str) else body
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        if status != 204:
            self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        if self.close_connection:
            self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def is_local(self):
        """The page with the pairing code only opens on this PC, for this user. The Host check blocks DNS rebinding."""
        return (self.client_address[0] == "127.0.0.1"
                and self.headers.get("Host") in (f"localhost:{WEB_PORT}", f"127.0.0.1:{WEB_PORT}")
                and opened_by_this_user(self.client_address[1]))

    def page(self, name, folder=WEB_DIR):
        with open(os.path.join(folder, name), "rb") as f:
            return f.read()

    def do_GET(self):
        path = self.path.split("?")[0]
        if path in ("/", "/index.html"):
            self.reply(200, self.page("remote.html"), "text/html; charset=utf-8")
        elif path == "/icon.png":
            self.reply(200, self.page("icon.png", HERE), "image/png")
        elif path in ("/connect", "/qrcode.js"):
            if not self.is_local():
                self.reply(403, "Open this page on the PC itself.")
            elif path == "/qrcode.js":
                self.reply(200, self.page("qrcode.js"), "text/javascript; charset=utf-8")
            else:
                t = settings.token
                data = json.dumps({"name": PC_NAME, "code": t[:4] + "-" + t[4:], "token": t, "port": WEB_PORT,
                                   "firewall": True, "linux": True, "addresses": lan_addresses()}).replace("<", "\\u003c")
                self.reply(200, self.page("connect.html").replace(b"/*DATA*/null", data.encode()), "text/html; charset=utf-8")
        else:
            self.reply(404, "not found")

    def do_POST(self):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = -1
        if not 0 <= length <= 65536 or self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            return self.reply(400, "bad length")
        body = self.rfile.read(length).decode("utf-8", "replace")
        path, ip = self.path.split("?")[0], self.client_address[0]

        if path == "/connect/newcode":
            # A custom header can't be sent cross-site without a CORS preflight, which we never approve.
            if self.headers.get("X-Local") != "1" or not self.is_local():
                return self.reply(403, "forbidden")
            settings.new_token()
            return self.reply(204)

        if guard.is_blocked(ip):
            return self.reply(429, "Too many wrong codes. Wait a minute.")
        if not settings.check(self.headers.get("X-Key")):
            guard.failed(ip)
            return self.reply(401, "wrong code")

        if path == "/api/hello":
            if ip not in self.greeted:
                self.greeted.add(ip)
                agent = self.headers.get("User-Agent") or ""
                notify(f"Connected: {next((k for k in ('iPhone', 'iPad', 'Android') if k in agent), 'Browser')} (Web, {ip})")
            return self.reply(200, json.dumps({"name": PC_NAME, "keys": settings.keys}), "application/json; charset=utf-8")
        if path == "/api/cmd":
            for line in body.split("\n"):
                keyboard.execute(line)
            return self.reply(204)
        if path == "/api/key":  # "set\t<profile.action>\t<shortcut>" or "reset\t<profile.action>"
            p = body.split("\t")
            if len(p) >= 2 and re.fullmatch(r"[01]\.[a-z_]{1,20}", p[1]):
                if p[0] == "reset":
                    settings.set_key(p[1], None)
                    return self.reply(204)
                if p[0] == "set" and len(p) == 3 and len(p[2]) <= 40 and p[2].isprintable():
                    settings.set_key(p[1], p[2])
                    return self.reply(204)
            return self.reply(400, "bad key")
        self.reply(404, "not found")


class WebServer(ThreadingHTTPServer):
    daemon_threads = True

    def handle_error(self, request, client_address):
        if not isinstance(sys.exc_info()[1], OSError):  # phones drop connections all the time
            super().handle_error(request, client_address)


# ---- Bluetooth ------------------------------------------------------------------------

class Bluetooth:
    """Registers a serial service with BlueZ, which then hands over each connection."""
    PATH = "/io/github/mahdi76911/PlayerRemote"
    XML = """<node><interface name="org.bluez.Profile1">
      <method name="Release"/>
      <method name="NewConnection"><arg type="o" direction="in"/><arg type="h" direction="in"/><arg type="a{sv}" direction="in"/></method>
      <method name="RequestDisconnection"><arg type="o" direction="in"/></method>
    </interface></node>"""

    def __init__(self):
        self.status, self.bus = "Bluetooth: not available", None

    def start(self):
        try:
            self.bus = Gio.bus_get_sync(Gio.BusType.SYSTEM)
            self.bus.register_object(self.PATH, Gio.DBusNodeInfo.new_for_xml(self.XML).interfaces[0], self.on_call, None, None)
        except GLib.Error as e:
            log(f"Bluetooth: {e.message}")
            return
        # Also covers Bluetooth being started or restarted later.
        Gio.bus_watch_name_on_connection(self.bus, "org.bluez", Gio.BusNameWatcherFlags.NONE,
                                         lambda *a: self.register(), lambda *a: self.set_status("not available"))

    def set_status(self, text):
        self.status = "Bluetooth: " + text
        log(self.status)
        hub.on_change()

    def register(self):
        options = {"Name": GLib.Variant("s", APP), "Role": GLib.Variant("s", "server"), "Channel": GLib.Variant("q", 0),
                   "RequireAuthentication": GLib.Variant("b", True), "RequireAuthorization": GLib.Variant("b", False)}

        def done(bus, result):
            try:
                bus.call_finish(result)
                self.set_status("ready")
            except GLib.Error as e:
                self.set_status("not available")
                log(e.message)
        self.bus.call("org.bluez", "/org/bluez", "org.bluez.ProfileManager1", "RegisterProfile",
                      GLib.Variant("(osa{sv})", (self.PATH, SERVICE_UUID, options)), None, Gio.DBusCallFlags.NONE, -1, None, done)

    def on_call(self, bus, sender, path, interface, method, params, invocation):
        if method == "NewConnection":
            # Other programs could call this too; only BlueZ (root) may hand us a connection.
            owner = bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetNameOwner",
                                  GLib.Variant("(s)", ("org.bluez",)), None, Gio.DBusCallFlags.NONE, 3000, None).unpack()[0]
            fds = invocation.get_message().get_unix_fd_list()
            if sender != owner or fds is None:
                return invocation.return_dbus_error("org.bluez.Error.Rejected", "not allowed")
            device = params.unpack()[0]
            if not self.device(device, "Paired"):
                return invocation.return_dbus_error("org.bluez.Error.Rejected", "not paired")
            fd = fds.get(params.get_child_value(1).get_handle())
            os.set_blocking(fd, True)
            name = self.device(device, "Alias") or "Phone"
            threading.Thread(target=self.serve, args=(fd, name), daemon=True).start()
        invocation.return_value(None)

    def device(self, path, prop):
        try:
            return self.bus.call_sync("org.bluez", path, "org.freedesktop.DBus.Properties", "Get",
                                      GLib.Variant("(ss)", ("org.bluez.Device1", prop)), None, Gio.DBusCallFlags.NONE, 3000, None).unpack()[0]
        except GLib.Error:
            return None

    @staticmethod
    def serve(fd, name):
        with os.fdopen(fd, "rb") as stream:
            serve_lines(stream, name, "Bluetooth")


# ---- Tray and startup -----------------------------------------------------------------

def open_connect_page(*_):
    subprocess.Popen(["xdg-open", CONNECT_URL], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)


def set_autostart(on):
    if on:
        os.makedirs(os.path.dirname(AUTOSTART), exist_ok=True)
        with open(AUTOSTART, "w", encoding="utf-8") as f:
            f.write(f"[Desktop Entry]\nType=Application\nName={APP}\nExec=player-remote --background\nIcon=player-remote\n")
    elif os.path.exists(AUTOSTART):
        os.remove(AUTOSTART)


def build_tray(loop, bluetooth):
    """Tray icon, if this desktop has one. Without it, opening the app again shows the connect page."""
    try:
        gi.require_version("Gtk", "3.0")
        gi.require_version("AyatanaAppIndicator3", "0.1")
        from gi.repository import AyatanaAppIndicator3 as Indicator, Gtk
    except (ValueError, ImportError):
        return None
    if not Gtk.init_check([])[0]:
        return None

    menu = Gtk.Menu()

    def add(item, handler=None, signal_name="activate"):
        if handler:
            item.connect(signal_name, handler)
        else:
            item.set_sensitive(False)
        menu.append(item)
        return item

    status, bt = add(Gtk.MenuItem(label="")), add(Gtk.MenuItem(label=""))
    menu.append(Gtk.SeparatorMenuItem())
    add(Gtk.MenuItem(label="Connect a phone…"), open_connect_page)
    startup = Gtk.CheckMenuItem(label="Start at login", active=os.path.exists(AUTOSTART))
    add(startup, lambda item: set_autostart(item.get_active()), "toggled")
    add(Gtk.MenuItem(label="Exit"), lambda *_: loop.quit())
    menu.show_all()

    def refresh():
        status.set_label(hub.status())
        bt.set_label(bluetooth.status)
    hub.on_change = refresh
    refresh()

    tray = Indicator.Indicator.new("player-remote", ICON, Indicator.IndicatorCategory.APPLICATION_STATUS)
    tray.set_title(APP)
    tray.set_status(Indicator.IndicatorStatus.ACTIVE)
    tray.set_menu(menu)
    return tray


def main():
    global settings
    parser = argparse.ArgumentParser(prog="player-remote", description="Control VLC on this PC from your phone.")
    parser.add_argument("--background", action="store_true", help="start without opening the connect page")
    parser.add_argument("--quit", action="store_true", help="stop the running receiver")
    args = parser.parse_args()
    if os.getuid() == 0:
        sys.exit("Run Player Remote as your normal user, not root.")

    os.makedirs(CONFIG_DIR, mode=0o700, exist_ok=True)
    lock = open(os.path.join(CONFIG_DIR, "lock"), "a+")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:  # already running
        if args.quit:
            lock.seek(0)
            os.kill(int(lock.read()), signal.SIGTERM)
        elif not args.background:
            open_connect_page()
        return
    if args.quit:
        return
    lock.truncate(0)
    lock.write(str(os.getpid()))
    lock.flush()

    settings = Settings()
    try:
        servers = [WebServer(("", WEB_PORT), WebHandler), LineServer(("", LINE_PORT), LineHandler),
                   socketserver.UDPServer(("", DISCOVERY_PORT), DiscoveryHandler)]
    except OSError as e:
        notify(f"Couldn't start: {e.strerror}. Is another user running Player Remote?")
        failed = GLib.MainLoop()
        GLib.timeout_add(500, failed.quit)  # lets the notification go out
        failed.run()
        sys.exit(1)
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()

    loop, bluetooth = GLib.MainLoop(), Bluetooth()
    for sig in (signal.SIGINT, signal.SIGTERM):
        GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, sig, loop.quit)
    tray = build_tray(loop, bluetooth)  # noqa: F841 (keeps the icon alive)
    bluetooth.start()
    if not keyboard.ready():
        notify("Can't press keys yet: no access to /dev/uinput. Log out and back in, or restart the PC.")
    if not args.background:
        open_connect_page()
    log(f"{APP} is running")
    loop.run()


if __name__ == "__main__":
    main()
