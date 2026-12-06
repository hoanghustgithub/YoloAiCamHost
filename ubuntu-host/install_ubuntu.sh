#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
echo "==> Installing system dependencies (Python3, venv, ffmpeg, openssh-client)..."
sudo apt-get update -y
sudo apt-get install -y python3 python3-venv python3-pip ffmpeg openssh-client

echo "==> Creating Python virtual environment..."
python3 -m venv "$APP_DIR/.venv"
"$APP_DIR/.venv/bin/pip" install --upgrade pip
"$APP_DIR/.venv/bin/pip" install -r "$APP_DIR/requirements.txt"

if [ ! -f "$APP_DIR/config.json" ]; then
  "$APP_DIR/.venv/bin/python" -c "import sys; sys.path.insert(0, '$APP_DIR'); from config import load_config; load_config('$APP_DIR/config.json')"
  echo "==> Created default config.json. Please edit dahua_ip and dahua_password:"
  echo "    nano $APP_DIR/config.json"
fi

echo "==> Done! Run manually with:"
echo "    $APP_DIR/.venv/bin/python $APP_DIR/main.py"
echo "==> Or install systemd 24/7 service:"
echo "    sudo sed \"s|/opt/yoloaicam|$APP_DIR|g; s|USER_NAME|$USER|g\" $APP_DIR/yolo-aicam-host.service | sudo tee /etc/systemd/system/yolo-aicam-host.service >/dev/null"
echo "    sudo systemctl daemon-reload && sudo systemctl enable --now yolo-aicam-host"
