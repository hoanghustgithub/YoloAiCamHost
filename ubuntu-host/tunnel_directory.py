import json
import re
import socket
import subprocess
import threading
import time
import urllib.request
from typing import Callable, Optional

from config import HostConfig


def get_local_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


def scan_lan_for_dahua(port: int = 37777, timeout_s: float = 0.25) -> list:
    import concurrent.futures

    local_ip = get_local_ip()
    parts = local_ip.split(".")
    if len(parts) != 4:
        return []
    prefix = ".".join(parts[:3])

    def probe(ip: str):
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.settimeout(timeout_s)
        try:
            if s.connect_ex((ip, port)) == 0:
                return ip
        except Exception:
            pass
        finally:
            s.close()
        return None

    found = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=64) as ex:
        for res in ex.map(probe, [f"{prefix}.{i}" for i in range(1, 255)]):
            if res:
                found.append(res)
    return found


class LanDiscoveryResponder:
    """Responds to UDP port 8888 YCAM_DISCOVER_V1 queries from Android Viewer."""

    MAGIC = b"YCAM_DISCOVER_V1"

    def __init__(self, device_id: str, lan_url_fn: Callable[[], str], remote_url_fn: Callable[[], str]):
        self.device_id = device_id
        self.lan_url_fn = lan_url_fn
        self.remote_url_fn = remote_url_fn
        self._running = False
        self._sock: Optional[socket.socket] = None

    def start(self) -> None:
        self._running = True
        threading.Thread(target=self._loop, daemon=True).start()

    def _loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("", 8888))
        self._sock = sock
        while self._running:
            try:
                data, addr = sock.recvfrom(512)
                if data.strip() == self.MAGIC:
                    payload = json.dumps({
                        "id": self.device_id,
                        "dir": "",
                        "lan": self.lan_url_fn(),
                        "remote": self.remote_url_fn() or "",
                        "pin": "",
                    }).encode("utf-8")
                    sock.sendto(payload, addr)
            except Exception:
                if not self._running:
                    break

    def stop(self) -> None:
        self._running = False
        if self._sock:
            try:
                self._sock.close()
            except Exception:
                pass


def publish_to_cloud_directory(directory_url: str, device_id: str, lan_url: str, remote_url: str) -> None:
    clean = directory_url.strip().rstrip("/")
    if not clean or not device_id:
        return
    endpoint = f"{clean}/devices/{device_id}.json"
    body = json.dumps({
        "lan": lan_url,
        "remote": remote_url or "",
        "updatedAt": int(time.time() * 1000),
    }).encode("utf-8")
    req = urllib.request.Request(
        endpoint,
        data=body,
        method="PUT",
        headers={"Content-Type": "application/json; charset=UTF-8", "User-Agent": "YoloAiCam/1.0"},
    )
    try:
        with urllib.request.urlopen(req, timeout=6):
            pass
    except Exception:
        pass


class RemoteTunnelRunner:
    """Maintains an Online tunnel (Pinggy SSH or fixed URL) and syncs to Cloudflare Worker."""

    URL_RE = re.compile(r"https://[a-zA-Z0-9-]+\.[a-zA-Z0-9.-]*(?:pinggy-free\.link|free\.pinggy\.link|pinggy\.link|free\.pinggy\.online|lhr\.life|trycloudflare\.com)[a-zA-Z0-9.-]*")

    def __init__(self, cfg: HostConfig, lan_url_fn: Callable[[], str]):
        self.cfg = cfg
        self.lan_url_fn = lan_url_fn
        self.public_url: str = cfg.fixed_remote_url.strip().rstrip("/")
        self._running = False
        self._proc: Optional[subprocess.Popen] = None

    def start(self) -> None:
        if self.public_url:
            publish_to_cloud_directory(self.cfg.directory_url, self.cfg.device_id, self.lan_url_fn(), self.public_url)
            return
        if self.cfg.tunnel_mode == "none":
            publish_to_cloud_directory(self.cfg.directory_url, self.cfg.device_id, self.lan_url_fn(), "")
            return
        self._running = True
        threading.Thread(target=self._loop, daemon=True).start()

    def _loop(self) -> None:
        backoff = 4
        while self._running:
            cmd = (
                ["cloudflared", "tunnel", "--url", f"http://127.0.0.1:{self.cfg.http_port}"]
                if self.cfg.tunnel_mode == "cloudflared"
                else [
                    "ssh", "-o", "StrictHostKeyChecking=no", "-o", "ExitOnForwardFailure=yes",
                    "-o", "ServerAliveInterval=20", "-o", "ServerAliveCountMax=4", "-p", "443",
                    "-R0:127.0.0.1:" + str(self.cfg.http_port), "qr@a.pinggy.io",
                ]
            )
            try:
                self._proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
                session_url = ""
                assert self._proc.stdout is not None
                for line in self._proc.stdout:
                    if not self._running:
                        break
                    if not session_url:
                        m = self.URL_RE.search(line)
                        if m and "dashboard.pinggy" not in m.group(0):
                            session_url = m.group(0)
                            self.public_url = session_url
                            backoff = 4
                            print(f"[Tunnel] Online URL: {session_url}")
                            publish_to_cloud_directory(
                                self.cfg.directory_url, self.cfg.device_id, self.lan_url_fn(), session_url
                            )
                self._proc.wait()
            except Exception as exc:
                print(f"[Tunnel] Error: {exc}")
            self.public_url = ""
            if self._running:
                time.sleep(backoff)
                backoff = min(30, backoff * 2)

    def stop(self) -> None:
        self._running = False
        if self._proc:
            try:
                self._proc.terminate()
            except Exception:
                pass
