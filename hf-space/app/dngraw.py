"""Minimal DNG reader and developer for uncompressed Bayer DNGs (phone Camera2 / vendor Pro mode).

No libraw needed. Handles: black/white level, DNG GainMap lens shading (OpcodeList2),
as-shot white balance, ForwardMatrix colour, edge-aware demosaic.
"""
from __future__ import annotations

import struct
from dataclasses import dataclass

import cv2
import numpy as np
import tifffile

# XYZ (D50) -> linear sRGB (Bradford adapted)
_XYZ50_TO_SRGB = np.array(
    [[3.1338561, -1.6168667, -0.4906146],
     [-0.9787684, 1.9161415, 0.0334540],
     [0.0719453, -0.2289914, 1.4052427]], dtype=np.float32)

_CFA_CODES = {  # CFAPattern bytes (0=R,1=G,2=B) -> pattern name
    (0, 1, 1, 2): "RGGB", (2, 1, 1, 0): "BGGR", (1, 0, 2, 1): "GRBG", (1, 2, 0, 1): "GBRG",
}


@dataclass
class RawFrame:
    bayer: np.ndarray          # float32 HxW, black-subtracted, gain-mapped, 0..1
    pattern: str
    neutral: np.ndarray        # AsShotNeutral (3,)
    fm1: np.ndarray
    fm2: np.ndarray
    crop: tuple                # (y0, x0, h, w)
    iso: float
    exposure: float
    noise_scale: float
    noise_offset: float


def _rat(v, n=None):
    a = np.array(v, dtype=np.float64).reshape(-1, 2)
    out = a[:, 0] / np.where(a[:, 1] == 0, 1, a[:, 1])
    return out


def _apply_gain_maps(bayer: np.ndarray, blob: bytes) -> None:
    """Apply DNG GainMap opcodes (id 9) in place. Other opcodes are ignored."""
    try:
        count = struct.unpack(">I", blob[:4])[0]
        pos = 4
        for _ in range(count):
            op_id, _ver, _flags, size = struct.unpack(">IIII", blob[pos:pos + 16])
            pos += 16
            params = blob[pos:pos + size]
            pos += size
            if op_id != 9:
                continue
            top, left, bottom, right, plane, planes, rp, cp, mv, mh = struct.unpack(">10I", params[:40])
            sv, sh, ov, oh = struct.unpack(">4d", params[40:72])
            mplanes = struct.unpack(">I", params[72:76])[0]
            gains = np.frombuffer(params[76:76 + 4 * mv * mh * mplanes], dtype=">f4").astype(np.float32)
            gains = gains.reshape(mv, mh, mplanes)[:, :, 0]
            rows = np.arange(top, bottom, rp)
            cols = np.arange(left, right, cp)
            # map coordinates: normalised position over the full area
            h_total = bottom - top
            w_total = right - left
            fy = ((rows - top) / max(h_total - 1, 1) - ov) / max(sv, 1e-9)
            fx = ((cols - left) / max(w_total - 1, 1) - oh) / max(sh, 1e-9)
            fy = np.clip(fy, 0, mv - 1).astype(np.float32)
            fx = np.clip(fx, 0, mh - 1).astype(np.float32)
            gy, gx = np.meshgrid(fy, fx, indexing="ij")
            up = cv2.remap(gains, gx, gy, interpolation=cv2.INTER_LINEAR)
            bayer[top:bottom:rp, left:right:cp] *= up
    except Exception:
        # A malformed map must never break development.
        return


def read_dng(path: str) -> RawFrame:
    with tifffile.TiffFile(path) as t:
        page = t.pages[0]
        tags = {tg.name: tg.value for tg in page.tags.values()}
        if page.compression != 1:
            raise ValueError("compressed DNG not supported by the built-in reader")
        raw = page.asarray().astype(np.float32)
    cfa = tuple(int(b) for b in tags["CFAPattern"])
    pattern = _CFA_CODES.get(cfa)
    if pattern is None:
        raise ValueError("unsupported CFA layout")
    white = float(np.array(tags.get("WhiteLevel", 65535)).reshape(-1)[0])
    bl = tags.get("BlackLevel", (0, 1))
    bl = np.array(bl, dtype=np.float64)
    if bl.size >= 2 and bl.size % 2 == 0 and tags.get("BlackLevelRepeatDim") is not None:
        bl = _rat(bl)
    black = float(np.mean(bl))
    # per-channel black on the 2x2 repeat (usually identical)
    raw -= black
    np.maximum(raw, 0, out=raw)
    raw /= max(white - black, 1.0)
    if tags.get("OpcodeList2"):
        _apply_gain_maps(raw, bytes(tags["OpcodeList2"]))
    np.clip(raw, 0, None, out=raw)

    neutral = _rat(tags["AsShotNeutral"])
    fm1 = _rat(tags["ForwardMatrix1"]).reshape(3, 3)
    fm2 = _rat(tags["ForwardMatrix2"]).reshape(3, 3) if "ForwardMatrix2" in tags else fm1
    cs = tags.get("DefaultCropSize", (raw.shape[1], raw.shape[0]))
    co = tags.get("DefaultCropOrigin", (0, 0))
    crop = (int(co[1]), int(co[0]), int(cs[1]), int(cs[0]))
    iso = float(np.array(tags.get("ISOSpeedRatings", 100)).reshape(-1)[0])
    et = _rat(tags["ExposureTime"])[0] if "ExposureTime" in tags else 0.0
    ns = tags.get("NoiseProfile", (0.0, 0.0))
    return RawFrame(raw, pattern, neutral, fm1, fm2, crop, iso, float(et), float(ns[0]), float(ns[1]))


_DEMOSAIC = {  # OpenCV's Bayer naming is shifted by one pixel relative to the usual convention
    "RGGB": cv2.COLOR_BayerBG2BGR_EA, "BGGR": cv2.COLOR_BayerRG2BGR_EA,
    "GRBG": cv2.COLOR_BayerGB2BGR_EA, "GBRG": cv2.COLOR_BayerGR2BGR_EA,
}


def demosaic_to_srgb_linear(frame: RawFrame, bayer: np.ndarray | None = None) -> np.ndarray:
    """Bayer (float 0..1) -> linear sRGB float32 (H,W,3), white balanced, cropped."""
    b = frame.bayer if bayer is None else bayer
    # per-site white balance on the mosaic (R, G, B gains)
    gains = 1.0 / np.maximum(frame.neutral, 1e-4)
    gains = gains / gains[1]
    site = {"RGGB": [[0, 1], [1, 2]], "BGGR": [[2, 1], [1, 0]],
            "GRBG": [[1, 0], [2, 1]], "GBRG": [[1, 2], [0, 1]]}[frame.pattern]
    wb = b.copy()
    for dy in range(2):
        for dx in range(2):
            wb[dy::2, dx::2] *= gains[site[dy][dx]]
    np.clip(wb, 0, 1, out=wb)
    mosaic16 = (wb * 65535.0 + 0.5).astype(np.uint16)
    del wb
    bgr = cv2.cvtColor(mosaic16, _DEMOSAIC[frame.pattern])
    rgb = bgr[:, :, ::-1].astype(np.float32) / 65535.0
    del bgr

    # interpolate between the two forward matrices by colour temperature proxy
    ratio = float(gains[0] / max(gains[2], 1e-4))
    t = float(np.clip((ratio - 0.45) / (1.10 - 0.45), 0.0, 1.0))
    fm = t * frame.fm1 + (1 - t) * frame.fm2
    m = (_XYZ50_TO_SRGB @ fm).astype(np.float32)
    # normalise so neutral stays neutral
    m = m / m.sum(axis=1, keepdims=True)
    out = rgb.reshape(-1, 3) @ m.T
    out = out.reshape(rgb.shape)
    np.clip(out, 0, None, out=out)
    y0, x0, h, w = frame.crop
    return out[y0:y0 + h, x0:x0 + w]
