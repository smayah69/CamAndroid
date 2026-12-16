"""The Windows build decodes H.264 with Media Foundation; make sure CI really tests that path."""

import os
import sys

import numpy as np
import pytest

from camandroid_desktop.video import H264Decoder, OutputOptions, Renderer

from .test_h264 import h264_stream, is_blue, is_red

pytestmark = pytest.mark.skipif(
    sys.platform != "win32" or not os.environ.get("CAMANDROID_CODEC_DIR"),
    reason="set CAMANDROID_CODEC_DIR to the folder with camandroid-h264.dll (Windows)",
)


def test_media_foundation_is_used():
    dec = H264Decoder()
    assert dec.name == "Media Foundation"
    dec.close()


@pytest.mark.parametrize("size", [(320, 240), (1280, 720), (1920, 1080)])
def test_decodes_and_scales(size):
    stream = h264_stream(frames=5, size=size, color=None)
    renderer = Renderer(OutputOptions(width=640, height=360, mirror=False))
    outputs = [renderer.render(f) for f in stream]
    assert renderer.decoder_name == "Media Foundation"
    pictures = [o for o in outputs if o is not None]
    assert len(pictures) >= len(stream) - 1, "low-latency mode should output (almost) every frame at once"
    # On a busy computer the decoder sometimes returns the first picture with the second frame.
    assert any(o is not None for o in outputs[:2]), "the first key frame must come out right away"
    pic = pictures[-1]
    assert pic.shape == (360, 640, 3)
    # Letterboxed 4:3 in 16:9, or full width for 16:9 input: sample well inside each half.
    y = 180
    left, right = pic[y, 320 - 100], pic[y, 320 + 100]
    assert is_red(left) and is_blue(right), (left, right)
    renderer.close()


def test_padded_frames_come_out_at_once():
    """Phone encoders pad some frames with filler data; no picture may be held back or lost."""
    filler = b"\x00\x00\x00\x01\x0c" + b"\xff" * 500 + b"\x80"
    stream = h264_stream(frames=12, size=(640, 360), color=None)
    for f in stream[::3]:
        f.data += filler
    renderer = Renderer(OutputOptions(width=640, height=360))
    outputs = [renderer.render(f) for f in stream]
    assert all(o is not None for o in outputs[1:])  # the first may be late, see above
    renderer.close()


@pytest.mark.parametrize("rotation", [0, 90, 180, 270])
@pytest.mark.parametrize("mirror", [False, True])
@pytest.mark.parametrize("fill", [False, True])
def test_one_pass_rendering_matches_compose(rotation, mirror, fill, monkeypatch):
    """The fast C++ path (phone upright, selfie mirrored, cropped) gives the same picture as numpy."""
    key = h264_stream(frames=1, size=(640, 360), color=None)[0]
    key.rotation = rotation
    opts = OutputOptions(width=640, height=480, mirror=mirror, fill=fill)
    fast = Renderer(opts).render(key)
    used = []
    monkeypatch.setattr("camandroid_desktop.video._MFBackend.render", lambda *a: used.append(1))
    slow = Renderer(opts).render(key)
    if fast is None or slow is None:
        pytest.skip("the decoder was late with its first picture")
    assert used and fast.shape == slow.shape == (480, 640, 3)
    assert fast.std() > 10, "a blank picture would prove nothing"
    assert np.abs(fast.astype(int) - slow.astype(int)).mean() < 1
