"""Burst merge in the RAW (Bayer) domain: align -> robust temporal merge.

Follows the structure of the published HDR+ method (Hasinoff et al. 2016), simplified:
dense optical-flow alignment on the green plane instead of tile search, and a
noise-model-driven robust weight instead of a frequency-domain merge.
"""
from __future__ import annotations

import cv2
import numpy as np

from .dngraw import RawFrame

_PLANES = {  # (row, col) offsets of R, G1, G2, B inside each 2x2 cell
    "RGGB": [(0, 0), (0, 1), (1, 0), (1, 1)],
    "BGGR": [(1, 1), (0, 1), (1, 0), (0, 0)],
    "GRBG": [(0, 1), (0, 0), (1, 1), (1, 0)],
    "GBRG": [(1, 0), (0, 0), (1, 1), (0, 1)],
}


def split_planes(bayer: np.ndarray, pattern: str) -> np.ndarray:
    offs = _PLANES[pattern]
    return np.stack([bayer[r::2, c::2] for r, c in offs])          # (4, H/2, W/2): R, G1, G2, B


def join_planes(planes: np.ndarray, pattern: str) -> np.ndarray:
    _, h, w = planes.shape
    out = np.empty((h * 2, w * 2), dtype=np.float32)
    for p, (r, c) in zip(planes, _PLANES[pattern]):
        out[r::2, c::2] = p
    return out


def _guide(planes: np.ndarray) -> np.ndarray:
    """8-bit gamma-encoded green guide image used for motion estimation."""
    g = 0.5 * (planes[1] + planes[2])
    g8 = np.clip(np.sqrt(np.clip(g, 0, 1)) * 255.0, 0, 255).astype(np.uint8)
    return cv2.GaussianBlur(g8, (0, 0), 1.0)


def sharpness(frame: RawFrame) -> float:
    """Variance of the Laplacian on the 8-bit guide image (comparable between frames)."""
    g = _guide(split_planes(frame.bayer, frame.pattern))
    return float(cv2.Laplacian(g, cv2.CV_32F).var())


def choose_reference(frames: list[RawFrame]) -> int:
    """Sharpest frame wins: handheld bursts always contain blurry frames."""
    return int(np.argmax([sharpness(f) for f in frames]))


def merge_burst(frames: list[RawFrame], ref_index: int | None = None, return_debug: bool = False):
    if ref_index is None:
        ref_index = choose_reference(frames)
    ref = frames[ref_index]
    pattern = ref.pattern
    rp = split_planes(ref.bayer, pattern)
    rg = _guide(rp)
    h, w = rg.shape
    gy, gx = np.mgrid[0:h, 0:w].astype(np.float32)
    dis = cv2.DISOpticalFlow_create(cv2.DISOPTICAL_FLOW_PRESET_MEDIUM)

    # noise std of the reference at each pixel (Poisson-Gaussian model from the DNG NoiseProfile)
    ref_g = 0.5 * (rp[1] + rp[2])
    sigma = np.sqrt(np.maximum(ref.noise_scale * ref_g + ref.noise_offset, 1e-8)).astype(np.float32)

    num = rp.copy()
    den = np.ones((h, w), dtype=np.float32)
    stats = []
    for i, f in enumerate(frames):
        if i == ref_index:
            continue
        fp = split_planes(f.bayer, f.pattern)
        fg = _guide(fp)
        flow = dis.calc(rg, fg, None)                                  # ref -> frame
        mx, my = gx + flow[..., 0], gy + flow[..., 1]
        warped = np.stack([cv2.remap(p, mx, my, cv2.INTER_CUBIC, borderMode=cv2.BORDER_REFLECT) for p in fp])
        wg = 0.5 * (warped[1] + warped[2])
        # robustness: compare after light smoothing so noise alone does not trigger rejection
        d = cv2.GaussianBlur(np.abs(wg - ref_g), (0, 0), 1.5)
        t = d / (sigma * 1.2 + 1e-6)
        wgt = np.clip((3.0 - t) / 2.0, 0.0, 1.0)                       # 1 when it agrees with the reference, 0 when it moved
        wgt = cv2.GaussianBlur(wgt, (0, 0), 2.0)
        num += warped * wgt
        den += wgt
        stats.append((i, float(np.mean(np.hypot(flow[..., 0], flow[..., 1]))), float(wgt.mean())))
    merged = join_planes(num / den, pattern)
    out = RawFrame(merged, ref.pattern, ref.neutral, ref.fm1, ref.fm2, ref.crop, ref.iso, ref.exposure,
                   ref.noise_scale / max(den.mean(), 1.0), ref.noise_offset / max(den.mean(), 1.0))
    if return_debug:
        return out, {"ref": ref_index, "stats": stats, "weight_sum": den}
    return out
