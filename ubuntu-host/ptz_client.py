import base64
import hashlib
import os
import queue
import re
import socket
import struct
import threading
import time
import urllib.request
from datetime import datetime, timezone
from typing import Dict, Optional, Tuple

from config import HostConfig


def _linear_to_alaw(sample: int) -> int:
    if sample >= 0:
        mask = 0xD5
    else:
        mask = 0x55
        sample = -sample - 1
    if sample > 32767:
        sample = 32767
    if sample >= 16384:
        seg = 7
    elif sample >= 8192:
        seg = 6
    elif sample >= 4096:
        seg = 5
    elif sample >= 2048:
        seg = 4
    elif sample >= 1024:
        seg = 3
    elif sample >= 512:
        seg = 2
    elif sample >= 256:
        seg = 1
    else:
        seg = 0
    aval = ((sample >> 4) & 0x0F) if seg == 0 else ((seg << 4) | ((sample >> (seg + 3)) & 0x0F))
    return aval ^ mask


def _linear_to_ulaw(sample: int) -> int:
    if sample < 0:
        sign = 0x80
        sample = -sample
    else:
        sign = 0x00
    if sample > 32635:
        sample = 32635
    sample += 132
    seg = 7
    mask = 0x4000
    while seg > 0 and (sample & mask) == 0:
        seg -= 1
        mask >>= 1
    mant = (sample >> (seg + 3)) & 0x0F
    return (sign | (seg << 4) | mant) ^ 0xFF


def encode_16k_pcm_to_g711(pcm_16k: bytes, payload_type: int = 8) -> bytes:
    count = len(pcm_16k) // 4
    if count <= 0:
        return b""
    out = bytearray(count)
    for i in range(count):
        s1, s2 = struct.unpack_from("<hh", pcm_16k, i * 4)
        avg = (s1 + s2) // 2
        out[i] = _linear_to_ulaw(avg) if payload_type == 0 else _linear_to_alaw(avg)
    return bytes(out)


def parse_backchannel_sdp(sdp: str, base_rtsp_url: str) -> Optional[Tuple[str, int]]:
    in_audio = False
    is_sendonly = False
    pt = 8
    control: Optional[str] = None

    def finalize() -> Optional[Tuple[str, int]]:
        if in_audio and is_sendonly and control:
            if control.lower().startswith("rtsp://"):
                return control, pt
            if control.startswith("/"):
                idx = base_rtsp_url.find("/", len("rtsp://"))
                root = base_rtsp_url[:idx] if idx > 0 else base_rtsp_url.rstrip("/")
                return root + control, pt
            return f"{base_rtsp_url.rstrip('/')}/{control}", pt
        return None

    for raw in sdp.replace("\r\n", "\n").split("\n"):
        line = raw.strip()
        if line.startswith("m="):
            res = finalize()
            if res:
                return res
            in_audio = line.startswith("m=audio ")
            is_sendonly = False
            control = None
            pt = 8
            if in_audio:
                pts = [int(x) for x in line.split()[3:] if x.isdigit()]
                if 8 in pts:
                    pt = 8
                elif 0 in pts:
                    pt = 0
                elif pts:
                    pt = pts[0]
        elif in_audio:
            if line == "a=sendonly":
                is_sendonly = True
            elif line.startswith("a=control:"):
                control = line.split(":", 1)[1].strip()
    return finalize()


class DvripCodec:
    """Binary DVRIP (port 37777) protocol encoder for Dahua PTZ."""

    HEADER_SIZE = 32
    CMD_LOGIN = 0xA0
    CMD_PTZ = 0x12

    @staticmethod
    def md5_upper(s: str) -> str:
        return hashlib.md5(s.encode("latin1")).hexdigest().upper()

    @staticmethod
    def gen1_hash(password: str) -> str:
        d = hashlib.md5(password.encode("latin1")).digest()
        chars = []
        for i in range(0, 16, 2):
            v = (d[i] + d[i + 1]) % 62
            if v < 10:
                chars.append(chr(v + 48))
            elif v < 36:
                chars.append(chr(v + 55))
            else:
                chars.append(chr(v + 61))
        return "".join(chars)

    @classmethod
    def header(cls, cmd: int, payload_len: int = 0) -> bytearray:
        h = bytearray(cls.HEADER_SIZE)
        h[0] = cmd & 0xFF
        struct.pack_into("<I", h, 4, payload_len)
        return h

    @classmethod
    def realm_request(cls) -> bytes:
        h = cls.header(cls.CMD_LOGIN)
        h[1] = 0x01
        h[24:32] = bytes.fromhex("050201010000a1aa")
        return bytes(h)

    @classmethod
    def login_request(cls, user: str, password: str, realm: str, random_str: str) -> Tuple[bytes, bytes]:
        ha1 = cls.md5_upper(f"{user}:{realm}:{password}")
        h2 = cls.md5_upper(f"{user}:{random_str}:{ha1}")
        h1 = cls.md5_upper(cls.gen1_hash(password))
        body = f"{user}&&{h2}{h1}".encode("latin1")
        h = cls.header(cls.CMD_LOGIN, len(body))
        h[1] = 0x05
        h[24:32] = bytes.fromhex("050200080000a1aa")
        return bytes(h), body

    @classmethod
    def ptz_packet(cls, channel: int, direction: str, speed: int, stop: bool) -> bytes:
        action = {"UP": 0, "DOWN": 1, "LEFT": 2, "RIGHT": 3}.get(direction.upper(), 2)
        h = cls.header(cls.CMD_PTZ)
        h[8] = 1 if stop else 0
        h[9] = channel & 0xFF
        h[10] = action & 0xFF
        if not stop:
            h[11] = 0
            h[12] = max(1, min(8, speed)) & 0xFF
        return bytes(h)


class DahuaDvripPtzClient:
    """Fast binary TCP (37777) PTZ client for Dahua H3I with ONVIF preset support."""

    def __init__(self, cfg_provider):
        self._cfg_provider = cfg_provider
        self._onvif = OnvifPtzClient(cfg_provider)
        self._lock = threading.Lock()
        self._sock: Optional[socket.socket] = None
        self._conn_key: Optional[str] = None
        self._active_dir: Optional[str] = None
        self._active_speed: int = 0

    def nudge(self, direction: str) -> Tuple[bool, str]:
        cfg: HostConfig = self._cfg_provider()
        if not cfg.is_dahua_configured():
            return False, "Dahua not configured"
        with self._lock:
            if self._send_dvrip(cfg, direction, speed=5, stop=False):
                time.sleep(0.28)
                self._send_dvrip(cfg, direction, speed=0, stop=True)
                return True, f"Moved {direction}"
        return self._onvif.nudge(direction)

    def start_continuous(self, direction: str, speed: int = 3) -> bool:
        cfg: HostConfig = self._cfg_provider()
        if not cfg.is_dahua_configured():
            return False
        clamped = max(1, min(8, speed))
        with self._lock:
            if self._active_dir == direction and self._active_speed == clamped and self._sock is not None:
                return True
            if self._active_dir and self._active_dir != direction:
                self._send_dvrip(cfg, self._active_dir, speed=0, stop=True)
            if self._send_dvrip(cfg, direction, speed=clamped, stop=False):
                self._active_dir = direction
                self._active_speed = clamped
                return True
        return self._onvif.start_continuous(direction, speed)

    def stop_movement(self) -> None:
        cfg: HostConfig = self._cfg_provider()
        with self._lock:
            dir_to_stop = self._active_dir
            self._active_dir = None
            self._active_speed = 0
            if dir_to_stop and cfg.is_dahua_configured():
                self._send_dvrip(cfg, dir_to_stop, speed=0, stop=True)
        self._onvif.stop_movement()

    def set_preset(self, preset_token: str = "1") -> bool:
        return self._onvif.set_preset(preset_token)

    def goto_preset(self, preset_token: str = "1") -> bool:
        self.stop_movement()
        return self._onvif.goto_preset(preset_token)

    def _send_dvrip(self, cfg: HostConfig, direction: str, speed: int, stop: bool) -> bool:
        key = f"{cfg.dahua_ip.strip()}:37777|{cfg.dahua_user.strip()}|{cfg.dahua_password}"
        ch = max(0, cfg.dahua_channel - 1)
        for _ in range(2):
            try:
                if self._sock is None or self._conn_key != key:
                    self._close_sock()
                    self._connect_and_login(cfg.dahua_ip.strip(), 37777, cfg.dahua_user.strip(), cfg.dahua_password)
                    self._conn_key = key
                assert self._sock is not None
                self._sock.sendall(DvripCodec.ptz_packet(ch, direction, speed, stop))
                return True
            except Exception:
                self._close_sock()
        return False

    def _connect_and_login(self, host: str, port: int, user: str, password: str) -> None:
        s = socket.create_connection((host, port), timeout=4.0)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s.sendall(DvripCodec.realm_request())
        _, body = self._read_packet(s)
        kv = {}
        for ln in body.decode("latin1", "ignore").splitlines():
            if ":" in ln:
                k, v = ln.split(":", 1)
                kv[k.strip()] = v.strip()
        realm = kv.get("Realm")
        random_str = kv.get("Random")
        if not realm or not random_str:
            s.close()
            raise RuntimeError("Missing Realm/Random")
        lh, lb = DvripCodec.login_request(user, password, realm, random_str)
        s.sendall(lh + lb)
        hdr, _ = self._read_packet(s)
        res = (hdr[8] << 8) | hdr[9]
        if res != 0x0008:
            s.close()
            raise RuntimeError(f"DVRIP login failed: 0x{res:04x}")
        self._sock = s

    @staticmethod
    def _read_packet(s: socket.socket) -> Tuple[bytes, bytes]:
        def recvn(n: int) -> bytes:
            buf = bytearray()
            while len(buf) < n:
                c = s.recv(n - len(buf))
                if not c:
                    raise EOFError("DVRIP socket closed")
                buf.extend(c)
            return bytes(buf)

        hdr = recvn(DvripCodec.HEADER_SIZE)
        plen = min(1024 * 1024, struct.unpack_from("<I", hdr, 4)[0])
        body = recvn(plen) if plen > 0 else b""
        return hdr, body

    def _close_sock(self) -> None:
        if self._sock:
            try:
                self._sock.close()
            except Exception:
                pass
        self._sock = None
        self._conn_key = None


class OnvifPtzClient:
    """ONVIF WS-Security PTZ & Preset controller for Dahua H3I."""

    def __init__(self, cfg_provider):
        self._cfg_provider = cfg_provider
        self._lock = threading.Lock()
        self._active_dir: Optional[str] = None
        self._active_speed: int = 0

    def nudge(self, direction: str) -> Tuple[bool, str]:
        cfg: HostConfig = self._cfg_provider()
        if not cfg.is_dahua_configured():
            return False, "Dahua not configured"
        pan, tilt = self._dir_to_vec(direction)
        ok = self._send_move(cfg, pan, tilt)
        if not ok:
            return False, "ONVIF move failed"
        time.sleep(0.28)
        self._send_stop(cfg)
        return True, f"Moved {direction}"

    def start_continuous(self, direction: str, speed: int = 3) -> bool:
        cfg: HostConfig = self._cfg_provider()
        if not cfg.is_dahua_configured():
            return False
        with self._lock:
            if self._active_dir == direction and self._active_speed == speed:
                return True
            scale = max(0.2, min(1.0, speed / 6.0))
            pan, tilt = self._dir_to_vec(direction)
            ok = self._send_move(cfg, pan * scale, tilt * scale)
            if ok:
                self._active_dir = direction
                self._active_speed = speed
            return ok

    def stop_movement(self) -> None:
        cfg: HostConfig = self._cfg_provider()
        with self._lock:
            if self._active_dir is None:
                return
            self._active_dir = None
            self._active_speed = 0
        if cfg.is_dahua_configured():
            self._send_stop(cfg)

    def set_preset(self, preset_token: str = "1") -> bool:
        return self._send_preset("SetPreset", preset_token)

    def goto_preset(self, preset_token: str = "1") -> bool:
        self.stop_movement()
        return self._send_preset("GotoPreset", preset_token)

    @staticmethod
    def _dir_to_vec(direction: str) -> Tuple[float, float]:
        return {
            "LEFT": (-0.6, 0.0),
            "RIGHT": (0.6, 0.0),
            "UP": (0.0, 0.6),
            "DOWN": (0.0, -0.6),
        }.get(direction.upper(), (0.0, 0.0))

    @staticmethod
    def _wsse_header(user: str, password: str) -> str:
        nonce = os.urandom(16)
        nonce_b64 = base64.b64encode(nonce).decode("ascii")
        created = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        digest = base64.b64encode(
            hashlib.sha1(nonce + created.encode("utf-8") + password.encode("utf-8")).digest()
        ).decode("ascii")
        return (
            '<s:Header><wsse:Security s:mustUnderstand="1" '
            'xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" '
            'xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">'
            f'<wsse:UsernameToken><wsse:Username>{user}</wsse:Username>'
            f'<wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">{digest}</wsse:Password>'
            f'<wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">{nonce_b64}</wsse:Nonce>'
            f'<wsu:Created>{created}</wsu:Created></wsse:UsernameToken></wsse:Security></s:Header>'
        )

    def _post_soap(self, cfg: HostConfig, body_xml: str) -> bool:
        url = f"http://{cfg.dahua_ip.strip()}:{cfg.dahua_port}/onvif/ptz_service"
        xml = (
            '<?xml version="1.0" encoding="UTF-8"?>'
            '<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope">'
            + self._wsse_header(cfg.dahua_user.strip(), cfg.dahua_password)
            + f"<s:Body>{body_xml}</s:Body></s:Envelope>"
        ).encode("utf-8")
        req = urllib.request.Request(
            url, data=xml, method="POST",
            headers={"Content-Type": "application/soap+xml; charset=utf-8"},
        )
        try:
            with urllib.request.urlopen(req, timeout=3) as resp:
                return 200 <= resp.status < 300
        except Exception:
            return False

    def _send_move(self, cfg: HostConfig, pan: float, tilt: float) -> bool:
        body = (
            '<ContinuousMove xmlns="http://www.onvif.org/ver20/ptz/wsdl">'
            "<ProfileToken>MediaProfile000</ProfileToken>"
            f'<Velocity><PanTilt x="{pan:.2f}" y="{tilt:.2f}" xmlns="http://www.onvif.org/ver10/schema"/></Velocity>'
            "</ContinuousMove>"
        )
        return self._post_soap(cfg, body)

    def _send_stop(self, cfg: HostConfig) -> bool:
        body = (
            '<Stop xmlns="http://www.onvif.org/ver20/ptz/wsdl">'
            "<ProfileToken>MediaProfile000</ProfileToken>"
            "<PanTilt>true</PanTilt><Zoom>false</Zoom></Stop>"
        )
        return self._post_soap(cfg, body)

    def _send_preset(self, action: str, preset_token: str) -> bool:
        cfg: HostConfig = self._cfg_provider()
        if not cfg.is_dahua_configured():
            return False
        body = (
            f'<{action} xmlns="http://www.onvif.org/ver20/ptz/wsdl">'
            f"<ProfileToken>MediaProfile000</ProfileToken><PresetToken>{preset_token}</PresetToken></{action}>"
        )
        return self._post_soap(cfg, body)


class DahuaTalkClient:
    """Streams 16kHz PCM audio to Dahua H3I speaker via ONVIF/RTSP Backchannel."""

    def __init__(self, cfg_provider):
        self._cfg_provider = cfg_provider
        self._queue: queue.Queue = queue.Queue(maxsize=16)
        self._running = False
        self._thread: Optional[threading.Thread] = None

    def push_pcm_16k(self, pcm: bytes) -> None:
        if not pcm:
            return
        cfg: HostConfig = self._cfg_provider()
        if not cfg.is_dahua_configured():
            return
        if not self._running:
            self._running = True
            self._thread = threading.Thread(target=self._loop, daemon=True)
            self._thread.start()
        if self._queue.full():
            try:
                self._queue.get_nowait()
            except queue.Empty:
                pass
        self._queue.put_nowait(pcm)

    def _loop(self) -> None:
        while self._running:
            try:
                first = self._queue.get(timeout=4.0)
            except queue.Empty:
                continue
            cfg: HostConfig = self._cfg_provider()
            if not cfg.is_dahua_configured():
                continue
            base_rtsp = f"rtsp://{cfg.dahua_ip.strip()}:{cfg.dahua_rtsp_port}/cam/realmonitor?channel={cfg.dahua_channel}&subtype=1"
            sock = None
            try:
                sock = socket.create_connection((cfg.dahua_ip.strip(), cfg.dahua_rtsp_port), timeout=4.0)
                track = self._setup_backchannel(sock, base_rtsp, cfg.dahua_user.strip(), cfg.dahua_password)
                if not track:
                    time.sleep(2.0)
                    continue
                _, pt = track
                seq = 1
                ts = 0
                ssrc = 0x5943414D

                def send_chunk(pcm_chunk: bytes) -> None:
                    nonlocal seq, ts
                    g711 = encode_16k_pcm_to_g711(pcm_chunk, pt)
                    for off in range(0, len(g711), 160):
                        sl = g711[off:off + 160]
                        rtp = struct.pack(">BBHII", 0x80, pt & 0x7F, seq & 0xFFFF, ts & 0xFFFFFFFF, ssrc) + sl
                        sock.sendall(struct.pack(">BBH", ord("$"), 0, len(rtp)) + rtp)
                        seq += 1
                        ts += len(sl)

                send_chunk(first)
                while self._running:
                    try:
                        nxt = self._queue.get(timeout=3.5)
                    except queue.Empty:
                        break
                    send_chunk(nxt)
            except Exception:
                time.sleep(1.0)
            finally:
                if sock:
                    try:
                        sock.close()
                    except Exception:
                        pass

    def _setup_backchannel(self, sock: socket.socket, base_rtsp: str, user: str, password: str) -> Optional[Tuple[str, int]]:
        cseq = 1
        www_auth: Optional[str] = None

        def send(method: str, url: str, extra: list) -> Tuple[int, Dict[str, str], str]:
            nonlocal cseq
            lines = [f"{method} {url} RTSP/1.0", f"CSeq: {cseq}", "User-Agent: YoloAiCam/1.0"] + extra
            cseq += 1
            if www_auth:
                realm = re.search(r'realm="([^"]+)"', www_auth)
                nonce = re.search(r'nonce="([^"]+)"', www_auth)
                if realm and nonce:
                    ha1 = hashlib.md5(f"{user}:{realm.group(1)}:{password}".encode()).hexdigest()
                    ha2 = hashlib.md5(f"{method}:{url}".encode()).hexdigest()
                    resp = hashlib.md5(f"{ha1}:{nonce.group(1)}:{ha2}".encode()).hexdigest()
                    lines.append(
                        f'Authorization: Digest username="{user}", realm="{realm.group(1)}", '
                        f'nonce="{nonce.group(1)}", uri="{url}", response="{resp}"'
                    )
            sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode("latin1"))
            return self._read_rtsp(sock)

        code, hdrs, body = send("DESCRIBE", base_rtsp, ["Require: www.onvif.org/ver20/backchannel", "Accept: application/sdp"])
        if code == 401:
            www_auth = hdrs.get("www-authenticate")
            if not www_auth:
                return None
            code, hdrs, body = send("DESCRIBE", base_rtsp, ["Require: www.onvif.org/ver20/backchannel", "Accept: application/sdp"])
        if code != 200:
            return None
        track = parse_backchannel_sdp(body, base_rtsp)
        if not track:
            return None
        ctrl_url, pt = track
        code, hdrs, _ = send("SETUP", ctrl_url, ["Require: www.onvif.org/ver20/backchannel", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1"])
        if code != 200:
            return None
        sess = hdrs.get("session", "").split(";")[0].strip()
        extra = ["Require: www.onvif.org/ver20/backchannel"]
        if sess:
            extra.append(f"Session: {sess}")
        code, _, _ = send("PLAY", base_rtsp, extra)
        return (ctrl_url, pt) if code == 200 else None

    @staticmethod
    def _read_rtsp(sock: socket.socket) -> Tuple[int, Dict[str, str], str]:
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = sock.recv(4096)
            if not chunk:
                return 0, {}, ""
            buf += chunk
        head, rest = buf.split(b"\r\n\r\n", 1)
        lines = head.decode("latin1", "ignore").split("\r\n")
        code = int(lines[0].split()[1]) if len(lines[0].split()) > 1 else 0
        hdrs = {}
        for ln in lines[1:]:
            if ":" in ln:
                k, v = ln.split(":", 1)
                hdrs[k.strip().lower()] = v.strip()
        clen = int(hdrs.get("content-length", "0") or 0)
        while len(rest) < clen:
            more = sock.recv(4096)
            if not more:
                break
            rest += more
        return code, hdrs, rest[:clen].decode("utf-8", "ignore")

    def stop(self) -> None:
        self._running = False
