"""Losses for GuidedSR. Everything is masked to output pixels whose content the sensor frame
holds (`valid` from synth.make_batch): elsewhere there is nothing to recover.

  field    L1 + `fft` × L1 between orthonormal spectra (as sr_train's L1FFTLoss: keeps edges)
  flow     Charbonnier on the flow at every level against the target, field px; coarse levels
           compare with the target pooled to their grid. Supervising the flow directly is what
           the synthetic warp makes possible — the field loss alone learns alignment slowly
  texture  a hinge on output gradient beyond the GT's where the visible frame has gradient:
           visible texture must not become fake temperature structure
"""
import torch
import torch.nn.functional as F


def _sobel_mag(x):
    k = torch.tensor([[1., 0., -1.], [2., 0., -2.], [1., 0., -1.]], device=x.device) / 8
    w = torch.stack([k, k.t()])[:, None]
    g = F.conv2d(F.pad(x.float(), (1, 1, 1, 1), mode='replicate'), w)
    return g.abs().sum(1, keepdim=True)


def charbonnier(x, eps=1e-3):
    return torch.sqrt(x * x + eps * eps)


def guided_loss(field, flows, batch, w_fft=1.0, w_flow=0.2, w_tex=0.5, tex_margin=0.02):
    gt, valid = batch['gt'], batch['valid']
    m = F.interpolate(valid, scale_factor=4.0, mode='nearest')
    msum = m.sum().clamp_min(1.0)
    l_pix = ((field - gt).abs() * m).sum() / msum
    fp = torch.view_as_real(torch.fft.rfft2((field * m).float(), norm='ortho'))
    ft = torch.view_as_real(torch.fft.rfft2((gt * m).float(), norm='ortho'))
    l_fft = (fp - ft).abs().mean()

    target = batch['flow']
    l_flow = 0.0
    for f, wt in zip(flows, (0.25, 0.5, 1.0)[-len(flows):]):     # finest last; GuidedLite has 2
        s = target.shape[-1] // f.shape[-1]
        tg = F.avg_pool2d(target, s) / s if s > 1 else target
        vm = F.avg_pool2d(valid, s) if s > 1 else valid
        l_flow = l_flow + wt * (charbonnier(f.float() - tg).sum(1, keepdim=True) * vm).sum() / vm.sum().clamp_min(1.0)

    gv = _sobel_mag(batch['vis'])
    excess = F.relu(_sobel_mag(field) - _sobel_mag(gt) - tex_margin)
    l_tex = (excess * gv.clamp(0, 0.25) * 4 * m).sum() / msum

    total = l_pix + w_fft * l_fft + w_flow * l_flow + w_tex * l_tex
    parts = {'pix': l_pix, 'fft': l_fft, 'flow': l_flow, 'tex': l_tex}
    return total, {k: float(v.detach()) for k, v in parts.items()}


def psnr_masked(a, b, m):
    mse = (((a - b) ** 2) * m).sum((1, 2, 3)) / m.sum((1, 2, 3)).clamp_min(1.0)
    return -10 * torch.log10(mse.clamp_min(1e-10))
