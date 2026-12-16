"""Asks Windows to treat the app like a live video app while the webcam is running.

CamAndroid normally sits behind Zoom or Teams. Windows then runs it on slow cores at low speed
(EcoQoS), where showing 1080p video takes longer than the time between two frames. Wi-Fi adapters
also pause the traffic now and then to look for other networks or to save power.
Everything is undone when the webcam stops (or the process ends).
"""

from __future__ import annotations

import contextlib
import ctypes
import logging
import sys
from collections.abc import Iterator

log = logging.getLogger(__name__)

_PROCESS_POWER_THROTTLING = 4
_EXECUTION_SPEED, _IGNORE_TIMER_RESOLUTION = 0x1, 0x4
_ABOVE_NORMAL = 0x8000
_WLAN_BACKGROUND_SCAN, _WLAN_MEDIA_STREAMING = 2, 3


class _Throttling(ctypes.Structure):
    _fields_ = [("version", ctypes.c_uint32), ("control", ctypes.c_uint32), ("state", ctypes.c_uint32)]


class _WlanInterface(ctypes.Structure):
    _fields_ = [("guid", ctypes.c_ubyte * 16), ("description", ctypes.c_wchar * 256), ("state", ctypes.c_uint32)]


@contextlib.contextmanager
def live_video(wifi: bool = True) -> Iterator[None]:
    """Full speed for this process and, with `wifi`, streaming mode for the Wi-Fi adapter."""
    if sys.platform != "win32":
        yield
        return
    priority = _full_speed()
    handle = _wlan_streaming() if wifi else None
    try:
        yield
    finally:
        if handle:
            ctypes.WinDLL("wlanapi").WlanCloseHandle(handle, None)  # ends streaming mode
        _normal_speed(priority)


def _kernel32():
    k = ctypes.WinDLL("kernel32")
    k.GetCurrentProcess.restype = ctypes.c_void_p
    k.GetPriorityClass.argtypes = [ctypes.c_void_p]
    k.SetPriorityClass.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
    k.SetProcessInformation.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p, ctypes.c_uint32]
    return k


def _throttling(k, control: int) -> bool:
    """Throttling off for the bits in `control`; Windows decides about the others."""
    s = _Throttling(1, control, 0)
    return bool(k.SetProcessInformation(k.GetCurrentProcess(), _PROCESS_POWER_THROTTLING, ctypes.byref(s),
                                        ctypes.sizeof(s)))


def _full_speed() -> int:
    k = _kernel32()
    # Windows 10 doesn't know about timer resolution and refuses the call; then ask for speed only.
    if not (_throttling(k, _EXECUTION_SPEED | _IGNORE_TIMER_RESOLUTION) or _throttling(k, _EXECUTION_SPEED)):
        log.info("Windows did not turn off background throttling")
    before = k.GetPriorityClass(k.GetCurrentProcess())
    k.SetPriorityClass(k.GetCurrentProcess(), _ABOVE_NORMAL)
    return before


def _normal_speed(priority: int) -> None:
    k = _kernel32()
    _throttling(k, 0)
    if priority:
        k.SetPriorityClass(k.GetCurrentProcess(), priority)


def _wlan_streaming() -> ctypes.c_void_p | None:
    """Returns the handle that keeps streaming mode on, or None (no Wi-Fi)."""
    try:
        w = ctypes.WinDLL("wlanapi")
    except OSError:
        return None
    w.WlanCloseHandle.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    w.WlanEnumInterfaces.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
    w.WlanSetInterface.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int, ctypes.c_uint32,
                                   ctypes.c_void_p, ctypes.c_void_p]
    w.WlanFreeMemory.argtypes = [ctypes.c_void_p]
    handle, version, found = ctypes.c_void_p(), ctypes.c_uint32(), ctypes.c_void_p()
    if w.WlanOpenHandle(2, None, ctypes.byref(version), ctypes.byref(handle)):
        return None
    if w.WlanEnumInterfaces(handle, None, ctypes.byref(found)):
        w.WlanCloseHandle(handle, None)
        return None
    try:
        count = ctypes.c_uint32.from_address(found.value).value
        for nic in (_WlanInterface * count).from_address(found.value + 8):
            results = []
            for opcode, on in ((_WLAN_MEDIA_STREAMING, 1), (_WLAN_BACKGROUND_SCAN, 0)):
                value = ctypes.c_int(on)
                results.append(w.WlanSetInterface(handle, nic.guid, opcode, 4, ctypes.byref(value), None))
            log.info("Wi-Fi streaming mode on %s: %s", nic.description,
                     "on" if not any(results) else f"partly or not available {results}")
    finally:
        w.WlanFreeMemory(found)
    return handle
