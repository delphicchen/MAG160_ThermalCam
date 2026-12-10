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

### 階段 0 結果（test13，2026-12-10，MT6989 / Android 36）
- NeuroPilot 載得到：LiteRT 回報 [NPU, CPU]，側載 APK 可用，手機端即時編譯可行。
- 三個模型在禁止退回 CPU 時都「Failed to compile model」：圖尾的 clamp(0,1) 變成
  RELU_0_TO_1，不在 MediaTek 編譯外掛的支援清單（LiteRT `vendors/mediatek/compiler/
  compiler_plugin.cc` kSupportedOps）。
- fp32 允許退回 CPU：建立 768 ms、中位 12.0 ms（ncnn Vulkan 40.4 ms，3.4 倍快），和 CPU fp32
  差 mean 0.02 / max 0.2 階（NPU 跑 fp16）。LiteRT CPU fp32 428 ms，所以 12 ms 確實在 NPU。
- 修正：模型拿掉 clamp（App 的後處理本來就夾 + range guard），另出直式 120×160 模型。

## 階段 1：接上畫面路徑（階段 0 成功才做）
- SR 執行緒：NPU 優先，失敗自動退回 ncnn；debug 顯示與 dump 記錄走哪條路、耗時。
- 尺寸：MAG160 橫 160×120；直式轉置後送同一個模型（或另編 120×160 版，看畫質）。
  其他相機（Tiny2C 256×192 等）各自一個固定尺寸模型。
- 範圍保護（range guard）沿用現行 C++ 的後處理。
- 精度：預設 a16w8 或 fp32（看速度）；a8w8 掉約 1.6 階，視覺確認後再決定。
- 文件：README 三處 changelog、THIRD_PARTY_NOTICES 加 LiteRT（Apache-2.0）。

### 階段 1 實作（test14）
- `LiteRtSr.kt`：行程內共用的 LiteRT 環境；每個畫面形狀（160×120、120×160）編譯一次、整個
  行程保留（轉向不重編）；允許少數運算退回 CPU。
- `NcnnUpscaler`：`open(..., useNpu)`，只對內建 full 模型；ncnn 照樣載入當退路。每個形狀
  第一次用時在合成畫面上自我檢查：和 ncnn 差 ≤ 1.5 階、耗時 ≤ ncnn 的 0.9 倍，否則不用。
  執行中 NPU 出錯就永久改回 ncnn。正規化、range guard、色盤仍走同一份 C++
  （`nativePrepNhwc` / `nativePost`，和 `nativeRun` 共用 helper）。
- 標籤：除錯資訊與載入提示顯示「SR NPU」；速度測試列出 App 的 NPU 判定（`LiteRtSr.verdicts`）
  並在禁止退回 CPU 下重測新模型（含直式）。
- 尚未：README changelog（正式版時）；使用者挑 medium / lite 時仍走 ncnn。

## 階段 2：Snapdragon NPU（2026-12-10 開工）
使用者決定（memory snapdragon-npu-decision）：接受 Qualcomm AI Stack License、同一個 APK、
8 Gen 2 以後（SM8550 v73、SM8650 v75、SM8750 v79、SM8845 / SM8850 v81）、有一支驍龍手機可測。

- **授權**：QAIRT 函式庫只能「包在 App 裡、object code」散布，不得單獨散布 → 不進 git。
  `tools/qnn_prepare.py libs` 在編譯前抓進 `app/qnn/`（.gitignore）；`gradle` 有這個資料夾
  才打包，沒有就和以前一樣（只有聯發科 NPU）。
- **預先編譯（AOT）**：手機上編譯要 90 MB 的 `libQnnHtpPrepare.so`，不採用。
  `qnn_prepare.py models` 用 `ai-edge-litert-sdk-qualcomm`（QAIRT 2.52.0.261104，和 LiteRT
  2.4.1 配對）在電腦上逐 SoC 編好 → `assets/npu/qnn/<name>_<SOC>.tflite`。
- **打包**：`libQnnHtp.so`、`libQnnSystem.so`、各代 `Stub`（ARM）與 `Skel`（Hexagon DSP，
  `keepDebugSymbols` 不 strip）。LiteRT 的高通 dispatch 改名 `libqc_litert_dispatch.so`：
  LiteRT 會在目錄裡遞迴找 `libLiteRtDispatch*`，和聯發科的放同一目錄時載入哪個不一定。
- **執行期**（`LiteRtSr.kt`）：`Build.SOC_MANUFACTURER` 判斷廠商。高通手機在
  `noBackupFilesDir/litert_qualcomm/` 建連結（dispatch 用原名＋`libQnn*`），當 dispatch 目錄；
  `ADSP_LIBRARY_PATH` 指向 native lib 目錄讓 DSP 找到 Skel。模型取 `Build.SOC_MODEL` 那份，
  沒有就走 ncnn。效能模式 `SUSTAINED_HIGH_PERFORMANCE`。聯發科路徑完全不變。
- **速度測試**：高通手機跑 AOT 模型（fp32 橫 / 直），並比 DEFAULT / SUSTAINED / BURST。
- 尚未：v7 的 AOT（v7 選定後一起編）；SM8635（8s Gen 3）等非 AOT 清單上的同代晶片。

## 之後
- 對齊網路編碼器上 NPU（PLAN_NPU_ALIGN.md）；AI 上色要拆圖或重訓成純卷積版。
