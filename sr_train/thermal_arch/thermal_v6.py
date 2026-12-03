"""
v6: multi-frame input (sr_train/PLAN_V6.md).

The network is v5's — SRVGGNetCompact 64/48/32 × 10, trained re-parameterised — with one
change at each end: the first conv takes N frames instead of one (the current frame
first, then the frames before it), and the nearest-neighbour skip that every SRVGG adds
to its output takes the current frame only. Everything between is the same graph, so the
phone pays for N input channels in the first conv and nothing else (+0.3 % of the full
model's MACs at N = 3, +1.2 % of the lite one's).

What the extra frames give a 160×120 sensor: a hand never holds still, so consecutive
frames sample the scene at different sub-pixel phases — real detail an upscaler cannot
get from one frame — and their noise is independent where the app's temporal filter
could not average it (anything that moves). The frames are the app's *display* fields:
after its motion-adaptive temporal IIR and DDE, normalised by the **current** frame's
display range. So static areas arrive already averaged, moving ones raw.

Training data are synthetic bursts made from single HR crops (`synth_burst`), entirely in
torch so it runs on the GPU in training and on the CPU in `scripts/eval_burst.py`:

  * camera motion: a drift of random speed and direction plus jitter and a little roll
    (static for a share of samples: a tripod);
  * an object moving on its own over the background (it reveals what it covered);
  * the same optics blur for every frame, area/bicubic/bilinear 4× down;
  * the °C sensor view of v4/v5 (`thermal_degradation._sensor_view`) with the fixed
    pattern shared by the whole burst and the pixel noise drawn per frame;
  * the app's temporal IIR run over the burst (`TemporalDenoise.kt`, same formula), for
    most samples, after a few warm-up frames;
  * the 1–99 % display stretch of the *current* frame, applied to every frame and the GT;
  * a share of bursts whose history is the current frame repeated (stream start, after
    the shutter: the app fills missing frames that way) or another scene (a cut).

No teacher: v5's teacher only ever saw one frame, and a target from one frame would pull a
multi-frame student back to single-frame quality.

`RepSRVGGBurst` / `SRVGGBurst` are the trained (re-parameterised) and shipped (plain)
forms; `rep_fold.py --burst` maps between them, `expand_first_conv` turns a single-frame
model into a burst one that starts out computing exactly the single-frame result.
"""

import math

import torch
from torch import nn
from torch.nn import functional as F

from thermal_arch.thermal_v5 import RepSRVGG

try:   # the registries exist in the Colab training env; the archs also work without them
    from basicsr.utils.registry import ARCH_REGISTRY
except ImportError:   # pragma: no cover — local tests without basicsr
    ARCH_REGISTRY = None


def _register_arch(cls):
    return ARCH_REGISTRY.register()(cls) if ARCH_REGISTRY is not None else cls


@_register_arch
class RepSRVGGBurst(RepSRVGG):
    """RepSRVGG whose input is N frames (current first); the skip uses the current one."""

    def forward(self, x):
        out = x
        for layer in self.body:
            out = layer(out)
        out = self.upsampler(out)
        return out + F.interpolate(x[:, :1], scale_factor=self.upscale, mode='nearest')


class SRVGGBurst(nn.Module):
    """The shipped form: SRVGGNetCompact (PReLU) with an N-frame input, skip from frame 0.
    Same state-dict keys as realesrgan's SRVGGNetCompact; no Real-ESRGAN import needed."""

    def __init__(self, num_in_ch=3, num_out_ch=1, num_feat=64, num_conv=10, upscale=4,
                 act_type='prelu'):
        super().__init__()
        if act_type != 'prelu':
            raise ValueError('SRVGGBurst supports act_type prelu only')
        self.upscale = upscale
        self.body = nn.ModuleList([nn.Conv2d(num_in_ch, num_feat, 3, 1, 1),
                                   nn.PReLU(num_parameters=num_feat)])
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1))
            self.body.append(nn.PReLU(num_parameters=num_feat))
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)

    def forward(self, x):
        out = x
        for layer in self.body:
            out = layer(out)
        return self.upsampler(out) + F.interpolate(x[:, :1], scale_factor=self.upscale,
                                                   mode='nearest')


def expand_first_conv(sd: dict, frames: int) -> dict:
    """A single-frame SRVGGNetCompact state dict → an N-frame one that computes the same
    output from frame 0 (the other frames' weights start at zero)."""
    out = {k: v.clone() for k, v in sd.items()}
    w = out['body.0.weight']
    if w.shape[1] != 1:
        raise ValueError(f'expected a 1-channel model, got {w.shape[1]} input channels')
    out['body.0.weight'] = torch.cat([w, w.new_zeros(w.shape[0], frames - 1, *w.shape[2:])], 1)
    return out


# ---- synthetic bursts --------------------------------------------------------------

def _rand(shape, gen, dev):
    return torch.rand(shape, generator=gen, device=dev)


def _randn(shape, gen, dev):
    return torch.randn(shape, generator=gen, device=dev)


def _uni(n, rng, gen, dev):
    lo, hi = float(rng[0]), float(rng[1])
    return lo + (hi - lo) * _rand((n,), gen, dev)


def _logu(n, rng, gen, dev):
    return torch.exp(_uni(n, [math.log(rng[0]), math.log(rng[1])], gen, dev))


def _blur(x: torch.Tensor, kernel: torch.Tensor) -> torch.Tensor:
    """x (b, L, H, W), one k×k kernel per sample (b, k, k), reflect-padded."""
    b, L, H, W = x.shape
    k = kernel.shape[-1]
    wt = kernel.to(x.dtype).repeat_interleave(L, 0)[:, None]          # (b·L, 1, k, k)
    y = F.conv2d(F.pad(x.reshape(1, b * L, H, W), [k // 2] * 4, mode='reflect'), wt,
                 groups=b * L)
    return y.reshape(b, L, H, W)


def _resize(x: torch.Tensor, size, mode: str) -> torch.Tensor:
    b, L, H, W = x.shape
    x = x.reshape(b * L, 1, H, W)
    if mode == 'area':
        y = F.interpolate(x, size=size, mode='area')
    else:
        y = F.interpolate(x, size=size, mode=mode, align_corners=False)
    return y.reshape(b, L, *size)


def _pick(probs, gen, dev) -> int:
    r, c = float(_rand((1,), gen, dev)), 0.0
    for i, p in enumerate(probs):
        c += p
        if r < c:
            return i
    return len(probs) - 1


def _noise(x: torch.Tensor, so: dict, sfx: str, gen, dev) -> torch.Tensor:
    """v5's noise stage (RealESRGAN): gaussian σ `noise_range`/255, else Poisson-like
    (std √(x/256) × `poisson_scale_range`, as `torch.poisson(x·256)/256 − x`); per sample,
    independent per frame (separate exposures). Clipped like upstream."""
    b = x.shape[0]
    gauss = (_rand((b,), gen, dev) < so.get('gaussian_noise_prob' + sfx, 0.3)).float()[:, None, None, None]
    sig = _uni(b, so.get('noise_range' + sfx, [1, 25]), gen, dev)[:, None, None, None] / 255.0
    scale = _uni(b, so.get('poisson_scale_range' + sfx, [0.05, 3.0]), gen, dev)[:, None, None, None]
    std = gauss * sig + (1 - gauss) * torch.sqrt(x.clamp_min(0) / 256.0) * scale
    return (x + std * _randn(x.shape, gen, dev)).clamp(0, 1)


def _second_order(x: torch.Tensor, kernel2, so: dict, gen, dev) -> torch.Tensor:
    """v5's degradation after the first blur — RealESRGAN's second-order chain without JPEG
    (the thermal path has none): resize, noise, second blur, resize, noise, resize to ¼.
    Scales, modes and kernels are shared by a burst's frames; the noise is not. x (b, L, H, W)
    → (b, L, H/4, W/4)."""
    b, L, H, W = x.shape
    modes = ('area', 'bilinear', 'bicubic')

    def scale(probs, rng):
        k = _pick(probs, gen, dev)                                   # up, down, keep
        if k == 0:
            return float(_uni(1, [1.0, rng[1]], gen, dev))
        return float(_uni(1, [rng[0], 1.0], gen, dev)) if k == 1 else 1.0

    s1 = scale(so.get('resize_prob', [0.2, 0.7, 0.1]), so.get('resize_range', [0.3, 1.5]))
    x = _resize(x, (max(16, int(H * s1)), max(16, int(W * s1))), modes[_pick([1 / 3] * 3, gen, dev)])
    x = _noise(x, so, '', gen, dev)
    if kernel2 is not None:
        use = (_rand((b,), gen, dev) < so.get('second_blur_prob', 0.5)).float()[:, None, None, None]
        x = use * _blur(x, kernel2) + (1 - use) * x
    s2 = scale(so.get('resize_prob2', [0.3, 0.6, 0.1]), so.get('resize_range2', [0.5, 1.2]))
    x = _resize(x, (max(8, int(H / 4 * s2)), max(8, int(W / 4 * s2))), modes[_pick([1 / 3] * 3, gen, dev)])
    x = _noise(x, so, '2', gen, dev)
    return _resize(x, (H // 4, W // 4), modes[_pick([1 / 3] * 3, gen, dev)])


def _down4(x: torch.Tensor, mode: str) -> torch.Tensor:
    b, L, H, W = x.shape
    x = x.reshape(b * L, 1, H, W)
    if mode == 'area':
        y = F.avg_pool2d(x, 4)
    else:
        y = F.interpolate(x, size=(H // 4, W // 4), mode=mode, align_corners=False,
                          antialias=True)
    return y.reshape(b, L, H // 4, W // 4)


def synth_burst(hr: torch.Tensor, kernel: torch.Tensor, opt: dict, gen=None, kernel2=None):
    """Synthetic burst from HR crops.

    hr      (b, 1, H, W) in [0, 1], H and W multiples of 4, with room for the border crop
    kernel  (b, k, k) optics blur, one per sample (shared by the burst's frames)
    kernel2 (b, k, k) the second-order chain's blur (`second_order.enabled`), or None
    opt     the yml: `burst` (motion, IIR, …) and the `sensor_*` ranges
    gen     a torch.Generator for repeatable bursts (evaluation); None = global RNG

    Returns (lq, gt): lq (b, N, h, w) display frames, current first; gt (b, 1, 4h, 4w)
    the current frame's scene with the same display stretch. Both lose `border_lr` field
    pixels (×4 for the GT) on each side, where older frames sampled outside the crop.
    """
    bo = opt.get('burst', {})
    N = int(bo.get('frames', 3))
    L = N + int(bo.get('warmup', 3))
    m = int(bo.get('border_lr', 8))
    b, _, H, W = hr.shape
    dev = hr.device
    hr = hr.float()

    # -- motion: frame j (0 = current) at x shows the current frame at R(j·ω)x + t_j ----
    speed = _logu(b, bo.get('speed_px', [0.1, 5.0]), gen, dev) * 4.0         # HR px / frame
    speed = speed * (_rand((b,), gen, dev) >= bo.get('static_prob', 0.25)).float()
    ang = _uni(b, [0, 2 * math.pi], gen, dev)
    vel = torch.stack([speed * torch.cos(ang), speed * torch.sin(ang)], 1)    # (b, 2)
    jit = _uni(b, bo.get('jitter_px', [0.0, 0.5]), gen, dev) * 4.0 * (speed > 0).float()
    steps = _randn((b, L, 2), gen, dev) * jit[:, None, None]
    steps[:, 0] = 0
    j = torch.arange(L, device=dev, dtype=torch.float32)
    t = vel[:, None] * j[None, :, None] + torch.cumsum(steps, 1)              # (b, L, 2)
    rot = _randn((b,), gen, dev) * math.radians(bo.get('rot_deg', 0.3)) * (speed > 0).float()
    theta_rot = rot[:, None] * j[None]                                        # (b, L)

    def grid(shift, angle):
        """affine_grid for (b·L) frames: shift in HR px, angle in rad."""
        c, s = torch.cos(angle), torch.sin(angle)
        th = torch.zeros(b * L, 2, 3, device=dev)
        th[:, 0, 0], th[:, 0, 1] = c.flatten(), -s.flatten() * H / W
        th[:, 1, 0], th[:, 1, 1] = s.flatten() * W / H, c.flatten()
        th[:, 0, 2] = (2.0 * shift[..., 0] / W).flatten()
        th[:, 1, 2] = (2.0 * shift[..., 1] / H).flatten()
        return F.affine_grid(th, (b * L, 1, H, W), align_corners=False)

    src = hr.repeat_interleave(L, 0)                                          # (b·L, 1, H, W)
    g_bg = grid(t, theta_rot)
    frames = F.grid_sample(src, g_bg, mode='bilinear', padding_mode='reflection',
                           align_corners=False)

    # -- an object moving on its own: an ellipse of texture from elsewhere in the crop ---
    has_obj = (_rand((b,), gen, dev) < bo.get('object_prob', 0.3)).float()
    if has_obj.any():
        ospeed = _uni(b, bo.get('object_speed_px', [0.3, 4.0]), gen, dev) * 4.0
        oang = _uni(b, [0, 2 * math.pi], gen, dev)
        ovel = torch.stack([ospeed * torch.cos(oang), ospeed * torch.sin(oang)], 1)
        t_obj = t + ovel[:, None] * j[None, :, None]
        g_obj = grid(t_obj, theta_rot)                                         # current coords
        cen = (_rand((b, 2), gen, dev) - 0.5) * 1.2                            # normalised
        rad = _uni(b, [0.12, 0.4], gen, dev)
        asp = _uni(b, [0.5, 2.0], gen, dev)
        off = (_rand((b, 2), gen, dev) - 0.5) * 1.0                            # texture source
        rep = lambda v: v.repeat_interleave(L, 0)                              # noqa: E731
        gx = (g_obj[..., 0] - rep(cen[:, 0])[:, None, None]) / (rep(rad * asp.sqrt())[:, None, None])
        gy = (g_obj[..., 1] - rep(cen[:, 1])[:, None, None]) / (rep(rad / asp.sqrt())[:, None, None])
        edge = 2.0 * 4.0 / min(H, W)                                           # ~1 field px soft
        mask = torch.clamp((1.0 - torch.sqrt(gx * gx + gy * gy)) / edge, 0, 1)[:, None]
        mask = mask * rep(has_obj)[:, None, None, None]
        tex = F.grid_sample(src, g_obj + rep(off)[:, None, None, :], mode='bilinear',
                            padding_mode='reflection', align_corners=False)
        frames = mask * tex + (1 - mask) * frames
    frames = frames.reshape(b, L, H, W)
    gt = frames[:, :1].clone()                         # the current frame, sharp

    # -- optics, sensor sampling ----------------------------------------------------------
    lr = _blur(frames, kernel)
    so = opt.get('second_order') or {}
    heavy = None
    if so.get('enabled', False):            # v5's heavier chain: v6 on the first blur alone
        heavy = _second_order(lr, kernel2, so, gen, dev)   # came out softer on real frames
    p = float(so.get('prob', 1.0))          # per sample; the rest get the plain 4× down
    if heavy is not None and p >= 1.0:      # (the heavy chain alone raised fake heat)
        lr = heavy
    else:
        r = float(_rand((1,), gen, dev))
        mode = 'area' if r < 0.6 else ('bicubic' if r < 0.8 else 'bilinear')
        light = _down4(lr, mode)                                                # (b, L, h, w)
        if heavy is None:
            lr = light
        else:
            use = (_rand((b,), gen, dev) < p).float()[:, None, None, None]
            lr = use * heavy + (1 - use) * light
    h, w = lr.shape[-2:]

    # -- the °C sensor view: fixed pattern per burst, pixel noise per frame ---------------
    span = _logu(b, opt.get('sensor_span_c', [0.5, 40.0]), gen, dev)
    hit = (_rand((b,), gen, dev) < opt.get('sensor_prob', 0.9)).float()
    to_disp = (hit / span)[:, None, None, None]
    sig = _logu(b, opt.get('sensor_noise_c', [0.04, 0.25]), gen, dev)[:, None, None, None]
    st = opt.get('sensor_stripe_c', [0.0, 0.10])
    fpn = (_uni(b, st, gen, dev)[:, None, None, None] * _randn((b, 1, 1, w), gen, dev)
           + _uni(b, st, gen, dev)[:, None, None, None] * _randn((b, 1, h, 1), gen, dev)
           + _uni(b, opt.get('sensor_map_c', [0.0, 0.05]), gen, dev)[:, None, None, None]
           * _randn((b, 1, h, w), gen, dev))
    lr = lr + to_disp * (fpn + sig * _randn((b, L, h, w), gen, dev))
    cols = (_rand((b, 1, 1, 1), gen, dev) < 0.5).float()
    gain = cols * _randn((b, 1, 1, w), gen, dev) + (1 - cols) * _randn((b, 1, h, 1), gen, dev)
    lr = lr * (1.0 + hit[:, None, None, None]
               * _uni(b, opt.get('sensor_gain', [0.0, 0.004]), gen, dev)[:, None, None, None] * gain)

    # -- the app's temporal IIR (TemporalDenoise.kt), oldest frame first ------------------
    use_iir = (_rand((b,), gen, dev) < bo.get('iir_prob', 0.85)).float()[:, None, None]
    s_iir = _uni(b, bo.get('iir_strength', [0.5, 0.95]), gen, dev)[:, None, None] * use_iir
    k_iir = float(bo.get('iir_k', 3.0))
    sig_d = (sig * to_disp)[:, :, 0].clamp_min(1e-4)                           # (b, 1, 1)
    hist = lr[:, L - 1]
    shown = [None] * L
    shown[L - 1] = hist
    for i in range(L - 2, -1, -1):
        f = lr[:, i]
        q = ((f - hist) / (k_iir * sig_d)) ** 2
        wgt = torch.where(q >= 6.0, torch.zeros_like(q), s_iir * torch.exp(-q))
        hist = f + wgt * (hist - f)
        shown[i] = hist
    lq = torch.stack(shown[:N], 1)                                              # (b, N, h, w)

    # -- the display stretch of the current frame, on every frame and the GT -------------
    qs = torch.quantile(lq[:, 0].flatten(1), torch.tensor([0.01, 0.99], device=dev), dim=1)
    lo = qs[0].view(b, 1, 1, 1)
    inv = 1.0 / (qs[1].view(b, 1, 1, 1) - lo).clamp_min(1e-3)
    lq = ((lq - lo) * inv).clamp(0, 1)
    gt = ((gt - lo) * inv).clamp(0, 1)

    # -- stream start / after the shutter: history = the current frame; or a scene cut ----
    if N > 1:
        dup = (_rand((b,), gen, dev) < bo.get('dup_prob', 0.1))
        if dup.any():
            lq[dup, 1:] = lq[dup, :1].expand(-1, N - 1, -1, -1)
        cut = (_rand((b,), gen, dev) < bo.get('cut_prob', 0.05)) & ~dup
        if cut.any() and b > 1:
            other = torch.roll(torch.arange(b, device=dev), 1)
            lq[cut, 1:] = lq[other[cut], 1:]

    if m > 0:
        lq = lq[..., m:h - m, m:w - m]
        gt = gt[..., 4 * m:H - 4 * m, 4 * m:W - 4 * m]
    return lq.contiguous(), gt.contiguous()


# ---- training model (needs the training env) ------------------------------------------

try:
    from collections import OrderedDict

    from basicsr.archs import build_network
    from basicsr.losses import build_loss
    from basicsr.models.sr_model import SRModel
    from basicsr.utils import get_root_logger
    from basicsr.utils.registry import MODEL_REGISTRY
except ImportError:   # pragma: no cover — local tests import the archs and synth_burst only
    MODEL_REGISTRY = None

if MODEL_REGISTRY is not None:

    @MODEL_REGISTRY.register()
    class ThermalBurstModel(SRModel):
        """SRModel on synthetic bursts: `feed_data` builds (lq, gt) on the GPU from the
        RealESRGANDataset's HR crop and first blur kernel; the loss is `pixel_opt`.
        The crop is `burst.crop` HR px (GT `crop − 8·border_lr`).

        Optional, as v5's ThermalDistillModel: a frozen single-frame teacher (`network_t`,
        `path.pretrain_network_t`, `param_key_t`) fed the *current* frame only, and
        `train.distill_opt` between the student's output and the teacher's.

        Optional `train.overshoot_opt` {loss_weight, margin, size}: a hinge on output above
        the GT's local maximum (size×size) + margin — the training form of the acceptance's
        fake-heat count (hallucination_check.gt_peaks: 5×5, 6 / 10 %). Added 2026-12-04:
        v5's heavier degradation fixed v6's soft edges on real frames but raised that count."""

        def init_training_settings(self):
            super().init_training_settings()
            self.net_t = None
            if not self.opt.get('network_t'):
                return
            self.net_t = build_network(self.opt['network_t']).to(self.device)
            path = self.opt['path'].get('pretrain_network_t')
            if not path:
                raise ValueError('network_t needs path.pretrain_network_t')
            self.load_network(self.net_t, path, True, self.opt['path'].get('param_key_t', 'params_ema'))
            self.net_t.eval()
            for p in self.net_t.parameters():
                p.requires_grad_(False)
            self.cri_kd = build_loss(self.opt['train']['distill_opt']).to(self.device)
            get_root_logger().info(f'Distillation teacher (current frame): {path}')

        def optimize_parameters(self, current_iter):
            os_opt = self.opt['train'].get('overshoot_opt')
            if self.net_t is None and not os_opt:
                return super().optimize_parameters(current_iter)
            self.optimizer_g.zero_grad()
            self.output = self.net_g(self.lq)
            loss_dict = OrderedDict()
            l_pix = self.cri_pix(self.output, self.gt)
            loss_dict['l_pix'] = l_pix
            total = l_pix
            if self.net_t is not None:
                cuda = self.device.type == 'cuda'
                half = torch.bfloat16 if cuda and torch.cuda.get_device_capability()[0] >= 8 else torch.float16
                with torch.no_grad(), torch.autocast('cuda', dtype=half, enabled=cuda):
                    target_t = self.net_t(self.lq[:, :1]).float()   # half: the teacher is most of the cost
                l_kd = self.cri_kd(self.output, target_t)
                loss_dict['l_kd'] = l_kd
                total = total + l_kd
            if os_opt:
                k = int(os_opt.get('size', 5))
                gmax = F.max_pool2d(self.gt, k, 1, k // 2)
                l_os = float(os_opt.get('loss_weight', 1.0)) * F.relu(
                    self.output - gmax - float(os_opt.get('margin', 0.02))).mean()
                loss_dict['l_os'] = l_os
                total = total + l_os
            total.backward()
            self.optimizer_g.step()
            self.log_dict = self.reduce_loss_dict(loss_dict)
            if self.ema_decay > 0:
                self.model_ema(decay=self.ema_decay)

        @torch.no_grad()
        def feed_data(self, data):
            if not self.is_train:
                return super().feed_data(data)
            hr = data['gt'].to(self.device)[:, :1]          # grey, replicated to RGB on disk
            crop = int(self.opt.get('burst', {}).get('crop', 320))
            _, _, H, W = hr.shape
            if H > crop or W > crop:
                y = int(torch.randint(0, H - crop + 1, (1,)))
                x = int(torch.randint(0, W - crop + 1, (1,)))
                hr = hr[..., y:y + crop, x:x + crop]
            k2 = data.get('kernel2')
            self.lq, self.gt = synth_burst(hr, data['kernel1'].to(self.device), self.opt,
                                           kernel2=None if k2 is None else k2.to(self.device))
