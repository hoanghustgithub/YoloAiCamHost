import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import List, Optional, Tuple
from urllib.parse import parse_qs, urlparse

from recorder_drive import RecordedClip, resolve_safe_clip_path


class HostState:
    """Thread-safe shared state between the AI/RTSP loop and the HTTP/MJPEG server."""

    def __init__(self, cfg):
        self.cfg = cfg
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        self.latest_lan_jpeg: Optional[bytes] = None
        self.latest_remote_jpeg: Optional[bytes] = None
        self.frame_seq = 0
        self.objects = 0
        self.alert_count = 0
        self.last_alert = "Chưa có"
        self.fps = "0.0"
        self.state_label = "Đang khởi động..."
        self.alerts: List[Tuple[str, bytes]] = []
        self.active_lan_clients = 0
        self.active_remote_clients = 0
        self.remote_url = ""

        # Callbacks wired by main.py
        self.on_ptz = None
        self.on_toggle_quality = None
        self.on_toggle_power = None
        self.on_toggle_flip_v = None
        self.on_toggle_flip_h = None
        self.on_toggle_roi = None
        self.on_toggle_autotracking = None
        self.on_set_home_preset = None
        self.on_talk_pcm = None
        self.list_clips_fn = None
        self.clips_dir = "clips"

    def has_active_stream_clients(self) -> bool:
        with self.lock:
            return (self.active_lan_clients + self.active_remote_clients) > 0

    def has_active_lan_clients(self) -> bool:
        with self.lock:
            return self.active_lan_clients > 0

    def has_active_remote_clients(self) -> bool:
        with self.lock:
            return self.active_remote_clients > 0

    def update_frame(
        self,
        lan_jpeg: bytes,
        objects: int,
        fps: float,
        state_label: str,
        trigger_alert: bool,
        remote_jpeg: Optional[bytes] = None,
    ) -> None:
        with self.cond:
            self.latest_lan_jpeg = lan_jpeg
            self.latest_remote_jpeg = remote_jpeg or lan_jpeg
            self.frame_seq += 1
            self.objects = objects
            self.fps = f"{fps:.1f}"
            self.state_label = state_label
            if trigger_alert:
                ts = time.strftime("%H:%M:%S %d/%m")
                self.last_alert = ts
                self.alert_count += 1
                self.alerts.insert(0, (ts, lan_jpeg))
                if len(self.alerts) > 10:
                    self.alerts.pop()
            self.cond.notify_all()

    def update_status_only(self, objects: int, fps: float, state_label: str) -> None:
        with self.lock:
            self.objects = objects
            self.fps = f"{fps:.1f}"
            self.state_label = state_label

    def build_status_json(self) -> bytes:
        with self.lock:
            scan_labels = {"ECO": "Siêu tiết kiệm (1 FPS)", "BALANCED": "Mát (2 FPS)", "MAX": "Mượt (Max)"}
            payload = {
                "objects": self.objects,
                "alertCount": self.alert_count,
                "lastAlert": self.last_alert,
                "fps": self.fps,
                "state": self.state_label,
                "personOnly": True,
                "scanModeLabel": scan_labels.get(self.cfg.scan_mode, self.cfg.scan_mode),
                "aiModeLabel": "Detect",
                "backgroundEnabled": True,
                "battery": "AC (Ubuntu PC)",
                "sourceLabel": "Dahua IP",
                "qualityLabel": self.cfg.quality,
                "flipV": self.cfg.flip_v,
                "flipH": self.cfg.flip_h,
                "telegramEnabled": False,
                "telegramConfigured": False,
                "pinEnabled": False,
                "roiZoom": self.cfg.roi_zoom,
                "autoTrack": self.cfg.auto_track,
                "remoteUrl": self.remote_url,
                "alerts": [t for t, _ in self.alerts],
            }
            return json.dumps(payload, ensure_ascii=False).encode("utf-8")


def make_handler(state: HostState):
    class YoloHttpHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format, *args):
            pass

        def _is_remote(self) -> bool:
            host_hdr = (self.headers.get("Host") or "").lower()
            return bool(
                self.headers.get("X-Forwarded-For")
                or self.headers.get("Via")
                or "pinggy" in host_hdr
                or "trycloudflare" in host_hdr
            )

        def _send_bytes(self, code: int, content_type: str, data: bytes) -> None:
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            parsed = urlparse(self.path)
            path = parsed.path
            if path == "/status":
                self._send_bytes(200, "application/json; charset=utf-8", state.build_status_json())
            elif path == "/latest.jpg":
                with state.lock:
                    frame = state.latest_lan_jpeg
                if frame:
                    self._send_bytes(200, "image/jpeg", frame)
                else:
                    self._send_bytes(404, "text/plain", b"No frame")
            elif path.startswith("/alerts/"):
                idx_str = path.removeprefix("/alerts/").split(".")[0]
                try:
                    idx = int(idx_str)
                except ValueError:
                    idx = -1
                with state.lock:
                    frame = state.alerts[idx][1] if 0 <= idx < len(state.alerts) else None
                if frame:
                    self._send_bytes(200, "image/jpeg", frame)
                else:
                    self._send_bytes(404, "text/plain", b"Not found")
            elif path == "/api/videos":
                clips: List[RecordedClip] = state.list_clips_fn() if state.list_clips_fn else []
                body = json.dumps({
                    "videos": [
                        {"name": c.name, "label": c.label, "sizeKb": c.size_kb, "url": c.url}
                        for c in clips
                    ]
                }).encode("utf-8")
                self._send_bytes(200, "application/json; charset=utf-8", body)
            elif path.startswith("/videos/"):
                fname = path.removeprefix("/videos/")
                full = resolve_safe_clip_path(state.clips_dir, fname)
                if not full:
                    self._send_bytes(404, "text/plain", b"Not found")
                    return
                self._serve_video_range(full)
            elif path == "/stream":
                self._serve_mjpeg(self._is_remote())
            elif path == "/" or path == "/index.html":
                html = _DASHBOARD_HTML.encode("utf-8")
                self._send_bytes(200, "text/html; charset=utf-8", html)
            else:
                self._send_bytes(200, "application/json; charset=utf-8", state.build_status_json())

        def do_POST(self):
            parsed = urlparse(self.path)
            path = parsed.path
            qs = parse_qs(parsed.query)
            if path == "/api/talk-stream":
                self._handle_talk_stream()
                return
            if path == "/api/talk":
                clen = int(self.headers.get("Content-Length", "0") or 0)
                if 0 < clen <= 65536:
                    pcm = self.rfile.read(clen)
                    if state.on_talk_pcm and pcm:
                        state.on_talk_pcm(pcm)
                self._send_bytes(200, "text/plain", b"OK")
                return

            if path == "/api/ptz" and state.on_ptz:
                d = (qs.get("dir", [""])[0]).upper()
                if d:
                    state.on_ptz(d)
            elif path == "/api/toggle-quality" and state.on_toggle_quality:
                state.on_toggle_quality()
            elif path == "/api/toggle-power" and state.on_toggle_power:
                state.on_toggle_power()
            elif path == "/api/toggle-flip-v" and state.on_toggle_flip_v:
                state.on_toggle_flip_v()
            elif path == "/api/toggle-flip-h" and state.on_toggle_flip_h:
                state.on_toggle_flip_h()
            elif path == "/api/toggle-roi" and state.on_toggle_roi:
                state.on_toggle_roi()
            elif path == "/api/toggle-autotracking" and state.on_toggle_autotracking:
                state.on_toggle_autotracking()
            elif path == "/api/set-home-preset" and state.on_set_home_preset:
                state.on_set_home_preset()
            self._send_bytes(200, "application/json; charset=utf-8", state.build_status_json())

        def _handle_talk_stream(self):
            te = (self.headers.get("Transfer-Encoding") or "").lower()
            if "chunked" in te:
                while True:
                    line = self.rfile.readline()
                    if not line:
                        break
                    sz = int(line.split(b";")[0].strip() or b"0", 16)
                    if sz == 0:
                        self.rfile.readline()
                        break
                    pcm = self.rfile.read(sz)
                    if state.on_talk_pcm and pcm:
                        state.on_talk_pcm(pcm)
                    self.rfile.readline()
            else:
                while True:
                    pcm = self.rfile.read(2048)
                    if not pcm:
                        break
                    if state.on_talk_pcm:
                        state.on_talk_pcm(pcm)
            self._send_bytes(200, "text/plain", b"OK")

        def _serve_video_range(self, full_path: str):
            total = os.path.getsize(full_path)
            rng = self.headers.get("Range")
            start, end, partial = 0, total - 1, False
            if rng and rng.startswith("bytes="):
                spec = rng.removeprefix("bytes=").split(",")[0].strip()
                if "-" in spec:
                    s_part, e_part = spec.split("-", 1)
                    if s_part.strip().isdigit():
                        start = max(0, min(total - 1, int(s_part.strip())))
                        end = min(total - 1, int(e_part.strip())) if e_part.strip().isdigit() else total - 1
                        partial = True
            length = max(0, end - start + 1)
            self.send_response(206 if partial else 200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Accept-Ranges", "bytes")
            if partial:
                self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
            self.send_header("Content-Length", str(length))
            self.send_header("Connection", "close")
            self.end_headers()
            with open(full_path, "rb") as f:
                f.seek(start)
                rem = length
                while rem > 0:
                    chunk = f.read(min(32768, rem))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    rem -= len(chunk)

        def _serve_mjpeg(self, is_remote: bool):
            with state.lock:
                if is_remote:
                    state.active_remote_clients += 1
                else:
                    state.active_lan_clients += 1
            try:
                self.send_response(200)
                self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                self.send_header("Connection", "close")
                self.end_headers()
                last_seq = -1
                last_write = 0.0
                while True:
                    with state.cond:
                        seq = state.frame_seq
                        frame = state.latest_remote_jpeg if is_remote else state.latest_lan_jpeg
                        now = time.monotonic()
                        min_ok = (not is_remote) or (now - last_write >= 0.085)
                        keepalive = frame is not None and (now - last_write >= 2.0)
                        if frame is not None and ((seq != last_seq and min_ok) or keepalive):
                            last_seq = seq
                            last_write = now
                        else:
                            state.cond.wait(timeout=0.25)
                            continue
                    hdr = f"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: {len(frame)}\r\n\r\n".encode("ascii")
                    self.wfile.write(hdr)
                    self.wfile.write(frame)
                    self.wfile.write(b"\r\n")
                    self.wfile.flush()
            except Exception:
                pass
            finally:
                with state.lock:
                    if is_remote:
                        state.active_remote_clients = max(0, state.active_remote_clients - 1)
                    else:
                        state.active_lan_clients = max(0, state.active_lan_clients - 1)

    return YoloHttpHandler


_DASHBOARD_HTML = """<!DOCTYPE html>
<html lang="vi">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>YOLO AI Cam — Ubuntu Host</title>
<style>
  body{margin:0;background:#09090b;color:#f4f4f5;font-family:system-ui,sans-serif;text-align:center}
  .bar{padding:10px 16px;background:#18181b;display:flex;justify-content:space-between;align-items:center}
  img{max-width:100%;max-height:72vh;background:#020617;display:block;margin:8px auto;border-radius:10px}
  .controls{display:flex;flex-wrap:wrap;gap:8px;justify-content:center;padding:10px}
  button{background:#27272a;color:#fff;border:0;border-radius:10px;padding:10px 14px;cursor:pointer;font-size:14px}
  button:hover{background:#3f3f46}
</style>
</head>
<body>
<div class="bar"><b>YOLO AI Cam (Ubuntu Host)</b><span id="st">Đang kết nối...</span></div>
<img src="/stream" alt="Live Stream"/>
<div class="controls">
  <button onclick="cmd('/api/ptz?dir=LEFT')">⬅ Trái</button>
  <button onclick="cmd('/api/ptz?dir=UP')">⬆ Lên</button>
  <button onclick="cmd('/api/ptz?dir=DOWN')">⬇ Xuống</button>
  <button onclick="cmd('/api/ptz?dir=RIGHT')">➡ Phải</button>
  <button onclick="cmd('/api/toggle-autotracking')">🎯 Auto-Track</button>
  <button onclick="cmd('/api/toggle-quality')">✨ Độ nét</button>
  <button onclick="cmd('/api/set-home-preset')">🏠 Lưu Home</button>
</div>
<div id="clips" style="padding:10px;font-size:13px;color:#a1a1aa"></div>
<script>
async function cmd(p){await fetch(p,{method:'POST'});refresh();}
async function refresh(){
  try{const r=await fetch('/status');const j=await r.json();
  document.getElementById('st').textContent=`${j.qualityLabel} | Người: ${j.objects} | ${j.fps} FPS | Track: ${j.autoTrack?'BẬT':'TẮT'}`;}catch(e){}
}
async function loadClips(){
  try{const r=await fetch('/api/videos');const j=await r.json();
  const el=document.getElementById('clips');
  if(!j.videos||!j.videos.length){el.textContent='Chưa có video đã lưu.';return;}
  el.innerHTML='<b>Video đã lưu:</b> '+j.videos.slice(0,8).map(v=>`<a style="color:#34d399;margin:0 6px" href="${v.url||('/videos/'+v.name)}" target="_blank">${v.label}</a>`).join('');}catch(e){}
}
setInterval(refresh,2000);setInterval(loadClips,15000);refresh();loadClips();
</script>
</body></html>"""


def start_http_server(state: HostState, port: int = 8080) -> ThreadingHTTPServer:
    ThreadingHTTPServer.allow_reuse_address = True
    srv = ThreadingHTTPServer(("0.0.0.0", port), make_handler(state))
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv
