"""Synthetic training triples for visible-guided thermal SR (PLAN_WIDE_COLORIZE.md, stage C).

From an aligned (thermal, visible) crop pair, all in torch so it runs on the GPU:

  * the visible frame's centre S×S is what the app hands the network (the visible crop inside the
    calibrated thermal footprint) and the thermal over that same area is the ground truth;
  * the thermal sensor, though, looks a little elsewhere: its pixel x sees the scene at W(x), a
    random similarity transform (shift up to `shift_lr` field px, ±scale, ±rotation) plus a smooth
    random field and, for a share of samples, a soft blob with its own extra shift (a nearer
    object: parallax differs with depth). The network must undo W;
  * that warped thermal goes through optics blur, 4× down and v6's °C sensor view (FPN stripes,
    2-D pattern, gain, pixel noise) and the app's 1–99 % display stretch — which the GT shares;
  * the visible frame gets the phone's problems: exposure and gamma, low light with the camera's
    gain, shot + read noise, defocus or motion blur, 8-bit steps, and the app's upscale of the
    footprint (the camera's 640×480 holds only ~270×200 px inside it at zoom 2.4); a share of
    samples get no usable visible frame at all.

Returned with the triple: the flow the network should find — for each field pixel p of the output
grid, where in the sensor frame (field px) its content is, minus p — and the mask of output pixels
whose content the sensor frame holds at all.
"""
import math

import torch
import torch.nn.functional as F

DEFAULTS = {
    'shift_lr': 20.0,            # max global shift, field px
    'small_shift_prob': 0.2,     # share of samples with a shift under 1 field px
    'scale': 0.03, 'rot_deg': 1.0,
    'field_prob': 0.5, 'field_lr': 2.0,        # smooth random field, amplitude in field px
    'blob_prob': 0.3, 'blob_lr': 6.0,          # a nearer object's extra shift
    'blur_sigma': [0.6, 2.4], 'aniso_prob': 0.3,
    'sensor_span_c': [0.5, 40.0], 'sensor_noise_c': [0.02, 0.20],
    'sensor_stripe_c': [0.0, 0.10], 'sensor_map_c': [0.0, 0.05], 'sensor_gain': [0.0, 0.004],
    'sensor_prob': 0.9,
    # the camera's Y plane comes out of the ISP already denoised: mild noise in normal light;
    # in low light the gain lifts the noise and the ISP smooths it (2026-12-07: the first run
    # used the thermal path's noise levels here and drowned the visible frame)
    'vis_gain': [0.4, 1.5], 'vis_gamma': [0.75, 1.35], 'dark_prob': 0.2, 'dark_gain': [0.08, 0.4],
    'vis_read_noise': [0.3, 2.5], 'vis_shot': [0.03, 0.4], 'isp_sigma': [0.6, 1.6],
    'defocus_prob': 0.4, 'defocus_sigma': [0.5, 2.5], 'motion_prob': 0.2, 'motion_len': [3, 9],
    'footprint_up_prob': 0.7, 'footprint_up': [1.0, 3.0],
    'no_vis_prob': 0.08,
}


def _rand(shape, gen, dev):
    return torch.rand(shape, generator=gen, device=dev)


def _randn(shape, gen, dev):
    return torch.randn(shape, generator=gen, device=dev)


def _uni(n, rng, gen, dev):
    return rng[0] + (rng[1] - rng[0]) * _rand((n,), gen, dev)


def _logu(n, rng, gen, dev):
    return torch.exp(_uni(n, [math.log(rng[0]), math.log(rng[1])], gen, dev))


def _gauss_kernels(sx, sy, th, k):
    """(b, k, k) anisotropic gaussians, normalised."""
    r = torch.arange(k, device=sx.device, dtype=torch.float32) - (k - 1) / 2
    yy, xx = torch.meshgrid(r, r, indexing='ij')
    c, s = torch.cos(th)[:, None, None], torch.sin(th)[:, None, None]
    u = c * xx + s * yy
    v = -s * xx + c * yy
    g = torch.exp(-0.5 * ((u / sx[:, None, None]) ** 2 + (v / sy[:, None, None]) ** 2))
    return g / g.sum((1, 2), keepdim=True)


def _conv_per_sample(x, kern):
    b, _, H, W = x.shape
    k = kern.shape[-1]
    y = F.conv2d(F.pad(x.reshape(1, b, H, W), [k // 2] * 4, mode='reflect'), kern[:, None], groups=b)
    return y.reshape(b, 1, H, W)


def _line_kernels(length, ang, k):
    """(b, k, k) motion-blur lines of the given length (px) and angle."""
    r = torch.arange(k, device=length.device, dtype=torch.float32) - (k - 1) / 2
    yy, xx = torch.meshgrid(r, r, indexing='ij')
    c, s = torch.cos(ang)[:, None, None], torch.sin(ang)[:, None, None]
    along = c * xx + s * yy
    across = -s * xx + c * yy
    g = torch.exp(-0.5 * (across / 0.5) ** 2) * (along.abs() <= length[:, None, None] / 2).float()
    return g / g.sum((1, 2), keepdim=True).clamp_min(1e-6)


def warp_params(b, opt, gen, dev):
    """The sensor's view W, as parameters: shift (b, 2) field px, scale, angle, the smooth
    field (b, 2, 4, 4) field px, and the blob (centre, radii, extra shift)."""
    o = {**DEFAULTS, **(opt or {})}
    ang = _uni(b, [0, 2 * math.pi], gen, dev)
    small = _rand((b,), gen, dev) < o['small_shift_prob']
    mag = torch.where(small, _uni(b, [0, 1], gen, dev), _uni(b, [0, o['shift_lr']], gen, dev))
    shift = torch.stack([mag * torch.cos(ang), mag * torch.sin(ang)], 1)
    scale = 1 + _uni(b, [-o['scale'], o['scale']], gen, dev)
    rot = _uni(b, [-1, 1], gen, dev) * math.radians(o['rot_deg'])
    fld = _randn((b, 2, 4, 4), gen, dev) * o['field_lr'] * (_rand((b,), gen, dev) < o['field_prob']).float()[:, None, None, None]
    blob_on = (_rand((b,), gen, dev) < o['blob_prob']).float()
    blob = {
        'c': _uni(2 * b, [0.2, 0.8], gen, dev).view(b, 2),
        'r': _uni(2 * b, [0.12, 0.35], gen, dev).view(b, 2),
        'd': torch.stack([torch.cos(ang), torch.sin(ang)], 1) * _uni(b, [-1, 1], gen, dev)[:, None]
             * o['blob_lr'] * blob_on[:, None],
    }
    return {'shift': shift, 'scale': scale, 'rot': rot, 'field': fld, 'blob': blob}


def _displacement(p, x, S):
    """W(x) − x in HR px for points x (b, h, w, 2) in HR px of the S×S output region."""
    b = x.shape[0]
    c = (S - 1) / 2
    cs, sn = torch.cos(p['rot']), torch.sin(p['rot'])
    rx, ry = x[..., 0] - c, x[..., 1] - c
    sc = p['scale'][:, None, None]
    ax = sc * (cs[:, None, None] * rx - sn[:, None, None] * ry) + c
    ay = sc * (sn[:, None, None] * rx + cs[:, None, None] * ry) + c
    d = torch.stack([ax - x[..., 0], ay - x[..., 1]], -1) + 4 * p['shift'][:, None, None, :]
    g = torch.stack([x[..., 0] / (S - 1) * 2 - 1, x[..., 1] / (S - 1) * 2 - 1], -1)
    fld = F.grid_sample(p['field'], g, mode='bicubic', padding_mode='border', align_corners=True)
    d = d + 4 * fld.permute(0, 2, 3, 1)
    bl = p['blob']
    u = (x[..., 0] / S - bl['c'][:, None, None, 0]) / bl['r'][:, None, None, 0]
    v = (x[..., 1] / S - bl['c'][:, None, None, 1]) / bl['r'][:, None, None, 1]
    m = torch.clamp((1 - torch.sqrt(u * u + v * v)) / 0.15, 0, 1)
    return d + 4 * m[..., None] * bl['d'][:, None, None, :]


def _pix_grid(h, w, step, offset, dev):
    ys = torch.arange(h, device=dev, dtype=torch.float32) * step + offset
    xs = torch.arange(w, device=dev, dtype=torch.float32) * step + offset
    yy, xx = torch.meshgrid(ys, xs, indexing='ij')
    return torch.stack([xx, yy], -1)


def make_batch(t_big, v_big, S, opt=None, gen=None, shift_override=None):
    """t_big, v_big (b, 1, B, B) in [0, 1], aligned, B > S (see `big_crop`); S % 4 == 0.
    A warp reaching past the crop samples reflected content — only on sensor pixels that look
    outside the output region, which no output pixel needs.

    Returns a dict:
      lr    (b, 1, S/4, S/4) the sensor's display field (stretched 0..1)
      vis   (b, 1, S, S)     the visible crop as the app would feed it
      gt    (b, 1, S, S)     the thermal on the visible grid, same stretch as lr
      flow  (b, 2, S/4, S/4) target: sensor position − p, field px (x, y)
      valid (b, 1, S/4, S/4) 1 where the sensor frame holds that content
      shift (b,)             |global shift| in field px (for per-shift evaluation)
    `shift_override` (b,) fixes the shift magnitude (evaluation); the direction stays random.
    """
    o = {**DEFAULTS, **(opt or {})}
    b, _, B, _ = t_big.shape
    dev = t_big.device
    off = (B - S) / 2
    p = warp_params(b, o, gen, dev)
    if shift_override is not None:
        n = p['shift'].norm(dim=1, keepdim=True).clamp_min(1e-6)
        p['shift'] = p['shift'] / n * shift_override[:, None]

    # -- what the sensor sees: sensor pixel x (HR px of the output region) shows the scene at W(x)
    x = _pix_grid(S, S, 1, 0.0, dev).expand(b, S, S, 2)
    w = x + _displacement(p, x, S) + off
    g = torch.stack([(w[..., 0] + 0.5) / B * 2 - 1, (w[..., 1] + 0.5) / B * 2 - 1], -1)
    seen = F.grid_sample(t_big, g, mode='bilinear', padding_mode='reflection', align_corners=False)
    gt = t_big[..., int(off):int(off) + S, int(off):int(off) + S]

    # -- target flow: for output field pixel p, the sensor pixel showing it is W⁻¹(p) (fixed point)
    h = S // 4
    pc = _pix_grid(h, h, 4, 1.5, dev).expand(b, h, h, 2)            # field-pixel centres, HR px
    xi = pc.clone()
    for _ in range(6):
        xi = pc - _displacement(p, xi, S)
    flow = ((xi - 1.5) / 4 - (pc - 1.5) / 4).permute(0, 3, 1, 2).contiguous()
    fi = (xi - 1.5) / 4
    valid = ((fi[..., 0] >= -0.5) & (fi[..., 0] <= h - 0.5) & (fi[..., 1] >= -0.5) & (fi[..., 1] <= h - 0.5))
    valid = valid.float()[:, None]

    # -- optics, sensor sampling, °C sensor view (v6), display stretch ----------------------
    sx = _uni(b, o['blur_sigma'], gen, dev)
    aniso = _rand((b,), gen, dev) < o['aniso_prob']
    sy = torch.where(aniso, sx * _uni(b, [0.5, 1.0], gen, dev), sx)
    k = 2 * int(math.ceil(3 * o['blur_sigma'][1])) + 1
    lr = _conv_per_sample(seen, _gauss_kernels(sx, sy, _uni(b, [0, math.pi], gen, dev), k))
    r = float(_rand((1,), gen, dev))
    if r < 0.6:
        lr = F.avg_pool2d(lr, 4)
    else:
        lr = F.interpolate(lr, size=(h, h), mode='bicubic' if r < 0.8 else 'bilinear',
                           align_corners=False, antialias=True)
    span = _logu(b, o['sensor_span_c'], gen, dev)
    hit = (_rand((b,), gen, dev) < o['sensor_prob']).float()
    to_disp = (hit / span)[:, None, None, None]
    sig = _logu(b, o['sensor_noise_c'], gen, dev)[:, None, None, None]
    st = o['sensor_stripe_c']
    fpn = (_uni(b, st, gen, dev)[:, None, None, None] * _randn((b, 1, 1, h), gen, dev)
           + _uni(b, st, gen, dev)[:, None, None, None] * _randn((b, 1, h, 1), gen, dev)
           + _uni(b, o['sensor_map_c'], gen, dev)[:, None, None, None] * _randn((b, 1, h, h), gen, dev))
    lr = lr + to_disp * (fpn + sig * _randn((b, 1, h, h), gen, dev))
    cols = (_rand((b, 1, 1, 1), gen, dev) < 0.5).float()
    gain = cols * _randn((b, 1, 1, h), gen, dev) + (1 - cols) * _randn((b, 1, h, 1), gen, dev)
    lr = lr * (1 + hit[:, None, None, None] * _uni(b, o['sensor_gain'], gen, dev)[:, None, None, None] * gain)
    qs = torch.quantile(lr.flatten(1), torch.tensor([0.01, 0.99], device=dev), dim=1)
    lo = qs[0].view(b, 1, 1, 1)
    inv = 1.0 / (qs[1].view(b, 1, 1, 1) - lo).clamp_min(1e-3)
    lr = ((lr - lo) * inv).clamp(0, 1)
    gt = ((gt - lo) * inv).clamp(0, 1)

    # -- the phone's visible frame ----------------------------------------------------------
    v = v_big[..., int(off):int(off) + S, int(off):int(off) + S]
    up = _rand((b,), gen, dev) < o['footprint_up_prob']
    f = torch.where(up, _uni(b, o['footprint_up'], gen, dev), torch.ones(b, device=dev))
    vs = []
    for i in range(b):                                   # per-sample size: a short loop
        n = max(8, int(round(S / float(f[i]))))
        vi = v[i:i + 1]
        if n < S:
            vi = F.interpolate(F.interpolate(vi, size=(n, n), mode='area'), size=(S, S),
                               mode='bilinear', align_corners=False)
        vs.append(vi)
    v = torch.cat(vs, 0)
    dark = _rand((b,), gen, dev) < o['dark_prob']
    gain_v = torch.where(dark, _uni(b, o['dark_gain'], gen, dev), _logu(b, o['vis_gain'], gen, dev))
    gam = _uni(b, o['vis_gamma'], gen, dev)
    v = (v.clamp_min(0) ** gam[:, None, None, None]) * gain_v[:, None, None, None]
    shot = _uni(b, o['vis_shot'], gen, dev)[:, None, None, None]
    read = _uni(b, o['vis_read_noise'], gen, dev)[:, None, None, None] / 255
    v = v + (torch.sqrt(v.clamp_min(0) / 256) * shot + read) * _randn(v.shape, gen, dev)
    iso = torch.where(dark, 1 / gain_v * _uni(b, [0.4, 1.0], gen, dev), torch.ones(b, device=dev))
    v = (v * iso[:, None, None, None]).clamp(0, 1)       # the camera's gain lifts noise and all
    if dark.any():                                       # … and the ISP's denoiser smooths it
        si = _uni(b, o['isp_sigma'], gen, dev)
        ki = 2 * int(math.ceil(3 * o['isp_sigma'][1])) + 1
        vd = _conv_per_sample(v, _gauss_kernels(si, si, torch.zeros(b, device=dev), ki))
        v = torch.where(dark[:, None, None, None], vd, v)
    dfc = _rand((b,), gen, dev) < o['defocus_prob']
    if dfc.any():
        s = _uni(b, o['defocus_sigma'], gen, dev)
        kd = 2 * int(math.ceil(3 * o['defocus_sigma'][1])) + 1
        vb = _conv_per_sample(v, _gauss_kernels(s, s, torch.zeros(b, device=dev), kd))
        v = torch.where(dfc[:, None, None, None], vb, v)
    mot = _rand((b,), gen, dev) < o['motion_prob']
    if mot.any():
        km = 2 * (o['motion_len'][1] // 2) + 1
        vb = _conv_per_sample(v, _line_kernels(_uni(b, o['motion_len'], gen, dev),
                                               _uni(b, [0, math.pi], gen, dev), km))
        v = torch.where(mot[:, None, None, None], vb, v)
    v = torch.round(v * 255) / 255
    nov = _rand((b,), gen, dev) < o['no_vis_prob']
    v = torch.where(nov[:, None, None, None], torch.zeros_like(v), v)

    return {'lr': lr.contiguous(), 'vis': v.contiguous(), 'gt': gt.contiguous(),
            'flow': flow, 'valid': valid, 'shift': p['shift'].norm(dim=1)}


def big_crop(S, margin=96):
    """Crop size the pair loader cuts: the output region plus context on every side (a pair
    image must be at least this tall; CIDIS's 448 px allows S = 256)."""
    return S + 2 * margin
