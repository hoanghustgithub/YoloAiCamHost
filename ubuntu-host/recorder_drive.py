import base64
import json
import os
import queue
import re
import subprocess
import threading
import time
import urllib.request
from dataclasses import dataclass
from datetime import datetime
from typing import Dict, List, Optional

import cv2
import numpy as np


@dataclass
class RecordedClip:
    name: str
    label: str
    size_kb: int
    url: str = ""


def format_clip_label(file_name: str, mtime: float) -> str:
    m = re.match(r"clip_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})\.mp4", file_name)
    if m:
        _, mm, dd, hh, mi, ss = m.groups()
        return f"{hh}:{mi}:{ss} {dd}/{mm}"
    return datetime.fromtimestamp(mtime).strftime("%H:%M:%S %d/%m")


def list_local_clips(clips_dir: str) -> List[RecordedClip]:
    if not os.path.isdir(clips_dir):
        return []
    entries = []
    for fname in os.listdir(clips_dir):
        if not fname.endswith(".mp4") or fname.endswith(".tmp.mp4"):
            continue
        full = os.path.join(clips_dir, fname)
        if os.path.isfile(full) and os.path.getsize(full) > 1024:
            st = os.stat(full)
            entries.append((
                st.st_mtime,
                RecordedClip(
                    name=fname,
                    label=format_clip_label(fname, st.st_mtime),
                    size_kb=max(1, st.st_size // 1024),
                ),
            ))
    entries.sort(key=lambda x: x[0], reverse=True)
    return [c for _, c in entries]


def prune_old_clips(clips_dir: str, max_clips: int = 30, max_total_bytes: int = 500 * 1024 * 1024) -> None:
    if not os.path.isdir(clips_dir):
        return
    files = []
    for fname in os.listdir(clips_dir):
        if fname.endswith(".mp4") and not fname.endswith(".tmp.mp4"):
            full = os.path.join(clips_dir, fname)
            if os.path.isfile(full):
                st = os.stat(full)
                files.append((st.st_mtime, st.st_size, full))
    files.sort(key=lambda x: x[0], reverse=True)
    while len(files) > max_clips:
        _, _, oldest = files.pop()
        try:
            os.remove(oldest)
        except OSError:
            pass
    total = sum(sz for _, sz, _ in files)
    while total > max_total_bytes and len(files) > 1:
        _, sz, oldest = files.pop()
        total -= sz
        try:
            os.remove(oldest)
        except OSError:
            pass


def resolve_safe_clip_path(clips_dir: str, requested_name: str) -> Optional[str]:
    clean = os.path.basename(requested_name)
    if not clean.endswith(".mp4") or clean.endswith(".tmp.mp4") or ".." in clean:
        return None
    full = os.path.join(clips_dir, clean)
    return full if os.path.isfile(full) else None


class VideoClipRecorder:
    """Records 2-minute H.264 MP4 clips (using ffmpeg pipe when available, OpenCV fallback)."""

    MAX_DURATION_S = 120.0
    IDLE_STOP_S = 15.0
    MIN_FRAME_INTERVAL_S = 0.095
    MAX_CLIP_BYTES = 26 * 1024 * 1024

    def __init__(self, clips_dir: str, on_clip_saved=None):
        self.clips_dir = clips_dir
        os.makedirs(self.clips_dir, exist_ok=True)
        self.on_clip_saved = on_clip_saved
        self._lock = threading.Lock()
        self._active = False
        self._proc: Optional[subprocess.Popen] = None
        self._cv_writer: Optional[cv2.VideoWriter] = None
        self._tmp_path = ""
        self._dst_path = ""
        self._enc_w = 0
        self._enc_h = 0
        self._clip_start = 0.0
        self._last_push = 0.0
        self._last_activity = 0.0

    def on_frame(self, bgr_frame: np.ndarray, has_activity: bool) -> None:
        now = time.monotonic()
        if has_activity:
            self._last_activity = now
        if not self._active and not has_activity:
            return
        if self._active and not has_activity and (now - self._last_activity > self.IDLE_STOP_S):
            self.finish_current_clip()
            return
        if now - self._last_push < self.MIN_FRAME_INTERVAL_S:
            return
        self._last_push = now

        h, w = bgr_frame.shape[:2]
        tw = (min(w, 1280) // 2) * 2
        th = (min(h, 720) // 2) * 2
        if tw < 64 or th < 64:
            return
        if w != tw or h != th:
            bgr_frame = cv2.resize(bgr_frame, (tw, th), interpolation=cv2.INTER_LINEAR)

        with self._lock:
            too_big = os.path.exists(self._tmp_path) and os.path.getsize(self._tmp_path) >= self.MAX_CLIP_BYTES
            if self._active and (now - self._clip_start >= self.MAX_DURATION_S or too_big or tw != self._enc_w or th != self._enc_h):
                self._finish_locked()
            if not self._active:
                self._start_locked(tw, th, now)
            if self._proc is not None and self._proc.stdin is not None:
                try:
                    self._proc.stdin.write(bgr_frame.tobytes())
                except Exception:
                    self._finish_locked()
            elif self._cv_writer is not None:
                self._cv_writer.write(bgr_frame)

    def _start_locked(self, w: int, h: int, now: float) -> None:
        stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
        self._tmp_path = os.path.join(self.clips_dir, f"clip_{stamp}.tmp.mp4")
        self._dst_path = os.path.join(self.clips_dir, f"clip_{stamp}.mp4")
        self._enc_w = w
        self._enc_h = h
        self._clip_start = now
        try:
            self._proc = subprocess.Popen(
                [
                    "ffmpeg", "-y", "-loglevel", "error",
                    "-f", "rawvideo", "-vcodec", "rawvideo",
                    "-pix_fmt", "bgr24", "-s", f"{w}x{h}", "-r", "10", "-i", "-",
                    "-c:v", "libx264", "-preset", "veryfast", "-b:v", "1400k",
                    "-movflags", "+faststart", self._tmp_path,
                ],
                stdin=subprocess.PIPE,
            )
            self._active = True
        except FileNotFoundError:
            fourcc = cv2.VideoWriter_fourcc(*"mp4v")
            self._cv_writer = cv2.VideoWriter(self._tmp_path, fourcc, 10.0, (w, h))
            self._active = True

    def finish_current_clip(self) -> None:
        with self._lock:
            self._finish_locked()

    def _finish_locked(self) -> None:
        if not self._active:
            return
        self._active = False
        if self._proc is not None:
            try:
                if self._proc.stdin:
                    self._proc.stdin.close()
                self._proc.wait(timeout=15)
            except Exception:
                self._proc.kill()
            self._proc = None
        if self._cv_writer is not None:
            self._cv_writer.release()
            self._cv_writer = None
        if os.path.exists(self._tmp_path) and os.path.getsize(self._tmp_path) > 2048:
            os.replace(self._tmp_path, self._dst_path)
            prune_old_clips(self.clips_dir)
            if self.on_clip_saved:
                self.on_clip_saved(self._dst_path)
        elif os.path.exists(self._tmp_path):
            os.remove(self._tmp_path)


class GoogleDriveUploader:
    """Streams recorded MP4 clips to Google Apps Script (5TB Drive) with 3x retry."""

    def __init__(self, script_url: str, state_file: str = "uploaded_drive.json"):
        self.script_url = script_url.strip()
        self.state_file = state_file
        self._queue: queue.Queue = queue.Queue()
        self._remote_clips: List[RecordedClip] = []
        self._uploaded_names = self._load_uploaded()
        self._running = True
        self._clips_dir_ref: Optional[str] = None
        self._worker = threading.Thread(target=self._run, daemon=True)
        self._worker.start()

    def _load_uploaded(self) -> set:
        if os.path.exists(self.state_file):
            try:
                with open(self.state_file, "r", encoding="utf-8") as f:
                    return set(json.load(f))
            except Exception:
                pass
        return set()

    def _mark_uploaded(self, name: str) -> None:
        self._uploaded_names.add(name)
        trimmed = sorted(self._uploaded_names, reverse=True)[:200]
        try:
            with open(self.state_file, "w", encoding="utf-8") as f:
                json.dump(trimmed, f)
        except Exception:
            pass

    def enqueue(self, path: str) -> None:
        if self.script_url.startswith("https://") and os.path.isfile(path):
            self._queue.put(path)

    def refresh_and_recover(self, clips_dir: str) -> None:
        self._clips_dir_ref = clips_dir
        if not self.script_url.startswith("https://"):
            return
        try:
            req = urllib.request.Request(self.script_url, headers={"User-Agent": "YoloAiCam/1.0"})
            with urllib.request.urlopen(req, timeout=10) as r:
                data = json.loads(r.read().decode("utf-8"))
            clips = [
                RecordedClip(
                    name=v["name"],
                    label=v.get("label", v["name"]),
                    size_kb=int(v.get("sizeKb", 0)),
                    url=v.get("url", ""),
                )
                for v in data.get("videos", [])
                if v.get("name") and v.get("url")
            ]
            if clips:
                self._remote_clips = clips
        except Exception:
            pass
        remote_names = {c.name for c in self._remote_clips}
        for c in list_local_clips(clips_dir)[:10]:
            if c.name not in self._uploaded_names and c.name not in remote_names:
                self.enqueue(os.path.join(clips_dir, c.name))

    def get_merged_clips(self, clips_dir: str) -> List[RecordedClip]:
        merged: Dict[str, RecordedClip] = {c.name: c for c in list_local_clips(clips_dir)}
        for c in self._remote_clips:
            if c.name not in merged:
                merged[c.name] = c
        return sorted(merged.values(), key=lambda x: x.name, reverse=True)

    def _run(self) -> None:
        last_scan = 0.0
        while self._running:
            now = time.monotonic()
            if self._clips_dir_ref and (now - last_scan >= 300.0):
                last_scan = now
                remote_names = {c.name for c in self._remote_clips}
                for c in list_local_clips(self._clips_dir_ref)[:5]:
                    if c.name not in self._uploaded_names and c.name not in remote_names:
                        self._upload_file(os.path.join(self._clips_dir_ref, c.name))
            try:
                path = self._queue.get(timeout=2.0)
            except queue.Empty:
                continue
            for delay in (0, 5, 15):
                if delay:
                    time.sleep(delay)
                if not os.path.isfile(path):
                    break
                if self._upload_file(path):
                    break

    def _upload_file(self, path: str) -> bool:
        try:
            with open(path, "rb") as f:
                b64 = base64.b64encode(f.read()).decode("ascii")
            name = os.path.basename(path)
            payload = json.dumps({"filename": name, "mimeType": "video/mp4", "dataBase64": b64}).encode("utf-8")
            req = urllib.request.Request(
                self.script_url,
                data=payload,
                method="POST",
                headers={"Content-Type": "application/json; charset=UTF-8", "User-Agent": "YoloAiCam/1.0"},
            )
            with urllib.request.urlopen(req, timeout=60) as r:
                res = json.loads(r.read().decode("utf-8"))
            if res.get("ok"):
                self._mark_uploaded(name)
                self._remote_clips.insert(
                    0,
                    RecordedClip(
                        name=name,
                        label=format_clip_label(name, os.path.getmtime(path)),
                        size_kb=int(res.get("sizeKb", os.path.getsize(path) // 1024)),
                        url=res.get("url", ""),
                    ),
                )
                return True
        except Exception:
            pass
        return False

    def stop(self) -> None:
        self._running = False
