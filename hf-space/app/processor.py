from __future__ import annotations

import io

import cv2
import numpy as np
from PIL import Image

from . import dngraw

NLMEANS_MAX_PIXELS = 16_000_000


# "vivo" look: colour matrix + luminance curve fitted to the phone's own JPEG of the same DNG
# (vivo Y400, one daylight scene). Matrix is blended halfway to identity to avoid overfitting.
_VIVO_M = np.array([[1.1556, 0.0857, -0.0679], [-0.1975, 0.8575, 0.0421], [0.0419, 0.0568, 1.0258]], dtype=np.float32)
_VIVO_CX = np.array([0.0, 0.02, 0.0224, 0.026, 0.0304, 0.0356, 0.0415, 0.0487, 0.0572, 0.0675, 0.0786, 0.0921,
                     0.1092, 0.1286, 0.1456, 0.1688, 0.2035, 0.238, 0.2804, 0.3321, 0.3981, 0.4692, 0.532,
                     0.609, 1.0, 3.0], dtype=np.float32)
_VIVO_CY = np.array([0.0, 0.0084, 0.009, 0.0111, 0.0144, 0.0189, 0.0248, 0.032, 0.0411, 0.0537, 0.069, 0.0884,
                     0.1099, 0.1285, 0.1473, 0.1838, 0.2636, 0.302, 0.3296, 0.3772, 0.4434, 0.4958, 0.5365,
                     0.5943, 0.93, 1.0], dtype=np.float32)
_LUMA = np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
SHADOW_LIFT = 0.3


def _srgb_encode(x: np.ndarray) -> np.ndarray:
    x = np.clip(x, 0.0, 1.0)
    return np.where(x <= 0.0031308, 12.92 * x, 1.055 * np.power(x, 1 / 2.4) - 0.055)


def _tone_vivo(lin: np.ndarray) -> np.ndarray:
    """Apply the fitted vivo-style colour and tone. Dim scenes get a capped exposure lift first."""
    lum = lin[::8, ::8] @ _LUMA
    med = float(np.median(lum))
    gain = float(np.clip(0.12 / max(med, 1e-4), 1.0, 2.5))
    out = np.empty(lin.shape, dtype=np.uint8)
    rng = np.random.default_rng(0)
    # Local shadow lift: brighten regions that are dark on a large scale (the phone does the same),
    # without touching fine detail, so texture stays as captured.
    hh, ww = lin.shape[:2]
    base = cv2.resize(lin[::8, ::8] @ _LUMA * gain, (ww, hh), interpolation=cv2.INTER_LINEAR)
    base = cv2.GaussianBlur(base, (0, 0), sigmaX=max(hh, ww) / 40.0)
    lift = 1.0 + SHADOW_LIFT * np.power(1.0 - np.clip(base / 0.20, 0.0, 1.0), 1.5)
    del base
    step = 256
    for y in range(0, lin.shape[0], step):
        x = lin[y:y + step] * gain * lift[y:y + step, :, None]
        x = np.clip(x @ _VIVO_M, 0.0, None)
        yl = x @ _LUMA
        y2 = np.interp(yl, _VIVO_CX, _VIVO_CY)
        x = np.clip(x * (y2 / np.maximum(yl, 1e-6))[..., None], 0.0, 1.0)
        x = _srgb_encode(x) * 255.0 + rng.random(x.shape, dtype=np.float32)   # dither against banding
        out[y:y + step] = np.clip(x, 0, 255).astype(np.uint8)
    return out


def _tone_to_srgb8(lin: np.ndarray) -> np.ndarray:
    """Linear sRGB -> display 8-bit: auto exposure, soft highlight roll-off, S-curve, vibrance."""
    lum = lin[::8, ::8] @ np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
    med = float(np.median(lum))
    gain = float(np.clip(0.20 / max(med, 1e-4), 0.8, 3.0))
    out = np.empty(lin.shape, dtype=np.uint8)
    white = 2.2
    step = 256
    for y in range(0, lin.shape[0], step):
        x = lin[y:y + step] * gain
        x = x * (1.0 + x / (white * white)) / (1.0 + x)      # extended Reinhard roll-off
        x = np.clip(x, 0.0, 1.0)
        x = np.where(x <= 0.0031308, 12.92 * x, 1.055 * np.power(x, 1 / 2.4) - 0.055)
        s = x * x * (3 - 2 * x)                               # gentle S-curve
        x = 0.7 * x + 0.3 * s
        g = x.mean(axis=2, keepdims=True)
        x = np.clip(g + (x - g) * 1.28, 0, 1)                 # saturation
        x = x * 255.0 + np.random.default_rng(y).random(x.shape, dtype=np.float32)  # dither: avoids banding
        out[y:y + step] = np.clip(x, 0, 255).astype(np.uint8)
    return out


def enhance_rgb8(rgb: np.ndarray, iso: float = 100.0, quality: int = 95) -> bytes:
    bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
    del rgb
    h, w = bgr.shape[:2]
    strength = float(np.clip(1.0 + iso / 250.0, 1.2, 5.0))
    # Denoise luma and chroma separately. Colour-NLMeans posterises smooth areas such as sky.
    ycc = cv2.cvtColor(bgr, cv2.COLOR_BGR2YCrCb)
    del bgr
    y, cr, cb = cv2.split(ycc)
    del ycc
    if h * w <= NLMEANS_MAX_PIXELS:
        y = cv2.fastNlMeansDenoising(y, None, h=strength, templateWindowSize=7, searchWindowSize=21)
    else:
        y = cv2.bilateralFilter(y, d=5, sigmaColor=8 + strength * 4, sigmaSpace=5)
    def smooth_chroma(c):
        small = cv2.resize(c, (w // 2, h // 2), interpolation=cv2.INTER_AREA)
        small = cv2.bilateralFilter(small, d=9, sigmaColor=10 + strength * 3, sigmaSpace=7)
        small = cv2.GaussianBlur(small, (0, 0), sigmaX=2.0)
        return cv2.resize(small, (w, h), interpolation=cv2.INTER_LINEAR)
    cr = smooth_chroma(cr)
    cb = smooth_chroma(cb)
    bgr = cv2.cvtColor(cv2.merge((y, cr, cb)), cv2.COLOR_YCrCb2BGR)
    del y, cr, cb

    # Local contrast: gentle large-radius unsharp on luminance only. Unlike CLAHE it never
    # blotches flat areas such as sky.
    lab = cv2.cvtColor(bgr, cv2.COLOR_BGR2LAB)
    del bgr
    l, a, b = cv2.split(lab)
    del lab
    lf = l.astype(np.float32)
    base = cv2.GaussianBlur(lf, (0, 0), sigmaX=max(h, w) / 90.0)
    l = np.clip(lf + 0.30 * (lf - base), 0, 255).astype(np.uint8)
    del lf, base
    bgr = cv2.cvtColor(cv2.merge((l, a, b)), cv2.COLOR_LAB2BGR)
    del l, a, b
    blur = cv2.GaussianBlur(bgr, (0, 0), sigmaX=1.2)
    bgr = cv2.addWeighted(bgr, 1.6, blur, -0.6, 0)
    del blur
    out = io.BytesIO()
    Image.fromarray(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)).save(out, format="JPEG", quality=quality, subsampling=0)
    return out.getvalue()


def _develop_with_rawpy(path: str) -> tuple[np.ndarray, float]:
    import rawpy  # fallback for compressed / unusual DNGs

    with rawpy.imread(path) as raw:
        rgb16 = raw.postprocess(output_bps=16, use_camera_wb=True, no_auto_bright=True,
                                gamma=(1, 1), output_color=rawpy.ColorSpace.sRGB)
    return rgb16.astype(np.float32) / 65535.0, 100.0


def enhance_dng_path(path: str, half_size: bool = False, quality: int = 95, look: str = "vivo") -> bytes:
    """Develop and enhance a single DNG. Returns JPEG bytes."""
    try:
        frame = dngraw.read_dng(path)
        lin = dngraw.demosaic_to_srgb_linear(frame)
        iso = frame.iso
    except Exception:
        lin, iso = _develop_with_rawpy(path)
    if half_size:
        lin = cv2.resize(lin, (lin.shape[1] // 2, lin.shape[0] // 2), interpolation=cv2.INTER_AREA)
    rgb8 = _tone_vivo(lin) if look == "vivo" else _tone_to_srgb8(lin)
    del lin
    return enhance_rgb8(rgb8, iso=iso, quality=quality)
