import os
from typing import List, Optional, Tuple

import cv2
import numpy as np
import onnxruntime as ort

from tracker import Detection


class MotionGate:
    """Lightweight frame-diff motion detector."""

    def __init__(self, threshold: float = 18.0, min_changed_ratio: float = 0.012):
        self.threshold = threshold
        self.min_changed_ratio = min_changed_ratio
        self._prev: Optional[np.ndarray] = None

    def has_motion(self, bgr_frame: np.ndarray) -> bool:
        gray = cv2.cvtColor(cv2.resize(bgr_frame, (160, 90)), cv2.COLOR_BGR2GRAY)
        if self._prev is None:
            self._prev = gray
            return True
        diff = cv2.absdiff(gray, self._prev)
        self._prev = gray
        changed = float(np.count_nonzero(diff > self.threshold)) / float(diff.size)
        return changed >= self.min_changed_ratio


class YoloOnnxPersonDetector:
    """ONNX Runtime person detector compatible with yolo26n.onnx (CPU or CUDA)."""

    def __init__(self, model_path: str, input_size: int = 640, conf_thresh: float = 0.30, iou_thresh: float = 0.45):
        if not os.path.exists(model_path):
            raise FileNotFoundError(f"ONNX model not found: {model_path}")
        providers = ["CUDAExecutionProvider", "CPUExecutionProvider"]
        avail = ort.get_available_providers()
        selected = [p for p in providers if p in avail] or ["CPUExecutionProvider"]
        self.session = ort.InferenceSession(model_path, providers=selected)
        self.input_name = self.session.get_inputs()[0].name
        self.input_size = input_size
        self.conf_thresh = conf_thresh
        self.iou_thresh = iou_thresh

    def detect_persons(self, bgr_frame: np.ndarray, roi_fraction: float = 1.0) -> List[Detection]:
        h, w = bgr_frame.shape[:2]
        if roi_fraction < 0.99:
            cw = int(w * roi_fraction)
            ch = int(h * roi_fraction)
            x0 = (w - cw) // 2
            y0 = (h - ch) // 2
            src = bgr_frame[y0:y0 + ch, x0:x0 + cw]
        else:
            x0, y0, cw, ch = 0, 0, w, h
            src = bgr_frame

        img_rgb, scale, pad_x, pad_y = self._letterbox(src, self.input_size)
        blob = img_rgb.astype(np.float32) / 255.0
        blob = np.transpose(blob, (2, 0, 1))[None, ...]

        out = self.session.run(None, {self.input_name: blob})[0]
        raw = self._parse_output(out)

        results: List[Detection] = []
        for det in raw:
            # Map from letterboxed input_size back to full frame [0..1]
            lx1 = (det.x1 * self.input_size - pad_x) / scale
            ly1 = (det.y1 * self.input_size - pad_y) / scale
            lx2 = (det.x2 * self.input_size - pad_x) / scale
            ly2 = (det.y2 * self.input_size - pad_y) / scale
            fx1 = max(0.0, min(1.0, (x0 + lx1) / float(w)))
            fy1 = max(0.0, min(1.0, (y0 + ly1) / float(h)))
            fx2 = max(0.0, min(1.0, (x0 + lx2) / float(w)))
            fy2 = max(0.0, min(1.0, (y0 + ly2) / float(h)))
            if fx2 > fx1 and fy2 > fy1:
                results.append(Detection(fx1, fy1, fx2, fy2, det.confidence, "person"))
        return results

    @staticmethod
    def _letterbox(bgr: np.ndarray, size: int) -> Tuple[np.ndarray, float, int, int]:
        h, w = bgr.shape[:2]
        scale = min(size / float(w), size / float(h))
        nw, nh = int(round(w * scale)), int(round(h * scale))
        resized = cv2.resize(bgr, (nw, nh), interpolation=cv2.INTER_LINEAR)
        rgb = cv2.cvtColor(resized, cv2.COLOR_BGR2RGB)
        canvas = np.full((size, size, 3), 114, dtype=np.uint8)
        px = (size - nw) // 2
        py = (size - nh) // 2
        canvas[py:py + nh, px:px + nw] = rgb
        return canvas, scale, px, py

    def _parse_output(self, out: np.ndarray) -> List[Detection]:
        arr = np.squeeze(out, axis=0)
        # End-to-end [N, 6] format: [x1, y1, x2, y2, conf, cls]
        if arr.ndim == 2 and arr.shape[1] == 6:
            dets = []
            for row in arr:
                conf = float(row[4])
                cls_id = int(row[5])
                if cls_id == 0 and conf >= self.conf_thresh:
                    dets.append(
                        Detection(
                            float(row[0]) / self.input_size,
                            float(row[1]) / self.input_size,
                            float(row[2]) / self.input_size,
                            float(row[3]) / self.input_size,
                            conf,
                            "person",
                        )
                    )
            return dets

        # Standard [4 + numClasses, numBoxes]
        if arr.shape[0] < arr.shape[1]:
            # [C, N] -> [N, C]
            arr = arr.T
        boxes_xywh = arr[:, :4]
        person_scores = arr[:, 4]
        mask = person_scores >= self.conf_thresh
        if not np.any(mask):
            return []
        boxes_xywh = boxes_xywh[mask]
        scores = person_scores[mask]

        cx, cy, bw, bh = boxes_xywh[:, 0], boxes_xywh[:, 1], boxes_xywh[:, 2], boxes_xywh[:, 3]
        x1 = cx - bw / 2.0
        y1 = cy - bh / 2.0
        boxes_cv = np.stack([x1, y1, bw, bh], axis=1).tolist()
        indices = cv2.dnn.NMSBoxes(boxes_cv, scores.tolist(), self.conf_thresh, self.iou_thresh)
        dets: List[Detection] = []
        if len(indices) > 0:
            for idx in np.array(indices).flatten():
                bx, by, bwi, bhi = boxes_cv[idx]
                dets.append(
                    Detection(
                        bx / self.input_size,
                        by / self.input_size,
                        (bx + bwi) / self.input_size,
                        (by + bhi) / self.input_size,
                        float(scores[idx]),
                        "person",
                    )
                )
        return dets


def draw_detections(bgr_frame: np.ndarray, detections: List[Detection]) -> np.ndarray:
    if not detections:
        return bgr_frame
    out = bgr_frame.copy()
    h, w = out.shape[:2]
    for d in detections:
        p1 = (int(d.x1 * w), int(d.y1 * h))
        p2 = (int(d.x2 * w), int(d.y2 * h))
        cv2.rectangle(out, p1, p2, (129, 185, 16), 2)
        cv2.putText(
            out,
            f"person {int(d.confidence * 100)}%",
            (p1[0], max(18, p1[1] - 6)),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.55,
            (255, 255, 255),
            2,
        )
    return out
