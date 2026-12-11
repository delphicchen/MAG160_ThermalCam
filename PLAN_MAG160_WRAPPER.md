# MAG160 電腦版：用模擬器執行原廠 arm64 SDK（wrapper）

Magnity 已不再維護 MAG160 的 coresdk，也拿不到 Windows / Linux 版 SDK。
電腦版要得到和手機版一樣的原廠溫度（含 FFC、校正檔），做法是在電腦上用 ARM64 模擬器
執行手機版同一份 `libcoresdk.so`（Elo 2020 kiosk SDK 內附的 arm64 build），
把它對外的依賴（C 函式庫、執行緒、USB）接到電腦上。

## 已查到的事實（2026-12-11）

| 項目 | 結果 | 影響 |
|---|---|---|
| C API | 匯出完整的 `MAG_*`（`MAG_NewChannel`、`MAG_Initialize`、`MAG_LinkCamera`、`MAG_StartProcessImage`、`MAG_GetTemperatureData`、`MAG_TriggerFFC`、`MAG_LoadDDT`…），和 Windows 版 ThermoGroupSDK 同名 | **不需要假 Java 環境**，直接呼叫 C API |
| USB | 內建（靜態連結）一份 libusb，85 個 `libusb_*` 全部匯出；Android 上 Java 開 USB 後把 fd 交給 `libusb_wrap_fd` | 在函式入口攔截 `libusb_*`，改呼叫電腦的 libusb；libusb 內部（usbfs ioctl、poll、pipe）完全不會執行 |
| 系統依賴 | 173 個匯入：libc、數學、stdio、檔案、時間、19 個 pthread、zlib `gz*`、寬字元/locale、Android log / Bitmap | 寫替身；Bitmap 用不到 |
| 資料匯入 | 只有 `__sF`（stdin/out/err）和 `_ctype_` | 自己提供 |
| 重定位 | 只有 RELATIVE / ABS64 / GLOB_DAT / JUMP_SLOT，沒有 TLS 重定位 | 載入器很單純 |
| stack protector | arm64 bionic 從 `TPIDR_EL0 + 0x28` 讀 guard | 每條執行緒給一塊 TLS |
| 內含 OpenCV（C API）和 libgcc unwinder | 例外處理會呼叫 `dl_iterate_phdr` | 替身要能回呼 guest |

## 架構（`android2/desktop/native/magbridge/`，C++）

1. **CPU 模擬器：Dynarmic**（azahar-emu/dynarmic，0BSD，ARM64 即時編譯，可多執行緒）。
   不用 Unicorn / qemu（GPL，不能跟我們的程式一起發布）。
2. **記憶體**：一整塊連續的主機記憶體當 guest 位址空間，用 page table 給 Dynarmic；
   guest 位址 = 區塊內偏移，所以替身拿到 guest 指標加上 base 就是主機指標。
   0 附近留空（抓空指標）。
3. **載入器**：讀 ELF64 的 `PT_LOAD` 段、套重定位、跑 `.init_array`（C++ 靜態初始化）。
   每個匯入函式指向一個「`svc #編號; ret`」小樁，Dynarmic 的 SVC 回呼依編號執行主機替身。
4. **libusb 攔截**：把 85 個 `libusb_*` 的入口改寫成同樣的 `svc; ret`，轉給主機 libusb
   （Linux 用系統 libusb，Windows 用 libusb + WinUSB）。
5. **執行緒**：guest `pthread_create` → 開一條主機執行緒、跑自己的 Dynarmic 實例，
   共用記憶體和 exclusive monitor（原子操作）。mutex / cond / key 對應主機物件。
6. **對外介面**：電腦版 Kotlin 端透過 JNI 呼叫 magbridge，提供和手機版
   `MagDeviceWrapper` 一樣的功能（開啟、溫度畫面、FFC）。

## 授權

- magbridge 和 Dynarmic 可以隨電腦版發布。
- `libcoresdk.so` 是 Magnity / Elo 的專有檔案：**電腦版不附**，第一次使用時請使用者自己指定
  （例如從 LibreTherm 的 APK 取出 `lib/arm64-v8a/libcoresdk.so`）。

## 步驟

### 第 1 步：可行性驗證（不需要熱像儀，只在 Linux）
- 1a. Dynarmic + 載入器 + 替身：跑 `.init_array`、`MAG_NewChannel`、`MAG_Initialize`、
  `MAG_IsInitialized`、`MAG_EnumCameras`（應回報沒有相機），全程不當機、沒有未實作的替身。
- 1b. 溫度計算比對：手機測試版在 MAG160 串流時存一個原廠 `.ddt`（`SaveDDT`）
  和同一幀的 `getTemperatureData`；電腦上用 `MAG_LoadDDT` 讀同一個檔、
  `MAG_GetTemperatureData` 取溫度，和手機的數值比對（預期逐點一致）。
- 完成的定義：1a 全過；1b 和手機差 0（或只差在取整）。

### 第 2 步：Linux 接上 MAG160（約 1 週）
- libusb 攔截、`MAG_LinkCamera` 開相機（取代 Android 的 fd）、`MAG_StartProcessImage`
  的畫面回呼、FFC；校正檔下載到使用者資料夾。
- 接進電腦版的熱像儀清單，和 Tiny / HIK 並列。
- **進度（2026-12-11）**：
  - USB 轉接（`usb_bridge.cpp`）完成：SDK 內建的 libusb 函式全部轉到電腦的 libusb，
    `libusb_wrap_fd` 改成自己開第一台 833c 相機。
  - 實機：160×120、約 15 fps、單核約 10%、記憶體 150 MB；FFC 正常（停約 0.8 秒、溫度不跳）。
  - 接進電腦版：magbridge 改成**子行程**（`host.cpp`），用 stdout 傳畫面、stdin 收指令；
    SDK 當掉只會結束子行程。使用者第一次選 `libcoresdk.so` 或直接選 APK，複製到快取資料夾。
  - 打包：在 Ubuntu 22.04 容器編譯（glibc 2.35），放進 jar；`.deb` 加 libusb 相依和 udev 規則。
  - 校正檔備份：`C:\Users\Delphic\MAG160_cali_backup\`（和 6 月的 `recon/mag_cali.bin` 相同）。
  - 待做：電腦版視窗實機測試（相機被拔掉，等插回）、拔插測試。

### 第 3 步：Windows 和穩定性（約 1 週）
- MinGW 交叉編譯 magbridge + Dynarmic；USB 用 libusb + WinUSB（Zadig 換驅動，寫進說明）。
- 拔插重連、長時間串流、關閉時的執行緒收尾；打包進 exe / zip / deb。

進度（2026-12-11）：
- `magbridge.exe` 用 MinGW-w64（Docker，`magbridge/mingw64.cmake`）編好：Dynarmic 關掉 xbyak 的快取拓撲（MinGW 12 標頭太舊，用不到），zlib 從原始碼編，libusb 用官方 1.0.30 的 MinGW64 靜態庫（`fetch_win_deps.sh`），全部靜態連結，只依賴 KERNEL32 和 msvcrt。
- 替身函式的 Windows 版：檔案（`_open`/`_stat64`/二進位模式）、管線（`_pipe` + PeekNamedPipe 模擬 poll）、時間（std::chrono）、mmap 讀檔改成 seek + read。
- Wine 裡：`magbridge.exe --list` = 0，原廠 SDK 載入（2242 個匯出）、初始化、列舉 0 台、沒相機時連線失敗、關閉通道都正常。
- 已打包進 exe / zip（`native/windows-x64/magbridge.exe`）。
- 還沒做：Windows 實機 + WinUSB 驅動、拔插重連、長時間串流。

## 風險

- SDK 內部的時序和重連執行緒是黑盒子：靠模擬器記錄每個替身呼叫來除錯。
- Dynarmic 沒實作到的指令：NDK r16b 只用 ARMv8.0 + NEON，Dynarmic 應該都支援；第 1 步就會知道。
- Windows 的 `long` 是 32 位元、`wchar_t` 是 16 位元：替身一律用固定寬度型別，
  printf / scanf 格式自己解析，不直接交給主機。
