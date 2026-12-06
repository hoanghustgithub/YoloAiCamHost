import json
import os
from dataclasses import dataclass, asdict

DEFAULT_DEVICE_ID = "YCAM-HOME01"
DEFAULT_DIRECTORY_URL = "https://yoloaicam.hoang-th237337.workers.dev"
DEFAULT_APPS_SCRIPT_URL = (
    "https://script.google.com/macros/s/"
    "AKfycbyWV-XsV36r_nccvPJGSQv1HYpK66cw35sBUXuIydkGS9jXgR2qfTLnTb1FFl-uPCaLLA/exec"
)


@dataclass
class HostConfig:
    dahua_ip: str = ""
    dahua_port: int = 80
    dahua_rtsp_port: int = 554
    dahua_user: str = "admin"
    dahua_password: str = ""
    dahua_channel: int = 1
    quality: str = "2K"  # "360p", "HD", "2K"
    scan_mode: str = "BALANCED"  # "ECO", "BALANCED", "MAX"
    flip_v: bool = False
    flip_h: bool = False
    roi_zoom: bool = False
    auto_track: bool = True
    http_port: int = 8080
    device_id: str = DEFAULT_DEVICE_ID
    directory_url: str = DEFAULT_DIRECTORY_URL
    drive_script_url: str = DEFAULT_APPS_SCRIPT_URL
    tunnel_mode: str = "pinggy"  # "pinggy", "cloudflared", "none"
    fixed_remote_url: str = ""
    model_path: str = ""

    def rtsp_url(self) -> str:
        subtype = 1 if self.quality == "360p" else 0
        return (
            f"rtsp://{self.dahua_user}:{self.dahua_password}"
            f"@{self.dahua_ip}:{self.dahua_rtsp_port}/cam/realmonitor"
            f"?channel={self.dahua_channel}&subtype={subtype}"
        )

    def is_dahua_configured(self) -> bool:
        return bool(self.dahua_ip.strip() and self.dahua_user.strip() and self.dahua_password)


def load_config(config_path: str = "config.json") -> HostConfig:
    cfg = HostConfig()
    if os.path.exists(config_path):
        with open(config_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        for k, v in data.items():
            if hasattr(cfg, k):
                setattr(cfg, k, v)
    # Allow env overrides
    cfg.dahua_ip = os.getenv("YCAM_DAHUA_IP", cfg.dahua_ip)
    cfg.dahua_user = os.getenv("YCAM_DAHUA_USER", cfg.dahua_user)
    cfg.dahua_password = os.getenv("YCAM_DAHUA_PASS", cfg.dahua_password)
    cfg.fixed_remote_url = os.getenv("YCAM_REMOTE_URL", cfg.fixed_remote_url)
    if not os.path.exists(config_path):
        save_config(cfg, config_path)
    return cfg


def save_config(cfg: HostConfig, config_path: str = "config.json") -> None:
    with open(config_path, "w", encoding="utf-8") as f:
        json.dump(asdict(cfg), f, indent=2, ensure_ascii=False)
