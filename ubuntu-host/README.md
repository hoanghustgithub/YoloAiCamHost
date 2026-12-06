# YOLO AI Cam — Ubuntu PC Host

Bản Host chạy 24/7 trên máy tính Ubuntu, tương thích **100%** với ứng dụng **Android Viewer (`v4.5.1`)** mà không cần sửa gì trên điện thoại người xem.

## Tính năng
- **Kéo RTSP Dahua H3I (2K mặc định)** qua FFmpeg low-latency + nhận diện người bằng `yolo26n.onnx` (CPU hoặc NVIDIA CUDA).
- **Tách luồng LAN 2K vs 4G độc lập** (18 FPS LAN, ~11 FPS 4G).
- **Smooth Auto-Tracking + Auto-Home Preset 1** qua ONVIF WS-Security.
- **Đàm thoại 2 chiều ra loa Dahua H3I** (PCM 16kHz → G.711A/U qua RTSP Audio Backchannel).
- **Ghi clip H.264 `.mp4` dài 2 phút** + tự động đẩy lên **Google Drive 5 TB** (retry 3 lần + tự bù khi khởi động lại).
- **Tự đồng bộ LAN (UDP 8888) & 4G/5G** (Pinggy SSH / Cloudflare Tunnel + `yoloaicam.hoang-th237337.workers.dev`).

## Cài đặt nhanh trên Ubuntu
```bash
git clone https://github.com/hoanghustgithub/YoloAiCamHost.git
cd YoloAiCamHost/ubuntu-host
chmod +x install_ubuntu.sh
./install_ubuntu.sh
nano config.json   # Điền dahua_ip (vd 192.168.1.161) và dahua_password
.venv/bin/python main.py
```
