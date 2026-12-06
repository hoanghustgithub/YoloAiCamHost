import math
import time
from dataclasses import dataclass
from typing import List, Optional, Tuple


@dataclass
class Detection:
    x1: float
    y1: float
    x2: float
    y2: float
    confidence: float
    label: str = "person"


@dataclass
class TrackingCommand:
    kind: str  # "START", "STOP", "RETURN_HOME", "NONE"
    direction: str = ""  # "LEFT", "RIGHT", "UP", "DOWN"
    speed: int = 1


class AutoTracker:
    """Smooth continuous PTZ tracker with hysteresis deadzone, EMA smoothing, and Auto-Home."""

    def __init__(
        self,
        enter_deadzone_x: float = 0.13,
        exit_deadzone_x: float = 0.06,
        enter_deadzone_y: float = 0.20,
        exit_deadzone_y: float = 0.12,
        lost_stop_delay_s: float = 0.55,
        auto_home_delay_s: float = 25.0,
        manual_pause_s: float = 5.0,
        ema_alpha: float = 0.65,
    ):
        self.enter_deadzone_x = enter_deadzone_x
        self.exit_deadzone_x = exit_deadzone_x
        self.enter_deadzone_y = enter_deadzone_y
        self.exit_deadzone_y = exit_deadzone_y
        self.lost_stop_delay_s = lost_stop_delay_s
        self.auto_home_delay_s = auto_home_delay_s
        self.manual_pause_s = manual_pause_s
        self.ema_alpha = ema_alpha

        self._paused_until = 0.0
        self._smooth_cx: Optional[float] = None
        self._smooth_cy: Optional[float] = None
        self._last_seen_at = 0.0
        self._is_moving = False
        self._moved_away_from_home = False

    def notify_manual_ptz(self, now_s: Optional[float] = None) -> bool:
        now = time.monotonic() if now_s is None else now_s
        self._paused_until = now + self.manual_pause_s
        self._smooth_cx = None
        self._smooth_cy = None
        self._moved_away_from_home = True
        was_moving = self._is_moving
        self._is_moving = False
        return was_moving

    def mark_at_home(self) -> None:
        self._moved_away_from_home = False

    def reset(self) -> bool:
        self._smooth_cx = None
        self._smooth_cy = None
        was_moving = self._is_moving
        self._is_moving = False
        return was_moving

    def evaluate(
        self,
        detections: List[Detection],
        flip_h: bool = False,
        flip_v: bool = False,
        now_s: Optional[float] = None,
    ) -> TrackingCommand:
        now = time.monotonic() if now_s is None else now_s
        if now < self._paused_until:
            if self._is_moving:
                self._is_moving = False
                return TrackingCommand("STOP")
            return TrackingCommand("NONE")

        target = self._select_target(detections)
        if target is None:
            if self._is_moving and (now - self._last_seen_at >= self.lost_stop_delay_s):
                self._is_moving = False
                self._smooth_cx = None
                self._smooth_cy = None
                return TrackingCommand("STOP")
            if now - self._last_seen_at >= 2.0:
                self._smooth_cx = None
                self._smooth_cy = None
            if (
                self._moved_away_from_home
                and self._last_seen_at > 0.0
                and (now - self._last_seen_at >= self.auto_home_delay_s)
            ):
                self._moved_away_from_home = False
                return TrackingCommand("RETURN_HOME")
            return TrackingCommand("NONE")

        self._last_seen_at = now
        raw_cx = (target.x1 + target.x2) / 2.0
        raw_cy = (target.y1 + target.y2) / 2.0
        cx = raw_cx if self._smooth_cx is None else (self.ema_alpha * raw_cx + (1.0 - self.ema_alpha) * self._smooth_cx)
        cy = raw_cy if self._smooth_cy is None else (self.ema_alpha * raw_cy + (1.0 - self.ema_alpha) * self._smooth_cy)
        self._smooth_cx = cx
        self._smooth_cy = cy

        dx = cx - 0.5
        dy = cy - 0.5
        abs_dx = abs(dx)
        abs_dy = abs(dy)
        limit_x = self.exit_deadzone_x if self._is_moving else self.enter_deadzone_x
        limit_y = self.exit_deadzone_y if self._is_moving else self.enter_deadzone_y

        if abs_dx <= limit_x and abs_dy <= limit_y:
            if self._is_moving:
                self._is_moving = False
                return TrackingCommand("STOP")
            return TrackingCommand("NONE")

        if abs_dx >= abs_dy:
            direction = "RIGHT" if dx > 0.0 else "LEFT"
            if flip_h:
                direction = "LEFT" if direction == "RIGHT" else "RIGHT"
            speed = self._proportional_speed(abs_dx)
        else:
            direction = "DOWN" if dy > 0.0 else "UP"
            if flip_v:
                direction = "UP" if direction == "DOWN" else "DOWN"
            speed = self._proportional_speed(abs_dy)

        self._is_moving = True
        self._moved_away_from_home = True
        return TrackingCommand("START", direction, speed)

    @staticmethod
    def _proportional_speed(offset: float) -> int:
        if offset > 0.34:
            return 6
        if offset > 0.24:
            return 4
        if offset > 0.15:
            return 2
        return 1

    def _select_target(self, detections: List[Detection]) -> Optional[Detection]:
        candidates = [
            d for d in detections
            if d.label.lower() == "person"
            and d.confidence >= 0.40
            and ((d.x2 - d.x1) * (d.y2 - d.y1)) >= 0.004
        ]
        if not candidates:
            return None
        if self._smooth_cx is not None and self._smooth_cy is not None and len(candidates) > 1:
            nearest = min(
                candidates,
                key=lambda d: math.hypot(((d.x1 + d.x2) / 2.0) - self._smooth_cx, ((d.y1 + d.y2) / 2.0) - self._smooth_cy),
            )
            dist = math.hypot(((nearest.x1 + nearest.x2) / 2.0) - self._smooth_cx, ((nearest.y1 + nearest.y2) / 2.0) - self._smooth_cy)
            if dist < 0.35:
                return nearest
        return max(candidates, key=lambda d: (d.x2 - d.x1) * (d.y2 - d.y1))
