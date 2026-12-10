# PLAN: MagViewer 電腦版（Windows + Linux）

2026-12-10 使用者：要電腦版上位機，搬移手機版功能，兼容 Windows / Linux。
本檔是計畫，尚未動工。

## 結論（評估）
- 影像處理與 AI（超分、補幀、降噪、DDE、色盤）可以做到**比手機好**：電腦 GPU 可即時跑大模型。
- 限制在兩處：各熱像模組有沒有電腦版 SDK；可見光融合要另外固定一顆 USB 鏡頭並重新校正，
  而且電腦鏡頭讀不到對焦距離，只靠 AI 影像測距。

## 技術路線：Kotlin + Compose Desktop（JVM）
- **共用**：`android2/.../pipeline/` 裡不依賴 Android 的約 2,200 行（Fusion、FusionCalibration、
  ImageOps、Palettes、TemporalDenoise、FrameInterp、DetailEnhance、SrModelDownloader）用 Gradle
  `srcDir` 直接引用，不搬檔、不動手機版建置。之後穩定了再抽成共用模組。
- **介面**：Compose Desktop 和手機一樣是 Compose / material3，`ViewerScreen` 的寫法多數可沿用；
  `ViewerViewModel` 拆掉 Android API（Context、SharedPreferences、Bitmap）後移植。
- **原生（C++ / ncnn）**：`cpp/*.cpp` 走 JNI，桌面 JVM 一樣能用。要改的只有 Android 的
  AAssetManager 載入（改成讀檔）和 CMake。ncnn 用官方 Linux / Windows 版或自行編譯，GPU 走 Vulkan
  （ncnn 動態載入 vulkan-1.dll / libvulkan.so，不需 Vulkan SDK）。
- **USB**：Android USB API → libusb（usb4java 或 JNA）。Windows 上 MAG160 要先用 Zadig 綁 WinUSB
  驅動（安裝說明要寫）。Linux 用 udev 規則（repo 已有 `99-magnity-thermal.rules`）。
- **打包**：Linux 出 `.deb` / tar.gz；Windows 出免安裝 zip（內附 JRE＋啟動器）。都在這台 Linux 上做：
  Windows 的 C++ DLL 用 MinGW-w64 交叉編譯（ncnn 也用 MinGW 從原始碼編）。不用 GitHub Actions。
- 為什麼不用 PySide6：repo 已有 `viewer.py`（MAG160 雛形，約 830 行），但要追上手機版等於把
  13,000 行 Kotlin 改寫成 Python，而且手機版之後的更新也要做兩次。

## 階段
| 階段 | 內容 | 驗收 |
|---|---|---|
| D0 | 骨架：Compose Desktop 視窗、共用 pipeline、MAG160（libusb，照 `MagDeviceWrapper.kt` / `magcam.py`）即時影像、色盤、點溫 | Linux、Windows 都能接 MAG160 看到畫面 |
| D1 | ncnn 原生庫（Linux .so / Windows .dll）：超分、補幀、降噪 | GPU 上即時跑；可選大模型 |
| D2 | 錄影 / 回放、截圖、分析工具（剖面線、直方圖、CSV） | |
| D3 | 其他熱像儀：Tiny1C / Tiny1B（廠商 Win/Linux SDK `AC010_256_SDK`）、HIK（Windows SDK）、Tiny2C（待查 SDK） | 依使用者手上的機器 |
| D4 | 可見光融合：USB 鏡頭擷取、校正精靈、AI 對齊、AI 上色、影像測距 | |
| — | 高德 MobIR 2S：只有 Android AAR，電腦版要另找 SDK 或解協定，先不排 | |

## 待使用者決定
- 哪幾台熱像儀一定要支援（決定 D3 範圍與順序）。
- 從哪個分支開始：手機版最新的 pipeline 在 `feature/fusion-guided-sr`，還沒合進 main。
