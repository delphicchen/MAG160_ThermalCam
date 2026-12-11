# PLAN: LibreTherm 電腦版（Windows + Linux）

2026-12-10 使用者：要電腦版上位機，搬移手機版功能，兼容 Windows / Linux。
2026-12-11 使用者：「繼續弄電腦版」→ 開始 D0（分支 `feature/desktop`，worktree `../mag160_thermalcam_desktop`）。

## 進度
- **D0（2026-12-11）**：`android2/desktop/`，獨立 Gradle 建置（不併進手機版的建置，手機版完全不受影響）。
  - 共用手機版原始碼原地編譯：Palettes、ImageOps、TemporalDenoise、DetailEnhance；
    `android/graphics/Rect.kt` 替身補 ImageOps 唯一用到的 Android 類別。
  - 回放 `.mgt`：播放（照時間戳、0.25–4×、循環）、逐幀、拖曳；色盤、γ、自動 / 手動範圍、降噪、DDE、
    平滑 ×4；最高 / 最低 / 中心標記、游標讀溫、點選固定測點；色條；設定記憶；三種語言（跟系統）。
  - `--snapshot` 無視窗繪圖（給驗證和腳本用）。
  - 打包：Linux tar.gz（67 MB，jpackage app image）、Windows 免安裝 zip（69 MB，Linux 的 jlink 用
    Windows JDK 的 jmods 做執行環境）。JDK 用 Temurin 21.0.13.1（兩平台同版）。
  - 2026-12-11 `.bat` 換成 `LibreTherm.exe`（C 啟動器，MinGW，無主控台視窗、有圖示）：zip 裡就地執行；
    另出**單一 exe**（70 MB）＝啟動器＋app zip＋48 位元組尾標，第一次啟動解壓到
    `%LOCALAPPDATA%\LibreTherm\app\<版本>-<hash>\`（Wine 約 4 秒，之後約 1 秒），新版會刪舊版資料夾。
    zip 讀取用 miniz（MIT，授權放 `legal/`）。Wine 測過：兩種版型、參數與結束碼傳遞、舊版清除。
  - 驗證：Linux 視窗版開檔、繪圖、讀數正常；Windows 版在 Wine（Docker）裡無視窗繪圖讀數與 Linux 相同，
    視窗版也能開。點擊 / 播放沒有自動測（這台沒有模擬輸入的工具），**要你在 Windows 實機測**。

- **即時來源框架（2026-12-11）**：不靠廠商 SDK、不用裝驅動。
  - 原生函式庫 `native/uvcraw*`：Linux 用 V4L2、Windows 用 Media Foundation（系統內建 UVC 驅動，
    關掉轉換器拿原始位元組）。Windows DLL 在 Docker 的 MinGW-w64 交叉編譯，只依賴系統 DLL；兩個平台的
    函式庫都打包進 jar，執行時解到使用者快取資料夾。
  - `LiveSource`：`UvcSource`（Tiny1C/1B 256×384、Tiny2C 256×386 依解析度辨認，溫度列的解法照手機版；
    其他鏡頭當「亮度＝溫度」測試用）、`ReplaySource`（.mgt 當即時來源）。
  - 即時畫面：側欄「尋找熱像儀」→ 點選連線；底部錄影列（fps、錄影 / 停止、資料夾）。錄影每一幀都寫進
    `.mgt`（`MgtWriter`，和手機同格式），預設存到 `Videos/LibreTherm`。
  - 測試用參數：`--camera <# | file.mgt>` 啟動就連線；`--live-snapshot` 無視窗抓幀（可同時錄影）。
  - 驗證：Linux 內建鏡頭（V4L2 YUYV 640×360）收幀正常；回放→錄影→讀回數值一致；Linux 視窗截圖
    （Docker Xvfb）即時畫面與錄影列正常；Windows 版在 Wine 裡 DLL 載入、MF 列舉不當機、回放錄影讀回與
    Linux 相同。**Tiny 機種、Windows 實機鏡頭都沒測過**（這台沒接熱像儀，Wine 沒有鏡頭）。
  - 還沒做：Tiny 的指令（FFC、發射率、增益）——模組會自己做 FFC，發射率先固定 0.95 寫進檔頭。
    Tiny2C 選 256×386 是否就會輸出溫度列（手機版是 SDK 設 YUYV_AND_TEMP_OUTPUT）待實機確認。
  - ~~下一步：HIK 4117 走系統 UVC 驅動 + 擴充單元控制，Windows 不用 Zadig；MAG160 等 SDK。~~
    後來改了：HIK 編譯手機的 `Hik4117Source.kt` 接 libusb（見 B4，Windows 要 Zadig）；MAG160 拿不到
    電腦版 SDK，改用模擬器跑手機的 arm64 原廠 SDK（`PLAN_MAG160_WRAPPER.md`）。

## 結論
- 影像處理與 AI（超分、補幀、降噪、DDE、色盤）可以做到**比手機好**：電腦 GPU 可即時跑大模型。
- 最大的卡點是 **MAG160 的原廠 SDK**：手機版用的 arm64 `libcoresdk.so` 來自 Elo Touch 2020 年體溫篩檢機的
  Android SDK（內含 Magnity coresdk，見 `android2/lib/README.md`；MAG-Mx APK 裡只有 32 位元版），電腦上不能用。電腦版要嘛向 Magnity 要 Windows / Linux SDK，要嘛走我們自己逆向的
  管線（`magcam.py` / git `fe26271`），後者每次 FFC 後溫度會漂（當初在手機上移除的原因）。
- 可見光融合要另外固定一顆 USB 鏡頭並重新校正；電腦鏡頭讀不到對焦距離，只靠 AI 影像測距。

## 視窗框架：建議 Kotlin + Compose Desktop，不用 Qt

| | Compose Desktop（建議） | PySide6（Qt / Python） | Qt C++ |
|---|---|---|---|
| 手機版程式沿用 | pipeline 約 1,700 行原封不動；ViewModel 的流程邏輯可抽出共用 | 全部改寫成 Python | 全部改寫成 C++ |
| 之後手機版的更新 | 共用部分改一次兩邊都有 | 每次做兩遍 | 每次做兩遍 |
| C++ / ncnn | 同一份 `cpp/*.cpp` 走 JNI | 另寫 Python 綁定，或用 ncnn 的 pip 版 | 直接用 |
| 在這台 Linux 上出 Windows 版 | JAR 跨平台，只有小 DLL 用 MinGW 交叉編譯 | Docker + Wine + PyInstaller（有現成流程） | 要 MXE 交叉編 Qt，最麻煩 |
| 介面元件 | 夠用（影像為主、疊圖、選單、對話框） | 最成熟（停駐視窗、表格、圖表） | 最成熟 |
| 你自己改 | Kotlin，要靠我 | 你熟 | 難 |
| 安裝檔大小（估） | 約 100 MB（含 JRE） | 約 150–300 MB（含 onnxruntime / OpenCV） | 約 60 MB |

- **選 Compose 的主因**：這個 App 的價值在 pipeline 和流程邏輯（AI 對齊閉迴路、range guard、補幀排程…），
  而它們還在快速演進。共用同一份程式，手機修一次電腦就有；用 Qt 等於永遠維護兩套。
- **什麼情況改選 PySide6**：如果你想自己動手改電腦版，或只要「MAG160 看畫面＋測溫＋錄影」這種
  精簡版。repo 的 `viewer.py`（約 830 行，自有管線）已經能在 Linux 上跑 MAG160，起步最快。
- Qt C++ 不建議：全部重寫，在 Linux 上交叉編 Windows 版最麻煩，你也不好改。

## 架構

```
android2/
  app/            手機版（D0 不動，只讀它的原始碼）
  desktop/        新：Compose Desktop App（同一個 Gradle 專案的 JVM 模組）
    src/          Main.kt、主視窗、設定、各熱像儀 Source（JNA / libusb）
    native/       桌面版 CMake：同一份 app/src/main/cpp/*.cpp → .so / .dll
```
- **共用 pipeline**：`desktop` 用 Gradle `srcDir` 引用 `app/.../pipeline/` 裡不依賴 Android 的檔案
  （Fusion、FusionCalibration、ImageOps、Palettes、TemporalDenoise、FrameInterp、DetailEnhance），
  用 include 清單挑檔，不搬檔、不改手機建置。
- **共用流程邏輯（S1）**：`ViewerViewModel`（3,331 行，28 個 Android import）裡和平台無關的部分
  抽成 `ThermalCore`，平台相關的經介面注入：`Prefs`、`ThermalSource`、`RgbSource`、`Assets`、`Log`。
  這一步會動到手機版，排在 feature 分支合進 main 之後，並要手機回歸測試。
- **原生**：`cpp/*.cpp` 目前用 AAssetManager 和 android/log。加一個小的 `asset_io.h`：Android 讀
  asset，桌面讀檔；log 也同樣包一層。兩邊編同一份 .cpp。
  ncnn 用官方 Linux 版，Windows 版用 MinGW 從原始碼編（含 Vulkan）；ncnn 執行時動態載入
  `vulkan-1.dll` / `libvulkan.so`，沒有 Vulkan 就退回 CPU。
- **畫面**：每幀把 ARGB 填進一張 Skia Bitmap 再畫；640×480 × 30 fps 綽綽有餘。

## 各熱像儀在電腦上

| 機種 | 手機版怎麼接 | 電腦版做法 | 狀態 |
|---|---|---|---|
| MAG160 | 原廠 `libcoresdk.so`（Android ARM） | A：Magnity 的 Windows / Linux SDK（JNA）；B：自有管線（`magcam.py` / `fe26271` 的 Kotlin 版，libusb） | **要你向 Magnity 索取電腦版 SDK**；沒有就走 B，FFC 後會漂 |
| Tiny1C / Tiny1B | 廠商 Android AAR | 廠商 `SDK/Win_Linux/AC010_256_SDK_V2.0.2`（JNA） | SDK 在手上，內容待拆 |
| Tiny2C | 廠商 Android AAR（ac020） | 要找電腦版 SDK | 待查 |
| HIK 4117 | 我們自己寫的 USB 協定（1,285 行） | 同一份協定改走 libusb，大多可沿用 | Windows 要用 Zadig 換驅動 |
| 高德 MobIR 2S | 廠商 Android AAR | 沒有電腦版 SDK | 不排 |

- Windows 上凡是走 libusb 的機種，都要先用 Zadig 換成 WinUSB 驅動；換了之後原廠 Windows 軟體就
  不能用那台，要換回去。安裝說明要寫清楚。Linux 用 udev 規則（repo 已有 `99-magnity-thermal.rules`）。

## 打包（全部在這台 Linux 上做，不用 GitHub Actions）
- **Linux**：`jpackage` 出 `.deb` 和 tar.gz。
- **Windows**：免安裝 zip。
  - JRE：用 Linux 的 `jlink` 配 Windows JDK 的 jmods（同版本）做出 Windows 執行環境。
  - Compose 的 skiko 用 Windows 版 jar；原生 DLL 用 MinGW-w64 交叉編譯。
  - 啟動器：小的 `.exe`（MinGW 編）或 `.bat`。
  - 先用 Wine 跑冒煙測試，實際測試在你的 Windows 電腦上。

## 階段

| 階段 | 內容 | 驗收 |
|---|---|---|
| D0 | 骨架：`desktop` 模組、共用 pipeline、主視窗、**回放手機錄的檔案**（不需熱像儀、不需 SDK） | Linux 和 Windows 都能開檔、換色盤、看點溫 |
| D1 | MAG160 即時影像：A 或 B 路線 | 兩個系統都能接 MAG160 即時看、測溫、FFC |
| D2 | 原生庫：超分（可選 v6 / v7 / 大模型）、補幀、降噪；GPU 選擇 | 獨顯或內顯上即時跑，沒 GPU 自動退 CPU |
| D3 | 錄影 / 回放、截圖；分析工具：剖面線、直方圖、多 ROI、CSV 匯出 | 電腦版強項，比手機好用 |
| S1 | 抽 `ThermalCore`，手機與電腦共用流程邏輯 | 手機回歸測試通過 |
| D4 | 其他熱像儀（依你手上的機器排序） | |
| D5 | 可見光融合：USB 鏡頭擷取、校正精靈、AI 對齊、AI 上色、影像測距 | |

- D0 先做「回放」是刻意的：不卡 SDK，就能把框架、共用 pipeline、兩個系統的打包全部跑通。
- D2 進度（2026-12-11）：超分完成第一版。手機的 v6 模型、ncnn 從原始碼編（Vulkan，執行時才載入 Vulkan loader），Linux `libltsr.so` / Windows `ltsr.dll`；range guard 和手機共用 `sr_core.h`。「自動」：有獨顯用獨顯，只有內顯就和 CPU 各量一次取快的（UHD 620：GPU 220 ms、CPU 93 ms）；llvmpipe 這類軟體 Vulkan 不列。Windows（Wine，CPU）輸出和 Linux 逐點相同。補幀、v7、AI 降噪還沒做。

## 風險
- MAG160 電腦版 SDK 拿不到 → 走自有管線，溫度精度不如手機版。
- Zadig 換驅動會影響原廠軟體，要寫清楚怎麼換回。
- Compose Desktop 的停駐視窗、表格等進階元件較少，分析工具介面要自己刻。
- Windows 版主要靠你實測，我這邊只能用 Wine 冒煙。

## 使用者決定（2026-12-11）
1. **熱像儀：除了高德 MobIR，全部支援**：MAG160、Tiny1C / Tiny1B、Tiny2C、HIK 4117。
2. ~~**MAG160 走 A**：使用者應該拿得到 Magnity 的電腦版 SDK~~ → 原廠已不維護、拿不到電腦版 SDK，
   改為模擬器執行手機的 arm64 SDK（magbridge，`PLAN_MAG160_WRAPPER.md`），Linux 已實機串流。
3. 分支 `feature/desktop`（從 main 開，獨立 worktree）。

## 熱像儀的電腦版 SDK 盤點（2026-12-11）
| 機種 | 電腦版 | 做法 |
|---|---|---|
| MAG160 | 等 Magnity 的 SDK | 拿到後依它的介面（多半是 DLL / .so）用 JNA 接 |
| Tiny1C / Tiny1B | `Tiny1C-SDK.zip` 的 `AC010_256_SDK_V2.0.2`：Windows x64 DLL、Linux x86-64 .so（libiruvc / libircmd / libirparse / libirtemp / libirprocess），和手機用的是同一套 IRUVC | JNA 呼叫 C 介面；廠商函式庫不進 git，打包時從 SDK 取出 |
| Tiny2C | 手邊只有 Android AAR（AC020） | **要找電腦版 SDK** |
| HIK 4117 | 我們自己的 USB 協定 | 改走 libusb（Windows 要 Zadig 換 WinUSB） |

順序：先做即時來源的共用框架（`LiveSource` 介面、即時畫面、錄成 .mgt），用「把 .mgt 當成即時來源」在這台
電腦上測；再接 Tiny1C、HIK；MAG160 等 SDK；Tiny2C 等找到 SDK。熱像儀都要你在自己的電腦上接實機測。

## 第二批（2026-12-11 起，使用者：「先做 2 3 4 5」，能用 Colab 就別本地跑）

| 步 | 內容 | 做法 | 驗收（本機能測的） |
|---|---|---|---|
| B1 | 拍照 PNG、ROI 框、發射率 | 拍照：目前畫面（含標記）存 PNG，旁邊存單幀 `.mgt`，Ctrl+S；ROI：拖框，多個，各自平均 / 最高 / 最低；發射率：**主機端換算**（8–14 µm 波段輻射，含反射溫度），不對模組或 SDK 下寫入指令 | 截圖、單元檢查換算公式（ε=1 不變、來回換算一致） |
| B2 | 補幀 ×2、v7 超分 | 補幀：編譯手機的 `FrameInterp.kt`；v7：在 **Colab** 用 `export_onnx.py --arch burst` + pnnx 轉 ncnn、`verify_ncnn.py` 對照 PyTorch；介面選 v6 / v7 | ncnn 和 PyTorch 差 < 1.5 階；兩種模型在 Linux / Wine 跑得起來 |
| B3 | 分析工具 | 剖面線（拖一條線，下方畫溫度曲線）、直方圖、多 ROI 表、CSV 匯出（整幀溫度矩陣；錄影的 ROI / 測點時間序列） | CSV 讀回和畫面讀數一致 |
| B4 | HIK 4117 | ~~影像走系統 UVC，指令走 UVC 擴充單元~~ → 改為**直接編譯手機的 `Hik4117Source.kt`**，底下用 Android USB 類別的替身接 libusb（`native/usb/`）：兩代韌體、串流測試、FRMI 解析全部沿用，不另寫一份協定。代價：Windows 要 Zadig 換 WinUSB（同 MAG160），Linux 用時暫時卸下 uvcvideo | 只能編譯和 Wine 冒煙；實機要使用者測 |

### 第二批進度（2026-12-11）

- **B1/B3 完成**：拍照（PNG + 單幀 .mgt，Ctrl+S）、工具（測點 / 框 ×8 / 剖面線）、圖表（直方圖、剖面）、整幀 CSV、整段錄影讀數 CSV；發射率在主機端換算（8–14 µm 波段輻射 + 反射溫度），錄影存原始讀值和原本的 ε。`--export-test` 在 Linux 和 Wine 結果一致。
- **B2 完成**：v7 在 Colab 轉 ncnn（`verify_ncnn` PASS：最大差 0.21 階；本機 160×120 / 120×160 / 256×192 都 ≤ 0.24 階），放 `desktop/models/sr/`；介面可選 v6 / v7。補幀：手機的 `frame_interp.cpp` 編進 ltsr，test_blob 一幀 10 ms（Wine 15 ms），中間幀落在前後兩幀之間。
- **B4 程式完成、未實測**：手機的 `ThermalSources` 拆成獨立檔（手機編譯通過）；電腦版編譯手機的 `ThermalSource.kt`、`Hik4117Source.kt`。libusb 重組的描述元和核心 `/sys` 的原始描述元逐位元組相同（本機 7 個裝置）；手機的 HIK 描述元解析在筆電鏡頭上正確找到 XU 3、4 和 MJPEG/YUY2 格式。Windows `ltusb.dll` 在 Wine 能載入。
- MAG160 的 INFO 多了 ε 和環境溫度（`MAG_GetFixPara`，唯讀），要等相機插回才驗得到。

- MAG160 的發射率：magbridge 只用讀取類函式，所以基準 ε 用 `MAG_GetFixPara` 讀出來，換算在主機端做。
- 每一步做完在本機 commit，不推送。

### 第三批（2026-12-11）：旋轉、AUTO γ、新圖示

- **旋轉 / 鏡像**：`Look.rotation`（0/90/180/270 順時針）、`Look.mirror`，順序同手機的 `orient`（先轉再鏡像，
  `ImageOps.rotate` / `flipHorizontal` 共用）。在 Renderer 一開頭套用，讀數、標記、拍照、CSV 都用轉過的格子；
  方向改變時降噪 / DDE / SR 歷史重來、標記清掉。設定依來源各記一份（`rotation@file`、`rotation@cam:<名稱>`，
  手機也是每台熱像儀各記鏡像）。錄影照畫面方向存（手機的 .mgt 存的就是轉過的格子），錄影中鎖住。
  驗證：`--export-test` 在 0° / 90°+鏡像 / 270° 下，整幀 CSV 和單幀 .mgt 與 numpy 直接轉向逐點相同；
  `--live-snapshot` 錄影 90°+鏡像與來源逐點相同。
- **AUTO γ**：照手機 `updateAutoGamma`（中位數對到中間色，m 限 0.25…0.71，τ 1 s 平滑、0.05 一階），換來源時直接跳到目標值。
  色條、直方圖、拍照的色條都用實際的 γ（`Rendered.gamma`）。驗證：手機那張手掌檔算出 γ 2.00，和公式一致。
- **圖示**：使用者給的兩張 2048 px 原圖放 `art/`，`art/make_icons.py` 產生手機 adaptive icon 前景（方框內部，
  外圍用擬合的底色漸層補滿）和電腦版 `icon.png` / `LibreTherm.ico`（整個圓角方框，外面透明）。
- 側欄新區塊沒截到圖（測試環境捲不到那裡），要使用者在視窗裡看。

### S1 第一步（2026-12-11）：手機和電腦共用的純 Kotlin 部分

- `media/MgtFormat.kt`：`.mgt` 的格式、讀（`Reader`）、寫（`Sink`），只用 FileChannel。手機的 `ThermalStream` 只剩
  MediaStore / SAF 的部分；電腦的 `MgtFile` / `MgtWriter` 只剩開檔。
- `pipeline/AutoDisplay.kt`：`RangeGlide`（自動範圍 0.4 s 平滑，手機傳入目前顯示的範圍當起點，行為不變）、
  `AutoGamma`（手機原本的 `updateAutoGamma`）。
- `ImageOps.orient` / `orientedSize`：手機原本的 `orient`。
- 電腦版因此多了手機即時畫面的範圍平滑（回放仍是每幀自己的範圍，和手機回放一樣）。
- 驗證：手機 `compileDebugKotlin`、`assembleDebug` 通過；電腦版 `--export-test` 三種方向的 CSV、補幀 PNG、AUTO γ 拍照
  和抽出前逐位元組相同，單幀 .mgt 只差存檔當下的時間戳；錄影 90°+鏡像逐點正確。手機要實機回歸（2.17-test2）。
- 第二步（還沒做）：整條處理順序（降噪 → 範圍 → DDE → γ → 超分歷史）抽成共用類別，手機的執行緒、NPU、融合不動。

## 第四批：版面改版與流暢度（2026-12-11，使用者回饋）

回饋：版面太複雜；顯示 15 fps 但不流暢；補幀沒作用；畫面不隨視窗縮放；高低溫要在畫面旁邊；要能選繁中／簡中／英文。

查到的原因（i5-8250U + UHD 620 筆電）：
- 超分太慢：CPU 跑 v6 106 ms、v7 240 ms；內顯更慢（v6 231 ms）。相機 15 fps 只給 67 ms，畫面實際只有 5～9 fps，「15 fps」是相機的幀率。
- ncnn CPU 執行緒：7 緒反而比 2 緒慢（160×120 太小，分不開）。2 緒：v6l 39 ms、v6m 74、v6 106。
- 補幀要求「連續兩幀」，超分慢時一定掉幀，所以從來沒有補過；補幀還和超分擠同一條執行緒。

改法：
1. 超分「自動」畫質：從最輕的模型往上量，挑在幀時間 75% 內跑得完的最清晰模型（v6 輕 → v6 中 → v6 → v7），量一次記住；CPU 執行緒數也量一次挑最快的。手動仍可選 v7 / v6 / v6 中 / v6 輕。手機的 v6 中、v6 輕模型一起打包。
2. 補幀：改成兩段管線（算圖、補幀各一條執行緒），不再要求連續幀，用實際到幀間隔排程；狀態列顯示相機 fps 和實際顯示 fps。
3. 版面：上方工具列（開啟、熱像儀、工具、色盤、超分、補幀、拍照、錄影、FFC、側欄開關）；畫面下方一條讀數列（最高、最低、中心、測點、游標、各框）；側欄分頁「顯示／量測／畫質／設定」，可以收起來；可選「保持比例／填滿視窗」；記住視窗大小。
4. 語言：設定頁可選「跟隨系統／繁體中文／简体中文／English」，即時切換。
