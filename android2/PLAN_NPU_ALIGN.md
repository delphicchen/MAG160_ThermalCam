# PLAN: AI 對齊走 NPU（可用時），否則 ncnn CPU

目標：手機有可用的 NPU 時，對齊網路跑在 NPU 上，並換成較大的模型；沒有 NPU 時退回現行的
ncnn search24（CPU）。使用者已同意必要時重新訓練（2026-12-09）。

## 進度（2026-12-09）
- **v4 sweep 完成**（Colab A100，6 萬步）：驗收中位誤差 search24 0.017 / search32 0.015 /
  **search32d 0.014** / search48d 0.010（但 48d 在 001716_709 那組失準，斜率 y −0.71）。
  電腦單執行緒：24 → 5.9 ms、32d → 11.0 ms、48d → 21.6 ms。
- **test12 出貨 search32d**（482 K 參數），**階段 1b 已做**：對齊在獨立 "align" 執行緒跑
  （ncnn 2 執行緒），一次一個工作，渲染執行緒收到答案才更新、再送下一個 → 畫面不等它。
- **v5（縮放）**：ScaleSearchAlignNet，熱像特徵在 K 個縮放下重取樣（固定矩陣 = 2 個 MatMul），
  相關改成**一個動態權重卷積**（ncnn 圖從 560 層降到 96 層，scale32d 單執行緒 9.4 ms，比 search32d 還快）。
  第 4 個輸出 ds = ln(足跡 / 熱像內容) → app 的 zoom × e^ds。Colab 訓練中（align_v5）。
- NPU：動態權重卷積（相關）不適合 NPU → 仍按階段 1：編碼器上 NPU、相關留 CPU。

## 現況（test10）
- 模型：SearchAlignNet search24（105 K 參數、127 MFLOPs），ncnn CPU fp32，手機上每幀約 7–20 ms。
- 輸入：熱像 30×40，可見光搜尋窗 100×136（landscape，portrait 轉置）。
- 結構：卷積編碼器 → 165 個位移的 cosine 相關 → softmax → soft-argmax。
- 手機：Xiaomi 14T Pro，Dimensity 9300+（MT6989，APU 790），Mali-G720。app minSdk 29。

## 已知與未知（LiteRT 文件，2026-12）
- 已知：LiteRT `CompiledModel` + `Accelerator.NPU` 支援 MediaTek NeuroPilot；支援清單有 Dimensity 9300
  (MT6989)；可 AOT 或裝置上 JIT 編譯；NPU 不可用時可自動退回 GPU/CPU；NPU 需 API 31+；
  2.3.0 起 NPU runtime 有 Maven 套件（含 MediaTek）。
- 補充（2026-12-09 查）：MediaTek 頁面支援清單含 MT6989；寫 AOT 與裝置上編譯都支援；文件只寫
  PODAI / Play Feature Delivery 的部署方式，**沒寫側載**。第三方 PR 指出 Maven 的
  `com.google.ai.edge.litert:litert-npu-runtime-mediatek:2.3.0` 只含 dispatch、不含編譯器 plugin
  → 可能**只能跑 AOT 預編譯（針對 MT6989）**的模型；另有回報「顯示 NPU 但其實退回 CPU」，
  所以階段 0 一定要量時間、比輸出，不能只看 API 回報。
- 未知（決定成敗）：
  1. **側載 APK** 能否把 MediaTek NPU runtime 打包進 APK 使用（文件只講 Google Play 的 PODAI / Feature
     Delivery）。HyperOS 是否允許一般 app 載入 vendor 的 neuron 函式庫。
  2. **精度**：MediaTek NPU 是否需要 int8，還是 fp16 可跑。
  3. PyTorch → .tflite 轉換（litert-torch）對我們的運算是否順利。

## 階段

### 階段 0：可行性探測（不訓練，先回答三個未知）
- 加 LiteRT 依賴 + MediaTek NPU runtime（Maven），只在 API 31+ 才嘗試。
- 用現有 search24 的**卷積編碼器**轉成 .tflite（fp32 / fp16 / int8 三版），放 assets，JIT 編譯。
- 接到既有「AI 速度測試」：結果寫入 fusion_dump 的 bench_*.txt（不需 adb）：
  NPU 是否可用、編譯時間、每次推論時間、和 ncnn 輸出的誤差。
- 驗收：使用者跑一次速度測試、分享 dump。若 NPU 拿不到 → 停在這裡，改做階段 1b。
- 成本：APK 會變大（LiteRT + NPU runtime，數 MB 起），先量實際大小。

### 階段 1：NPU 友善的模型（需重訓）
- 拆兩段：**編碼器放 NPU**（純卷積，NPU 最擅長，可 int8/fp16）；**相關 + softmax 留 CPU fp32**
  （165×C×300 次乘加，C++ 約 1 ms；soft-argmax 對 fp16 太敏感，test8 已遇過）。
- 有 NPU 預算後可換較大的編碼器：通道加寬、加深、感受野加大，以提升跨模態比對的穩健度；
  可考慮在更細的特徵格（例如 30×40）做相關，提高精度。
- 訓練沿用 align_v3 資料管線（Colab + 終端監控腳本）；驗收沿用 accept_align.py
  （要用和 JNI/LiteRT **相同的輸入 rank 與格式**驗證 — test9 的教訓）。
- 若做 int8：用真實 dump 輸入做量化校正集，驗收量化前後誤差。

### 階段 1b：CPU 端的便宜改善（不論 NPU 成敗都值得）
- 對齊移到獨立背景執行緒，渲染只取最新結果，不再拖慢畫面。
- 降頻：每秒 3–4 次即可（偏移只隨距離慢變，已有 EMA）。

### 階段 2：app 整合
- 啟動時偵測：API ≥ 31 且 LiteRT NPU 編譯成功 → 大模型走 NPU；否則 ncnn search24 CPU。
- Debug 顯示走的是哪條路（NPU / CPU）與耗時；dump 記錄。
- 文件：README 三處 changelog、THIRD_PARTY_NOTICES 加 LiteRT 授權。
