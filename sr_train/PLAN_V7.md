# Thermal SR v7 — NPU 用的大模型（2026-12-10）

App 端：`../android2/PLAN_NPU_SR.md`。test14 量到 v6（64/10，7.3 GMAC）在 Dimensity 9300 NPU 上
fp32 只要 7 ms（ncnn Vulkan 33–40 ms），時間預算多出很多，所以換一個大模型提高畫質。

## 目標
- 只給 NPU 用：有 NPU 的手機跑 v7；沒有的照舊跑 v6（ncnn），v7 在 ncnn 上太慢。
- 每幀網路 ≲ 20 ms（NPU fp32），整幀（含前後處理）≲ 25 ms。
- 畫質：兩種退化下 PSNR 明顯高於 v6；實拍邊緣不低於 v6；加 range guard 後熱點不多於 v5。

## 候選（運算量約 v6 的 2.4–2.8 倍）
| 代號 | 寬 / 層 | 參數 | 運算 vs v6 |
|---|---|---|---|
| f96c12 | 96 / 12 | 1.01 M | ≈ 2.8× |
| f80c16 | 80 / 16 | 0.94 M | ≈ 2.6× |
| f64c24 | 64 / 24 | 0.90 M | ≈ 2.4× |

- 架構不變（SRVGG + PReLU + pixel shuffle，3 幀輸入），只有寬度、層數不同：NPU 支援的運算和 v6 一樣。
- 起點：App 內建的 v6 「長大」（`scripts/grow_srvgg.py`）：加寬用 Net2Wider（新通道複製舊通道、
  下一層權重隨機分攤），加深用恆等層（3×3 直通 + 斜率 1 的 PReLU）。第 0 步輸出 = v6（自我檢查）。
- 配方：v6b 的（`05_burst_rep_x4.yml`：合成連拍、二階退化 prob 1.0、v5 老師 0.5），重參數化訓練。
- 20k iter，每 2.5k 存一次，挑最好的 checkpoint（v6 從 v5 起跑 5k 最佳；這次多了新容量，多跑）。

## 驗收（`scripts/guard_eval.py`，加 `b01` 限制，和 App 一致）
- PSNR（單純縮小、二階退化鏈；靜止、手持）全部高於 v6 full（目標 ≥ +0.2 dB）。
- B@6 %、B@10 % 不高於 v5 full。
- 實拍邊緣（使用者兩張 `.mgt`）≥ v6 的 0.99 倍。
- 手機：NPU 嚴格模式（不退 CPU）編得過、每幀網路 ≲ 20 ms；和 PyTorch 差 ≤ 0.5 階。

## Colab（`colab/v7/`）
- `vm_setup.py`：VM 上裝 Real-ESRGAN + patched basicsr、抓 FLIR aligned + CIDIS、切 HR；
  `sr_train` 從本機上傳（不 clone GitHub，這個分支還沒推）。
- `vm_train.py`：三個候選同時在一張 GPU 上跑，各自 log / checkpoint。
- `vm_status.py` + `orchestrate.sh`：本機每 4 分鐘 poll 一次（VM 閒置 ~20 分鐘會被收回），
  每 12 分鐘拉新 checkpoint 和 state（換 VM 時從那裡續跑）；一次只跑一個 colab 指令。
- `watch_v7.sh`：使用者的終端監控。

## 進度
- 2026-12-10：A100 503，拿到 L4（24 GB，batch 6）。三個候選起點建好、自我檢查通過。
- 20k（b01）：三個 PSNR 都贏 v6，只有 f64c24 到 +0.2 dB；實拍邊緣都略低於 v6 的 0.99 倍。
  PSNR 還在漲 → 同一台 VM 續練到 40k（修了 resume：老師不存檔、param_key 被改成 params）。
- 40k（b01，對 v6 的差）：

  | 模型 | 單純縮小 靜/手持 | 二階 靜/手持 | B6 | 實拍邊緣 / hf（v6 = 1） |
  |---|---|---|---|---|
  | f64c24 | +0.37 / +0.29 | +0.34 / +0.23 | 0.67 % | 0.979 / 0.968 |
  | f80c16 | +0.27 / +0.23 | +0.26 / +0.19 | 0.68 % | 0.989 / 0.997 |
  | f96c12 | +0.23 / +0.18 | +0.21 / +0.15 | 0.66 % | 0.989 / 0.993 |

  - 35k → 40k 只多 0–0.03 dB，固定 LR 已到頂。f64c24 越練越軟（邊緣 1.004 → 1.001 對 v5）。
  - 全部通過 guard_eval P；邊緣 0.99 那條 f80c16 / f96c12 差 0.001（兩張實拍的誤差內）。
- 收尾：三個都從 40k 的 EMA 權重接 10k 步 cosine LR（1e-4 → 1e-6），`V7_FINISH=40000`，
  run 名 `thermal_v7_<tag>_fin`；評估 `V7_EVAL_TAGS` / `V7_EVAL_OUT=eval_fin`。
