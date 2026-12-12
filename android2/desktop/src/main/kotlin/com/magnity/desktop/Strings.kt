package com.magnity.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/** UI text in the phone app's three languages: the system's, or the one picked in the
 *  settings ([pickLanguage]) — every string is read afresh, so the window redraws in it. */
object S {
    private enum class Lang { EN, TW, CN }

    private val system = Locale.getDefault().let { l ->
        when {
            l.language != "zh" -> Lang.EN
            l.script == "Hans" || l.country == "CN" || l.country == "SG" -> Lang.CN
            else -> Lang.TW
        }
    }

    /** [LANGUAGES]: "system", "zh-TW", "zh-CN" or "en". */
    var language by mutableStateOf(System.getenv("LIBRETHERM_LANG") ?: Settings.language)   // the variable: screenshots
        private set
    val LANGUAGES = listOf("system", "zh-TW", "zh-CN", "en")
    fun pickLanguage(c: String) { language = c; Settings.language = c }
    fun languageName(c: String) = when (c) {
        "zh-TW" -> "繁體中文"
        "zh-CN" -> "简体中文"
        "en" -> "English"
        else -> t("Follow the system", "跟隨系統", "跟随系统")
    }

    private val lang: Lang get() = when (language) { "en" -> Lang.EN; "zh-TW" -> Lang.TW; "zh-CN" -> Lang.CN; else -> system }

    private fun t(en: String, tw: String, cn: String) = when (lang) { Lang.EN -> en; Lang.TW -> tw; Lang.CN -> cn }

    val appName get() = "LibreTherm"
    val open get() = t("Open…", "開啟…", "打开…")
    val openTitle get() = t("Open a temperature recording", "開啟溫度錄影", "打开温度录像")
    val noFile get() = t("Open a LibreTherm temperature recording (.mgt) — Open… or Ctrl+O — or connect a camera.",
                   "開啟 LibreTherm 的溫度錄影（.mgt）— 按「開啟」或 Ctrl+O — 或接上熱像儀。",
                   "打开 LibreTherm 的温度录像（.mgt）— 按「打开」或 Ctrl+O — 或接上热像仪。")
    val palette get() = t("Palette", "色盤", "色盘")
    val gamma get() = t("Display γ", "顯示 γ", "显示 γ")
    val gammaAuto get() = t("AUTO γ", "AUTO γ", "AUTO γ")
    val gammaAutoHint get() = t("γ follows the scene: its median temperature gets the palette's middle colour; dragging γ turns AUTO off",
                          "γ 跟著場景：中位數溫度對到色盤的中間色；拖動 γ 就回到手動",
                          "γ 跟着场景：中位数温度对到色盘的中间色；拖动 γ 就回到手动")
    val orientation get() = t("Orientation", "畫面方向", "画面方向")
    fun rotated(deg: Int) = t("Turned $deg°", "已轉 $deg°", "已转 $deg°")
    val mirror get() = t("Mirror (left ↔ right)", "鏡像（左右翻轉）", "镜像（左右翻转）")
    val orientHint get() = t("remembered for recordings and for each camera; recordings are saved turned as shown",
                       "錄影檔和每台熱像儀各自記住；錄影會照畫面方向存",
                       "录像文件和每台热像仪各自记住；录像会照画面方向保存")
    val orientLocked get() = t("can't change while recording", "錄影中不能改", "录像中不能改")
    val range get() = t("Range", "溫度範圍", "温度范围")
    val auto get() = t("Auto", "自動", "自动")
    val low get() = t("Low °C", "低 °C", "低 °C")
    val high get() = t("High °C", "高 °C", "高 °C")
    val useCurrent get() = t("Use current", "用目前範圍", "用当前范围")
    val denoise get() = t("Temporal denoise", "時域降噪", "时域降噪")
    val dde get() = t("Detail enhancement (DDE)", "細節增強（DDE）", "细节增强（DDE）")
    val ddeHint get() = t("display only — colours no longer scale with °C", "只影響畫面 — 顏色不再與溫度成正比",
                    "仅影响画面 — 颜色不再与温度成正比")
    val smooth get() = t("Smooth ×4 (bicubic)", "平滑 ×4（雙三次）", "平滑 ×4（双三次）")
    val flatField get() = t("Flat field (lens ring)", "平場校正（鏡頭鍋蓋）", "平场校正（镜头锅盖）")
    val flatHint get() = t("For a bigger or add-on lens whose edge reads colder than the centre: fill the view with something uniform (a sheet of paper, the lens cap), click Calibrate and hold still for a few seconds. Kept per camera; nothing is written to the camera.",
                           "大鏡頭或外加鏡頭造成邊緣比中心冷一圈時使用：用均勻的物體（一張紙、鏡頭蓋）蓋滿畫面，按「校正」並保持不動幾秒。每台相機各存一份，不寫入相機。",
                           "大镜头或外加镜头造成边缘比中心冷一圈时使用：用均匀的物体（一张纸、镜头盖）盖满画面，按“校正”并保持不动几秒。每台相机各存一份，不写入相机。")
    fun flatSaved(c: String) = t("Calibrated: corrects up to $c °C", "已校正：最大修正 $c °C", "已校正：最大修正 $c °C")
    val flatCalibrate get() = t("Calibrate", "校正", "校正")
    val flatBusy get() = t("Hold still…", "保持不動…", "保持不动…")
    val flatClear get() = t("Clear", "清除", "清除")
    val flatHold get() = t("Hold still on the uniform view…", "對著均勻物體保持不動…", "对着均匀物体保持不动…")
    fun flatDone(c: String) = t("Flat field saved: corrects up to $c °C", "平場校正完成：最大修正 $c °C", "平场校正完成：最大修正 $c °C")
    fun flatFailed(c: String) = t("Flat field not saved: the view spans $c °C — something warm or cold is in it",
                                  "平場校正未儲存：畫面溫差 $c °C，裡面有熱或冷的東西", "平场校正未保存：画面温差 $c °C，里面有热或冷的东西")
    fun flatMoved(c: String) = t("Flat field not saved: the view changed by $c °C while calibrating (moved, or an FFC) — try again",
                                 "平場校正未儲存：校正時畫面變化了 $c °C（移動或剛好 FFC），請再試一次",
                                 "平场校正未保存：校正时画面变化了 $c °C（移动或刚好 FFC），请再试一次")
    fun flatSmall(c: String) = t("Flat field saved: only $c °C — this lens shows no ring to speak of",
                                 "平場校正已儲存：最大只差 $c °C，這個鏡頭沒有明顯鍋蓋", "平场校正已保存：最大只差 $c °C，这个镜头没有明显锅盖")
    val sr get() = t("Thermal SR ×4 (AI)", "AI 超分 ×4（Thermal SR）", "AI 超分 ×4（Thermal SR）")
    val srAuto get() = t("Automatic (discrete GPU first)", "自動（獨顯優先）", "自动（独显优先）")
    val srCpu get() = t("CPU (slower)", "CPU（較慢）", "CPU（较慢）")
    val srSmoothHint get() = t("used when Thermal SR is off or cannot run", "AI 超分關閉或無法執行時使用",
                         "AI 超分关闭或无法运行时使用")
    fun srKind(k: String) = when (k) {
        "discrete" -> t("discrete", "獨顯", "独显")
        "integrated" -> t("integrated", "內顯", "集显")
        else -> k
    }
    fun srCannot(why: String) = t("Thermal SR cannot run: $why — bicubic instead", "AI 超分無法執行：$why，改用雙三次",
                                  "AI 超分无法运行：$why，改用双三次")
    val readouts get() = t("Readouts", "讀數", "读数")
    val max get() = t("Max", "最高", "最高")
    val min get() = t("Min", "最低", "最低")
    val center get() = t("Centre", "中心", "中心")
    val spot get() = t("Spot", "測點", "测点")
    val cursor get() = t("Cursor", "游標", "光标")
    val spotHint get() = t("Click the picture to pin a spot, again to remove it.", "點畫面固定測點，再點一次取消。",
                     "点画面固定测点，再点一次取消。")
    val file get() = t("File", "檔案", "文件")
    val size get() = t("Size", "解析度", "分辨率")
    val frames get() = t("Frames", "幀數", "帧数")
    val duration get() = t("Length", "長度", "长度")
    val rate get() = t("Frame rate", "幀率", "帧率")
    val emissivity get() = t("Emissivity", "發射率", "发射率")
    val recorded get() = t("Recorded", "錄製時間", "录制时间")
    val speed get() = t("Speed", "速度", "速度")
    val loop get() = t("Loop", "循環", "循环")
    val camera get() = t("Camera", "熱像儀", "热像仪")
    val findCameras get() = t("Find cameras", "尋找熱像儀", "寻找热像仪")
    val noCamera get() = t("No camera found. Plug the camera in and try again.", "找不到熱像儀，接上後再按一次。",
                     "找不到热像仪，接上后再按一次。")
    val otherCamera get() = t("not a thermal camera — brightness shown as °C, to test the path only",
                        "不是熱像儀 — 亮度當溫度顯示，只用來測試", "不是热像仪 — 亮度当温度显示，仅用于测试")
    val disconnect get() = t("Disconnect", "中斷連線", "断开连接")
    val ffc get() = t("FFC (shutter)", "FFC 校正", "FFC 校正")
    val mag160Detail get() = t("vendor SDK, run in an emulator", "原廠 SDK（模擬器執行）", "原厂 SDK（模拟器运行）")
    val sdkMissing get() = t("first time: choose libcoresdk.so, or the LibreTherm APK that carries it",
                       "第一次使用：選 libcoresdk.so，或直接選 LibreTherm 的 APK", "第一次使用：选 libcoresdk.so，或直接选 LibreTherm 的 APK")
    val sdkPickTitle get() = t("The MAG160 SDK: libcoresdk.so (arm64-v8a) or the LibreTherm APK",
                         "MAG160 SDK：libcoresdk.so（arm64-v8a）或 LibreTherm 的 APK", "MAG160 SDK：libcoresdk.so（arm64-v8a）或 LibreTherm 的 APK")
    val sdkChange get() = t("Use another SDK file…", "更換 SDK 檔…", "更换 SDK 文件…")
    val sdkArm32 get() = t("this is the 32-bit SDK (armeabi-v7a); the 64-bit one (arm64-v8a) is needed",
                     "這是 32 位元的 SDK（armeabi-v7a），要用 64 位元版（arm64-v8a）", "这是 32 位的 SDK（armeabi-v7a），需要 64 位版（arm64-v8a）")
    val sdkNotInApk get() = t("this APK has no lib/arm64-v8a/libcoresdk.so", "這個 APK 裡沒有 lib/arm64-v8a/libcoresdk.so",
                        "这个 APK 里没有 lib/arm64-v8a/libcoresdk.so")
    val sdkNotSdk get() = t("not the MAG160 SDK (libcoresdk.so, arm64-v8a)", "不是 MAG160 的 SDK（libcoresdk.so，arm64-v8a）",
                      "不是 MAG160 的 SDK（libcoresdk.so，arm64-v8a）")
    val mag160NotFound get() = t("no MAG160 on USB", "USB 上找不到 MAG160", "USB 上找不到 MAG160")
    val mag160NoAccess get() = if (NativeFiles.windows)
        t("no access to the MAG160: give it the WinUSB driver with Zadig first",
          "無法存取 MAG160：要先用 Zadig 把驅動換成 WinUSB", "无法访问 MAG160：要先用 Zadig 把驱动换成 WinUSB")
    else t("no USB permission for the MAG160: the .deb sets it up; otherwise add the udev rule (README)",
           "沒有 MAG160 的 USB 權限：裝 .deb 版會自動設定，否則要加 udev 規則（見 README）",
           "没有 MAG160 的 USB 权限：装 .deb 版会自动设置，否则要加 udev 规则（见 README）")
    val record get() = t("Record", "錄影", "录像")
    val stopRecord get() = t("Stop", "停止", "停止")
    val recordFolder get() = t("Folder…", "資料夾…", "文件夹…")
    val recordFolderTitle get() = t("Where to save recordings", "錄影存放的資料夾", "录像保存的文件夹")
    fun recording(n: Int, s: Float) = t("REC %d frames · %.1f s", "錄影中 %d 幀 · %.1f 秒", "录像中 %d 帧 · %.1f 秒").format(n, s)
    fun saved(name: String) = t("Saved $name", "已存 $name", "已保存 $name")
    fun cameraFailed(why: String) = t("Camera: $why", "熱像儀：$why", "热像仪：$why")
    fun cameraLost(why: String) = t("The camera stopped: $why", "熱像儀中斷：$why", "热像仪中断：$why")
    fun recordFailed(why: String) = t("Recording failed: $why", "錄影失敗：$why", "录像失败：$why")
    fun openFailed(why: String) = t("Cannot open: $why", "無法開啟：$why", "无法打开：$why")
    fun saveFailed(why: String) = t("Could not save: $why", "無法儲存：$why", "无法保存：$why")

    val hikDetail get() = if (NativeFiles.windows)
        t("the phone app's protocol over WinUSB — give it that driver with Zadig first",
          "沿用手機版協定（WinUSB）— 要先用 Zadig 把驅動換成 WinUSB", "沿用手机版协议（WinUSB）— 要先用 Zadig 把驱动换成 WinUSB")
    else t("the phone app's protocol over libusb", "沿用手機版協定（libusb）", "沿用手机版协议（libusb）")
    val hikTesting get() = t("finding its live stream (a few seconds)", "尋找即時溫度串流中（約數秒）", "寻找实时温度串流中（约数秒）")

    // Thermal SR model, frame interpolation
    val srModel get() = t("Model", "模型", "模型")
    val srV6 get() = t("v6 — light", "v6 — 輕量", "v6 — 轻量")
    val srV7 get() = t("v7 — sharper, for a discrete GPU", "v7 — 較清晰，適合獨顯", "v7 — 较清晰，适合独显")
    val interp get() = t("Frame interpolation ×2", "補幀 ×2", "补帧 ×2")
    val interpHint get() = t("display only — an in-between picture measures nothing", "只影響畫面 — 中間幀不是量測值",
                       "仅影响画面 — 中间帧不是测量值")
    val interpWaiting get() = t("waiting for the next frame", "等待下一幀", "等待下一帧")
    val interpCut get() = t("skipped: the frames differ too much", "略過：前後兩幀差太多", "略过：前后两帧差太多")
    fun interpFailed(why: String) = t("cannot run: $why", "無法執行：$why", "无法运行：$why")

    // emissivity
    val emisCustom get() = t("Set the emissivity here", "在這裡設定發射率", "在这里设置发射率")
    fun emisSource(e: Float) = t("off: the file's / camera's own, %.2f", "關閉時用檔案 / 熱像儀的值：%.2f",
                                 "关闭时用文件 / 热像仪的值：%.2f").format(e)
    val reflected get() = t("Reflected (surroundings) °C", "反射（環境）溫度 °C", "反射（环境）温度 °C")
    val emisSkin get() = t("Skin .98", "皮膚 .98", "皮肤 .98")
    val emisMatte get() = t("Matte .95", "霧面 .95", "雾面 .95")
    val emisWood get() = t("Wood .90", "木材 .90", "木材 .90")
    val emisHint get() = t("converted on this computer — nothing is sent to the camera; shiny metal still reads low",
                     "在電腦上換算，不會寫入熱像儀；亮面金屬仍會偏低",
                     "在电脑上换算，不会写入热像仪；亮面金属仍会偏低")

    // tools, analysis, export
    val tools get() = t("Tools", "工具", "工具")
    val toolSpot get() = t("Spot", "測點", "测点")
    val toolRoi get() = t("Box", "框", "框")
    val toolLine get() = t("Profile line", "剖面線", "剖面线")
    val roiHint get() = t("Drag on the picture to draw a box (up to 8).", "在畫面上拖曳畫框（最多 8 個）。",
                    "在画面上拖拽画框（最多 8 个）。")
    val lineHint get() = t("Drag on the picture to draw the profile line.", "在畫面上拖曳畫剖面線。", "在画面上拖拽画剖面线。")
    val mean get() = t("avg", "平均", "平均")
    val clearAll get() = t("Clear all", "全部清除", "全部清除")
    val charts get() = t("Charts (histogram, profile)", "圖表（直方圖、剖面）", "图表（直方图、剖面）")
    val histogram get() = t("Histogram", "直方圖", "直方图")
    val profile get() = t("Profile A → B", "剖面 A → B", "剖面 A → B")
    val noLine get() = t("draw a profile line", "先畫一條剖面線", "先画一条剖面线")
    val snapshot get() = t("Snapshot", "拍照", "拍照")
    val snapshotFolder get() = t("Snapshot folder…", "照片資料夾…", "照片文件夹…")
    val snapshotFolderTitle get() = t("Where to save snapshots", "照片存放的資料夾", "照片保存的文件夹")
    val exportFrame get() = t("Export frame CSV…", "匯出這一幀 CSV…", "导出这一帧 CSV…")
    val exportSeries get() = t("Export every frame's readouts (CSV)…", "匯出每一幀的讀數（CSV）…", "导出每一帧的读数（CSV）…")
    val exportTitle get() = t("Save as CSV", "存成 CSV", "保存为 CSV")
    fun exporting(p: Float) = t("Exporting… %d %%", "匯出中… %d %%", "导出中… %d %%").format((p * 100).toInt())

    // layout (top bar, side panel's pages), language, speed
    val tabDisplay get() = t("Display", "顯示", "显示")
    val tabMeasure get() = t("Measure", "量測", "测量")
    val tabQuality get() = t("Quality", "畫質", "画质")
    val tabSettings get() = t("Settings", "設定", "设置")
    val panelShow get() = t("Show the side panel", "展開側欄", "展开侧栏")
    val panelHide get() = t("Hide the side panel", "收起側欄", "收起侧栏")
    val languageTitle get() = t("Language", "語言", "语言")
    val folders get() = t("Folders", "資料夾", "文件夹")
    val info get() = t("About what is shown", "目前內容", "当前内容")
    val keepAspect get() = t("Keep the picture's proportions", "保持畫面比例", "保持画面比例")
    val keepAspectHint get() = t("off: stretched to fill the window", "關閉時拉伸填滿視窗", "关闭时拉伸填满窗口")
    val processing get() = t("Processing", "處理", "处理")
    val srQuality get() = t("Model", "模型", "模型")
    val srAutoModel get() = t("Automatic — the sharpest that keeps up", "自動 — 跟得上的最清晰模型", "自动 — 跟得上的最清晰模型")
    val srDevice get() = t("Runs on", "運算裝置", "运算设备")
    val srTiming get() = t("timing Thermal SR on this computer (once)…", "正在量這台電腦的超分速度（只量一次）…",
                           "正在测这台电脑的超分速度（只测一次）…")
    fun srModelName(name: String) = when (name) {
        "v7" -> t("v7 — sharpest", "v7 — 最清晰", "v7 — 最清晰")
        "v6" -> t("v6", "v6", "v6")
        "v6m" -> t("v6 medium", "v6 中型", "v6 中型")
        "v6l" -> t("v6 lite — fastest", "v6 輕量 — 最快", "v6 轻量 — 最快")
        else -> name
    }
    fun srTimes(ms: String) = t("this computer: $ms", "這台電腦：$ms", "这台电脑：$ms")
    fun cameraFps(f: Float) = t("camera %.1f fps", "相機 %.1f fps", "相机 %.1f fps").format(f)
    fun displayFps(f: Float) = t("shown %.0f fps", "顯示 %.0f fps", "显示 %.0f fps").format(f)
    fun interpOn(ms: Float) = t("×2 · %.1f ms per in-between picture", "×2 · 每張中間幀 %.1f ms", "×2 · 每张中间帧 %.1f ms").format(ms)
    val srShort get() = t("AI SR", "AI 超分", "AI 超分")
    val interpShort get() = t("Interpolate ×2", "補幀 ×2", "补帧 ×2")
    val noCameras get() = t("Find cameras to list them here", "按「尋找熱像儀」列出接上的熱像儀", "按「寻找热像仪」列出接上的热像仪")
    val readoutsNone get() = t("—", "—", "—")

    fun paletteName(id: String) = when (id) {
        "inferno" -> t("inferno", "熔岩", "熔岩")
        "ironbow" -> t("ironbow", "鐵紅", "铁红")
        "jet" -> t("jet", "藍紅", "蓝红")
        "gray" -> t("white hot", "白熱", "白热")
        "black_hot" -> t("black hot", "黑熱", "黑热")
        "hot" -> t("hot", "熱金屬", "热金属")
        "viridis" -> t("viridis", "翠綠", "翠绿")
        "rainbow" -> t("rainbow", "彩虹", "彩虹")
        "nipy_spectral" -> t("spectral", "光譜", "光谱")
        else -> id
    }
}
