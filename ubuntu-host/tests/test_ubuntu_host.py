import json
import os
import sys
import tempfile
import unittest
import urllib.request

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))

from config import HostConfig, load_config
from ptz_client import DvripCodec, encode_16k_pcm_to_g711, parse_backchannel_sdp
from recorder_drive import (
    RecordedClip,
    format_clip_label,
    list_local_clips,
    prune_old_clips,
    resolve_safe_clip_path,
)
from server import HostState, start_http_server
from tracker import AutoTracker, Detection


class TestUbuntuHost(unittest.TestCase):
    def test_auto_tracker_hysteresis_and_auto_home(self):
        tracker = AutoTracker(lost_stop_delay_s=0.5, auto_home_delay_s=5.0)
        det_center = [Detection(0.45, 0.35, 0.60, 0.65, 0.9)]
        self.assertEqual("NONE", tracker.evaluate(det_center, now_s=1.0).kind)

        det_right = [Detection(0.80, 0.35, 0.95, 0.65, 0.9)]
        cmd = tracker.evaluate(det_right, flip_h=False, now_s=2.0)
        self.assertEqual("START", cmd.kind)
        self.assertEqual("RIGHT", cmd.direction)

        self.assertEqual("NONE", tracker.evaluate([], now_s=2.2).kind)
        self.assertEqual("STOP", tracker.evaluate([], now_s=2.6).kind)
        self.assertEqual("RETURN_HOME", tracker.evaluate([], now_s=7.5).kind)

    def test_g711_and_sdp_backchannel_parser(self):
        pcm = b"\x00\x00" * 32
        self.assertEqual(16, len(encode_16k_pcm_to_g711(pcm, 8)))
        self.assertEqual(16, len(encode_16k_pcm_to_g711(pcm, 0)))

        sdp = (
            "v=0\r\nm=video 0 RTP/AVP 96\r\na=control:trackID=0\r\n"
            "m=audio 0 RTP/AVP 8 0\r\na=sendonly\r\na=control:trackID=2\r\n"
        )
        res = parse_backchannel_sdp(sdp, "rtsp://192.168.1.161:554/cam/realmonitor?channel=1&subtype=1")
        self.assertIsNotNone(res)
        self.assertEqual(8, res[1])
        self.assertTrue(res[0].endswith("/trackID=2"))

    def test_recorder_storage_safety_and_prune(self):
        with tempfile.TemporaryDirectory() as tmp:
            for i in range(1, 5):
                p = os.path.join(tmp, f"clip_20261207_03550{i}.mp4")
                with open(p, "wb") as f:
                    f.write(b"\x00" * 2048)
                os.utime(p, (i * 1000, i * 1000))
            with open(os.path.join(tmp, "clip_20261207_035599.tmp.mp4"), "wb") as f:
                f.write(b"\x00" * 2048)

            self.assertIsNone(resolve_safe_clip_path(tmp, "../evil.mp4"))
            self.assertIsNone(resolve_safe_clip_path(tmp, "clip_20261207_035599.tmp.mp4"))
            self.assertIsNotNone(resolve_safe_clip_path(tmp, "clip_20261207_035501.mp4"))

            prune_old_clips(tmp, max_clips=2)
            clips = list_local_clips(tmp)
            self.assertEqual(2, len(clips))
            self.assertEqual("clip_20261207_035504.mp4", clips[0].name)
            self.assertEqual("03:55:04 07/12", format_clip_label(clips[0].name, 0))

    def test_http_server_status_videos_and_range(self):
        with tempfile.TemporaryDirectory() as tmp:
            clip_path = os.path.join(tmp, "clip_20261207_035501.mp4")
            with open(clip_path, "wb") as f:
                f.write(b"0123456789" * 300)

            cfg = HostConfig()
            state = HostState(cfg)
            state.clips_dir = tmp
            state.list_clips_fn = lambda: list_local_clips(tmp)
            state.update_frame(b"\xff\xd8\xff\xd9", 1, 15.0, "Đang quét Người", True)

            srv = start_http_server(state, port=0)
            port = srv.server_address[1]
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=3) as r:
                    self.assertEqual(200, r.status)
                    html = r.read().decode("utf-8")
                    self.assertIn("YOLO AI Cam", html)

                with urllib.request.urlopen(f"http://127.0.0.1:{port}/status", timeout=3) as r:
                    self.assertEqual(200, r.status)
                    st = json.loads(r.read().decode("utf-8"))
                    self.assertEqual(1, st["objects"])
                    self.assertEqual("2K", st["qualityLabel"])
                    self.assertTrue(st["autoTrack"])

                with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/videos", timeout=3) as r:
                    vids = json.loads(r.read().decode("utf-8"))["videos"]
                    self.assertEqual(1, len(vids))

                req = urllib.request.Request(
                    f"http://127.0.0.1:{port}/videos/clip_20261207_035501.mp4",
                    headers={"Range": "bytes=0-9"},
                )
                with urllib.request.urlopen(req, timeout=3) as r:
                    self.assertEqual(206, r.status)
                    self.assertEqual(b"0123456789", r.read())
            finally:
                srv.shutdown()
                srv.server_close()

    def test_dvrip_binary_codec(self):
        realm_pkt = DvripCodec.realm_request()
        self.assertEqual(32, len(realm_pkt))
        self.assertEqual(0xA0, realm_pkt[0])

        lh, lb = DvripCodec.login_request("admin", "pass123", "Realm1", "Rand1")
        self.assertEqual(32, len(lh))
        self.assertTrue(lb.startswith(b"admin&&"))

        ptz_move = DvripCodec.ptz_packet(channel=0, direction="RIGHT", speed=4, stop=False)
        self.assertEqual(32, len(ptz_move))
        self.assertEqual(0x12, ptz_move[0])
        self.assertEqual(0, ptz_move[8])  # start
        self.assertEqual(3, ptz_move[10])  # RIGHT = 3
        self.assertEqual(4, ptz_move[12])  # speed

        ptz_stop = DvripCodec.ptz_packet(channel=0, direction="RIGHT", speed=0, stop=True)
        self.assertEqual(1, ptz_stop[8])  # stop


if __name__ == "__main__":
    unittest.main()
