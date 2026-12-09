# PLAN: Thermal SR 走 NPU（可用時），否則現行 ncnn Vulkan / CPU

目標：MAG160 的 Thermal SR（v6，SRVGGNetCompact 64/10、3 幀輸入、每幀約 7 GMAC）在聯發科 NPU
上跑，取代目前的瓶頸（ncnn Vulkan 約 43 ms/幀，實幀約 15 fps，靠補幀才 30）。使用者同意
2026-12-10。對齊網路的 NPU 計畫見 PLAN_NPU_ALIGN.md（排在 SR 之後）。

## 為什麼先做 SR
- 運算只有 3×3 卷積、PReLU、pixel shuffle、相加：全是 NPU 的強項，沒有 GridSample / 動態相關。
- 不必重訓：直接從 App 內建的 ncnn 權重重建（`sr_train/scripts/export_litert.py`，和 ncnn 差 0.0004 階）。
- 它是現在畫面路徑的瓶頸；對齊網路已在背景執行緒、約 10 ms。

## 已知（2026-12-10）
- Maven `com.google.ai.edge.litert:litert:2.4.1` + `litert-npu-runtime-mediatek:2.4.1`：
  後者內含 `libLiteRtCompilerPlugin_MediaTek.so` 與 `libLiteRtDispatch_MediaTek.so`
  → **可在手機上編譯**（不必事先為 MT6989 AOT）。它用系統的 NeuroPilot 函式庫
  （`uses-native-library` `libneuronusdk_adapter.mtk.so` 等，required=false）。
- API：`Environment.create(mapOf(DispatchLibraryDir/CompilerPluginLibraryDir → 目錄))`、
  `CompiledModel.create(assets, path, Options(Accelerator.NPU).disableAutoFallbackToCpu(), env)`、
  `getLastNativeInferenceDurationNanoseconds()`。
- 轉檔結果（120×160 橫向，NHWC，1×120×160×3 → 1×480×640×1）：
  fp32 1.54 MB（和 PyTorch 完全一致）、a16w8 0.43 MB（平均差 0.36 階、p99 1.95）、
  a8w8 0.42 MB（平均差 1.6 階、p99 5.4）。量化版的輸入輸出是整數（scale / zero point 在 JSON）。

## 未知（階段 0 要回答）
1. 側載 APK 能否載入系統的 NeuroPilot 函式庫（HyperOS 有沒有對一般 app 開放）。
2. NPU 接受哪個精度（fp32 會不會自動跑 fp16；int8 / int16 是否整張圖都上 NPU）。
3. 實際耗時：是否真在 NPU（有回報「顯示 NPU 但其實退回 CPU」）→ 一律量時間、比輸出。

## 階段 0：探測（本次）
- App 加 LiteRT + MediaTek runtime；原生函式庫改為安裝時解壓（`useLegacyPackaging`），
  LiteRT 依目錄找 dispatch / 編譯器 plugin。
- assets/npu/：三個 .tflite、量化參數 JSON、一張真實熱像測試輸入（120×160×3 float）。
- 「AI 速度測試」最後加一段：ncnn（現行 SR，同一輸入）→ LiteRT CPU fp32（參考答案）→
  每個模型在 NPU（禁止退回 CPU）：建立 / 首次 / 中位耗時、和參考答案的差（8 位元階）。
  每一步即時寫入 `fusion_dump/bench_npu_*.txt`（萬一 vendor 函式庫讓 App 閃退，檔案留著最後一步）。
- 驗收：使用者跑一次速度測試、分享 dump。

## 階段 1：接上畫面路徑（階段 0 成功才做）
- SR 執行緒：NPU 優先，失敗自動退回 ncnn；debug 顯示與 dump 記錄走哪條路、耗時。
- 尺寸：MAG160 橫 160×120；直式轉置後送同一個模型（或另編 120×160 版，看畫質）。
  其他相機（Tiny2C 256×192 等）各自一個固定尺寸模型。
- 範圍保護（range guard）沿用現行 C++ 的後處理。
- 精度：預設 a16w8 或 fp32（看速度）；a8w8 掉約 1.6 階，視覺確認後再決定。
- 文件：README 三處 changelog、THIRD_PARTY_NOTICES 加 LiteRT（Apache-2.0）。

## 階段 2：之後
- 對齊網路編碼器上 NPU（PLAN_NPU_ALIGN.md）；AI 上色要拆圖或重訓成純卷積版。
- Snapdragon 手機：加 `litert-npu-runtime-qualcomm`。
