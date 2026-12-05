# MagViewer 2.15 計畫（2026-12-05）

基準：2.14（`35d30c5`）。三段，依序做、每段編譯一次。PLAN_OPTIMIZATION.md 的錯誤項
（移除 libirutils AAR、withMutableSnapshot、P0.3、「163 行重複取樣」）不做。

## A. 低風險優化（PLAN_OPTIMIZATION 第 1 組）

- [x] A1 錄影不再卡 sr-render：`recorder` / `thermalWriter` 改 `@Volatile`，`feedRecorder`
      不拿 `recLock`；.mgt 溫度幀改丟獨立單執行緒 `thermalExec`（保序、積壓 > 50 幀就丟），
      影片幀照舊丟 `recExec`（忙就略過）；`stopRecording` 把 `r.stop()` / `t.close()` 排進各自的
      executor，保證排在已送出的寫入之後，不再需要 `recLock`。
- [x] A2 多幀 SR 歷史重設：`TemporalDenoise.lastSceneCut`（自動快門 / 場景跳變）→
      `srHistoryReset = true`；`pushHistory` 的 key 加入 `detailEnhance`。
      限制：時間降噪關閉時沒有場景跳變偵測。
- [x] A3 刪除與 `thermal_160x120_fp16` 位元相同的 `assets/model/thermal_120x160_fp16.{param,bin}`
      （`NcnnUpscaler.assetFor` 本來就 fallback 到 160x120）；改 `assets/model/README.md`。
- [x] A4 `packaging.jniLibs.excludes` 排除 `libcpucl.so`、`libhcl.so`（AC020 AAR 內的華為 NPU
      庫，沒有任何 .so 引用）。
- [x] A5 `Anime4kGpu` 拿掉內部 `anime4k-gl` 執行緒：EGL context 直接綁在呼叫端（sr-render，
      建立 / 呼叫 / 關閉都在這條）。
- [x] A6 取幀迴圈事件驅動：`ThermalSource.frameSignal`（CONFLATED channel），各 source 出幀時
      `post()`；迴圈 `await(1000)` 取代 `delay(4)`（沒有 signal 的 source 照舊輪詢）。
- [x] A7 背景省電：App 不可見且沒在錄影時，迴圈不做 Stage A/B（不跑 SR / 補幀），回前景時
      `rangeSnap` + 重設時間濾波與 SR 歷史；AF 狀態同步只在可見時跑。
- [x] A8 `frame_interp.cpp`：工作區（金字塔、梯度、累加、flow、列表）跨幀重用；warp 改用
      常駐 worker pool，不再每幀建 3 條 `std::thread`。

## B. Tiny1 / Tiny2C 增益（高 / 低 / 自動）

- [x] B1 `ThermalSource`：`gainSpan(Gain): ClosedFloatingPointRange<Float>?`（null = 不支援）、
      `setGain(Gain): Boolean`。
      - Tiny1C/1B：`IRCMD.setPropTPDParams(TPD_PROP_GAIN_SEL, GAIN_SEL_HIGH/LOW)`（IRUVC 範例
        `PopupCalibration`）；範圍 −20…150 / 0…550 °C（範例防灼燒門檻 150 / 550）。
      - Tiny2C：`IrcmdEngine.basicGainSet(HIGH_GAIN/LOW_GAIN)`；範圍 −15…150 / 0…550 °C。
      - 溫度換算兩種增益都是 1/64 K，不用改。
- [x] B2 ViewModel：`gainMode`（HIGH / LOW / AUTO，依相機種類存 `gain_mode@<kind>`），
      `gainNow`（相機目前的增益）。連線後套用。切換在 IO 執行緒，完成後重設時間濾波、
      SR 歷史、`rangeSnap`。手動範圍滑桿的 domain 跟著目前增益的範圍走。
- [x] B3 自動增益（自己實作，與 InfiRay SDK `autoGainSwitch` 同參數）：高→低：≥ 10 % 像素
      > 130 °C 持續 5 s；低→高：≥ 95 % 像素 < 110 °C 持續 5 s；切換後 7 s 內不再判斷。
- [x] B4 UI：畫面頂端（影像上方、狀態列下方的空白）一列小晶片「增益 高 −20…150 °C ▾」，
      只在相機支援增益時出現；點開下拉：高增益 / 低增益 / 自動增益，各列顯示溫度範圍；
      自動模式時晶片顯示「自動·高」等。字串 en / zh-TW / zh-CN。

## C. 高德 MobIR 2S（ZX05A_2S）

SDK：`高德魔热MobIR 2S - sdk.rar` → `ZM11A_ANDROID_SDK/app/libs/`。只需要
`zm04c_v2.0.24_20251114_release.aar`（`com.guide.zm04c.*`，無其他 AAR 依賴；arm64：
`libguide_sdk_zm04c.so`、`libusb1.0.so`、`libyuv.so`）。高階封裝 `GuideInterface`（lib_temp）
對 ZX05A 只是轉呼叫 `ZX05AGuideInterfaceProxy`，流程照它：

1. `UsbManager.openDevice` → `setUsbFileDescriptor(fd)`
2. `createModuleInstance(EnumInitType.MODE_ASIC_Y16_2)` → handle（0 = 失敗）
3. `registerImgCallBack(handle, cb, ByteArray(0), 1f)`；`cb.ImageCallBack(DataOutputIr, param)`
   給 `y16Data`（256×192）
4. 溫度：`measureTempMatrix(handle, y16, 0, 0, w, h, FloatArray)`（°C）
5. 量程：`setMeasureRange(handle, EnumITARange.ordinal)`：0 人體、1 工業低溫、2 工業高溫
   （ZX05A2SConfig 支援 2/0/1）→ 高增益 = 工業低溫、低增益 = 工業高溫
6. 快門 `setMeasureParams(handle, SHUTTER_NOW, "")`；發射率 `setMeasureParamsFloat(SET_EMISS, e)`
7. 收尾 `pauseCallBack` / `destroyModuleInstance(handle)`

辨識：USB 產品名 `"MoblR 2S"`（SDK 原文，小寫 L）/ `"MobIR 2S"`，VID 0x4206（PID 0x3702…0x3708
在 SDK 的 `USBIrDeviceManager` 清單內）。

- [x] C1 `libs/guide/zm04c_v2.0.24_20251114_release.aar` + gradle；`libyuv.so` 若與其他 AAR 撞名
      加 pickFirst。
- [x] C2 `MobirSource`（kind `"mobir2s"`）：上面流程、`frameSignal`、`diag()`、增益 = 量程。
- [x] C3 `ThermalSources`：`isKnown` / `label` / `forDevice`；`device_filter.xml` 加 VID 0x4206；
      連線顯示名稱。
- [x] C4 README ×3（支援相機、致謝列入 Guide Sensmart SDK）。

未確認（要實機）：MobIR 2S 的實際 PID、量程溫度範圍（暫列 −20…150 / −20…400 °C）、
Y16 回呼的方向（SDK 的 rotate 參數；先用 270 = 範例預設）。

## D. 主畫面調整（使用者 2026-12-05 第二輪）

- [x] D1 fps 移到讀數列右側（與 ε、融合距離同一欄，三行內不撐高讀數列）；右下角原本的
      `120×160 → 480×640 · fps` 改成超分模式按鈕「熱成像超分 ▾」：熱成像超分 / Anime4K /
      雙三次 / 原始解析度，各列顯示輸出尺寸；裝了多種模型大小時，大小選擇也在這個選單。
      預設改為熱成像超分（`upscaler` 預設 NCNN；沒有對應模型時照舊退回 Anime4K）。
      選單裡的放大演算法、模型大小、顯示解析度移除；模型下載 / 匯入留在選單。
      通知（拍照、增益…）改成浮在影像底部。
- [x] D2 簡中 FFC → 打档刷新（按鈕 + 完成 / 失敗狀態；`labels.xml` 模式，其他語言照舊 FFC）。
- [x] D3 選單新增「溫度數值更新頻率」：即時 / 4 / 2 / 1 Hz（`readout_hz`）。只影響畫面上
      MIN / MAX / CTR / ROI 的數字（讀數列與影像標籤）；標記位置每幀移動，拍照錄影不變。
      新放 SPOT / ROI 時立即更新。
- [x] D4（2.15.1）補幀開啟時幀率分兩行：`IR`（熱像）/ `MEMC`（含補出的幀，`displayFps`），
      三種語言都用英文；簡中選單「插帧」→「补帧」。
- [x] D5 暫停 / 拍照 / 錄影改成繪製圖示（固定寬度）；接 MobIR 2S / 2T 時 FFC 右邊多一顆
      「AF」：zm04c `setImageParamsInt(AUTO_FOCUS=16, 0)`（SDK 範例走 lib_temp 封裝，ZX05A 的
      影像參數全被改成 SET_ROTATION，範例的點畫面對焦其實沒送到相機）。diag 顯示 af ret。
- [x] D6（2.15.2）自動對焦（選單，預設開）：連線後畫面靜止 1 s 對焦一次；之後 8×8 區塊均值
      與上次對焦的畫面差 > 15 % 溫度跨度、且靜止 1 s、距上次 AF ≥ 4 s 時再對焦；每次 AF 後
      2.5 s 不判斷。2S 低增益量程 2 → 3（`ZX05A2SConfig` 只列 1 / 3）；2S focalPx 577.4
      （7 mm、25°），2T 照舊 240.7。待實機：AF 回傳值、自動對焦門檻、量程 3 的實際範圍。
- [x] D7（未發版）官方 App 的 2S 量程：−20～150 °C / 100～600 °C / 自動切換 → 低增益範圍
      改 100…600 °C。2T 的 SDK 設定只有 0 人體 / 1 工業低溫 → 2T 不顯示增益晶片、固定 1。
      （2.15.3 發版）
- [x] D8（2.15.4）SPOT 讀數變開關：開啟後點畫面才放 SPOT、拖曳才放 ROI；關閉時觸碰畫面
      不做事。.mgt 回放照舊一點就量。
- [x] D9（2.15.4）回放套用即時畫面的時間降噪 + 超分（`render()` 加 `lut` 參數，回放用自己的
      γ；`renderForPlayback` 在 sr-render 執行緒算、回傳獨立 Bitmap）。下一幀接續濾波，其他跳轉
      先跑前 8 幀；讀數仍是原始值。回放開著且沒錄影時，即時迴圈不做 Stage A/B。
- [x] D10（2.15.4）音量鍵手動對焦（MobIR）：上 = 往遠、下 = 往近；單按 AF_FINE_*，按住重複
      AF_NEAR/FAR；通知顯示 GET_AF_CURRENT_POS。原生 `setAFOperation(type)` 只在 MODE_TYPE == 4
      （MODE_ASIC_Y16_2，我們用的）時送 USB 指令，值被忽略（方向寫死在指令裡）。手動對焦也更新
      `afAt`，自動 AF 要等場景改變才會蓋掉。
- [x] D11（2.15.5）朋友實測 2.15.4：單按（AF_FINE_*，USB cmd 53）2S 不動；按住（AF_NEAR/FAR，
      cmd 52，按鍵重複 ~20 次/s）會動但衝過頭；位置永遠 0（原生 AF 指令表沒有讀位置）。
      → 音量鍵一律送大步，最快每 300 ms 一步；拿掉位置顯示。SUB/ADD_STEP（cmd 54）可能是更細
      的一格，也可能是改步距設定 — 使用者決定先不試。
- [x] D12（2.15.6）朋友 2S 用一陣子後畫面凍結：cb 照跑、每張相同、全畫面 31.80 °C（Δ 0.000），
      matrix ret=0。原生庫有「NUC 中不輸出」「等量程切換完成」等路徑，推測卡在裡面；成因未證實
      （AF 與自動快門撞在一起？）。→ MobirSource 偵測凍結（Y16 或溫度與上一張完全相同、或整張
      單一值）回報 `frozenSince`；迴圈在連線 / 切增益 8 s 後才算，凍 4 s 打檔、10 s 重連。
      送模組的指令加鎖一次一個（SDK 執行緒只 tryLock，免得等畫面的指令死結）。Debug 加 Y16
      min..max 與連續相同張數。
- [x] D13（2.15.7）原廠 App 正常、我們重插重裝都全平 → 反組譯 `GuideManager::setRange`：
      MODE_TYPE 4（MODE_ASIC_Y16_2）只收 0/1（其他回 −1 不送），與模組回報的現行量程
      （parseHotData，每幀在回呼前解析）相同就不送，不同送 USB cmd 5；updateStream 換量程時
      `isHigh = range != 0`。我們高增益送 1 = 100…600 °C 量程，低增益送 3 被拒。SDK demo 只對
      ZX11A 設量程，ZX05A 從不設。→ 高增益 0、低增益 1；2T 不送量程；凍結看門狗在低增益不動作
      （低於量程下限的場景可能真的讀成平的）。
- [x] D14（2.15.7）使用者：數值更新太快 → 選項改 2 / 1 / 0.5 Hz（拿掉即時、4 Hz），預設 1 Hz；
      存成週期 `readout_ms`（500 / 1000 / 2000），舊的 `readout_hz` 不再讀。
- [x] D15（2.15.7）朋友回饋：(1) 最高 / 最低點標記也照讀值頻率移動（用 `readingsOf` 那張的
      maxPos / minPos）；(2) App 鎖直式，橫拿時標籤是躺的 → 標籤依重力方向（OrientationEventListener，
      過 45° 再多 15° 才換邊、平放保持）旋轉並夾在畫面內；(3) 連著相機時 keepScreenOn。

## 驗證

`JAVA_HOME=/opt/android-studio/jbr ./gradlew :app:assembleDebug --offline`，每段一次。
實機：Tiny1/Tiny2C 切三種增益看讀值與範圍、自動切換；錄影 + .mgt 時 fps；退背景 CPU；
補幀 ×2 的 flow/warp ms；MobIR 2S 連線出圖。

## 狀態（2026-12-05）

A / B / C / D 全部完成，`assembleDebug` 通過。2.15 發版（versionCode 48，debug keystore 簽章，
與 2.14 相同）；AAR 依使用者決定 commit，rar / docx 由 `.gitignore` 擋下。
- APK 未壓縮內容 −3.3 MB（重複模型 + NPU 庫）；新增 Guide 庫 +1.6 MB。debug 增量打包
  檔案大小不會變，clean / release build 才看得到。
- `app/libs/guide/` 的 AAR：SDK 包裡沒有授權檔；「未經書面許可不得摘錄、複製、散布」只寫在
  說明文件（docx）的版權頁，管的是文件本身。AAR 沒明文允許也沒明文禁止 — 推上公開 repo
  前要使用者決定。docx / 原始 rar 不可進 repo。
- 待實機：上面「驗證」各項；MobIR 2S 的 USB 名稱/PID、量程範圍、Y16 方向（diag 有
  frame w×h、matrix ret、range ret 可看）。
