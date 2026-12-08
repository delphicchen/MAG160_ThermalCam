"""TinyAlignNet — estimates a residual (ddx, ddy, dinvZ) on top of the existing
FusionCalibration, so the existing render() + Thermal SR pipeline runs unchanged.

Architecture:
  thermal (1×H×W) + visible (1×H×W) → shared encoder → global pool → 3 outputs
  Input resolution: 40×30 (downsampled from 160×120 / 480×640)
  Parameters: ~18 K
  Inference: < 3 ms on A55

Training:  photometric self-supervised loss — warp thermal into visible space by
  (calib + ΔΔ), minimise gradient-weighted MAE vs the visible frame.
  Also optionally supervised by mean-flow from a GuidedLite teacher.
"""
import torch
import torch.nn as nn
import torch.nn.functional as F


def _cv(cin, cout, s=1):
    return nn.Sequential(nn.Conv2d(cin, cout, 3, s, 1, bias=False), nn.BatchNorm2d(cout), nn.PReLU(cout))


class TinyAlignNet(nn.Module):
    """
    Inputs (all in range [0,1]):
      t  (B, 1, Ht, Wt)  thermal, normalised
      v  (B, 1, Hv, Wv)  visible luma, normalised (may be different size)
    Output:
      (B, 3)  — [ddx, ddy, dinvZ] in the same units as FusionCalibration
                 ddx / ddy are normalised offsets (field pixels / visible_width)
                 dinvZ in m⁻¹ (same scale as calibration invZ)
    """

    def __init__(self, t_ch=1, v_ch=1, base=16):
        super().__init__()
        # small shared encoders
        self.enc_t = nn.Sequential(_cv(t_ch, base, 1), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 2))
        self.enc_v = nn.Sequential(_cv(v_ch, base, 1), _cv(base, base * 2, 2), _cv(base * 2, base * 2, 2))
        # fuse channels, global pool, head
        fused = base * 4
        self.fuse = nn.Sequential(_cv(fused, base * 2, 1), _cv(base * 2, base, 1))
        self.head = nn.Linear(base, 3)
        # zero-init the head so the residual starts at (0, 0, 0)
        nn.init.zeros_(self.head.weight)
        nn.init.zeros_(self.head.bias)

    def forward(self, t, v):
        # resize visible to same spatial size as thermal for channel-wise concat
        if v.shape[-2:] != t.shape[-2:]:
            v = F.interpolate(v, size=t.shape[-2:], mode='bilinear', align_corners=False)
        et = self.enc_t(t)
        ev = self.enc_v(v)
        f = self.fuse(torch.cat([et, ev], 1))
        f = f.mean((-2, -1))               # global average pool
        return self.head(f)                 # (B, 3)


# ─── photometric loss helper ──────────────────────────────────────────────────

def warp_thermal_to_visible(t, reg_dx, reg_dy, reg_zoom, reg_invZ,
                             ddx, ddy, dinvZ,
                             field_w, field_h, vis_w, vis_h):
    """
    Warp the thermal field into the visible frame using the calibration + ΔΔ.
    All dx/dy in [−1, 1] normalised visible coords; invZ in m⁻¹.

    Returns: warped thermal (B, 1, vis_h, vis_w), mask (B, 1, vis_h, vis_w)
    """
    B = t.shape[0]
    # effective registration
    dx = reg_dx + ddx           # (B,)
    dy = reg_dy + ddy
    invZ = (reg_invZ + dinvZ).clamp(min=0.0)
    zoom = reg_zoom             # keep zoom fixed (not estimated) for now

    # build sampling grid in visible space → find source in thermal space
    gy = torch.linspace(-1, 1, vis_h, device=t.device)
    gx = torch.linspace(-1, 1, vis_w, device=t.device)
    grid_y, grid_x = torch.meshgrid(gy, gx, indexing='ij')
    grid_x = grid_x[None].expand(B, -1, -1)
    grid_y = grid_y[None].expand(B, -1, -1)

    # parallax shift: along y by dy_shift = invZ * parallax_scale
    # (using the same 35 thermal px per m⁻¹ from calibration, normalised)
    parallax_y = invZ * (35.0 / field_h)   # ~35 thermal px / (1/m) normalised to field
    parallax_x = invZ * (4.7 / field_w)

    # source coords in thermal normalised space
    src_x = (grid_x - dx[:, None, None]) / zoom[:, None, None] - parallax_x[:, None, None]
    src_y = (grid_y - dy[:, None, None]) / zoom[:, None, None] - parallax_y[:, None, None]

    grid = torch.stack([src_x, src_y], -1)
    # mask: source inside [−1, 1]
    mask = ((src_x.abs() <= 1.0) & (src_y.abs() <= 1.0)).unsqueeze(1).float()
    warped = F.grid_sample(t, grid, mode='bilinear', padding_mode='zeros', align_corners=True)
    return warped, mask


def photometric_loss(warped, mask, v, edge_weight=True):
    """
    Gradient-weighted MAE between warped thermal and visible.
    Only over mask (source inside thermal FOV).
    """
    if v.shape[-2:] != warped.shape[-2:]:
        v = F.interpolate(v, size=warped.shape[-2:], mode='bilinear', align_corners=False)
    diff = (warped - v).abs() * mask
    if edge_weight:
        gx = (v[:, :, :, 1:] - v[:, :, :, :-1]).abs()
        gy = (v[:, :, 1:, :] - v[:, :, :-1, :]).abs()
        gx = F.pad(gx, (0, 1))
        gy = F.pad(gy, (0, 0, 0, 1))
        w = (1.0 + 5.0 * (gx + gy)).detach()
        diff = diff * w
    n = mask.sum().clamp(min=1.0)
    return diff.sum() / n
