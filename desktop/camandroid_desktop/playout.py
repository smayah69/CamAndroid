"""Decides when each frame is shown, so video that arrives unevenly still moves evenly."""

from __future__ import annotations

import collections
import math


class LagMeter:
    """How far behind real time the shown video is, beyond the usual capture-to-screen delay.

    Phone timestamps and this computer's clock are unrelated, so the smallest difference seen
    recently (the fastest a frame ever got here) is taken as "on time".
    """

    WINDOW_S = 60.0

    def __init__(self):
        self._buckets: collections.deque[tuple[int, float]] = collections.deque()  # (second, min offset)
        self._last_ts = None

    def arrived(self, arrival: float, timestamp_us: int) -> float:
        """Records a frame. Returns how much later than "on time" it came, in seconds."""
        ts = timestamp_us / 1e6
        if self._last_ts is not None and not (0 <= ts - self._last_ts < 5):
            self.reset()  # camera restarted or switched: new time base
        self._last_ts = ts
        offset = arrival - ts
        second = int(arrival)
        if self._buckets and self._buckets[-1][0] == second:
            self._buckets[-1] = (second, min(self._buckets[-1][1], offset))
        else:
            self._buckets.append((second, offset))
        while self._buckets and self._buckets[0][0] < second - self.WINDOW_S:
            self._buckets.popleft()
        return offset - self._offset()

    def reset(self) -> None:
        self._buckets.clear()

    def _offset(self) -> float:
        return min(o for _, o in self._buckets)

    def on_time(self, timestamp_us: int) -> float:
        """When a frame would get here without any delay (this computer's clock)."""
        return timestamp_us / 1e6 + self._offset()

    def delay(self, now: float, timestamp_us: int) -> float:
        if not self._buckets:
            return 0.0
        return max(0.0, now - self.on_time(timestamp_us))


class Playout(LagMeter):
    """Shows every frame a little after it was due instead of the moment it arrives.

    Wi-Fi delivers frames in clumps (several at once, then nothing for 100 ms). Shown on arrival,
    most of a clump is never seen. Waiting about as long as frames are usually late puts them back
    in step with the camera. On a good network that wait is a few milliseconds.
    """

    MAX_WAIT_S = 0.12  # more would put the picture noticeably behind the voice
    HISTORY_S = 4.0
    SHRINK_PER_S = 0.02  # going back to a shorter wait slowly keeps the motion even

    def __init__(self):
        super().__init__()
        self.wait = 0.0
        self._late: collections.deque[tuple[float, float]] = collections.deque()  # (arrival, lateness)

    def reset(self) -> None:
        super().reset()
        self._late.clear()

    def arrived(self, arrival: float, timestamp_us: int) -> float:
        late = super().arrived(arrival, timestamp_us)
        elapsed = arrival - self._late[-1][0] if self._late else 0.0
        self._late.append((arrival, late))
        while self._late[0][0] < arrival - self.HISTORY_S:
            self._late.popleft()
        usual = sorted(x for _, x in self._late)[math.ceil(len(self._late) * 0.97) - 1]
        self.wait = min(self.MAX_WAIT_S, max(usual, self.wait - self.SHRINK_PER_S * max(0.0, elapsed)))
        return late

    def due(self, timestamp_us: int) -> float:
        """When to show the frame (this computer's clock)."""
        return self.on_time(timestamp_us) + self.wait
