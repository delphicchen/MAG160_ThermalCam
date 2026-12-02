# Thermal SR v6 — 多幀輸入（2026-12-02）

App 端的配合見 `../android2/PLAN_TEMPORAL.md` 階段 3。

## 目標
三種大小（完整 64/10、中量 48/10、輕量 32/10）都改成吃 **3 幀**（當前、前一、前二），
手機端只多第一層卷積的輸入通道：完整 +0.3 %、輕量 +1.2 % 運算。
v5 的單幀模型從一幀拿不到的東西：手持時連續幀落在不同的次像素相位（真實細節），以及
App 時域降噪平均不到的地方（會動的東西）彼此獨立的雜訊。

## 模型
- `RepSRVGGBurst`（訓練）/ `SRVGGBurst`（出貨）：v5 的網路，第一層卷積 N 通道，
  最近鄰殘差只取第 0 幀（當前）。
- 起點：App 內建 v5（ncnn → .pth），第一層卷積加寬到 3 幀、新權重為 0，再展開成重參數化格式
  （`rep_fold.py --burst --init --frames 3`，自我檢查：輸出必須等於 v5）。
- ncnn 輸入 blob 叫 `frames`（單幀模型是 `data`），App 靠這個名字分辨，N 由第一層卷積讀出。
- 不用老師：v5 的老師只看一幀，拿它當目標會把多幀學生拉回單幀的水準。

## 訓練資料：合成連拍（`thermal_v6.synth_burst`，GPU 上、全程 torch）
1. 從資料集的 400 裁切取 320 HR；L = 3 + 3 幀（後 3 幀只給 IIR 暖機）。
2. 相機運動：速度 0.1–5 場像素/幀（log-uniform）、方向隨機、抖動、少量旋轉；25 % 靜止（腳架）。
3. 30 % 加一個自己移動的物體（橢圓、紋理取自裁切別處）：學會遮擋時退回當前幀。
4. 同一個光學模糊核、4× 降取樣（area / bicubic / bilinear）。
5. °C 感測器視角：FPN（條紋、2-D 殘差、增益）整段連拍共用；像素雜訊每幀獨立，
   原始雜訊 0.04–0.25 °C（v5 是 IIR 之後的 0.02–0.20）。
6. 85 % 跑 App 的時域 IIR（`TemporalDenoise.kt` 同公式，強度 0.5–0.95）。
7. 以**當前幀**的 1–99 % 拉伸所有幀與 GT。
8. 10 % 歷史幀 = 當前幀複製（串流開頭 / 快門後，App 就是這樣補）；5 % 歷史幀換成別的場景。
9. 四邊各切掉 8 場像素（舊幀在那裡取樣到裁切外）：LR 64、GT 256。

## 評估（`scripts/eval_burst.py`）
CIDIS val 200 張，用同一條退化流程、固定種子做成連拍；兩種情況：**靜止**、**手持**。
v5 吃當前幀（= App 現況），v6 吃 3 幀，bicubic 是底線。和 `eval_psnr.py` 不同，這裡的輸入有雜訊，
訓練過的模型應該贏 bicubic。

本機（CPU，CIDIS val 前 20 張）基準，v6 還沒訓練：

| | 靜止 | 手持 |
|---|---|---|
| bicubic | 25.76 dB | 25.63 dB |
| v5 完整 | 28.66 | 27.99 |
| v5 輕量 | 28.19 | 27.60 |
| v6 起點（= v5 完整） | 28.66 | 27.99 |

## 驗收（每個大小分別判斷）
- 靜止、手持兩種情況的 PSNR 都高於同大小的 v5。
- 捏造熱點數（`hallucination_check.py --arch burst`，幀重複 = 靜止）不高於同大小的 v5。
- 兩項都過才放進 App。

## 本機已驗證
- `synth_burst`：形狀、靜止無雜訊時各幀相同、已知平移 2 px/幀 → 量到 2.02 px、
  IIR 開啟時靜止雜訊 0.046 → 0.028。
- `rep_fold.py --burst --init --frames 3`：完整、輕量的 v5 加寬後輸出與 v5 完全相同；折回誤差 ~1e-6。
- 匯出鏈：`export_onnx.py --arch burst` → pnnx → ncnn fp16 → `verify_ncnn.py` PASS；
  .param 有 `Input frames` 與取當前幀的 `Crop`。
- notebook 各 code cell 語法正確。

## Colab SMOKE（2026-12-02，T4，用 colab CLI 跑，A100 當時無容量）
- 整條流程跑通：起點（三種大小自我檢查 0 誤差）→ `ThermalBurstModel` 訓練 → 折回 → 評估 → 匯出 → verify PASS。
- 每種大小只訓練 300 iter 就贏同大小的 v5（CIDIS val 200 張，dB）：

| | 靜止 v5 → v6 | 手持 v5 → v6 |
|---|---|---|
| 完整 | 28.44 → 28.87 | 27.73 → 28.08 |
| 中量 | 28.23 → 28.63 | 27.56 → 27.88 |
| 輕量 | 28.00 → 28.38 | 27.35 → 27.67 |
| bicubic | 26.79 | 26.07 |

- 捏造熱點（20 張）：完整 425 → 453、中量 480 → 478、輕量 380 → 422，正式訓練後再判斷。
- T4 速度：batch 12 約 0.14–0.155 s/iter（60k ≈ 2.3–2.6 小時／大小）；v6 沒有老師，batch 12 在 T4 也放得下
  （notebook 預設 <30 GB 用 batch 6，沿用自 v5）。

## 檔案
| 檔案 | 用途 |
|---|---|
| `thermal_arch/thermal_v6.py` | `RepSRVGGBurst`、`SRVGGBurst`、`expand_first_conv`、`synth_burst`、`ThermalBurstModel` |
| `options/05_burst_rep_x4.yml` | v6 設定（連拍、感測器、網路、損失） |
| `scripts/rep_fold.py` | `--burst`、`--init --frames N` |
| `scripts/export_onnx.py` | `--arch burst`：輸入 blob `frames`，寫 `_inputname.txt` |
| `scripts/convert_ncnn.sh` / `verify_ncnn.py` | 讀輸入 blob 名稱 |
| `scripts/hallucination_check.py` | `--arch burst` |
| `scripts/eval_burst.py` | 退化連拍上的 PSNR，單幀 vs 多幀 |
| `colab/train_thermal_sr_v6.ipynb` | Run all：起點 → 訓練三種大小 → 評估 → 匯出 |
