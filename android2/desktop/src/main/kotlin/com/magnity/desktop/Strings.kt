package com.magnity.desktop

import java.util.Locale

/** UI text in the phone app's three languages, picked from the system locale. */
object S {
    private enum class Lang { EN, TW, CN }

    private val lang = Locale.getDefault().let { l ->
        when {
            l.language != "zh" -> Lang.EN
            l.script == "Hans" || l.country == "CN" || l.country == "SG" -> Lang.CN
            else -> Lang.TW
        }
    }

    private fun t(en: String, tw: String, cn: String) = when (lang) { Lang.EN -> en; Lang.TW -> tw; Lang.CN -> cn }

    val appName = "MagViewer Desktop"
    val open = t("Open…", "開啟…", "打开…")
    val openTitle = t("Open a temperature recording", "開啟溫度錄影", "打开温度录像")
    val noFile = t("Open a MagViewer temperature recording (.mgt) — Open… or Ctrl+O — or connect a camera.",
                   "開啟 MagViewer 的溫度錄影（.mgt）— 按「開啟」或 Ctrl+O — 或接上熱像儀。",
                   "打开 MagViewer 的温度录像（.mgt）— 按「打开」或 Ctrl+O — 或接上热像仪。")
    val palette = t("Palette", "色盤", "色盘")
    val gamma = t("Display γ", "顯示 γ", "显示 γ")
    val range = t("Range", "溫度範圍", "温度范围")
    val auto = t("Auto", "自動", "自动")
    val low = t("Low °C", "低 °C", "低 °C")
    val high = t("High °C", "高 °C", "高 °C")
    val useCurrent = t("Use current", "用目前範圍", "用当前范围")
    val denoise = t("Temporal denoise", "時域降噪", "时域降噪")
    val dde = t("Detail enhancement (DDE)", "細節增強（DDE）", "细节增强（DDE）")
    val ddeHint = t("display only — colours no longer scale with °C", "只影響畫面 — 顏色不再與溫度成正比",
                    "仅影响画面 — 颜色不再与温度成正比")
    val smooth = t("Smooth ×4 (bicubic)", "平滑 ×4（雙三次）", "平滑 ×4（双三次）")
    val readouts = t("Readouts", "讀數", "读数")
    val max = t("Max", "最高", "最高")
    val min = t("Min", "最低", "最低")
    val center = t("Centre", "中心", "中心")
    val spot = t("Spot", "測點", "测点")
    val cursor = t("Cursor", "游標", "光标")
    val spotHint = t("Click the picture to pin a spot, again to remove it.", "點畫面固定測點，再點一次取消。",
                     "点画面固定测点，再点一次取消。")
    val file = t("File", "檔案", "文件")
    val size = t("Size", "解析度", "分辨率")
    val frames = t("Frames", "幀數", "帧数")
    val duration = t("Length", "長度", "长度")
    val rate = t("Frame rate", "幀率", "帧率")
    val emissivity = t("Emissivity", "發射率", "发射率")
    val recorded = t("Recorded", "錄製時間", "录制时间")
    val speed = t("Speed", "速度", "速度")
    val loop = t("Loop", "循環", "循环")
    val camera = t("Camera", "熱像儀", "热像仪")
    val findCameras = t("Find cameras", "尋找熱像儀", "寻找热像仪")
    val noCamera = t("No camera found. Plug the camera in and try again.", "找不到熱像儀，接上後再按一次。",
                     "找不到热像仪，接上后再按一次。")
    val otherCamera = t("not a thermal camera — brightness shown as °C, to test the path only",
                        "不是熱像儀 — 亮度當溫度顯示，只用來測試", "不是热像仪 — 亮度当温度显示，仅用于测试")
    val disconnect = t("Disconnect", "中斷連線", "断开连接")
    val record = t("Record", "錄影", "录像")
    val stopRecord = t("Stop", "停止", "停止")
    val recordFolder = t("Folder…", "資料夾…", "文件夹…")
    val recordFolderTitle = t("Where to save recordings", "錄影存放的資料夾", "录像保存的文件夹")
    fun recording(n: Int, s: Float) = t("REC %d frames · %.1f s", "錄影中 %d 幀 · %.1f 秒", "录像中 %d 帧 · %.1f 秒").format(n, s)
    fun saved(name: String) = t("Saved $name", "已存 $name", "已保存 $name")
    fun cameraFailed(why: String) = t("Camera: $why", "熱像儀：$why", "热像仪：$why")
    fun cameraLost(why: String) = t("The camera stopped: $why", "熱像儀中斷：$why", "热像仪中断：$why")
    fun recordFailed(why: String) = t("Recording failed: $why", "錄影失敗：$why", "录像失败：$why")
    fun openFailed(why: String) = t("Cannot open: $why", "無法開啟：$why", "无法打开：$why")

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
