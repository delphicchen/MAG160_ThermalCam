"""Synthetic training triples for visible-guided thermal SR (PLAN_WIDE_COLORIZE.md, stage C).

From an aligned (thermal, visible) pair of whole frames, all in torch so it runs on the GPU:

  * the visible frame is what the app hands the network (the visible crop inside the calibrated
    thermal footprint) and the thermal on the same grid is the ground truth;
  * the thermal sensor sits a few cm from the phone's camera, so it sees each scene point
    displaced by a parallax that grows with 1/distance — along one direction, by the layer the
    point is on. The scene gets 0–3 layers in front of the background (iso-contours of the
    smoothed thermal or visible frame, so depth edges are object edges), slanted planes, and on
    top a zoom error (±10 %), a roll, a free shift and a smooth residual. The calibration is set
    for one distance (mostly the nearest layer's: the AF), give or take. The network must
    undo all of it; what a near object hides in the visible view is filled smoothly for the
    sensor's view;
  * the sensor's frame goes through optics blur, 4× down and v6's °C sensor view (FPN stripes,
    2-D pattern, gain, pixel noise) and the app's 1–99 % display stretch — which the GT shares;
  * the visible frame gets the phone's problems: exposure and gamma, low light with the camera's
    gain and ISP smoothing, shot + read noise, defocus or motion blur, 8-bit steps, and the
    app's upscale of the footprint (the camera's 640×480 holds only ~270×200 px inside it at
    zoom 2.4); a share of samples get no usable visible frame at all.

Returned with the triple: the flow the network should find — for each field pixel p of the
output grid, where in the sensor frame (field px) its content is, minus p — and the mask of
output pixels whose position falls inside the sensor frame.
"""
import math

import torch
import torch.nn.functional as F

DEFAULTS = {
    # geometry, field px (see geom_params). Parallax ≈ 30 px × (1/Z m) on the user's MAG160 +
    # phone (calibration 2026-10-12: dy slope 0.094 × zoom 2.38 × 120-160 px)
    'layer_probs': [0.25, 0.35, 0.25, 0.15],   # 0–3 layers in front of the background
    'span': [(0.5, 0.0, 15.0), (0.35, 15.0, 40.0), (0.15, 40.0, 60.0)],   # far↔near spread
    'far_disp': [0.0, 8.0],                    # the background's own disparity
    'ramp_prob_bg': 0.4, 'ramp_prob': 0.15, 'ramp_max': 0.25,   # slanted planes, px per px
    'ref_near_prob': 0.6,                      # calibration distance = the nearest layer's
    'af_sigma': 3.0, 'af_big_prob': 0.15, 'af_big': 20.0,       # … give or take
    'epi_deg': 20.0,                           # parallax direction within ±20° of ±y
    'zoom_err': [0.0, 0.10], 'rot_deg': 2.0,
    'shift_big_prob': 0.3, 'shift_small': [0.0, 4.0], 'shift_big': [4.0, 20.0],
    'field_prob': 0.5, 'field_lr': 2.0,        # smooth residual (lens distortion etc.)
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


def _layers(t, v, o, gen):
    """Depth layers in visible coordinates: (b, K, H, W) masks, nearest last, K ≤ 3 per sample
    (unused slots are zero). Each is an iso-contour of the smoothed thermal or visible frame —
    so depth edges follow object edges, as they do in a real scene — optionally inside a soft
    random ellipse (not every warm thing is at the same depth)."""
    b, _, H, W = t.shape
    dev = t.device
    K = len(o['layer_probs']) - 1
    pr = torch.tensor(o['layer_probs'], device=dev, dtype=torch.float32)
    n = torch.multinomial(pr.expand(b, -1), 1, generator=gen).view(b)
    small_t, small_v = F.avg_pool2d(t, 4), F.avg_pool2d(v, 4)
    h, w = small_t.shape[-2:]
    yy, xx = torch.meshgrid(torch.linspace(0, 1, H, device=dev), torch.linspace(0, 1, W, device=dev),
                            indexing='ij')
    masks = []
    for k in range(K):
        src = torch.where((_rand((b,), gen, dev) < 0.6)[:, None, None, None], small_t, small_v)
        sg = _uni(b, [1.0, 3.5], gen, dev)                 # field px: whole objects, not texture
        sm = _conv_per_sample(src, _gauss_kernels(sg, sg, torch.zeros(b, device=dev), 23))
        flip = (_rand((b,), gen, dev) < 0.4)[:, None, None, None]      # a cold thing in front
        sm = torch.where(flip, 1 - sm, sm)
        q = _uni(b, [0.35, 0.9], gen, dev)
        tau = torch.stack([torch.quantile(sm[i].flatten(), q[i]) for i in range(b)])
        sm = F.interpolate(sm, size=(H, W), mode='bilinear', align_corners=False)
        m = torch.sigmoid((sm - tau[:, None, None, None]) / 0.01)
        win = _rand((b,), gen, dev) < 0.7
        c = _uni(2 * b, [0.15, 0.85], gen, dev).view(b, 2)
        r = _uni(2 * b, [0.15, 0.6], gen, dev).view(b, 2)
        u = (xx[None] - c[:, None, None, 0]) / r[:, None, None, 0]
        vv = (yy[None] - c[:, None, None, 1]) / r[:, None, None, 1]
        e = torch.clamp((1 - torch.sqrt(u * u + vv * vv)) / 0.08, 0, 1)[:, None]
        m = torch.where(win[:, None, None, None], m * e, m)
        masks.append(m * (n > k).float()[:, None, None, None])
    return torch.cat(masks, 1), n


def geom_params(b, n_layers, o, gen, dev):
    """Where the sensor sees things, in field px. For a scene point at visible position p on
    layer k (field coordinates, frame centre c):
        D_k(p) = e · (d_k + g_k · (p − c) − d_ref) + (s·R − I)(p − c) + t + field(p)
    e: the parallax direction (unit, near the network's y axis — the app turns the frames so);
    d_k: layer k's disparity (field px, larger = nearer), g_k: a slanted plane's gradient;
    d_ref: the disparity the calibration was set for (the AF distance, give or take);
    s, R: the zoom error and roll; t: a free shift; field: a smooth 4×4 residual."""
    K = 4
    phi = math.radians(o['epi_deg']) * _uni(b, [-1, 1], gen, dev)
    sgn = torch.where(_rand((b,), gen, dev) < 0.5, -1.0, 1.0)
    e = torch.stack([torch.sin(phi), torch.cos(phi)], 1) * sgn[:, None]
    # spread between the farthest and nearest layer, split into rising steps
    ch = torch.tensor([c[0] for c in o['span']], device=dev, dtype=torch.float32)
    pick = torch.multinomial(ch.expand(b, -1), 1, generator=gen).view(b)
    lo = torch.tensor([c[1] for c in o['span']], device=dev, dtype=torch.float32)[pick]
    hi = torch.tensor([c[2] for c in o['span']], device=dev, dtype=torch.float32)[pick]
    span = lo + (hi - lo) * _rand((b,), gen, dev)
    cuts = torch.sort(_rand((b, K - 1), gen, dev), 1).values
    steps = torch.cat([cuts[:, :1], cuts[:, 1:] - cuts[:, :-1]], 1)            # (b, K-1)
    live = (torch.arange(K - 1, device=dev)[None] < n_layers[:, None]).float()
    steps = steps * live
    steps = steps / steps.sum(1, keepdim=True).clamp_min(1e-6) * span[:, None]
    d0 = _uni(b, o['far_disp'], gen, dev)
    d = torch.cat([d0[:, None], d0[:, None] + torch.cumsum(steps, 1)], 1)      # (b, K)
    gm = _uni(b * K, [0, o['ramp_max']], gen, dev).view(b, K)
    gang = _uni(b * K, [0, 2 * math.pi], gen, dev).view(b, K)
    gon = (_rand((b, K), gen, dev) < torch.tensor([o['ramp_prob_bg']] + [o['ramp_prob']] * (K - 1),
                                                     device=dev)).float()
    g = torch.stack([torch.cos(gang), torch.sin(gang)], -1) * (gm * gon)[..., None]   # (b, K, 2)
    # the layer the AF / calibration was set for: mostly the nearest one
    near = torch.rand((b,), generator=gen, device=dev) < o['ref_near_prob']
    rnd = (torch.rand((b,), generator=gen, device=dev) * (n_layers + 1).float()).long().clamp(max=K - 1)
    ref = torch.where(near, n_layers, rnd)
    big = _rand((b,), gen, dev) < o['af_big_prob']
    err = torch.where(big, _uni(b, [-o['af_big'], o['af_big']], gen, dev),
                      _randn((b,), gen, dev) * o['af_sigma'])
    d_ref = d.gather(1, ref[:, None]).view(b) + err
    sa = _uni(b, o['zoom_err'], gen, dev) * torch.where(_rand((b,), gen, dev) < 0.5, -1.0, 1.0)
    rot = _uni(b, [-1, 1], gen, dev) * math.radians(o['rot_deg'])
    bigt = _rand((b,), gen, dev) < o['shift_big_prob']
    tm = torch.where(bigt, _uni(b, o['shift_big'], gen, dev), _uni(b, o['shift_small'], gen, dev))
    ta = _uni(b, [0, 2 * math.pi], gen, dev)
    t = torch.stack([torch.cos(ta), torch.sin(ta)], 1) * tm[:, None]
    fld = _randn((b, 2, 4, 4), gen, dev) * o['field_lr'] * (_rand((b,), gen, dev) < o['field_prob']).float()[:, None, None, None]
    return {'e': e, 'd': d, 'g': g, 'd_ref': d_ref, 'scale': 1 + sa, 'rot': rot, 't': t, 'field': fld}


def _disp(p, P, k, fh, fw):
    """Field-px displacement D at points P (b, …, 2) in field coordinates, if the scene there
    were on layer k (k = None: P's layer disparity is given as p['d_at'])."""
    b = P.shape[0]
    sh = (b,) + (1,) * (P.dim() - 2)
    c = torch.tensor([(fw - 1) / 2, (fh - 1) / 2], device=P.device)
    rel = P - c
    cs, sn = torch.cos(p['rot']).view(sh), torch.sin(p['rot']).view(sh)
    sc = p['scale'].view(sh)
    ax = sc * (cs * rel[..., 0] - sn * rel[..., 1]) - rel[..., 0]
    ay = sc * (sn * rel[..., 0] + cs * rel[..., 1]) - rel[..., 1]
    if k is None:
        dk = p['d_at']
    else:
        dk = p['d'][:, k].view(sh) + (p['g'][:, k].view(sh + (2,)) * rel).sum(-1)
    par = dk - p['d_ref'].view(sh)
    D = torch.stack([ax, ay], -1) + par[..., None] * p['e'].view(sh + (2,)) + p['t'].view(sh + (2,))
    gx = P[..., 0] / max(fw - 1, 1) * 2 - 1
    gy = P[..., 1] / max(fh - 1, 1) * 2 - 1
    g = torch.stack([gx, gy], -1).view(b, -1, 1, 2)
    f = F.grid_sample(p['field'], g, mode='bicubic', padding_mode='border', align_corners=True)
    return D + f.view(b, 2, *P.shape[1:-1]).movedim(1, -1)


def _pix_grid(h, w, step, offset, dev):
    ys = torch.arange(h, device=dev, dtype=torch.float32) * step + offset
    xs = torch.arange(w, device=dev, dtype=torch.float32) * step + offset
    yy, xx = torch.meshgrid(ys, xs, indexing='ij')
    return torch.stack([xx, yy], -1)


def _fill_behind(img, keep, cell=8):
    """img where keep = 1, else a smooth fill from the kept part nearby (normalised
    convolution at 1/cell, a broad blur, the global mean where nothing is near)."""
    num = F.avg_pool2d(img * keep, cell)
    den = F.avg_pool2d(keep, cell)
    for _ in range(4):
        num = F.avg_pool2d(num, 5, 1, 2, count_include_pad=False)
        den = F.avg_pool2d(den, 5, 1, 2, count_include_pad=False)
    gm = (img * keep).sum((2, 3), keepdim=True) / keep.sum((2, 3), keepdim=True).clamp_min(1)
    fill = (num + 1e-3 * gm) / (den + 1e-3)
    fill = F.interpolate(fill, size=img.shape[-2:], mode='bilinear', align_corners=False)
    return img * keep + fill * (1 - keep)


def make_batch(t_full, v_full, opt=None, gen=None):
    """t_full, v_full (b, 1, H, W) in [0, 1], aligned whole frames; H, W multiples of 4. The
    visible frame plays the app's footprint crop; the sensor's field is H/4 × W/4.

    Returns a dict:
      lr    (b, 1, H/4, W/4) the sensor's display field (stretched 0..1)
      vis   (b, 1, H, W)     the visible crop as the app would feed it
      gt    (b, 1, H, W)     the thermal on the visible grid, same stretch as lr
      flow  (b, 2, H/4, W/4) target: sensor position − p, field px (x, y)
      valid (b, 1, H/4, W/4) 1 where the sensor frame holds that position
    """
    o = {**DEFAULTS, **(opt or {})}
    b, _, H, W = t_full.shape
    dev = t_full.device
    fh, fw = H // 4, W // 4
    masks, n_layers = _layers(t_full, v_full, o, gen)
    K = masks.shape[1] + 1
    p = geom_params(b, n_layers, o, gen, dev)

    # -- target: the composited layer disparity at the field-pixel centres
    Pf = _pix_grid(fh, fw, 1, 0.0, dev).expand(b, fh, fw, 2)
    mf = F.interpolate(masks, size=(fh, fw), mode='area')
    rel = Pf - torch.tensor([(fw - 1) / 2, (fh - 1) / 2], device=dev)
    d_at = p['d'][:, 0, None, None] + (p['g'][:, 0, None, None] * rel).sum(-1)
    for k in range(1, K):
        dk = p['d'][:, k, None, None] + (p['g'][:, k, None, None] * rel).sum(-1)
        d_at = d_at * (1 - mf[:, k - 1]) + dk * mf[:, k - 1]
    flow = _disp({**p, 'd_at': d_at}, Pf, None, fh, fw)
    q = Pf + flow
    valid = ((q[..., 0] >= -0.5) & (q[..., 0] <= fw - 0.5) & (q[..., 1] >= -0.5) & (q[..., 1] <= fh - 0.5))
    valid = valid.float()[:, None]
    flow = flow.permute(0, 3, 1, 2).contiguous()

    # -- what the sensor sees: far to near, each layer moved by its own D, nearer over farther;
    #    a layer's part hidden behind nearer ones in the visible view is filled smoothly
    X = _pix_grid(H, W, 1, 0.0, dev).expand(b, H, W, 2)                # sensor pixels, HR px
    Xf = (X - 1.5) / 4
    nearer = torch.zeros_like(t_full)
    keeps = []
    for k in range(K - 1, -1, -1):
        own = torch.ones_like(t_full) if k == 0 else masks[:, k - 1:k]
        keeps.append((k, own, own * (1 - nearer)))
        nearer = torch.maximum(nearer, own) if k > 0 else nearer
    seen = None
    for k, own, keep in sorted(keeps, key=lambda z: z[0]):
        img = t_full if bool((keep >= 1).all()) else _fill_behind(t_full, keep)
        Pk = Xf.clone()
        for _ in range(8):                                            # P + D_k(P) = X
            Pk = Xf - _disp(p, Pk, k, fh, fw)
        Ph = Pk * 4 + 1.5
        g = torch.stack([(Ph[..., 0] + 0.5) / W * 2 - 1, (Ph[..., 1] + 0.5) / H * 2 - 1], -1)
        val = F.grid_sample(img, g, mode='bilinear', padding_mode='reflection', align_corners=False)
        if seen is None:
            seen = val
        else:
            a = F.grid_sample(own, g, mode='bilinear', padding_mode='zeros', align_corners=False)
            seen = seen * (1 - a) + val * a
    gt = t_full
    h, w = fh, fw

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
        lr = F.interpolate(lr, size=(h, w), mode='bicubic' if r < 0.8 else 'bilinear',
                           align_corners=False, antialias=True)
    span = _logu(b, o['sensor_span_c'], gen, dev)
    hit = (_rand((b,), gen, dev) < o['sensor_prob']).float()
    to_disp = (hit / span)[:, None, None, None]
    sig = _logu(b, o['sensor_noise_c'], gen, dev)[:, None, None, None]
    st = o['sensor_stripe_c']
    fpn = (_uni(b, st, gen, dev)[:, None, None, None] * _randn((b, 1, 1, w), gen, dev)
           + _uni(b, st, gen, dev)[:, None, None, None] * _randn((b, 1, h, 1), gen, dev)
           + _uni(b, o['sensor_map_c'], gen, dev)[:, None, None, None] * _randn((b, 1, h, w), gen, dev))
    lr = lr + to_disp * (fpn + sig * _randn((b, 1, h, w), gen, dev))
    cols = (_rand((b, 1, 1, 1), gen, dev) < 0.5).float()
    gain = cols * _randn((b, 1, 1, w), gen, dev) + (1 - cols) * _randn((b, 1, h, 1), gen, dev)
    lr = lr * (1 + hit[:, None, None, None] * _uni(b, o['sensor_gain'], gen, dev)[:, None, None, None] * gain)
    qs = torch.quantile(lr.flatten(1), torch.tensor([0.01, 0.99], device=dev), dim=1)
    lo = qs[0].view(b, 1, 1, 1)
    inv = 1.0 / (qs[1].view(b, 1, 1, 1) - lo).clamp_min(1e-3)
    lr = ((lr - lo) * inv).clamp(0, 1)
    gt = ((gt - lo) * inv).clamp(0, 1)

    # -- the phone's visible frame ----------------------------------------------------------
    v = v_full
    up = _rand((b,), gen, dev) < o['footprint_up_prob']
    f = torch.where(up, _uni(b, o['footprint_up'], gen, dev), torch.ones(b, device=dev))
    vs = []
    for i in range(b):                                   # per-sample size: a short loop
        nh, nw = max(8, int(round(H / float(f[i])))), max(8, int(round(W / float(f[i]))))
        vi = v[i:i + 1]
        if nh < H:
            vi = F.interpolate(F.interpolate(vi, size=(nh, nw), mode='area'), size=(H, W),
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
            'flow': flow, 'valid': valid, 'layers': n_layers}
