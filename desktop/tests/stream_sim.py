"""End-to-end smoothness simulation (run by hand; needs Windows and a built android/core).

    real phone server (JVM) -> simulated Wi-Fi -> real StreamSession + decoder -> real shared memory

A fourth party reads the shared memory like the camera DLL does and measures what a video app sees:
how long each picture stays on screen, freezes, and the delay from capture to display.

    python -m tests.stream_sim --classpath <core classes and jars> [--runs 3] [--only wifi-drops]
"""

from __future__ import annotations

import argparse
import bisect
import ctypes
import mmap
import os
import random
import select
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import numpy as np

W, H = 1280, 720
CLIP_SEGMENTS, CLIP_SEGMENT_S = 8, 10


def make_clip(path: Path, fps: int = 60) -> None:
    """Small H.264 clip; the frame number is drawn as 16 black/white blocks on top."""
    from fractions import Fraction

    import av

    enc = av.CodecContext.create("libx264", "w")
    enc.width, enc.height, enc.pix_fmt = W, H, "yuv420p"
    enc.time_base, enc.framerate, enc.bit_rate = Fraction(1, fps), Fraction(fps, 1), 350_000
    gop = fps * CLIP_SEGMENT_S
    enc.options = {"tune": "zerolatency", "preset": "veryfast",
                   "x264-params": f"repeat-headers=1:keyint={gop}:min-keyint={gop}:scenecut=0"}
    yy, xx = np.mgrid[0:H, 0:W]
    base = (90 + 60 * np.sin(xx / 90) * np.cos(yy / 70)).astype(np.uint8)
    packets = []
    for i in range(gop * CLIP_SEGMENTS):
        f = np.full((H * 3 // 2, W), 128, np.uint8)
        f[:H] = base
        x = i * 6 % (W - 100)
        f[300:420, x:x + 100] = 220
        for b in range(16):
            f[:64, b * 80:(b + 1) * 80] = 235 if i >> b & 1 else 16
        frame = av.VideoFrame.from_ndarray(f, format="yuv420p")
        frame.pts = i
        packets += enc.encode(frame)
    packets += enc.encode(None)
    with open(path, "wb") as out:
        out.write(struct.pack(">I", len(packets)))
        for p in packets:
            out.write(struct.pack(">?I", p.is_keyframe, p.size) + bytes(p))


# -- simulated Wi-Fi --------------------------------------------------------------------------


class Link:
    """TCP proxy; phone -> PC traffic goes through a rate limit, stalls and power-save batching."""

    def __init__(self, target_port: int, rate, batch_s: float = 0.0):
        self.rate, self.batch_s, self.target = rate, batch_s, target_port  # rate(t) in Mbit/s
        self.server = socket.create_server(("127.0.0.1", 0))
        self.port = self.server.getsockname()[1]
        self.start = time.monotonic()
        threading.Thread(target=self._accept, daemon=True).start()

    def _accept(self) -> None:
        while True:
            try:
                pc, _ = self.server.accept()
            except OSError:
                return
            phone = socket.socket()
            phone.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 64 * 1024)  # what is in the air
            phone.connect(("127.0.0.1", self.target))
            for s in (pc, phone):
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            threading.Thread(target=self._up, args=(pc, phone), daemon=True).start()
            threading.Thread(target=self._down, args=(phone, pc), daemon=True).start()

    def _up(self, pc, phone) -> None:
        try:
            while data := pc.recv(65536):
                time.sleep(0.002)
                phone.sendall(data)
        except OSError:
            pass
        phone.close()

    def _down(self, phone, pc) -> None:
        tokens, last = 0.0, time.monotonic()
        try:
            while True:
                time.sleep(0.001)
                now = time.monotonic()
                tokens = min(tokens + self.rate(now - self.start) * 125_000 * (now - last), 65536)
                last = now
                if self.batch_s:  # radio asleep except for a few ms every batch_s
                    tokens = min(tokens + self.rate(now - self.start) * 125_000 * 0.001, 400_000)
                    if (now - self.start) % self.batch_s > 0.006:
                        continue
                while tokens >= 1 and select.select([phone], [], [], 0)[0]:
                    data = phone.recv(int(min(tokens, 65536)))
                    if not data:
                        return
                    tokens -= len(data)
                    pc.sendall(data)
        except (OSError, ValueError):
            pass
        finally:
            pc.close()


def steps(*values: tuple[float, float]):
    """((seconds, Mbit/s), ...) repeated forever."""
    total = sum(s for s, _ in values)

    def rate(t: float) -> float:
        t %= total
        for s, r in values:
            if t < s:
                return r
            t -= s
        return values[-1][1]

    return rate


def stalls(seed: int, mean_gap: float = 2.5, good: float = 25.0):
    """Good Wi-Fi with random dead moments of 0.1 to 0.6 s (scans, interference)."""
    rng = random.Random(seed)
    edges, t = [], 1.0
    while t < 600:
        t += rng.expovariate(1 / mean_gap)
        d = rng.uniform(0.1, 0.6)
        edges += [t, t + d]
        t += d
    return lambda now: good if bisect.bisect(edges, now) % 2 == 0 else 0.0


SCENARIOS = {
    "good-wifi": dict(rate=lambda seed: lambda t: 40.0),
    "power-save": dict(rate=lambda seed: lambda t: 40.0, batch=0.1),
    "wifi-drops": dict(rate=lambda seed: steps((4, 20), (5, 2.5), (3, 12), (5, 1.2), (3, 20))),
    "wifi-stalls": dict(rate=stalls),
    "weak-wifi": dict(rate=lambda seed: lambda t: 2.0),
    "pc-background": dict(rate=lambda seed: lambda t: 40.0, size=(1920, 1080), eco=True),
}


# -- what the video app sees --------------------------------------------------------------------


def watch(mapping: str, size: int, stop: threading.Event, out: list[tuple[float, int]]) -> None:
    shm = mmap.mmap(-1, size, tagname=mapping, access=mmap.ACCESS_READ)
    seen = -1
    while not stop.is_set():
        seq, = struct.unpack_from("<I", shm, 16)
        if seq != seen and not seq & 1:
            w, h = struct.unpack_from("<II", shm, 8)
            if w and h:
                row = np.frombuffer(shm, np.uint8, w * 3, 64 + (h // 30) * w * 3)
                blocks = row[[(2 * b + 1) * w // 32 * 3 for b in range(16)]] > 128
                out.append((time.time(), int(sum(1 << b for b in range(16) if blocks[b]))))
                del row
            seen = seq
        time.sleep(0.0005)


def set_eco(on: bool) -> None:
    """What Windows does to an app behind other windows: slow cores (EcoQoS)."""
    class State(ctypes.Structure):
        _fields_ = [("version", ctypes.c_uint32), ("control", ctypes.c_uint32), ("state", ctypes.c_uint32)]
    k = ctypes.WinDLL("kernel32")
    k.GetCurrentProcess.restype = ctypes.c_void_p
    s = State(1, 1, int(on))
    k.SetProcessInformation(ctypes.c_void_p(k.GetCurrentProcess()), 4, ctypes.byref(s), 12)


def run_client(port: int, code: str, w: int, h: int, secs: float, eco: bool, mapping: str) -> None:
    from camandroid_desktop import vcam
    from camandroid_desktop.client import PhoneConnection, StreamSettings
    from camandroid_desktop.session import SessionCallbacks, StreamSession, Target
    from camandroid_desktop.store import DeviceStore
    from camandroid_desktop.video import OutputOptions

    if eco:
        set_eco(True)
    vcam.MAPPING_NAME = mapping  # don't disturb a running CamAndroid
    store = DeviceStore(Path(tempfile.mkdtemp()) / "devices.json")
    with PhoneConnection("127.0.0.1", port) as conn:
        conn.pair(store, code)
    session = StreamSession(store, Target(host="127.0.0.1", port=port), StreamSettings(width=w, height=h, fps=60),
                            OutputOptions(width=w, height=h), SessionCallbacks(on_preview=lambda img: None))
    session.start()
    time.sleep(secs)
    session.stop()
    session.join(5)


def simulate(name: str, seed: int, args, clip: Path) -> dict:
    sc = SCENARIOS[name]
    w, h = sc.get("size", (W, H))
    tmp = Path(tempfile.mkdtemp())
    with socket.create_server(("127.0.0.1", 0)) as s:
        port = s.getsockname()[1]
    phone = subprocess.Popen([args.java, "-cp", args.classpath, "com.camandroid.core.SimPhoneKt", str(port),
                              str(tmp / "code"), str(clip), str(tmp / "sent"), str(args.key_interval)])
    stop, shown = threading.Event(), []
    try:
        while not (tmp / "code").exists() or not (tmp / "code").read_text():
            time.sleep(0.1)
        link = Link(port, sc["rate"](seed), sc.get("batch", 0.0))
        mapping = f"Local\\CamAndroidSim{os.getpid()}"
        from camandroid_desktop import vcam
        keep = mmap.mmap(-1, vcam.MAP_SIZE, tagname=mapping)
        threading.Thread(target=watch, args=(mapping, vcam.MAP_SIZE, stop, shown), daemon=True).start()
        subprocess.run([sys.executable, "-m", "tests.stream_sim", "--client", str(link.port),
                        (tmp / "code").read_text(), str(w), str(h), str(args.seconds), str(int(sc.get("eco", False))),
                        mapping], check=True)
        del keep
    finally:
        stop.set()
        phone.kill()
        phone.wait()
    sent: dict[int, list[float]] = {}
    for line in (tmp / "sent").read_text().splitlines():
        i, t = line.split()
        sent.setdefault(int(i), []).append(int(t) / 1e6)
    start = shown[0][0] + 2 if shown else 0  # skip the first 2 s
    times, delay, capture = [], [], []
    for t, i in shown:
        sends = [x for x in sent.get(i, []) if x <= t]
        if t >= start and sends:
            times.append(t)
            capture.append(sends[-1])
            delay.append(t - sends[-1])
    gaps = np.diff(times) * 1000
    # Judder: how unevenly time passes on screen compared with how it passed in front of the camera.
    judder = np.abs(np.diff(times) - np.diff(capture)) * 1000
    span = times[-1] - times[0]
    return {"fps": len(gaps) / span, "gap95": np.percentile(gaps, 95), "gapmax": gaps.max(),
            "freeze/min": (gaps > 150).sum() * 60 / span, "frozen%": 100 * gaps[gaps > 150].sum() / 1000 / span,
            "judder": judder.mean(), "delay": np.median(delay) * 1000, "delay95": np.percentile(delay, 95) * 1000}


def main() -> None:
    if len(sys.argv) > 1 and sys.argv[1] == "--client":
        port, code, w, h, secs, eco, mapping = sys.argv[2:]
        return run_client(int(port), code, int(w), int(h), float(secs), eco == "1", mapping)
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--java", default="java")
    ap.add_argument("--classpath", required=True)
    ap.add_argument("--clip", type=Path, default=Path(tempfile.gettempdir()) / "camandroid-sim.clip")
    ap.add_argument("--runs", type=int, default=3)
    ap.add_argument("--seconds", type=float, default=25)
    ap.add_argument("--key-interval", type=int, default=2)
    ap.add_argument("--only", action="append", choices=list(SCENARIOS))
    args = ap.parse_args()
    if not args.clip.exists():
        make_clip(args.clip)
    print(f"{'scenario':14} run " + " ".join(f"{k:>10}" for k in
          ("fps", "gap95", "gapmax", "freeze/min", "frozen%", "judder", "delay", "delay95")))
    for name in args.only or SCENARIOS:
        for run in range(args.runs):
            r = simulate(name, run, args, args.clip)
            print(f"{name:14} {run + 1:3} " + " ".join(f"{v:10.1f}" for v in r.values()), flush=True)


if __name__ == "__main__":
    main()
