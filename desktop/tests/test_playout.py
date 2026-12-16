import sys

import pytest

from camandroid_desktop import performance
from camandroid_desktop.playout import Playout


def show_times(arrivals: list[tuple[float, float]]) -> list[float]:
    """(capture, arrival) in seconds -> when each frame is shown."""
    p, out = Playout(), []
    for capture, arrival in arrivals:
        p.arrived(arrival, int(capture * 1e6))
        out.append(max(arrival, p.due(int(capture * 1e6))))
    return out


def test_good_network_adds_no_delay():
    frames = [(i / 60, 100 + i / 60 + 0.005 + (i % 3) * 0.001) for i in range(300)]
    shown = show_times(frames)
    assert max(s - a for s, (_, a) in zip(shown, frames, strict=True)) < 0.005


def test_clumps_are_spread_out_again():
    # Wi-Fi power saving: everything captured in 100 ms arrives at once.
    frames = [(i / 60, 100 + (int(i / 6) + 1) * 0.1) for i in range(600)]
    shown = show_times(frames)[300:]
    gaps = [b - a for a, b in zip(shown, shown[1:], strict=False)]
    assert max(gaps) < 0.03 and min(gaps) > 0.005


def test_wait_is_limited_and_shrinks_again():
    p = Playout()
    for i in range(120):
        p.arrived(i / 60 + (0.5 if i % 4 else 0), int(i / 60 * 1e6))
    assert p.wait == Playout.MAX_WAIT_S
    for i in range(120, 1200):
        p.arrived(i / 60, int(i / 60 * 1e6))
    assert p.wait < 0.01


def test_camera_switch_starts_over():
    p = Playout()
    p.arrived(10.0, 5_000_000)
    p.arrived(10.1, 900_000_000)  # other camera, other clock
    assert p.due(900_000_000) == pytest.approx(10.1)


@pytest.mark.skipif(sys.platform != "win32", reason="Windows process settings")
def test_live_video_mode_is_undone():
    k = performance._kernel32()
    before = k.GetPriorityClass(k.GetCurrentProcess())
    with performance.live_video():
        assert k.GetPriorityClass(k.GetCurrentProcess()) == 0x8000
    assert k.GetPriorityClass(k.GetCurrentProcess()) == before
