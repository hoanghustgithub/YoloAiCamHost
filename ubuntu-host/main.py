import argparse
import getpass
import os
import signal
import sys
import threading
import time

os.environ.setdefault("OPENCV_FFMPEG_CAPTURE_OPTIONS", "rtsp_transport;tcp|fflags;nobuffer|flags;low_delay|stimeout;5000000")
import cv2

from config import HostConfig, load_config, save_config
from detector import MotionGate, YoloOnnxPersonDetector, draw_detections
from ptz_client import DahuaDvripPtzClient, DahuaTalkClient
from recorder_drive import GoogleDriveUploader, VideoClipRecorder
from server import HostState, start_http_server
from tracker import AutoTracker
from tunnel_directory import LanDiscoveryResponder, RemoteTunnelRunner, get_local_ip, scan_lan_for_dahua


class LatestFrameGrabber:
    """Continuously drains FFmpeg RTSP frames on a dedicated thread so AI/stream always sees the newest frame."""

    def __init__(self, rtsp_url: str):
        self.cap = cv2.VideoCapture(rtsp_url, cv2.CAP_FFMPEG)
        self.cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        self._lock = threading.Lock()
        self._frame = None
        self._last_ok_ts = time.monotonic()
        self._running = self.cap.isOpened()
        self._thread = None
        if self._running:
            self._thread = threading.Thread(target=self._loop, daemon=True)
            self._thread.start()

    def is_opened(self) -> bool:
        return self._running

    def _loop(self) -> None:
        while self._running:
            ok, frame = self.cap.read()
            if not ok or frame is None:
                self._running = False
                break
            with self._lock:
                self._frame = frame
                self._last_ok_ts = time.monotonic()

    def read_latest(self):
        with self._lock:
            frame = self._frame
            self._frame = None
            return frame, self._last_ok_ts

    def release(self) -> None:
        self._running = False
        if self._thread:
            self._thread.join(timeout=1.5)
        self.cap.release()


def find_model_path(cfg: HostConfig) -> str:
    if cfg.model_path and os.path.exists(cfg.model_path):
        return cfg.model_path
    candidates = [
        os.path.join(os.path.dirname(__file__), "yolo26n.onnx"),
        os.path.join(os.path.dirname(__file__), "..", "host", "src", "main", "assets", "yolo26n.onnx"),
    ]
    for p in candidates:
        if os.path.exists(p):
            return os.path.abspath(p)
    raise FileNotFoundError("yolo26n.onnx not found. Copy it into ubuntu-host/ or set model_path in config.json.")


def main() -> None:
    parser = argparse.ArgumentParser(description="YOLO AI Cam Host (Ubuntu)")
    parser.add_argument("--ip", help="Dahua camera IP address")
    parser.add_argument("--user", help="Dahua username (default: admin)")
    parser.add_argument("--password", help="Dahua password")
    args = parser.parse_args()

    cfg_path = os.path.join(os.path.dirname(__file__), "config.json")
    cfg = load_config(cfg_path)
    changed = False
    if args.ip:
        cfg.dahua_ip = args.ip.strip()
        changed = True
    if args.user:
        cfg.dahua_user = args.user.strip()
        changed = True
    if args.password:
        cfg.dahua_password = args.password
        changed = True

    if not cfg.dahua_ip.strip():
        print("[Discovery] Scanning LAN for Dahua cameras (port 37777)...")
        found_ips = scan_lan_for_dahua()
        if found_ips:
            print(f"[Discovery] Found Dahua candidate(s): {', '.join(found_ips)}")
            if len(found_ips) == 1:
                cfg.dahua_ip = found_ips[0]
                changed = True
    if not cfg.is_dahua_configured() and sys.stdin.isatty():
        if not cfg.dahua_ip.strip():
            cfg.dahua_ip = input("Enter Dahua Camera IP: ").strip()
        if not cfg.dahua_password:
            cfg.dahua_password = getpass.getpass("Enter Dahua Camera Password: ")
        changed = True
    if changed:
        save_config(cfg, cfg_path)
    if not cfg.is_dahua_configured():
        print("[Config] Please configure dahua_ip and dahua_password in ubuntu-host/config.json or pass --ip/--password.")
        sys.exit(1)

    model_path = find_model_path(cfg)
    print(f"[AI] Loading ONNX model: {model_path}")
    detector = YoloOnnxPersonDetector(model_path)
    motion_gate = MotionGate()
    tracker = AutoTracker()
    ptz = DahuaDvripPtzClient(lambda: cfg)
    talk = DahuaTalkClient(lambda: cfg)

    clips_dir = os.path.join(os.path.dirname(__file__), "clips")
    drive = GoogleDriveUploader(cfg.drive_script_url, state_file=os.path.join(os.path.dirname(__file__), "uploaded_drive.json"))
    recorder = VideoClipRecorder(clips_dir, on_clip_saved=drive.enqueue)
    threading.Thread(target=lambda: drive.refresh_and_recover(clips_dir), daemon=True).start()

    state = HostState(cfg)
    state.clips_dir = clips_dir
    state.list_clips_fn = lambda: drive.get_merged_clips(clips_dir)

    restart_rtsp = threading.Event()

    def toggle_quality():
        order = ["360p", "HD", "2K"]
        cfg.quality = order[(order.index(cfg.quality) + 1) % len(order)] if cfg.quality in order else "2K"
        save_config(cfg, cfg_path)
        restart_rtsp.set()

    def toggle_power():
        order = ["ECO", "BALANCED", "MAX"]
        cfg.scan_mode = order[(order.index(cfg.scan_mode) + 1) % len(order)] if cfg.scan_mode in order else "BALANCED"
        save_config(cfg, cfg_path)

    def toggle_flip_v():
        cfg.flip_v = not cfg.flip_v
        save_config(cfg, cfg_path)

    def toggle_flip_h():
        cfg.flip_h = not cfg.flip_h
        save_config(cfg, cfg_path)

    def toggle_roi():
        cfg.roi_zoom = not cfg.roi_zoom
        save_config(cfg, cfg_path)

    def toggle_autotracking():
        cfg.auto_track = not cfg.auto_track
        if not cfg.auto_track and tracker.reset():
            threading.Thread(target=ptz.stop_movement, daemon=True).start()
        save_config(cfg, cfg_path)

    def on_ptz(direction: str):
        tracker.notify_manual_ptz()
        threading.Thread(target=lambda: ptz.nudge(direction), daemon=True).start()

    state.on_ptz = on_ptz
    state.on_toggle_quality = toggle_quality
    state.on_toggle_power = toggle_power
    state.on_toggle_flip_v = toggle_flip_v
    state.on_toggle_flip_h = toggle_flip_h
    state.on_toggle_roi = toggle_roi
    state.on_toggle_autotracking = toggle_autotracking
    state.on_set_home_preset = lambda: threading.Thread(target=lambda: ptz.set_preset("1"), daemon=True).start()
    state.on_talk_pcm = talk.push_pcm_16k

    http_srv = start_http_server(state, port=cfg.http_port)
    lan_url_fn = lambda: f"http://{get_local_ip()}:{cfg.http_port}"
    tunnel = RemoteTunnelRunner(cfg, lan_url_fn)
    tunnel.start()

    udp = LanDiscoveryResponder(cfg.device_id, lan_url_fn, lambda: tunnel.public_url)
    udp.start()
    print(f"[Host] Running on {lan_url_fn()} (Device ID: {cfg.device_id})")

    running = True

    def handle_sig(_sig, _frame):
        nonlocal running
        running = False

    signal.signal(signal.SIGINT, handle_sig)
    signal.signal(signal.SIGTERM, handle_sig)

    last_yolo_ts = 0.0
    last_alert_ts = 0.0
    last_dets = []
    last_fps = 0.0
    scan_intervals = {"ECO": 1.0, "BALANCED": 0.48, "MAX": 0.05}

    while running:
        state.remote_url = tunnel.public_url
        restart_rtsp.clear()
        grabber = LatestFrameGrabber(cfg.rtsp_url())
        if not grabber.is_opened():
            grabber.release()
            print("[RTSP] Cannot connect to Dahua, retrying in 3s...")
            time.sleep(3.0)
            continue
        print(f"[RTSP] Connected ({cfg.quality}): {cfg.dahua_ip}")

        while running and not restart_rtsp.is_set():
            frame, last_ok = grabber.read_latest()
            if frame is None:
                if time.monotonic() - last_ok > 10.0:
                    print("[RTSP] Stream interrupted, reconnecting...")
                    break
                time.sleep(0.01)
                continue

            if cfg.flip_v and cfg.flip_h:
                frame = cv2.flip(frame, -1)
            elif cfg.flip_v:
                frame = cv2.flip(frame, 0)
            elif cfg.flip_h:
                frame = cv2.flip(frame, 1)

            now = time.monotonic()
            state.remote_url = tunnel.public_url
            base_interval = scan_intervals.get(cfg.scan_mode, 0.48)
            if cfg.auto_track and last_dets:
                base_interval = min(base_interval, 0.20)

            has_clients = state.has_active_stream_clients()
            if has_clients and (now - last_yolo_ts < base_interval):
                recorder.on_frame(frame, has_activity=bool(last_dets))
                annotated = draw_detections(frame, last_dets)
                lan_jpg = cv2.imencode(".jpg", annotated, [cv2.IMWRITE_JPEG_QUALITY, 90])[1].tobytes()
                rem_jpg = None
                if state.has_active_remote_clients() and annotated.shape[1] > 1280:
                    th = int(1280 * annotated.shape[0] / annotated.shape[1])
                    scaled = cv2.resize(annotated, (1280, th))
                    rem_jpg = cv2.imencode(".jpg", scaled, [cv2.IMWRITE_JPEG_QUALITY, 75])[1].tobytes()
                state.update_frame(lan_jpg, len(last_dets), last_fps, "Đang quét Người", False, rem_jpg)
                continue

            if not has_clients and (now - last_yolo_ts < base_interval):
                time.sleep(0.02)
                continue

            last_yolo_ts = now
            has_motion = (cfg.scan_mode == "MAX") or motion_gate.has_motion(frame)
            if not has_motion:
                recorder.on_frame(frame, has_activity=bool(last_dets))
                if cfg.auto_track:
                    _dispatch_track(tracker.evaluate([], cfg.flip_h, cfg.flip_v, now), ptz, tracker)
                if has_clients:
                    annotated = draw_detections(frame, last_dets)
                    lan_jpg = cv2.imencode(".jpg", annotated, [cv2.IMWRITE_JPEG_QUALITY, 90])[1].tobytes()
                    state.update_frame(lan_jpg, len(last_dets), 0.0, "Nghỉ (Không chuyển động)", False)
                continue

            t0 = time.monotonic()
            dets = detector.detect_persons(frame, roi_fraction=0.6 if cfg.roi_zoom else 1.0)
            elapsed = max(0.001, time.monotonic() - t0)
            last_fps = 1.0 / elapsed
            last_dets = dets

            if cfg.auto_track:
                _dispatch_track(tracker.evaluate(dets, cfg.flip_h, cfg.flip_v, now), ptz, tracker)

            recorder.on_frame(frame, has_activity=has_motion or bool(dets))
            trigger_alert = bool(dets) and (now - last_alert_ts > 5.0)
            if trigger_alert:
                last_alert_ts = now

            if has_clients or trigger_alert:
                annotated = draw_detections(frame, dets)
                lan_jpg = cv2.imencode(".jpg", annotated, [cv2.IMWRITE_JPEG_QUALITY, 90])[1].tobytes()
                rem_jpg = None
                if state.has_active_remote_clients() and annotated.shape[1] > 1280:
                    th = int(1280 * annotated.shape[0] / annotated.shape[1])
                    scaled = cv2.resize(annotated, (1280, th))
                    rem_jpg = cv2.imencode(".jpg", scaled, [cv2.IMWRITE_JPEG_QUALITY, 75])[1].tobytes()
                state.update_frame(lan_jpg, len(dets), last_fps, "Đang quét Người", trigger_alert, rem_jpg)
            else:
                state.update_status_only(len(dets), last_fps, "Đang quét Người")

        grabber.release()

    recorder.finish_current_clip()
    ptz.stop_movement()
    talk.stop()
    drive.stop()
    tunnel.stop()
    udp.stop()
    http_srv.shutdown()


def _dispatch_track(cmd, ptz: DahuaDvripPtzClient, tracker: AutoTracker) -> None:
    if cmd.kind == "START":
        threading.Thread(target=lambda: ptz.start_continuous(cmd.direction, cmd.speed), daemon=True).start()
    elif cmd.kind == "STOP":
        threading.Thread(target=ptz.stop_movement, daemon=True).start()
    elif cmd.kind == "RETURN_HOME":
        def _go():
            if ptz.goto_preset("1"):
                tracker.mark_at_home()
        threading.Thread(target=_go, daemon=True).start()


if __name__ == "__main__":
    main()
