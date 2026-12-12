package com.magnity.viewer.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.hardware.camera2.CameraMetadata
import android.app.LocaleManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.LocaleList
import android.provider.OpenableColumns
import android.util.Log
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.magnity.viewer.R
import com.magnity.viewer.camera.RgbCamera
import com.magnity.viewer.media.FrameComposer
import com.magnity.viewer.media.MediaSaver
import com.magnity.viewer.media.ThermalStream
import com.magnity.viewer.media.VideoRecorder
import com.magnity.viewer.pipeline.Anime4kGpu
import com.magnity.viewer.pipeline.ArgbImage
import com.magnity.viewer.pipeline.FlatField
import com.magnity.viewer.pipeline.FrameInterp
import com.magnity.viewer.pipeline.Fusion
import com.magnity.viewer.pipeline.FusionCalibration
import com.magnity.viewer.pipeline.ImageOps
import com.magnity.viewer.pipeline.AutoGamma
import com.magnity.viewer.pipeline.RangeGlide
import com.magnity.viewer.pipeline.DetailEnhance
import com.magnity.viewer.pipeline.NcnnAlignNet
import com.magnity.viewer.pipeline.LiteRtAlign
import com.magnity.viewer.pipeline.LiteRtSrProbe
import com.magnity.viewer.pipeline.NcnnGuidedSr
import com.magnity.viewer.pipeline.NcnnUpscaler
import com.magnity.viewer.pipeline.Palettes
import com.magnity.viewer.pipeline.SrModelDownloader
import com.magnity.viewer.pipeline.SrTier
import com.magnity.viewer.pipeline.TemporalDenoise
import com.magnity.viewer.usb.Gain
import com.magnity.viewer.usb.Hik4117Source
import com.magnity.viewer.usb.MagDeviceWrapper
import com.magnity.viewer.usb.ThermalSource
import com.magnity.viewer.usb.ThermalSources
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One processed display frame + measurement results. */
/** The gain chip's choice: a fixed gain, or [AUTO] (switches by the scene, see
 *  [ViewerViewModel.autoGainStep]). */
enum class GainMode { HIGH, LOW, AUTO }

data class FrameResult(
    val bitmap: android.graphics.Bitmap,  // palette-mapped, oriented, upscaled (w·k × h·k)
    val w: Int,                   // native oriented grid — stats, markers, SPOT live here
    val h: Int,
    val tempMin: Float,
    val tempMax: Float,
    val minPos: Int,              // index into the oriented native grid
    val maxPos: Int,
    val fpa: Long?,
    val scaleLoC: Float,          // display range in °C (colour bar labels)
    val scaleHiC: Float,
    val emissivity: Float,        // ε in effect for this frame (stamped into captures)
    /** Oriented native grid of absolute °C, before any denoising — what SPOT reads and
     *  what the .mgt temperature file stores. Read-only: it is the pipeline's buffer. */
    val temps: FloatArray,
    /** Where the thermal grid sits inside [bitmap], normalized; null = it fills it
     *  (everything except the wide-search fusion mode). Markers and taps map through it. */
    val inset: android.graphics.RectF? = null,
    /** Wide search: the registration (zoom, dx, dy) and the window (left, top, side) this
     *  frame was composed with ([Fusion.wideWindow]) — the screen scales it to a pinched
     *  [ViewerViewModel.wideView] until the next frame catches up. */
    val wide: FloatArray? = null,
    /** The visible camera's AF window in normalized [bitmap] coordinates — the patch the
     *  AUTO object distance is measured on. Null = fusion off or the crosshair is off. */
    val afBox: android.graphics.RectF? = null,
    /** AF regions the HAL reports using, in the same coordinates as [afBox]
     *  (diagnostics). Null = not reported, fusion off or the crosshair is off. */
    val afHalBoxes: List<android.graphics.RectF>? = null,
    /** The camera's own picture ([ThermalSource.videoFrame]): no temperatures — [temps]
     *  is empty, min/max are NaN, readouts, markers and the colour bar stay off. */
    val videoOnly: Boolean = false,
    /** A display-only in-between frame ([ViewerViewModel.frameInterp]): the picture is
     *  interpolated, everything else is the previous real frame's. */
    val interpolated: Boolean = false,
)

/**
 * Live viewer state. Temperature comes from the factory SDK only — it reports absolute
 * °C and runs its own NUC and shutter management.
 *
 * Our own reconstruction pipeline (FactoryNuc + Radiometry + flat-field + seam fixes)
 * was removed on 2026-09-16; see docs/OWN_PIPELINE_REMOVED.md for what it did and how to
 * bring it back from git history.
 */
class ViewerViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        const val TAG = "MagViewer"
        const val ACTION_USB_PERMISSION = "com.magnity.viewer.USB_PERMISSION"
        /** LocationManager.FUSED_PROVIDER, which the SDK only has from Android 12. */
        private const val FUSED_PROVIDER = "fused"
        /** AUTO 1/Z smoothing factor per thermal frame (~0.3 s time constant). */
        private const val AUTO_INVZ_ALPHA = 0.15f
        /** AI 對齊 loop gain per frame at full confidence (the net's slope ≈ −0.9: ~10 frames). */
        private const val ALIGN_GAIN = 0.3f
        /** Gain across the parallax line: calibration error does not move with the scene. */
        private const val ALIGN_OFF_GAIN = 0.05f
        /** Confidence (softmax peak over 165 shifts): below LO no update, full gain from HI,
         *  and a lock is only taken from ACQ. search32d on the phone dumps: a blank visible
         *  ≤ 0.09, another burst's visible (a wrong match) median 0.18, max 0.27; matched
         *  scenes 0.5–0.8. 2.16 updated from 0.05, so close-up false matches (0.07–0.10)
         *  drove the distance to the 0.4 m limit; a probe at ∞ in a close-up found the
         *  background at ~0.2 (fusion_train/scripts/sim_ranging.py). */
        private const val ALIGN_CONF_LO = 0.2f
        private const val ALIGN_CONF_HI = 0.45f
        private const val ALIGN_CONF_ACQ = 0.4f
        /** Answers in a row below ALIGN_CONF_LO (~5 s) before the image distance is dropped. */
        private const val ALIGN_LOST = 65
        /** Image ranging: nearest 0.4 m — nearer, the thermal footprint leaves the visible
         *  frame (MAG160 on the 14T Pro). */
        private const val IMG_MAX_INVZ = 2.5f
        /** The cross-line correction c0 + c1·(1/Z) (frame fractions; c1 per m⁻¹): a parallax
         *  line fitted from two calibrated distances can be tilted, and its error across the
         *  line grows as the object comes closer — 2.16's fixed ±0.05 ran out close up. */
        private const val ALIGN_C0_MAX = 0.05f
        private const val ALIGN_C1_MAX = 0.04f
        /** Per unmatched answer, the cross-line correction fades (half in ~65 answers, ~5 s). */
        private const val ALIGN_DECAY = 0.989f
        /** Unmatched answers per probe step, and the 1/Z the probe steps through: the net
         *  sees ±1.6 m⁻¹ around where it looks, so 0.8 apart leaves no gap. */
        private const val ALIGN_SCAN = 8
        private val ALIGN_LADDER = floatArrayOf(0f, 0.8f, 1.6f, 2.4f)
        /** 2 Hz ticks out of the calibrated range before the align panel opens (1.5 s). */
        private const val PROMPT_TICKS = 3
        /** Share of the previous smoothed edge map kept per visible frame — kills
         *  frame-to-frame Sobel flicker at the cost of one frame of trail. */
        private const val EDGE_IIR_KEEP = 0.5f
        /** Thermal gradient, as a fraction of the display range per pixel, at which
         *  the EDGES overlay is fully suppressed (double-edge suppression knee). */
        private const val GATE_GRAD_REL = 0.03f
        /** Sensor pixels added around the sampled patch when computing EDGES, so a small
         *  registration drift stays inside what already has history. */
        private const val EDGE_ROI_MARGIN = 8
        /** Wide search's on-screen zoom changes by this factor per +/− tap. */
        private const val WIDE_VIEW_STEP = 1.25f
        /** Upper limit of the picture's on-screen zoom ([viewZoom]). */
        const val VIEW_ZOOM_MAX = 8f
        /** The fusion zoom's default: also the mark of "never set" (see [zoomInEffect]). */
        const val DEFAULT_FUSION_ZOOM = 1.6f
        /** Per-frame processing stages timed for the status line, in order. */
        private val STAGES = arrayOf("in", "dn", "rng", "up", "fuse", "bmp", "rec")
        /** Real frames further apart than this are not interpolated (a stall, or so slow
         *  that half-way motion is a guess). */
        private const val INTERP_MAX_GAP_MS = 200f
        /** Past fields kept for a multi-frame upscaler (v6 takes 2; room for up to 5 frames). */
        private const val SR_HISTORY_MAX = 4
        /** AUTO gain (InfiRay's autoGainSwitch values): high → low when this share of the
         *  pixels is above GAIN_UP_C, low → high when this share is below GAIN_DOWN_C, each
         *  held for GAIN_TRIGGER_MS; no new switch within GAIN_HOLD_MS of the last one. */
        private const val GAIN_UP_C = 130f
        private const val GAIN_UP_SHARE = 0.10f
        private const val GAIN_DOWN_C = 110f
        private const val GAIN_DOWN_SHARE = 0.95f
        private const val GAIN_TRIGGER_MS = 5000L
        private const val GAIN_HOLD_MS = 7000L
        // auto AF (autoFocusStep)
        private const val AF_GRID = 8
        private const val AF_SETTLE_MS = 2500L
        private const val AF_STILL_MS = 1000L
        private const val AF_GAP_MS = 4000L
        private const val AF_STILL = 0.04f
        private const val AF_SCENE = 0.15f
        private const val AF_MIN_SPAN_C = 3f
        /** Manual focus (volume keys): the shortest gap between two steps. */
        private const val FOCUS_STEP_MS = 300L
        /** A frozen stream ([ThermalSource.frozenSince]): FFC after this long, reconnect
         *  after the longer one — not counting the first seconds after connect or a gain
         *  switch, while the module may still hold its picture. */
        private const val FROZEN_FFC_MS = 4000L
        private const val FROZEN_RECOVER_MS = 10_000L
        private const val FROZEN_GRACE_MS = 8000L
        /** .mgt frames waiting for the writer thread before new ones are dropped (~2 s). */
        private const val THERMAL_BACKLOG_MAX = 50
        private const val ST_IN = 0; private const val ST_DN = 1; private const val ST_RNG = 2
        private const val ST_UP = 3; private const val ST_FUSE = 4; private const val ST_BMP = 5
        private const val ST_REC = 6
        /** Smoothing of the stage timings (≈ the last 10 frames). */
        private const val STAGE_EMA = 0.1f
        /** Calibration wizard: suggested distance per step (m; the first, far one also takes ∞). */
        val WIZARD_STEPS_M = floatArrayOf(3f, 1f, 0.5f, 0.3f)
        /** Simple wizard: far, then two nearer points whose distance comes from the lens
         *  spacing ([FusionCalibration.invZFromParallax]) — nothing to measure there. */
        val WIZARD_SIMPLE_STEPS_M = floatArrayOf(3f, 1f, 0.4f)
        /** Nearer than the far point by at least this (1/m), or the two are one distance. */
        const val WIZARD_MIN_DINVZ = 0.2f
        /** A wizard sample further than this from the fitted line is flagged for a redo. */
        const val WIZARD_MAX_RESIDUAL_PX = 3f
        /** Consecutive frames one press of the fusion debug dump saves. */
        private const val FUSION_DUMP_FRAMES = 10
        // the auto range's glide (0.4 s) and AUTO γ's (1 s, slower, or the two together make the
        // picture pump) are in pipeline/AutoDisplay.kt, shared with the desktop app
        /** Default [minSpan], °C: a few times an uncooled core's noise (~50 mK), still
         *  narrow enough to show half-degree differences in the middle of the palette. */
        const val DEFAULT_MIN_SPAN = 1.0f
        /** Thermal SR speed guard: frames skipped after it loads (Vulkan warm-up), frames
         *  measured before judging, and the share of the camera's rate it must keep. */
        private const val SR_WARMUP_FRAMES = 25
        private const val SR_CHECK_FRAMES = 50
        private const val SR_MIN_RATE_SHARE = 0.65f
    }

    enum class Upscaler { BICUBIC, ANIME4K, NCNN }
    /** The SR button's choices: an [Upscaler] at 4×, or [NATIVE] = the sensor's own grid. */
    enum class SrMode { THERMAL, ANIME4K, BICUBIC, NATIVE }

    /** The connected camera's source; swapped in [connect] when another kind is plugged in. */
    @Volatile var sdk: ThermalSource = MagDeviceWrapper(); private set

    // ---- UI state ---------------------------------------------------------------

    /** UI text in the app's current language. Status and notices are built with it, so a
     *  line already on screen stays in the old language until it is next replaced. */
    fun str(@StringRes id: Int, vararg args: Any): String =
        getApplication<Application>().getString(id, *args)

    private fun plural(@PluralsRes id: Int, n: Int, vararg args: Any): String =
        getApplication<Application>().resources.getQuantityString(id, n, *args)

    // Per-app language (Android 13+ LocaleManager): the system stores it, shows it under
    // Settings → Apps → Language too, and applies it without restarting the activity.
    // "" = follow the system — the only choice before Android 13, where the drawer hides it.
    val languageSelectable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    var appLanguage by mutableStateOf(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            app.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
        else ""); private set

    fun setLanguage(tag: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        getApplication<Application>().getSystemService(LocaleManager::class.java)
            .applicationLocales = LocaleList.forLanguageTags(tag)
        appLanguage = tag
    }

    var status by mutableStateOf(str(R.string.st_disconnected)); private set
    var connected by mutableStateOf(false); private set
    var paused by mutableStateOf(false)

    // User settings persist across runs (SharedPreferences); runtime state below does not.
    private val prefs = app.getSharedPreferences("viewer_settings", Context.MODE_PRIVATE)
    private fun pref(key: String, def: Boolean, onSet: (Boolean) -> Unit = {}) =
        Persisted(prefs, key, def, { k, d -> getBoolean(k, d) }, { k, v -> putBoolean(k, v) },
                  onSet = onSet)
    private fun pref(key: String, def: Int) =
        Persisted(prefs, key, def, { k, d -> getInt(k, d) }, { k, v -> putInt(k, v) })
    private fun pref(key: String, def: Float, skipWrite: () -> Boolean = { false },
                     onSet: (Float) -> Unit = {}) =
        Persisted(prefs, key, def, { k, d -> getFloat(k, d) }, { k, v -> putFloat(k, v) },
                  skipWrite, onSet)

    var paletteName by Persisted(prefs, "palette", Palettes.NAMES.first(),
        { k, d -> getString(k, d)?.takeIf { it in Palettes.NAMES } ?: d },
        { k, v -> putString(k, v) })
    var autoScale: Boolean by pref("auto_scale", true) { auto ->
        // the auto range is kept in memory only; save it when it becomes the manual range
        if (!auto) prefs.edit().putFloat("scale_lo", scaleLo).putFloat("scale_hi", scaleHi).apply()
    }
    // Module measurement range the manual scale slider spans: the current gain's span on
    // a camera that switches gain, else the MAG160 spec (its SDK does not report one).
    val tempMinC: Float get() = gainSpans[gainNow]?.start ?: -20f
    val tempMaxC: Float get() = gainSpans[gainNow]?.endInclusive ?: 150f
    var scaleLo: Float by pref("scale_lo", 0f, skipWrite = { autoScale })   // manual display range, °C
    var scaleHi: Float by pref("scale_hi", 100f, skipWrite = { autoScale })
    /** Auto range is never narrower than this (°C); see [ImageOps.autoRange]. */
    var minSpan: Float by pref("min_span", DEFAULT_MIN_SPAN)
    /** Display gamma (contrast curve) of the palette, see [Palettes.lut]; display only. */
    var displayGamma: Float by pref("display_gamma", 1f)
    /** AUTO γ (the colour bar's AUTO button): γ follows the scene so its median
     *  temperature gets the palette's middle colour; a manual γ turns it off. */
    var autoGamma by pref("auto_gamma", false)
    /** The γ AUTO picked last (0.05 steps, glides like the range). */
    var autoGammaValue by mutableFloatStateOf(1f); private set
    private val autoGammaCalc = AutoGamma()       // processing thread
    /** The γ the picture uses: AUTO's or the manual one. */
    val shownGamma: Float get() = if (autoGamma) autoGammaValue else displayGamma
    /** The palette LUT as shown: [paletteName] through [shownGamma]. */
    fun displayLut(): IntArray = Palettes.lut(paletteName, shownGamma)
    // default = camera plugged straight into the phone's USB-C port, portrait UI
    var rotation by pref("rotation", 90)            // 0/90/180/270 clockwise
    var mirror by pref("mirror", true)
    var upscale by pref("upscale", 4)               // display upscale 1/2/4 (4 → 640×480)
    var upscaler by Persisted(prefs, "upscaler", Upscaler.NCNN,
        { k, d -> runCatching { Upscaler.valueOf(getString(k, d.name)!!) }.getOrDefault(d) },
        { k, v -> putString(k, v.name) },
        // picking Thermal SR again after the speed guard switched it off = keep it, slow or not
        onSet = { if (it == Upscaler.NCNN && srSwitchedForSpeed) srKeepSlow = true })
    /** The user chose Thermal SR over frame rate; the speed guard stays out of it. */
    var srKeepSlow by pref("sr_keep_slow", false)
    /** Thermal SR model size the user picked ([chooseSrTier]); a lighter one runs cooler.
     *  When none of that size is installed, the full model runs. */
    var srTier by Persisted(prefs, "sr_tier", SrTier.FULL,
        { k, d -> runCatching { SrTier.valueOf(getString(k, d.name)!!) }.getOrDefault(d) },
        { k, v -> putString(k, v.name) },
        onSet = { ncnnReload = true }); private set

    /** The SR button's current choice ([upscale] 1 = [SrMode.NATIVE]). */
    val srMode: SrMode get() = if (upscale <= 1) SrMode.NATIVE else when (upscaler) {
        Upscaler.NCNN -> SrMode.THERMAL
        Upscaler.ANIME4K -> SrMode.ANIME4K
        Upscaler.BICUBIC -> SrMode.BICUBIC
    }

    fun chooseSrMode(m: SrMode) {
        when (m) {
            SrMode.THERMAL -> upscaler = Upscaler.NCNN
            SrMode.ANIME4K -> upscaler = Upscaler.ANIME4K
            SrMode.BICUBIC -> upscaler = Upscaler.BICUBIC
            SrMode.NATIVE -> {}
        }
        upscale = if (m == SrMode.NATIVE) 1 else 4
    }

    /** The SR menu's pick; after the speed guard stepped down a size, picking again = keep it. */
    fun chooseSrTier(t: SrTier) {
        if (srSteppedForSpeed) srKeepSlow = true
        srTier = t
    }
    var spatialDenoise by pref("spatial_denoise", true)
    /**
     * The thermal SR model was trained on noisy, FPN-degraded input and denoises on its
     * own; a bilateral pass in front of it only removes detail the model reconstructs from
     * and costs frame time. Spatial denoise is skipped while this is true — the saved
     * setting is untouched, so it comes back with Anime4K / bicubic. Temporal denoise
     * stays: a single-frame model cannot remove frame-to-frame flicker.
     */
    val thermalSrActive: Boolean get() = upscaler == Upscaler.NCNN && upscale > 1
    var temporalDenoise by pref("temporal_denoise", true)   // display only — readouts stay per-frame
    /** Display frame interpolation ×2 (see [presentNow]); display only. */
    var frameInterp by pref("frame_interp", false)
    var temporalStrength by pref("temporal_strength", 0.85f)
    /** The Tiny1C / 1B module's own temporal filter: −1 = leave it as the module starts,
     *  0 = off … 3. Not stored in the module: set again on every connect and gain switch. */
    var moduleTnr by pref("module_tnr", -1); private set

    fun pickModuleTnr(level: Int) {
        moduleTnr = level
        if (!connected || !sdk.hasModuleTnr) return
        viewModelScope.launch(Dispatchers.IO) {
            if (!sdk.setModuleTnr(level)) notice = str(R.string.n_module_tnr_failed)
        }
    }

    /** The Tiny1C / 1B module's auto FFC: −1 = as the module starts, 0 = off (only the FFC
     *  button), else every that many s. The module's own schedule — an app timer would
     *  shutter on top of it. Not stored in the module: set again on every connect. */
    var ffcInterval by pref("ffc_interval", -1); private set

    fun pickFfcInterval(seconds: Int) {
        ffcInterval = seconds
        if (!connected || !sdk.hasFfcSchedule) return
        viewModelScope.launch(Dispatchers.IO) {
            if (!sdk.setFfcInterval(seconds)) notice = str(R.string.n_ffc_interval_failed)
        }
    }

    /** Flat field ([FlatField]: a bigger / add-on lens's ring) of this camera at this gain,
     *  subtracted from every frame while [flatFieldOn]; recordings get the corrected field. */
    var flatFieldOn by pref("flat_field_on", true)
    var flatField by mutableStateOf<FlatField?>(null); private set
    var flatCapturing by mutableStateOf(false); private set
    @Volatile private var flatCapture: FlatField.Capture? = null

    private fun flatKey() = "flat@${sdk.kind}" + if (gainSpans.isEmpty()) "" else "@${gainNow.name}"
    private fun loadFlatField() { flatField = FlatField.decode(prefs.getString(flatKey(), null)) }

    fun startFlatCapture() {
        if (!connected || flatCapture != null) return
        flatCapture = FlatField.Capture(sdk.width, sdk.height)
        flatCapturing = true
        notice = str(R.string.n_flat_hold)
    }

    /** Processing thread: one frame (°C, sensor orientation, no flat field yet). */
    private fun flatCaptureStep(degC: FloatArray) {
        val c = flatCapture ?: return
        c.add(degC)
        if (!c.done) return
        flatCapture = null
        val res = c.result()
        val key = flatKey()
        viewModelScope.launch {
            flatCapturing = false
            val f = res.field
            if (f == null) {
                notice = if (res.moved) str(R.string.n_flat_moved, "%.1f".format(res.movedC))
                         else str(R.string.n_flat_failed, "%.0f".format(res.spanC))
                return@launch
            }
            prefs.edit().putString(key, f.encode()).apply()
            flatField = f
            flatFieldOn = true
            notice = if (res.small) str(R.string.n_flat_small, "%.2f".format(f.spanC))
                     else str(R.string.n_flat_done, "%.1f".format(f.spanC))
        }
    }

    fun clearFlatField() {
        prefs.edit().remove(flatKey()).apply()
        flatField = null
    }
    /** DDE on the display ([DetailEnhance]); palette no longer linear in °C while on. */
    var detailEnhance by pref("detail_enhance", false)
    var showMaxRoi by pref("show_max", true)
    /** How long the on-screen MIN / MAX / CTR / ROI numbers hold, in ms: 500 / 1000 / 2000
     *  (2, 1 or 0.5 Hz; every frame was too fast to read). The MAX / MIN markers move at
     *  the same pace; captures stay per frame ([readingsOf]). */
    var readoutMs by pref("readout_ms", 1000)
    /** Focus by itself (MobIR 2S / 2T): after connecting, and when the camera holds still
     *  on a new scene ([autoFocusStep]). */
    var autoFocus by pref("auto_focus", true)
    var showMinRoi by pref("show_min", true)
    var showCenter by pref("show_center", true)
    /** Target emissivity handed to the SDK, (0, 1]; applied on connect and on change. */
    var emissivity: Float by pref("emissivity", 1.0f, onSet = { applyEmissivity() })
    /** Write the phone's location into snapshots and videos (needs precise location). */
    var geotag: Boolean by pref("geotag", false) { updateLocationUpdates() }
    /** Latest fix while [geotag] is on; null = none yet. */
    var location by mutableStateOf<Location?>(null); private set
    // the compat listener: before Android 11 LocationListener's other callbacks are abstract,
    // and a bare lambda dies with AbstractMethodError when the system calls one
    private val locationListener = LocationListenerCompat { location = it }
    private var locationActive = false

    // ---- visible-camera fusion (beta) ----
    var fusionOn: Boolean by pref("fusion_on", false) { updateFusionCamera() }
    var fusionMode by Persisted(prefs, "fusion_mode", Fusion.Mode.EDGES,
        { k, d -> runCatching { Fusion.Mode.valueOf(getString(k, d.name)!!) }.getOrDefault(d) },
        { k, v -> putString(k, v.name) })
    var fusionStrength by pref("fusion_strength", 0.6f)
    // manual registration: the visible FOV (~75°) is wider than the thermal lens (~50°)
    var fusionZoom by pref("fusion_zoom", DEFAULT_FUSION_ZOOM)
    var fusionDx by pref("fusion_dx", 0f)
    var fusionDy by pref("fusion_dy", 0f)
    var fusionRotation by pref("fusion_rotation", 90)   // visible sensor → portrait
    /** Wide search's on-screen zoom around the thermal footprint (the +/− buttons over the
     *  picture): 1 = the whole visible frame, up to [wideViewMax], where the footprint
     *  fills the screen as in overlay. Session only: wide search opens on the whole frame. */
    var wideView by mutableFloatStateOf(1f); private set
    /** The registration zoom of the last wide-search frame: [wideView]'s upper limit. */
    var wideViewMax by mutableFloatStateOf(1f); private set
    /** Processing thread: the last wide-search compose's registration + window. */
    private var fusedWide: FloatArray? = null
    fun wideZoomIn() { wideView = (wideView * WIDE_VIEW_STEP).coerceAtMost(wideViewMax) }
    fun wideZoomOut() { wideView = (wideView / WIDE_VIEW_STEP).coerceAtLeast(1f) }
    /** Pinch in wide search: [wideView] by [factor]; the screen bridges to the next frame. */
    fun wideZoomBy(factor: Float) { wideView = (wideView * factor).coerceIn(1f, wideViewMax.coerceAtLeast(1f)) }

    /** On-screen zoom of the picture outside wide search (pinch; the 1× button glides
     *  back): display only — readings, the colour range, snapshots and recordings keep the
     *  whole frame. [viewCx] / [viewCy]: the shown window's centre, 0..1 across the
     *  picture. Session only, like [wideView]. */
    var viewZoom by mutableFloatStateOf(1f); private set
    var viewCx by mutableFloatStateOf(0.5f); private set
    var viewCy by mutableFloatStateOf(0.5f); private set

    /** Zoom to [z], keeping the picture point under ([fx], [fy]) — 0..1 across the
     *  picture box — where it is on screen. */
    fun zoomViewAt(z: Float, fx: Float = 0.5f, fy: Float = 0.5f) {
        val z0 = viewZoom
        val z1 = z.coerceIn(1f, VIEW_ZOOM_MAX)
        val px = (fx - 0.5f) / z0 + viewCx
        val py = (fy - 0.5f) / z0 + viewCy
        viewZoom = z1
        setViewCentre(px - (fx - 0.5f) / z1, py - (fy - 0.5f) / z1)
    }

    /** Moves the zoomed picture by ([dx], [dy]), fractions of the picture box. */
    fun panView(dx: Float, dy: Float) = setViewCentre(viewCx - dx / viewZoom, viewCy - dy / viewZoom)

    private fun setViewCentre(cx: Float, cy: Float) {
        val h = 0.5f / viewZoom              // the window never leaves the picture
        viewCx = cx.coerceIn(h, 1f - h)
        viewCy = cy.coerceIn(h, 1f - h)
    }

    fun resetView() { viewZoom = 1f; viewCx = 0.5f; viewCy = 0.5f }
    /** Straight-line spacing between the phone's lens and the thermal lens, cm (ruler);
     *  0 = not entered. What the simple wizard turns an alignment into a distance with. */
    var fusionBaselineCm by pref("fusion_baseline_cm", 0f)
    /** The align sliders replace the range/action rows while this is on. */
    var fusionAligning by mutableStateOf(false)

    // ---- distance-compensated registration ----
    /** Where the object distance comes from; AUTO degrades to MANUAL while the
     *  lens focus distance is unreported or untrusted (see [effectiveDistanceSource]). */
    var fusionDistanceSource by Persisted(prefs, "fusion_dist_src",
        FusionCalibration.DistanceSource.MANUAL,
        { k, d -> runCatching {
            FusionCalibration.DistanceSource.valueOf(getString(k, d.name)!!) }.getOrDefault(d) },
        { k, v -> putString(k, v.name) })
    /** Manual slider position, linear in 1/Z over 0…[FusionCalibration.MAX_INVZ]. */
    var fusionManualInvZ by pref("fusion_manual_invz", 1f / 3f)
    /** Saved alignments at known distances, as a small JSON string. */
    var fusionCalibJson: String by Persisted(prefs, "fusion_calib", "",
        { k, d -> getString(k, d) ?: d }, { k, v -> putString(k, v) },
        onSet = { FusionCalibration.decodeSamples(it).let { ss ->
            calibFit = FusionCalibration.fit(ss); focusMap = FusionCalibration.FocusMap(ss) } })
    var calibSamples by mutableStateOf(FusionCalibration.decodeSamples(fusionCalibJson))
        private set
    @Volatile private var calibFit = FusionCalibration.fit(calibSamples)
    /** Fit over [calibSamples]; not [FusionCalibration.Fit.usable] until the first sample. */
    val calibFitState: FusionCalibration.Fit get() = calibFit
    /** Raw lens reading → 1/Z learned from the samples (UNCALIBRATED lenses). */
    @Volatile var focusMap = FusionCalibration.FocusMap(calibSamples); private set
    /** Offer to re-align when the focus leaves the calibrated range (AUTO). */
    var fusionCalibPrompt: Boolean by pref("fusion_calib_prompt", true)
    /** [ThermalSource.kind] of the last camera connected; the registration above
     *  (zoom / offset / samples) belongs to it — see [switchCameraProfile]. */
    var cameraKind by Persisted(prefs, "camera_kind", "mag160",
        { k, d -> getString(k, d) ?: d }, { k, v -> putString(k, v) })
    /** Draw the visible camera's AF window over the fused image. */
    var fusionCrosshair: Boolean by pref("fusion_crosshair", true)
    /** Wide search: AI colouring ([NcnnGuidedSr]) draws the thermal image lined up with what
     *  the visible camera sees, in place of the plain inset (PLAN_WIDE_COLORIZE.md).
     *  Switching it on tries again after a missing model or a failure. */
    var wideAi: Boolean by pref("wide_ai", false) { guidedSkip = null; guidedCpu = false }
    /** How long a thermal frame takes from the sensor to [prepare], in ms: AI colouring pairs
     *  it with the visible frame taken that much before it arrived, not the newest one — two
     *  moments apart are what ghosts when anything moves (PLAN_WIDE_COLORIZE.md C5). */
    var wideAiLagMs: Int by pref("wide_ai_lag_ms", 60)
    /** AI colouring on the GPU (Vulkan); off = the CPU, which was faster on the user's phone
     *  (Mali-G720: 63 vs 104 ms, 2.16-test4). Takes effect at the next frame. */
    var wideAiGpu: Boolean by pref("wide_ai_gpu", false) { guidedCpu = false }
    /** Use TinyAlignNet for alignment-only correction; thermal SR still runs (test7). */
    var wideAiAlign: Boolean by pref("wide_ai_align", false)
    /** Snap/Rec also write the per-pixel temperatures as a .mgt file. */
    var saveThermalData: Boolean by pref("save_thermal_data", false)
    /** Timing overlay on the thermal image (the main screen's Debug button). */
    var debugOsd: Boolean by pref("debug_osd", false)
    /** The align panel is open because of that prompt (not the drawer button). */
    var calibPromptActive by mutableStateOf(false); private set
    private var calibPromptSnoozed = false
    private var outOfRangeTicks = 0
    /** Distance currently driving the overlay ("≈3.0 m" / "∞"), updated per frame in fuse(). */
    var fusionDistanceLabel by mutableStateOf("∞"); private set

    // RGB focus diagnostics, mirrored from RgbCamera (~2 Hz) for the drawer line.
    var focusCalibration by mutableStateOf<Int?>(null); private set
    var focusDiopters by mutableStateOf<Float?>(null); private set
    var afActive by mutableStateOf(false); private set
    var afScanning by mutableStateOf(false); private set
    /** The centred AF window is in force (else the HAL meters the whole frame). */
    var afCentreRegion by mutableStateOf(false); private set
    /** Last CONTROL_AF_STATE, null = not reported. */
    var afState by mutableStateOf<Int?>(null); private set
    /** How many weighted AF regions the HAL reports; 0 = whole frame, null = not reported. */
    var halAfRegionCount by mutableStateOf<Int?>(null); private set
    /** Physical lens behind the logical camera (null = not reported) and how often it changed. */
    var activePhysicalId by mutableStateOf<String?>(null); private set
    var lensSwitches by mutableStateOf(0); private set
    private val rgbCameraLazy = lazy { RgbCamera(getApplication()) }
    private val rgbCamera by rgbCameraLazy
    /** From the Activity's onStart / onStop; read by the processing loop too. */
    @Volatile private var appVisible = true

    var spot: Pair<Int, Int>? by mutableStateOf(null)   // oriented (x,y), null = none
    /** Dragged area on the oriented grid (right/bottom exclusive); replaces [spot] and is
     *  replaced by it — one ROI at a time. Cleared like SPOT: its readout, or a long press
     *  while [spotOn]. */
    var roiBox: android.graphics.Rect? by mutableStateOf(null)

    /** SPOT / ROI switched on from its readout: only then does a tap (SPOT) or a drag (ROI)
     *  on the picture place one — a stray touch places nothing. */
    var spotOn by mutableStateOf(false); private set

    fun setSpot(x: Int, y: Int) { roiBox = null; spot = x to y; refreshReadings() }
    fun setBox(r: android.graphics.Rect) { spot = null; roiBox = r; refreshReadings() }
    fun clearRoi() { spot = null; roiBox = null }
    /** The SPOT readout: on (then tap or drag the picture), or off and cleared. */
    fun toggleSpot() { if (spotOn) { spotOn = false; clearRoi() } else spotOn = true }

    var lastFrame by mutableStateOf<FrameResult?>(null); private set
    /** The last real frame on screen: what captures take while an in-between frame shows
     *  (that frame carries this one's readouts anyway). */
    @Volatile var lastRealFrame: FrameResult? = null; private set
    /** The real frame the on-screen numbers come from, renewed every [readoutMs]. */
    private var readFrame by mutableStateOf<FrameResult?>(null)
    @Volatile private var readAtNs = 0L

    /** What the readouts and the image's labels read for [fr]: [fr] itself, or with
     *  [readoutMs] set the frame held since the last refresh — if it has [fr]'s grid. */
    fun readingsOf(fr: FrameResult?): FrameResult? {
        val held = readFrame
        return if (fr != null && held != null && readoutMs > 0 && !fr.videoOnly &&
                   !held.videoOnly && held.w == fr.w && held.h == fr.h) held else fr
    }

    /** A new SPOT / ROI reads the newest frame at once, not at the next refresh. */
    private fun refreshReadings() {
        lastRealFrame?.let { readFrame = it; readAtNs = System.nanoTime() }
    }
    var ffcBusy by mutableStateOf(false); private set
    /** The connected camera has a focus motor (MobIR 2S / 2T): the AF button shows. */
    var canFocus by mutableStateOf(false); private set
    var afBusy by mutableStateOf(false); private set
    /** °C span per gain of the connected camera; empty = it has one fixed range (MAG160,
     *  HIK) and the gain chip stays hidden. */
    var gainSpans by mutableStateOf<Map<Gain, ClosedFloatingPointRange<Float>>>(emptyMap()); private set
    /** The user's pick for this camera kind (saved as `gain_mode@<kind>`). */
    var gainMode by mutableStateOf(GainMode.HIGH); private set
    /** The gain the camera runs at now — [GainMode.AUTO] moves it. */
    var gainNow by mutableStateOf(Gain.HIGH); private set
    var sdkBusy by mutableStateOf(false); private set
    var fps by mutableFloatStateOf(0f); private set     // processed (= displayed) frames/s
    var recording by mutableStateOf(false); private set
    var recordStartMs by mutableStateOf(0L); private set
    /** transient user message (screenshot saved, …); the UI clears it */
    var notice by mutableStateOf<String?>(null)
    /** Per-stage timing text for the debug overlay; only built while [debugOsd] is on. */
    var debugInfo by mutableStateOf(""); private set
    /** Transcript of the last [runSdkSmokeTest], or the HIK 4117 diagnostic report (kept
     *  current while that camera is connected); null = neither. */
    var sdkLog by mutableStateOf<String?>(null); private set
    /** Open temperature capture (.mgt) being reviewed; null = live view. */
    var playback by mutableStateOf<ThermalPlayback?>(null); private set
    // above init, which loads them on Dispatchers.IO (see `connecting` below)
    /** Imported Thermal SR models: input sizes ("120x160", …) per model size; empty = only
     *  the APK's own. */
    var srImported by mutableStateOf<Map<SrTier, List<String>>>(emptyMap()); private set
    /** Model sizes installed (bundled or imported) — the ones the drawer lets you pick. */
    var srTiers by mutableStateOf(setOf(SrTier.FULL)); private set

    private var loop: Job? = null

    // Declared ABOVE init: init launches the auto-connect poll on Dispatchers.IO, which can
    // run before the constructor reaches properties declared further down — `connecting`
    // was still null there (NPE on launch, only on some starts).
    private val connecting = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var retryNotBefore = 0L        // cooldown after a failed open
    @Volatile private var lastDevId: String? = null   // detect replug (re-enumeration)
    /** A UVC device under an unknown id that failed to open or stream as a Tiny2C (a
     *  webcam, say): skipped by the poll until it is replugged (new deviceId). */
    @Volatile private var rejectedCandidate: String? = null
    @Volatile private var currentDevice: UsbDevice? = null

    /** One attached USB device, for the list shown while no camera streams. */
    data class UsbEntry(val id: String, val label: String?, val name: String?)
    /** Everything on the USB bus, refreshed by the 2 s poll. */
    var usbDevices by mutableStateOf<List<UsbEntry>>(emptyList()); private set
    /** "0A0A:2602 · Tiny2C" of the streaming camera; null when none. */
    var connectedUsb by mutableStateOf<String?>(null); private set

    private fun devKey(d: UsbDevice) = "${d.vendorId}:${d.productId}:${d.deviceId}"

    /** VID/PID pairs a Tiny2C has streamed from, "0a0a:2602,…" (see [ThermalSources.learned]). */
    private var tiny2cIds by Persisted(prefs, "tiny2c_ids", "",
        { k, d -> getString(k, d) ?: d }, { k, v -> putString(k, v) })

    init {
        // permission may have been revoked in system settings since the last run
        if (geotag && !hasLocationPermission()) geotag = false else updateLocationUpdates()
        if (fusionOn && !hasCameraPermission()) fusionOn = false else updateFusionCamera()
        refreshSrModelInfo()

        ThermalSources.learned = parseUsbIds(tiny2cIds)

        // Poll-based auto-connect — USB attach broadcasts are unreliable on newer
        // Androids; scanning UsbManager every 2 s always works.
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
            while (isActive) {
                val all = usb.deviceList.values.toList()
                usbDevices = all.map { d ->
                    UsbEntry(ThermalSources.idText(d), ThermalSources.label(d),
                             runCatching { d.productName }.getOrNull())
                }
                if (!connected && !connecting.get() && System.currentTimeMillis() >= retryNotBefore) {
                    val dev = all.firstOrNull { ThermalSources.isKnown(it) }
                        ?: all.firstOrNull {
                            ThermalSources.isCandidate(it) && devKey(it) != rejectedCandidate
                        }
                    if (dev != null) {
                        val devId = devKey(dev)
                        if (devId != lastDevId) {
                            retryNotBefore = 0L   // replug / re-enumeration → clear cooldown
                        }
                        // Only auto-connect a device we ALREADY have permission for.
                        // Permission is requested elsewhere (ATTACHED broadcast in
                        // MainActivity, and the manual Connect button) — NOT here — so
                        // we never spam the USB-permission dialog on every
                        // re-enumeration the way the old 2 s poll did.
                        if (usb.hasPermission(dev)) {
                            Log.i(TAG, "auto-connect")
                            connect(dev, true)
                        }
                    }
                }
                delay(2000)
            }
        }

        // Mirror the RGB focus diagnostics into Compose state (~2 Hz) so the drawer
        // line updates without the camera executor touching UI state itself. Only while
        // the phone camera runs: otherwise nothing there changes.
        viewModelScope.launch {
            while (isActive) {
                if (appVisible && rgbCameraLazy.isInitialized() && rgbCamera.running) {
                    focusCalibration = rgbCamera.focusCalibration
                    focusDiopters = rgbCamera.focusDiopters
                    afActive = rgbCamera.afActive
                    afScanning = rgbCamera.afScanning
                    afCentreRegion = rgbCamera.afCentreRegion
                    afState = rgbCamera.afState
                    halAfRegionCount = rgbCamera.halAfRegions?.size
                    activePhysicalId = rgbCamera.activePhysicalId
                    lensSwitches = rgbCamera.lensSwitches
                    checkCalibRange()
                }
                delay(500)
            }
        }
    }

    // ---- connection -----------------------------------------------------------


    fun connect(device: UsbDevice, permissionGranted: Boolean) {
        if (!ThermalSources.isCandidate(device)) return
        if (!connecting.compareAndSet(false, true)) {
            Log.i(TAG, "connect already in progress — skipping")
            return
        }
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                status = str(R.string.st_opening)
                sdk = ThermalSources.forDevice(device, sdk)
                switchCameraProfile(sdk.kind)
                sdk.open(ctx) { p -> status = str(R.string.st_cali_download, p) }
                sdk.start()
                if (!sdk.setEmissivity(emissivity)) Log.w(TAG, "emissivity not applied on connect")
                if (sdk.hasModuleTnr && moduleTnr >= 0 && !sdk.setModuleTnr(moduleTnr)) {
                    Log.w(TAG, "module TNR not applied on connect")
                }
                if (sdk.hasFfcSchedule && ffcInterval >= 0 && !sdk.setFfcInterval(ffcInterval)) {
                    Log.w(TAG, "auto FFC schedule not applied on connect")
                }
                initGain()
                loadFlatField()
                afAt = 0L
                canFocus = sdk.canFocus
                connected = true
                lastDevId = devKey(device)
                currentDevice = device
                connectedUsb = ThermalSources.idText(device) + " · " + when (sdk) {
                    is MagDeviceWrapper -> "MAG160"
                    is Hik4117Source -> "HIK 4117"
                    is com.magnity.viewer.usb.MobirSource -> "MobIR"
                    is com.magnity.viewer.usb.Tiny1Source -> if (sdk.kind == "tiny1b") "Tiny1B" else "Tiny1C"
                    else -> "Tiny2C"
                }
                (sdk as? Hik4117Source)?.let { sdkLog = it.report() }
                status = str(R.string.st_connected, sdk.width, sdk.height)
                startSdkLoop()
                // test builds: the stream test runs by itself, the tester only sends the report
                if ((sdk as? Hik4117Source)?.autoTest == true) runHik4117Test()
            } catch (e: Throwable) {
                Log.e(TAG, "connect failed", e)
                status = str(R.string.st_connect_failed,
                             "${ThermalSources.idText(device)}: ${e.message ?: ""}")
                runCatching { sdk.close() }
                connected = false
                if (!ThermalSources.isKnown(device)) rejectedCandidate = devKey(device)
                // let the firmware settle before the next auto-attempt
                retryNotBefore = System.currentTimeMillis() + 5000
            } finally {
                connecting.set(false)
            }
        }
    }

    fun disconnect() {
        loop?.cancel()
        streamGen++                          // the render thread drops what it still holds
        stopRecording()
        // Hold the connect gate until close() finishes, or the 2 s poll can start a new
        // open() while the old link is still being torn down.
        val gated = connecting.compareAndSet(false, true)
        viewModelScope.launch(Dispatchers.IO) {
            try { runCatching { sdk.close() } } finally { if (gated) connecting.set(false) }
        }
        connected = false
        connectedUsb = null
        resetView()
        flatCapture = null
        flatCapturing = false
        gainSpans = emptyMap()
        canFocus = false
        lastFrame = null
        lastRealFrame = null
        readFrame = null
        fps = 0f; fpsWindowStart = 0L; fpsWindowFrames = 0
        displayFps = 0f
        status = str(R.string.st_disconnected)
    }

    /** Drop the dead camera and let the 2 s poll reconnect (same devId retains USB
     *  permission, so no re-prompt). Used when the stream stalls without a clean
     *  re-enumeration — otherwise the loop would freeze on the last frame forever. */
    private fun recover() {
        Log.w(TAG, "stream recover: close SDK, poll will reconnect")
        runCatching { sdk.close() }
        connected = false
        connectedUsb = null
        gainSpans = emptyMap()
        canFocus = false
        // an unknown UVC device that never streamed is not a Tiny2C — don't loop on it
        currentDevice?.takeIf { !ThermalSources.isKnown(it) }?.let {
            rejectedCandidate = devKey(it)
            status = str(R.string.st_connect_failed, "${ThermalSources.idText(it)}: no frames")
        }
        retryNotBefore = System.currentTimeMillis() + 2000
    }

    /** A USB permission step that ended before [connect] (shown on the waiting screen). */
    fun reportUsb(message: String) {
        if (!connected) status = message
    }

    /** Manual connect: scan for the camera, reuse remembered permission or ask. */
    fun requestConnect() {
        val ctx = getApplication<Application>()
        val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        // a UVC device under an unknown id may still be a Tiny2C — tried only from here
        val dev = usb.deviceList.values.firstOrNull { ThermalSources.isKnown(it) }
            ?: usb.deviceList.values.firstOrNull { ThermalSources.isCandidate(it) } ?: run {
            status = str(R.string.st_not_found)
            return
        }
        if (usb.hasPermission(dev)) {
            connect(dev, true)
        } else {
            status = str(R.string.st_requesting_usb)
            usb.requestPermission(
                dev,
                android.app.PendingIntent.getBroadcast(
                    ctx, 0,
                    Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName),
                    android.app.PendingIntent.FLAG_MUTABLE,
                )
            )
        }
    }

    /** The SDK owns the shutter and its own NUC reference. */
    fun doFfc() {
        if (!connected || ffcBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            ffcBusy = true
            try {
                val ok = sdk.triggerFfc()
                temporalFilter.requestReset()   // don't blend pre-FFC frames into the new NUC
                srHistoryReset = true           // nor feed them to a multi-frame upscaler
                status = str(if (ok) R.string.st_ffc_done else R.string.st_ffc_failed)
            } finally {
                ffcBusy = false
            }
        }
    }

    /** Open or close the module's shutter by hand (MobIR debug test, 2.15.8). */
    fun moduleShutter(open: Boolean) {
        if (!connected) return
        viewModelScope.launch(Dispatchers.IO) {
            val ok = sdk.shutter(open)
            status = str(R.string.st_shutter, (if (open) "open" else "close") + if (ok) " OK" else " failed")
        }
    }

    /** One autofocus pass on a camera with a focus motor ([canFocus]). */
    fun doAutoFocus() {
        if (!connected || !canFocus || afBusy) return
        afAt = android.os.SystemClock.elapsedRealtime()   // auto AF waits for the lens
        viewModelScope.launch(Dispatchers.IO) {
            afBusy = true
            try {
                val ok = sdk.autoFocus()
                temporalFilter.requestReset()   // don't blend the blurred frames into the sharp ones
                srHistoryReset = true
                status = str(if (ok) R.string.st_af_done else R.string.st_af_failed)
            } finally {
                afBusy = false
            }
        }
    }

    private val focusBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** The volume keys focus by hand ([focusStep]): a camera with a focus motor is live on
     *  screen (not a capture in playback). */
    val volumeFocus: Boolean get() = connected && canFocus && playback == null

    /** When the last manual focus step went out (elapsedRealtime ms). */
    @Volatile private var focusStepAt = 0L

    /** One manual focus step (volume keys): the coarse one — the fine one does not move a
     *  2S. At most one per [FOCUS_STEP_MS], so holding a key steps at a pace one can stop
     *  on instead of the key repeat's ~20/s, which ran past the focus. */
    fun focusStep(near: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!volumeFocus || now - focusStepAt < FOCUS_STEP_MS) return
        if (!focusBusy.compareAndSet(false, true)) return
        focusStepAt = now
        // counts as a focus: auto AF leaves the hand-set one alone until the scene changes
        afAt = now
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ok = sdk.focusStep(near, fine = false)
                notice = str(if (!ok) R.string.n_focus_failed
                             else if (near) R.string.n_focus_near else R.string.n_focus_far)
            } finally {
                focusBusy.set(false)
            }
        }
    }

    /** When the last AF command went out (elapsedRealtime ms); 0 = none since connecting. */
    @Volatile private var afAt = 0L
    // auto AF, stage A thread only: the picture as block means ([afBlocks])
    private var afRef: FloatArray? = null       // what the last AF focused on
    private var afRefOf = -1L                   // the [afAt] that [afRef] belongs to
    private var afAnchor: FloatArray? = null    // the start of the current still stretch
    private var afStillSince = 0L

    /**
     * Auto AF, per frame on the stage A thread ([t]: the frame in °C, [w]×[h]). Focus once
     * the picture holds still for [AF_STILL_MS] after connecting, and again when it holds
     * still on a scene that differs from the one last focused on by [AF_SCENE] of its span
     * (the camera was pointed elsewhere) — not within [AF_GAP_MS] of the last AF. Each AF
     * gets [AF_SETTLE_MS] for the lens before the picture counts again.
     */
    private fun autoFocusStep(t: FloatArray, w: Int, h: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        val b = afBlocks(t, w, h)
        val at = afAt
        if (afBusy || (at != 0L && now - at < AF_SETTLE_MS)) { afAnchor = null; return }
        if (at != 0L && afRefOf != at) { afRef = b; afRefOf = at; afAnchor = null; return }
        val ref = if (at == 0L) null else afRef
        val scale = maxOf(spreadOf(ref ?: b), AF_MIN_SPAN_C)
        val anchor = afAnchor
        if (anchor == null || meanAbsDiff(b, anchor) > AF_STILL * scale) {
            afAnchor = b; afStillSince = now; return
        }
        if (now - afStillSince < AF_STILL_MS) return
        val due = if (at == 0L) true
                  else ref != null && now - at >= AF_GAP_MS && meanAbsDiff(b, ref) > AF_SCENE * scale
        if (due) { afAnchor = null; doAutoFocus() }
    }

    /** [t] ([w]×[h]) as [AF_GRID]×[AF_GRID] block means. */
    private fun afBlocks(t: FloatArray, w: Int, h: Int): FloatArray {
        val g = AF_GRID
        val sum = FloatArray(g * g); val cnt = IntArray(g * g)
        for (y in 0 until h) {
            val row = y * w; val by = y * g / h * g
            for (x in 0 until w) { val k = by + x * g / w; sum[k] += t[row + x]; cnt[k]++ }
        }
        for (k in sum.indices) if (cnt[k] > 0) sum[k] /= cnt[k]
        return sum
    }

    private fun spreadOf(a: FloatArray): Float = (a.maxOrNull() ?: 0f) - (a.minOrNull() ?: 0f)

    private fun meanAbsDiff(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }

    // ---- gain (Tiny1C/1B, Tiny2C, MobIR) ------------------------------------------

    private val gainBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** When the camera last changed gain (elapsedRealtime ms): AUTO waits after it. */
    @Volatile private var gainSwitchedAt = 0L
    /** Since when AUTO's switch condition has held (stage A thread); 0 = it does not. */
    private var gainCondSince = 0L

    /** Connect (IO thread): the camera's spans, this kind's saved mode, and the module set
     *  to match — it may still be in the gain a previous session left it in. */
    private fun initGain() {
        val spans = Gain.entries.mapNotNull { g -> sdk.gainSpan(g)?.let { g to it } }.toMap()
        gainSpans = spans
        if (spans.isEmpty()) return
        gainMode = runCatching {
            GainMode.valueOf(prefs.getString("gain_mode@${sdk.kind}", null) ?: "HIGH")
        }.getOrDefault(GainMode.HIGH)
        val g = if (gainMode == GainMode.LOW) Gain.LOW else Gain.HIGH   // AUTO starts high
        if (!sdk.setGain(g)) Log.w(TAG, "gain $g not applied on connect")
        gainNow = g
        gainSwitchedAt = android.os.SystemClock.elapsedRealtime()
        gainCondSince = 0L
    }

    /** The gain chip's menu. */
    fun chooseGain(m: GainMode) {
        if (gainSpans.isEmpty()) return
        gainMode = m
        prefs.edit().putString("gain_mode@${sdk.kind}", m.name).apply()
        gainCondSince = 0L
        when (m) {
            GainMode.HIGH -> applyGain(Gain.HIGH)
            GainMode.LOW -> applyGain(Gain.LOW)
            GainMode.AUTO -> {}          // from the current gain; the scene decides
        }
    }

    private fun applyGain(g: Gain) {
        if (!connected || g == gainNow || !gainBusy.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (sdk.setGain(g)) {
                    gainNow = g
                    gainSwitchedAt = android.os.SystemClock.elapsedRealtime()
                    // the new gain's frames are a different picture: start clean
                    temporalFilter.requestReset()
                    srHistoryReset = true
                    rangeGlide.snap()
                    // the module may take its own TNR default with the gain
                    if (sdk.hasModuleTnr && moduleTnr >= 0) sdk.setModuleTnr(moduleTnr)
                    loadFlatField()               // the ring is calibrated per gain
                    notice = str(R.string.n_gain_set, str(gainLabel(g)), gainSpanText(g))
                } else {
                    notice = str(R.string.n_gain_failed)
                }
            } finally {
                gainBusy.set(false)
            }
        }
    }

    /** "−20…150 °C" for [g] on the connected camera, "" when it has no such gain. */
    fun gainSpanText(g: Gain): String =
        gainSpans[g]?.let { "%.0f…%.0f °C".format(it.start, it.endInclusive) } ?: ""

    /**
     * AUTO, per frame on the stage A thread, with InfiRay's own `autoGainSwitch`
     * parameters (IRUVC sample): high → low once ≥ 10 % of the pixels stay above 130 °C for
     * 5 s; low → high once ≥ 95 % stay below 110 °C for 5 s; nothing within 7 s of a switch.
     * [above] / [below] count the frame's pixels over [GAIN_UP_C] / under [GAIN_DOWN_C].
     */
    private fun autoGainStep(above: Int, below: Int, n: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - gainSwitchedAt < GAIN_HOLD_MS || gainBusy.get()) { gainCondSince = 0L; return }
        val want = when (gainNow) {
            Gain.HIGH -> above >= n * GAIN_UP_SHARE
            Gain.LOW -> below >= n * GAIN_DOWN_SHARE
        }
        if (!want) { gainCondSince = 0L; return }
        if (gainCondSince == 0L) gainCondSince = now
        if (now - gainCondSince >= GAIN_TRIGGER_MS) {
            gainCondSince = 0L
            applyGain(if (gainNow == Gain.HIGH) Gain.LOW else Gain.HIGH)
        }
    }

    private var emissivityJob: Job? = null

    /** Slider drags fire on every step — push only the value it settles on. */
    private fun applyEmissivity() {
        emissivityJob?.cancel()
        emissivityJob = viewModelScope.launch(Dispatchers.IO) {
            delay(150)
            if (connected && !sdk.setEmissivity(emissivity)) notice = str(R.string.n_emis_not_applied)
        }
    }

    // ---- geo-tag --------------------------------------------------------------

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** Listen for fixes only while geo-tagging is on; a listener on the main executor just
     *  stores the fix, so nothing touches the processing loop. */
    @SuppressLint("MissingPermission")
    private fun updateLocationUpdates() {
        val ctx = getApplication<Application>()
        val lm = ctx.getSystemService(LocationManager::class.java) ?: return
        val want = geotag && hasLocationPermission()
        if (want == locationActive) return
        if (!want) {
            removeLocationUpdates(lm)
            locationActive = false
            location = null
            return
        }
        // "fused" is a platform provider from Android 12; older phones may still list one
        val providers = if (LocationManagerCompat.hasProvider(lm, FUSED_PROVIDER))
            listOf(FUSED_PROVIDER)
        else listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { LocationManagerCompat.hasProvider(lm, it) }
        val req = LocationRequestCompat.Builder(10_000)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateDistanceMeters(5f)
            .build()
        try {
            location = providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
            providers.forEach {
                LocationManagerCompat.requestLocationUpdates(lm, it, req, ctx.mainExecutor, locationListener)
            }
            locationActive = true
        } catch (e: Exception) {
            Log.e(TAG, "location updates failed", e)
            notice = str(R.string.n_location_unavailable, e.message ?: "")
        }
    }

    /** Removing a listener needs no location permission (the platform call asks for
     *  none); the compat wrapper is only annotated as if it did. */
    @SuppressLint("MissingPermission")
    private fun removeLocationUpdates(lm: LocationManager) {
        runCatching { LocationManagerCompat.removeUpdates(lm, locationListener) }
    }

    /** The fix to embed in a capture: null when geo-tag is off or the fix is over 10 min old. */
    private fun captureLocation(): Location? =
        location?.takeIf { geotag && System.currentTimeMillis() - it.time < 10 * 60_000 }

    // ---- visible-camera fusion ------------------------------------------------

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /** Main thread. The phone camera runs only while fusion is on AND the app is in the
     *  foreground — Android revokes background camera access anyway. */
    private fun updateFusionCamera() {
        if (!fusionOn) fusionAligning = false
        val want = fusionOn && appVisible && hasCameraPermission()
        if (want == (rgbCameraLazy.isInitialized() && rgbCamera.running)) return
        if (want) {
            rgbCamera.start { msg -> fusionOn = false; notice = str(R.string.n_visible_failed, msg) }
        } else {
            rgbCamera.stop()
            edgeSmooth = null
            edgeRoi = null
        }
    }

    /** From the Activity's onStart / onStop. */
    fun onAppVisible(visible: Boolean) {
        appVisible = visible
        updateFusionCamera()
    }

    // ---- distance compensation --------------------------------------------------

    /** The lens focus distance is trustworthy only at these calibration levels. */
    fun focusTrusted(): Boolean =
        focusCalibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE ||
        focusCalibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED

    /** AUTO can drive the overlay whenever the lens reports a focus reading. */
    private fun autoDistanceReady(): Boolean = focusDiopters != null

    /** The lens reading is used as diopters directly: a trusted lens, or an UNCALIBRATED
     *  one (often close in practice) until [focusMap] has learned from 2+ alignments. */
    fun focusRawAsDiopters(): Boolean = focusTrusted() || !focusMap.usable

    /** Lens reading → 1/Z: as-is (see [focusRawAsDiopters]), else through [focusMap]. */
    private fun focusToInvZ(d: Float): Float =
        if (focusRawAsDiopters()) d.coerceAtLeast(0f) else focusMap.invZAt(d)

    /** Distance source actually driving the overlay: AUTO falls back to MANUAL
     *  while the focus distance is unreported. */
    fun effectiveDistanceSource(): FusionCalibration.DistanceSource =
        if (fusionDistanceSource == FusionCalibration.DistanceSource.AUTO && !autoDistanceReady())
            FusionCalibration.DistanceSource.MANUAL
        else fusionDistanceSource

    /** Display text for an inverse distance: "∞", "1.5 m", "10 m". */
    fun distanceText(invZ: Float): String {
        if (invZ <= 1e-4f) return "∞"
        val z = 1f / invZ
        return if (z >= 10f) "%.0f m".format(z) else "%.1f m".format(z)
    }

    /** Save the current slider alignment as a sample at 1/invZ; the same distance
     *  (within 1 cm⁻¹… tolerance) replaces its previous sample. */
    fun addCalibSample(invZ: Float, zoom: Float, dx: Float, dy: Float) {
        val rest = calibSamples.filter { kotlin.math.abs(it.invZ - invZ) > 1e-4f }
        // record the lens reading too: it teaches AUTO the focus → distance map
        calibSamples = (rest + FusionCalibration.CalibSample(invZ, zoom, dx, dy, checkedFocus(invZ, rest)))
            .sortedByDescending { it.invZ }
        fusionCalibJson = FusionCalibration.encodeSamples(calibSamples)
        calibPromptActive = false
    }

    /** Distance the Save dialog should suggest from the lens; null = no reading. */
    fun suggestedInvZ(): Float? = focusDiopters?.let { focusToInvZ(it) }

    /** The align panel's Done. Leaving a prompt without saving snoozes it until the
     *  focus comes back into the calibrated range. */
    fun endAligning() {
        if (calibPromptActive) calibPromptSnoozed = true
        calibPromptActive = false
        fusionAligning = false
    }

    /** The prompt's Align button: seed the sliders from the fit's guess at the current
     *  distance — only a nudge should be needed — and open the panel. */
    fun startPromptedAlign() {
        val f = calibFit
        if (f.usable) {
            val d = focusDiopters
            val iz = if (d != null && autoDistanceReady()) focusToInvZ(d) else fusionManualInvZ
            val (z, x, y) = f.at(iz)
            fusionZoom = z; fusionDx = x; fusionDy = y
        }
        startAligning()
    }

    /** The prompt's dismiss: stay as we are until the focus is back in range. */
    fun dismissCalibPrompt() {
        calibPromptSnoozed = true
        calibPromptActive = false
    }

    /** ~2 Hz (main thread): raise the "align?" offer when the AUTO object distance sits
     *  more than [FusionCalibration.RANGE_TOL_M] outside the saved distances for
     *  [PROMPT_TICKS] ticks. The panel is NOT opened — the offer is a button over the
     *  image, so a passing focus change can't interrupt what you are looking at. */
    private fun checkCalibRange() {
        val d = focusDiopters
        // AI 對齊 measures the distance from the picture: no offer needed
        if (!fusionOn || fusionDistanceSource != FusionCalibration.DistanceSource.AUTO ||
            d == null || afScanning || imageRanging()) { outOfRangeTicks = 0; return }
        // compare in 1/Z: on an untrusted lens the reading goes through the learned map
        if (FusionCalibration.inRange(focusToInvZ(d), calibSamples.map { it.invZ })) {
            outOfRangeTicks = 0
            calibPromptSnoozed = false
            calibPromptActive = false
            return
        }
        if (!fusionCalibPrompt || calibPromptSnoozed || fusionAligning) return
        if (++outOfRangeTicks < PROMPT_TICKS) return
        outOfRangeTicks = 0
        calibPromptActive = true
    }

    private fun parseUsbIds(s: String): Set<Pair<Int, Int>> = s.split(',').mapNotNull { e ->
        val (v, p) = e.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
        (v.toIntOrNull(16) ?: return@mapNotNull null) to (p.toIntOrNull(16) ?: return@mapNotNull null)
    }.toSet()

    /** First frame from a Tiny2C under an id not in the list: remember it, so the next
     *  plug-in connects on its own. */
    private fun learnTiny2c() {
        val d = currentDevice ?: return
        if (sdk !is com.magnity.viewer.usb.Tiny2cSource || ThermalSources.isKnown(d)) return
        val learned = ThermalSources.learned + (d.vendorId to d.productId)
        ThermalSources.learned = learned
        tiny2cIds = learned.joinToString(",") { "%04x:%04x".format(it.first, it.second) }
        Log.i(TAG, "learned Tiny2C id ${ThermalSources.idText(d)}")
    }

    /**
     * Another kind of camera than last time: each lens sits elsewhere on the phone and has
     * its own field of view, so park this camera's mirror and registration under `<key>@<kind>` and
     * bring back the new camera's (the defaults on its first connect).
     */
    private fun switchCameraProfile(kind: String) {
        val old = cameraKind
        if (kind == old) {
            // first connect since mirror became per camera: the HIK 4117's own picture
            // is the right way round already (issue #4), the others keep what they had
            if (!prefs.contains("mirror@$kind")) {
                if (kind == "hik4117") mirror = false
                prefs.edit().putBoolean("mirror@$kind", mirror).apply()
            }
            return
        }
        prefs.edit()
            .putBoolean("mirror@$old", mirror)
            .putFloat("fusion_zoom@$old", fusionZoom)
            .putFloat("fusion_dx@$old", fusionDx)
            .putFloat("fusion_dy@$old", fusionDy)
            .putFloat("fusion_baseline_cm@$old", fusionBaselineCm)
            .putString("fusion_calib@$old", fusionCalibJson)
            .apply()
        mirror = prefs.getBoolean("mirror@$kind", kind != "hik4117")
        fusionZoom = prefs.getFloat("fusion_zoom@$kind", DEFAULT_FUSION_ZOOM)
        fusionDx = prefs.getFloat("fusion_dx@$kind", 0f)
        fusionDy = prefs.getFloat("fusion_dy@$kind", 0f)
        fusionBaselineCm = prefs.getFloat("fusion_baseline_cm@$kind", 0f)
        fusionCalibJson = prefs.getString("fusion_calib@$kind", "") ?: ""
        calibSamples = FusionCalibration.decodeSamples(fusionCalibJson)
        cameraKind = kind
        Log.i(TAG, "camera profile $old → $kind (${calibSamples.size} calibration samples)")
    }

    // ---- calibration file -------------------------------------------------------

    fun exportCalibration(uri: android.net.Uri) {
        val text = FusionCalibration.encodeFile(FusionCalibration.CalibFile(
            fusionRotation, fusionZoom, fusionDx, fusionDy, calibSamples))
        viewModelScope.launch(Dispatchers.IO) {
            notice = runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!
                    .use { it.write(text.toByteArray()) }
                plural(R.plurals.n_calib_exported, calibSamples.size, calibSamples.size)
            }.getOrElse { str(R.string.n_export_failed, it.message ?: "") }
        }
    }

    fun importCalibration(uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val f = runCatching {
                getApplication<Application>().contentResolver.openInputStream(uri)!!
                    .use { it.readBytes().decodeToString() }
            }.getOrNull()?.let { FusionCalibration.decodeFile(it) }
            withContext(Dispatchers.Main) {
                if (f == null) { notice = str(R.string.n_not_calib); return@withContext }
                fusionRotation = f.rotation
                fusionZoom = f.zoom; fusionDx = f.dx; fusionDy = f.dy
                calibSamples = f.samples.sortedByDescending { it.invZ }
                fusionCalibJson = FusionCalibration.encodeSamples(calibSamples)
                notice = plural(R.plurals.n_calib_imported, f.samples.size, f.samples.size)
            }
        }
    }

    fun deleteCalibSample(index: Int) {
        calibSamples = calibSamples.filterIndexed { i, _ -> i != index }
        fusionCalibJson = FusionCalibration.encodeSamples(calibSamples)
    }

    fun clearCalibSamples() {
        calibSamples = emptyList()
        fusionCalibJson = FusionCalibration.encodeSamples(calibSamples)
    }

    /** The lens reading to store with a sample at [invZ], or null (with a notice) when it
     *  contradicts the readings already in [others] — see [FusionCalibration.focusConsistent]. */
    private fun checkedFocus(invZ: Float, others: List<FusionCalibration.CalibSample>): Float? {
        val d = focusDiopters ?: return null
        if (FusionCalibration.focusConsistent(d, invZ, others)) return d
        notice = str(R.string.n_focus_dropped, distanceText(invZ))
        return null
    }

    // ---- calibration wizard (PLAN_CALIBRATION.md, B) ------------------------------

    /** Wizard page: null = not running, 0 = intro, 1..[wizardSteps].size = one distance
     *  each, past that = the summary. */
    var wizardStep by mutableStateOf<Int?>(null); private set
    /** Simple run (distances from the lens spacing) or the advanced, measured one. */
    var wizardSimple by mutableStateOf(true); private set
    /** Suggested distance per step of this run (m). */
    val wizardSteps: FloatArray get() = if (wizardSimple) WIZARD_SIMPLE_STEPS_M else WIZARD_STEPS_M

    /** tan of the visible camera's half field of view along upright x / y; null = the
     *  phone doesn't report its optics, and only the advanced wizard can run. */
    private fun uprightFovTan(): Pair<Float, Float>? {
        val (tx, ty) = rgbCamera.fovTan ?: return null
        // the upright frame's width runs along the sensor's y when it is mounted 90°/270°
        return if (fusionRotation == 90 || fusionRotation == 270) ty to tx else tx to ty
    }

    fun wizardSimpleAvailable(): Boolean = rgbCamera.fovTan != null

    /** Simple run, past the far step: 1/Z of the alignment on the sliders now, from its
     *  shift against the far sample. Null = not applicable, or not clearly nearer yet. */
    fun wizardComputedInvZ(): Float? {
        if (!wizardSimple || fusionBaselineCm <= 0f) return null
        val far = wizardTaken[1] ?: return null
        val (tx, ty) = uprightFovTan() ?: return null
        return FusionCalibration.invZFromParallax(far, fusionDx, fusionDy, tx, ty,
                                                  fusionBaselineCm / 100f)
            .takeIf { it >= far.invZ + WIZARD_MIN_DINVZ }
    }
    /** Samples taken in this run, by step; the saved calibration changes only on finish. */
    var wizardTaken by mutableStateOf(mapOf<Int, FusionCalibration.CalibSample>()); private set
    private var wizardBackup: Triple<Float, Float, Float>? = null

    /** Starting zoom from the two lenses' fields of view (the phone reports its own; see
     *  [ThermalSource.focalPx]); null = the phone camera doesn't report its optics. */
    /** The zoom the overlay uses without a calibration: the sliders' once moved off the
     *  default, else the optics' estimate ([estimatedZoom]: Camera2's field of view and the
     *  thermal camera's focal length) — the fixed 1.6 was ~25 % off for a MAG160 / 4117
     *  (≈ 2.2) or a Tiny1C (≈ 1.3) on a typical main camera, more than AI 對齊 can hide:
     *  it moves the overlay, it does not scale it. */
    fun zoomInEffect(): Float =
        if (fusionZoom == DEFAULT_FUSION_ZOOM) estimatedZoom() ?: fusionZoom else fusionZoom

    /** The live align panel: its sliders start from the zoom in effect, not the default. */
    fun startAligning() {
        if (fusionZoom == DEFAULT_FUSION_ZOOM) estimatedZoom()?.let { fusionZoom = it }
        fusionAligning = true
    }

    /** The panel's Reset: the optics' zoom (the default where there is none), no offset. */
    fun resetAlignSliders() {
        fusionZoom = estimatedZoom() ?: DEFAULT_FUSION_ZOOM
        fusionDx = 0f; fusionDy = 0f
    }

    fun estimatedZoom(): Float? {
        val vis = uprightFovTan()?.first ?: return null
        val ow = lastFrame?.w ?: return null           // oriented thermal width
        return (vis / (ow / 2f / sdk.focalPx)).takeIf { it in 1f..3f }
    }

    fun startWizard() {
        wizardBackup = Triple(fusionZoom, fusionDx, fusionDy)
        wizardTaken = emptyMap()
        fusionAligning = false
        wizardStep = 0
    }

    /** Intro → first distance: zoom from the optics, offsets from the old calibration if any. */
    fun wizardBegin(simple: Boolean) {
        wizardSimple = simple
        estimatedZoom()?.let { fusionZoom = it }
        calibFit.takeIf { it.usable }?.let { f -> fusionDx = f.dxAt(0f); fusionDy = f.dyAt(0f) }
        fusionAligning = true
        wizardStep = 1
    }

    /** The distance for this step was entered: pre-set X/Y from what is known so far, so
     *  only a nudge is left — the line once two distances exist, else the far sample. */
    fun wizardSeed(invZ: Float) {
        val ss = wizardTaken.values.toList()
        when {
            ss.map { it.invZ }.distinct().size >= 2 ->
                FusionCalibration.fit(ss).let { fusionDx = it.dxAt(invZ); fusionDy = it.dyAt(invZ) }
            ss.isNotEmpty() -> { fusionDx = ss[0].dx; fusionDy = ss[0].dy }
        }
    }

    /** Save the current alignment for this step at the measured [invZ]; ZOOM stays from the
     *  first step on, so every sample shares it. */
    fun wizardSave(invZ: Float) {
        val step = wizardStep ?: return
        val others = wizardTaken.filterKeys { it != step }
        val s = FusionCalibration.CalibSample(invZ, fusionZoom, fusionDx, fusionDy,
                                              checkedFocus(invZ, others.values.toList()))
        wizardTaken = others + (step to s)
        if (s.focusD != null || focusDiopters == null) notice = str(R.string.n_wizard_saved, distanceText(invZ))
        wizardAdvance()
    }

    fun wizardSkip() = wizardAdvance()

    /** Go to the next step that has no sample yet, else the summary. */
    private fun wizardAdvance() {
        val n = wizardSteps.size
        val next = (1..n).firstOrNull { it !in wizardTaken && it > (wizardStep ?: 0) }
        wizardStep = next ?: (n + 1)
        fusionAligning = next != null
    }

    /** Summary → take one step again. */
    fun wizardRedo(step: Int) {
        // simple run: the nearer points' distances were worked out from the far one
        wizardTaken = if (wizardSimple && step == 1) emptyMap() else wizardTaken - step
        wizardStep = step
        fusionAligning = true
    }

    /** Replace the calibration with this run's samples and let the lens drive the distance. */
    fun wizardFinish() {
        val ss = wizardTaken.values.sortedByDescending { it.invZ }
        if (ss.map { it.invZ }.distinct().size < 2) return
        calibSamples = ss
        fusionCalibJson = FusionCalibration.encodeSamples(calibSamples)
        fusionDistanceSource = FusionCalibration.DistanceSource.AUTO
        calibPromptActive = false
        wizardEnd()
        notice = str(R.string.n_wizard_done)
    }

    fun wizardCancel() {
        wizardBackup?.let { (z, x, y) -> fusionZoom = z; fusionDx = x; fusionDy = y }
        wizardEnd()
    }

    private fun wizardEnd() {
        wizardStep = null
        wizardTaken = emptyMap()
        wizardBackup = null
        fusionAligning = false
    }

    // exponential smoothing of the AUTO 1/Z so AF hunting doesn't jitter the overlay
    private var autoInvZ = 0f
    private var lastDistSrc: FusionCalibration.DistanceSource? = null

    /** Inverse distance in effect this frame (render thread): AI 對齊's image distance
     *  once it has one, else the distance source's. */
    private fun currentInvZ(): Float {
        val s = sourceInvZ()                       // keeps the focus filter running under AI
        return if (imageRanging()) (imgInvZ ?: s).coerceAtMost(IMG_MAX_INVZ) else s
    }

    private fun sourceInvZ(): Float {
        val src = effectiveDistanceSource()
        if (src != lastDistSrc) {           // seed the filter on entry — no jump
            lastDistSrc = src
            if (src == FusionCalibration.DistanceSource.AUTO)
                autoInvZ = rgbCamera.focusDiopters?.let { focusToInvZ(it) } ?: 0f
        }
        return when (src) {
            FusionCalibration.DistanceSource.INFINITY -> 0f
            FusionCalibration.DistanceSource.MANUAL -> fusionManualInvZ
            FusionCalibration.DistanceSource.AUTO -> {
                // trusted diopters are already 1/Z in m⁻¹ (0 = ∞); else learned map
                val d = rgbCamera.focusDiopters
                if (d != null && d >= 0f) autoInvZ += AUTO_INVZ_ALPHA * (focusToInvZ(d) - autoInvZ)
                autoInvZ
            }
        }
    }

    /** The registration in effect this frame: the fit evaluated at [invZ] once
     *  samples exist, else the manual sliders (also while aligning, so the
     *  sliders move the overlay live). */
    private data class Registration(val zoom: Float, val dx: Float, val dy: Float)

    private fun registration(invZ: Float): Registration {
        if (fusionAligning) return Registration(fusionZoom, fusionDx, fusionDy)
        val f = calibFit
        return if (f.usable) f.at(invZ).let { (z, x, y) -> Registration(z, x, y) }
               else Registration(zoomInEffect(), fusionDx, fusionDy)
    }

    /** Visible frame, registration and 1/Z the last [fuse] used (render thread). */
    private var lastFuse: Triple<RgbCamera.LumaFrame, Registration, Float>? = null

    // ---- fusion debug dump (PLAN_TRIANGULATION.md, B1) ----------------------------

    /** Frames of the current burst still to write; set from the UI, counted down by the processing loop. */
    @Volatile private var fusionDumpLeft = 0
    private var fusionDumpStamp = ""
    var fusionDumpCount by mutableStateOf(0); private set

    fun requestFusionDump() {
        if (fusionDumpLeft == 0) fusionDumpLeft = FUSION_DUMP_FRAMES
        // MAG160: also the SDK's own .ddt of this frame + its temperatures (PLAN_MAG160_WRAPPER.md 1b)
        (sdk as? MagDeviceWrapper)?.let { mag ->
            val dir = java.io.File(getApplication<Application>().getExternalFilesDir(null), "fusion_dump")
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
            viewModelScope.launch(Dispatchers.IO) {
                val ok = runCatching { mag.dumpDdt(dir, stamp) }.getOrDefault(false)
                withContext(Dispatchers.Main) { notice = if (ok) "MAG160 DDT: mag_$stamp" else "MAG160 DDT failed" }
            }
        }
    }

    /**
     * Processing thread: the raw oriented thermal field (°C), the same field after the
     * temporal/spatial denoisers, the visible frame of the same fuse() turned upright by
     * the mounting rotation, and the registration in effect, as
     * `<files>/fusion_dump/fd_<burst time>_<k>.{f32,dn.f32,u8,json}` for offline matching,
     * and the frame as shown ([shown], `.png`). With AI colouring ([gd]) also the network's
     * own inputs and outputs, in its geometry: `.ai_t.f32` (thermal, 0..1), `.ai_v.u8`
     * (visible crop), `.ai_out.u8` (field), `.ai_cov.u8` (coverage) — enough to rerun the
     * PyTorch model on exactly what the phone's ran on.
     */
    private fun dumpFusion(raw: FloatArray, dn: FloatArray, ow: Int, oh: Int, lo: Float, hi: Float,
                           gd: Guided?, shown: ArgbImage?) {
        val (fr, reg, invZ) = lastFuse ?: return
        val k = FUSION_DUMP_FRAMES - fusionDumpLeft
        if (k == 0) fusionDumpStamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
        val last = --fusionDumpLeft == 0
        val rot = fusionRotation
        val (vis, uw, uh) = uprightLuma(fr, rot)
        val therm = raw.copyOf()
        val thermDn = dn.copyOf()
        // the shown pixels live in a buffer the next frame reuses
        val png = shown?.let { Triple(it.px.copyOf(), it.w, it.h) }
        val kept = gd?.kept
        val ai = if (gd == null) "" else {
            val nw = if (gd.transpose) oh else ow
            val nh = if (gd.transpose) ow else oh
            val g = guided
            ",\"ai\":{\"net_w\":$nw,\"net_h\":$nh,\"transpose\":${gd.transpose}," +
                "\"crop\":[${gd.crop.joinToString(",")}],\"lo\":$lo,\"hi\":$hi," +
                "\"vulkan\":${g?.vulkan},\"int8\":${g?.int8},\"imported\":${g?.fromFiles},\"kept\":${kept != null}," +
                "\"ms\":[${g?.lastTimings()?.joinToString(",")}]," +
                "\"t_thermal_ns\":${gd.tThermal},\"t_visible_ns\":${gd.fr.tNs}," +
                "\"t_latest_ns\":${rgbCamera.latest()?.tNs},\"lag_ms\":${gd.lagMs}}"
        }
        // alignment-only mode: the net's own inputs (net geometry) and its correction
        // (the last answer's job: the one in flight is the other)
        val aj = if (gd == null && wideAiAlign) alignLast else null
        val alIn = aj?.let { it.t.copyOf() to it.v.copyOf() }
        val al = if (aj == null) "" else
            ",\"align\":{\"pred\":[${alignPred[0]},${alignPred[1]}],\"off\":[${alignOffXAt(aj.invZ)},${alignOffYAt(aj.invZ)}]," +
                "\"c0\":$alignC0,\"c1\":$alignC1,\"lock\":$alignLock,\"npu\":$alignOnNpu," +
                "\"conf\":$alignConf,\"img_invz\":${imgInvZ},\"src_invz\":${sourceInvZ()},\"job_invz\":${aj.invZ}," +
                "\"transpose\":$alignTransposed,\"bad\":$alignBad,\"v_size\":[${NcnnAlignNet.V_W},${NcnnAlignNet.V_H}]," +
                "\"ms\":${aj.ms},\"frames\":${aj.frames}}"
        val meta = "{\"thermal_w\":$ow,\"thermal_h\":$oh,\"visible_w\":$uw,\"visible_h\":$uh," +
            "\"fusion_rotation\":$rot,\"thermal_rotation\":$rotation,\"thermal_mirror\":$mirror," +
            "\"zoom\":${reg.zoom},\"dx\":${reg.dx},\"dy\":${reg.dy},\"invZ\":$invZ," +
            "\"distance_source\":\"${effectiveDistanceSource()}\",\"focus_diopters\":${rgbCamera.focusDiopters}," +
            "\"af_state\":${rgbCamera.afState}," +
            "\"calib\":${FusionCalibration.encodeSamples(calibSamples)}$ai$al}\n"
        val dir = java.io.File(getApplication<Application>().getExternalFilesDir(null), "fusion_dump")
        val stamp = "${fusionDumpStamp}_$k"
        fun f32(a: FloatArray) = java.nio.ByteBuffer.allocate(a.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .also { bb -> a.forEach { bb.putFloat(it) } }.array()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                dir.mkdirs()
                java.io.File(dir, "fd_$stamp.f32").writeBytes(f32(therm))
                java.io.File(dir, "fd_$stamp.dn.f32").writeBytes(f32(thermDn))
                java.io.File(dir, "fd_$stamp.u8").writeBytes(vis)
                java.io.File(dir, "fd_$stamp.json").writeText(meta)
                if (kept != null) {
                    java.io.File(dir, "fd_$stamp.ai_t.f32").writeBytes(f32(kept.t))
                    java.io.File(dir, "fd_$stamp.ai_v.u8").writeBytes(kept.v)
                    java.io.File(dir, "fd_$stamp.ai_out.u8").writeBytes(kept.field)
                    java.io.File(dir, "fd_$stamp.ai_cov.u8").writeBytes(kept.cover)
                }
                alIn?.let { (t, v) ->
                    java.io.File(dir, "fd_$stamp.al_t.f32").writeBytes(f32(t))
                    java.io.File(dir, "fd_$stamp.al_v.f32").writeBytes(f32(v))
                }
                png?.let { (px, w, h) ->
                    val bmp = android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
                    java.io.File(dir, "fd_$stamp.png").outputStream().use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                    bmp.recycle()
                }
            }.onFailure { Log.e(TAG, "fusion dump failed", it) }
            if (last) {
                fusionDumpCount++
                notice = str(R.string.n_fusion_dumped, fusionDumpCount)
            }
        }
    }

    /** Pack `<files>/fusion_dump` into one zip in the cache (`share/`, the FileProvider's
     *  root) for the share sheet; null when there is nothing to pack. */
    suspend fun zipFusionDumps(): java.io.File? = withContext(Dispatchers.IO) {
        val ctx = getApplication<Application>()
        val dir = java.io.File(ctx.getExternalFilesDir(null), "fusion_dump")
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) return@withContext null
        val out = java.io.File(ctx.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val zip = java.io.File(out, "fusion_dump_$stamp.zip")
        java.util.zip.ZipOutputStream(zip.outputStream().buffered()).use { zs ->
            for (f in files) {
                zs.putNextEntry(java.util.zip.ZipEntry("fusion_dump/${f.name}"))
                f.inputStream().use { it.copyTo(zs) }
                zs.closeEntry()
            }
        }
        zip
    }

    /** Delete every saved fusion dump (after sharing them). */
    fun clearFusionDumps() {
        val dir = java.io.File(getApplication<Application>().getExternalFilesDir(null), "fusion_dump")
        viewModelScope.launch(Dispatchers.IO) {
            val n = dir.listFiles()?.count { it.isFile && it.delete() } ?: 0
            notice = str(R.string.n_fusion_dumps_cleared, n)
        }
    }

    /** Visible luma turned upright by the mounting rotation [rot]: (pixels, width, height). */
    private fun uprightLuma(fr: RgbCamera.LumaFrame, rot: Int): Triple<ByteArray, Int, Int> {
        val lw = fr.width; val lh = fr.height
        val uw = if (rot == 90 || rot == 270) lh else lw
        val uh = if (rot == 90 || rot == 270) lw else lh
        val out = ByteArray(uw * uh)
        for (uy in 0 until uh) for (ux in 0 until uw) {
            // same sensor index as Fusion's rowPart + colPart
            val i = when (rot) {
                90 -> uy + (lh - 1 - ux) * lw
                180 -> (lh - 1 - uy) * lw + (lw - 1 - ux)
                270 -> (lw - 1 - uy) + ux * lw
                else -> uy * lw + ux
            }
            out[uy * uw + ux] = fr.data[i]
        }
        return Triple(out, uw, uh)
    }

    /** [fuse] publishes the AF window for the frame it just built (render thread). */
    private var afBoxOut: android.graphics.RectF? = null
    private var afHalBoxesOut: List<android.graphics.RectF>? = null

    /**
     * The visible camera's AF window in normalized coordinates of the composed frame.
     * Overlay modes map display → visible with n_vis = (n_disp − 0.5)/zoom + 0.5 + d, so
     * the lens centre comes back at 0.5 − d·zoom and the window's side scales with zoom;
     * wide search shows the visible frame through [win] ([Fusion.wideWindow]; the whole
     * frame at view 1, where the AF window sits dead centre at its true size).
     */
    private fun afBox(reg: Registration, win: FloatArray?): android.graphics.RectF? {
        if (!fusionCrosshair) return null
        val frac = RgbCamera.AF_CENTER_FRAC
        val cx = if (win != null) (0.5f - win[0]) / win[2] else 0.5f - reg.dx * reg.zoom
        val cy = if (win != null) (0.5f - win[1]) / win[2] else 0.5f - reg.dy * reg.zoom
        val half = if (win != null) frac / 2f / win[2] else frac * reg.zoom / 2f
        return android.graphics.RectF(cx - half, cy - half, cx + half, cy + half)
    }

    /**
     * The HAL-reported AF regions ([RgbCamera.halAfRegions], sensor-normalized) in the
     * composed frame's coordinates, for comparing with [afBox]. Sensor → upright by the
     * mounting rotation (the same mapping as Fusion's row/col parts), then the overlay
     * projection n_disp = (n_vis − 0.5 − d)·zoom + 0.5; wide search is the upright frame
     * seen through [win].
     */
    private fun afHalBoxes(reg: Registration, win: FloatArray?): List<android.graphics.RectF>? {
        if (!fusionCrosshair) return null
        val regions = rgbCamera.halAfRegions ?: return null
        fun up(sx: Float, sy: Float): Pair<Float, Float> = when (fusionRotation) {
            90 -> (1f - sy) to sx
            180 -> (1f - sx) to (1f - sy)
            270 -> sy to (1f - sx)
            else -> sx to sy
        }
        fun disp(n: Float, d: Float, w0: Float) =
            if (win != null) (n - w0) / win[2] else (n - 0.5f - d) * reg.zoom + 0.5f
        val wl = win?.get(0) ?: 0f; val wt = win?.get(1) ?: 0f
        return regions.map { r ->
            val (ax, ay) = up(r.left, r.top)
            val (bx, by) = up(r.right, r.bottom)
            android.graphics.RectF(disp(minOf(ax, bx), reg.dx, wl), disp(minOf(ay, by), reg.dy, wt),
                                   disp(maxOf(ax, bx), reg.dx, wl), disp(maxOf(ay, by), reg.dy, wt))
        }
    }

    /** Temporally smoothed EDGES map in sensor pixels — what compose() samples. */
    private var edgeSmooth: FloatArray? = null
    /** Visible frame and sensor rect [edgeSmooth] was last brought up to date for. */
    private var edgeCacheId = -1L
    private var edgeRoi: IntArray? = null
    /** Wide-search output, reused per frame (the Bitmap copies it). */
    private var wideBuf = IntArray(0)

    /**
     * Blend the visible camera into the display pixels (render thread). Overlay modes
     * draw into [img] in place; wide search returns the whole visible frame with the
     * thermal image inset, plus that inset's rect. Null = no visible frame yet, draw
     * thermal only. [gate] is the thermal-gradient gating field for EDGES
     * (see [thermalGate]).
     */
    private fun fuse(img: ArgbImage, gate: FloatArray?, gw: Int, gh: Int, gd: Guided? = null)
            : Pair<ArgbImage, android.graphics.RectF?>? {
        afBoxOut = null
        afHalBoxesOut = null
        // AI colouring lined the thermal image up with one visible frame: draw that one
        val fr = gd?.fr ?: rgbCamera.latest() ?: return null
        val invZ = gd?.invZ ?: currentInvZ()
        // AI 對齊: the image distance is already in invZ; add the off-line offset
        val baseReg = gd?.reg ?: registration(invZ)
        val ranging = gd == null && imageRanging()
        val reg = if (ranging) baseReg.copy(dx = baseReg.dx + alignOffXAt(invZ), dy = baseReg.dy + alignOffYAt(invZ))
        else baseReg
        lastFuse = Triple(fr, reg, invZ)
        val wide = fusionMode == Fusion.Mode.SEARCH
        val view = wideView
        val win = if (wide) Fusion.wideWindow(reg.zoom, reg.dx, reg.dy, view) else null
        fusedWide = win?.let { floatArrayOf(reg.zoom, reg.dx, reg.dy, it[0], it[1], it[2]) }
        afBoxOut = afBox(reg, win)
        afHalBoxesOut = afHalBoxes(reg, win)
        fusionDistanceLabel = (if (invZ <= 1e-4f) "∞" else "≈" + distanceText(invZ)) +
            if (ranging && imgInvZ != null) " AI" else ""
        val w = img.w; val h = img.h
        if (wide) {
            val zmax = reg.zoom.coerceAtLeast(1f)
            if (zmax != wideViewMax) wideViewMax = zmax
            val n = fr.width * fr.height
            if (wideBuf.size != n) wideBuf = IntArray(n)
            val r = Fusion.composeWide(img.px, w, h, fr.data, fr.width, fr.height,
                                       fusionStrength, reg.zoom, reg.dx, reg.dy,
                                       fusionRotation, view, wideBuf, gd?.res?.cover)
            return ArgbImage(r.pixels, r.width, r.height) to
                android.graphics.RectF(r.rectL, r.rectT, r.rectL + r.rectW, r.rectT + r.rectH)
        }
        val edge = if (fusionMode == Fusion.Mode.EDGES) edgesFor(fr, reg, w, h) else null
        Fusion.compose(img.px, w, h, fr.data, fr.width, fr.height, edge, gate, gw, gh,
                       fusionMode, fusionStrength,
                       reg.zoom, reg.dx, reg.dy, fusionRotation)
        return img to null
    }

    /**
     * The smoothed EDGES map, brought up to date for visible frame [fr] over the patch
     * this registration samples (plus a margin). Sobel runs once per visible frame, not
     * per thermal frame, and only again for the same frame if the patch moved outside
     * what was computed. Temporal IIR on the magnitude: Sobel flickers frame-to-frame on
     * noisy luma, the smoothed map is what compose() samples.
     */
    private fun edgesFor(fr: RgbCamera.LumaFrame, reg: Registration, dispW: Int, dispH: Int)
            : FloatArray {
        val sm = edgeSmooth?.takeIf { it.size == fr.data.size }
            ?: FloatArray(fr.data.size).also { edgeSmooth = it; edgeRoi = null }
        val want = Fusion.sampledRect(dispW, dispH, fr.width, fr.height,
                                      reg.zoom, reg.dx, reg.dy, fusionRotation) ?: return sm
        val have = edgeRoi
        val covered = have != null && have[0] <= want[0] && have[1] <= want[1] &&
                      have[2] >= want[2] && have[3] >= want[3]
        if (edgeCacheId != fr.id || !covered) {
            val m = EDGE_ROI_MARGIN
            val roi = intArrayOf((want[0] - m).coerceAtLeast(0), (want[1] - m).coerceAtLeast(0),
                                 (want[2] + m).coerceAtMost(fr.width),
                                 (want[3] + m).coerceAtMost(fr.height))
            Fusion.smoothEdges(fr.data, fr.width, fr.height, roi, have, sm, EDGE_IIR_KEEP)
            edgeRoi = roi
            edgeCacheId = fr.id
        }
        return sm
    }

    override fun onCleared() {
        if (rgbCameraLazy.isInitialized()) rgbCamera.stop()
        if (locationActive) {
            getApplication<Application>().getSystemService(LocationManager::class.java)
                ?.let { removeLocationUpdates(it) }
        }
        loop?.cancel()
        // each closes behind the frames already queued for it; shutdown() lets them run
        recorder?.let { r -> recorder = null; runCatching { recExec.execute { r.stop() } } }
        thermalWriter?.let { t -> thermalWriter = null; runCatching { thermalExec.execute { t.close() } } }
        recExec.shutdown()
        thermalExec.shutdown()
        playback?.close(); playback = null
        // ncnn and Anime4K belong to the render thread: close them there, after whatever
        // frame it is still finishing
        streamGen++
        runCatching { renderExec.execute { anime4k?.close(); ncnn?.close(); guided?.close() } }
        renderExec.shutdown()
        runCatching { alignExec.execute { alignNet?.close(); alignNet = null; alignNpu?.close(); alignNpu = null } }
        alignExec.shutdown()
        presentExec.shutdownNow()
        runCatching { sdk.close() }
    }

    // ---- processing loop --------------------------------------------------------

    /**
     * The SDK pushes frames from its own thread into the [ThermalSource]; this picks each
     * new one up as soon as it lands. No FFC bookkeeping — the SDK does its own.
     */
    private fun startSdkLoop() {
        loop?.cancel()
        val gen = ++streamGen
        loop = viewModelScope.launch(Dispatchers.Default) {
            val startedAt = System.currentTimeMillis()
            val startedAtE = android.os.SystemClock.elapsedRealtime()
            var frozenFfcSent = false
            var lastSeen = 0L
            var lastSeenAt = startedAt
            var lastProcessed = -1L
            var lastVideo = 0L
            var learnChecked = false
            rangeGlide.snap()
            srHistoryReset = true
            var hidden = false
            // the next frame: the source's doorbell when it has one, else a short poll
            suspend fun idle(pollMs: Long) {
                val sig = sdk.frameSignal
                if (sig != null) sig.await(1000) else delay(pollMs)
            }
            while (isActive && connected) {
                if (paused) { delay(50); continue }

                val fc = sdk.frameCount
                val now = System.currentTimeMillis()
                if (sdk.stallRecovery && fc == 0L && now - startedAt > 8000) {
                    Log.w(TAG, "SDK delivered no frames — recovering")
                    recover(); break
                }
                if (sdk.stallRecovery && fc == lastSeen && fc > 0L && now - lastSeenAt > 6000) {
                    Log.w(TAG, "SDK stream stalled — recovering")
                    recover(); break
                }
                // frames still coming but frozen (a MobIR 2S after a while, 12-05): FFC
                // once, then reconnect
                // (not in a low-gain range: a scene below its floor may read flat for real)
                val fz = if (gainNow == Gain.LOW && gainSpans.isNotEmpty()) 0L else sdk.frozenSince
                if (fz == 0L) frozenFfcSent = false
                else {
                    val nowE = android.os.SystemClock.elapsedRealtime()
                    val age = nowE - maxOf(fz, maxOf(startedAtE, gainSwitchedAt) + FROZEN_GRACE_MS)
                    if (age > FROZEN_RECOVER_MS) {
                        Log.w(TAG, "SDK stream frozen — recovering")
                        recover()
                        status = str(R.string.st_frozen_reconnect)
                        break
                    }
                    if (age > FROZEN_FFC_MS && !frozenFfcSent) {
                        Log.w(TAG, "SDK stream frozen — FFC")
                        frozenFfcSent = true
                        notice = str(R.string.n_frozen_ffc)
                        doFfc()
                    }
                }
                if (fc != lastSeen) { lastSeen = fc; lastSeenAt = now }
                if (fc > 0L && !learnChecked) { learnChecked = true; learnTiny2c() }

                // App in the background, or a capture open in playback, and not recording:
                // nobody sees the live picture, so no denoise / upscaling / interpolation
                // (the phone used to stay warm; playback gets the render thread to itself).
                // The camera keeps streaming, so the stall checks above still run.
                if ((!appVisible || playback != null) && !recording) {
                    hidden = true
                    lastProcessed = fc
                    delay(250)
                    continue
                }
                if (hidden) {
                    // back on screen: start clean instead of gliding from a stale scene
                    hidden = false
                    rangeGlide.snap()
                    srHistoryReset = true
                    temporalFilter.requestReset()
                }

                // no temperatures from this camera: show its own picture instead
                val vs = sdk.videoSeq
                if (fc == 0L && vs > 0L) {
                    if (vs == lastVideo) { idle(4); continue }
                    lastVideo = vs
                    val t0 = System.nanoTime()
                    val bmp = sdk.videoFrame()
                    if (bmp == null) { delay(20); continue }
                    lastFrame = videoResult(bmp).also { lastRealFrame = it }
                    tickFps()
                    status = frameStatus(vs, t0) + " · video only"
                    if (debugOsd) debugInfo = debugText()
                    (sdk as? Hik4117Source)?.let { sdkLog = it.report() }
                    continue
                }
                // process each SDK frame once, as soon as it lands (no fixed period)
                if (fc == lastProcessed) { idle(4); continue }
                val temp = sdk.getTemperatureData()
                if (temp == null) { delay(20); continue }
                lastProcessed = fc
                try {
                    // stage A here; upscaling, fusion and the Bitmap run on the render
                    // thread, so this frame's prep overlaps the previous frame's network
                    submitRender(prepare(temp, fc, gen))
                } catch (e: Throwable) {
                    Log.e(TAG, "display error", e)
                    status = "display: ${e::class.java.simpleName}: ${e.message}"
                }
            }
        }
    }

    // ---- render thread (pipeline stage B) -----------------------------------------

    /** Bumped on every new stream and on disconnect: frames of an older one still in the
     *  render thread are dropped instead of overwriting the new state. */
    @Volatile private var streamGen = 0

    /**
     * Stage B of the pipeline: Thermal SR / Anime4K, fusion and the frame's Bitmap. One
     * thread, so ncnn, Anime4K and the fusion state are only ever touched from here; the
     * processing loop (stage A) hands each frame over through [renderSlot] and goes on
     * with the next. Throughput is then the slower stage's, not the sum of both.
     */
    private val renderExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sr-render")
    }
    /** One-frame mailbox: a frame not yet picked up is replaced by the newer one. */
    private val renderSlot = java.util.concurrent.atomic.AtomicReference<Prepared?>(null)
    /** Frames stage A prepared that stage B never got to (it was still busy). */
    @Volatile private var renderDropped = 0L

    private fun submitRender(p: Prepared) {
        if (renderSlot.getAndSet(p) != null) { renderDropped++; return }
        // the slot was empty: no drain is pending for it, so queue one (each drain takes
        // at most one frame, whichever is newest when it runs)
        runCatching { renderExec.execute { renderSlot.getAndSet(null)?.let(::deliver) } }
    }

    /** Render thread: finish [p] and publish it. */
    private fun deliver(p: Prepared) {
        if (p.gen != streamGen) return
        try {
            val tB = System.nanoTime()
            val res = finish(p)
            if (p.gen != streamGen) return
            present(res, p.shown, p.gen)
            val tRec = System.nanoTime()
            // the pipeline runs at its slower stage's pace
            checkSrSpeed(maxOf(p.prepMs, (tRec - tB) / 1e6f))
            feedRecorder(res)
            lap(ST_REC, tRec)
            tickFps()
            status = frameStatus(p.fc, p.t0)
            if (debugOsd) debugInfo = debugText()
            (sdk as? Hik4117Source)?.let { sdkLog = it.report() }
        } catch (e: Throwable) {
            Log.e(TAG, "display error", e)
            status = "display: ${e::class.java.simpleName}: ${e.message}"
        }
    }

    // ---- present thread (display frame interpolation) ------------------------------

    /**
     * Puts finished frames on screen. With [frameInterp] off it only forwards them; on, it
     * shows each real frame's in-between frame as soon as the real one arrives and the
     * real one half a frame period later, so the picture moves at twice the rate and real
     * frames show ~½ period late. Its own thread: the flow + warp (a few ms on the CPU)
     * then overlaps the next frame's upscaling instead of adding to it.
     */
    private val presentExec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "present")
    }
    private val interp by lazy { FrameInterp() }               // present thread

    /** The last real frame, its field (what it was upscaled from) and its pixels. */
    private class Shown(val fr: FrameResult, val field: FloatArray, val px: IntArray, val gen: Int)

    // present thread only
    private var presPrev: Shown? = null
    private var presPending: java.util.concurrent.ScheduledFuture<*>? = null
    private var presPendingFrame: FrameResult? = null
    private var presPendingGen = 0
    private var presLastNs = 0L
    private var presPeriodMs = 0f
    private var pxSpare = IntArray(0)
    private val interpMs = FloatArray(2)
    private var shownWindowStart = 0L
    private var shownWindowFrames = 0
    /** Frames/s on screen, interpolated ones included ([frameInterp]); present thread. */
    var displayFps by mutableFloatStateOf(0f); private set
    /** Debug overlay line for the interpolation (written by the present thread). */
    @Volatile private var interpNote = ""

    /** Render thread: hand a finished real frame and the field it came from over. */
    private fun present(res: FrameResult, field: FloatArray, gen: Int) {
        runCatching { presentExec.execute { presentNow(res, field, gen) } }
    }

    private fun show(fr: FrameResult, real: Boolean) {
        lastFrame = fr
        val now = System.nanoTime()
        if (real) {
            lastRealFrame = fr
            val held = readFrame
            val ms = readoutMs
            if (ms <= 0 || held == null || held.w != fr.w || held.h != fr.h ||
                held.videoOnly != fr.videoOnly || now - readAtNs >= ms * 1_000_000L) {
                readFrame = fr; readAtNs = now
            }
        }
        if (shownWindowStart == 0L) shownWindowStart = now
        shownWindowFrames++
        if (now - shownWindowStart >= 1_000_000_000L) {
            displayFps = shownWindowFrames * 1e9f / (now - shownWindowStart)
            shownWindowStart = now; shownWindowFrames = 0
        }
    }

    /** A real frame still waiting for its slot goes up now (before a newer one). */
    private fun flushPending() {
        presPending?.cancel(false)
        presPending = null
        val fr = presPendingFrame ?: return
        presPendingFrame = null
        if (presPendingGen == streamGen) show(fr, real = true)
    }

    private fun presentNow(res: FrameResult, field: FloatArray, gen: Int) {
        if (gen != streamGen) return
        flushPending()
        val now = System.nanoTime()
        val gapMs = if (presLastNs == 0L) 0f else (now - presLastNs) / 1e6f
        presLastNs = now
        if (gapMs in 1f..INTERP_MAX_GAP_MS) {
            presPeriodMs = if (presPeriodMs == 0f) gapMs else presPeriodMs + 0.2f * (gapMs - presPeriodMs)
        }
        if (!frameInterp) {
            presPrev = null
            interpNote = ""
            show(res, real = true)
            return
        }
        // this frame's pixels: for the in-between frame now, and as the next one's "previous"
        val bw = res.bitmap.width; val bh = res.bitmap.height
        val px = pxSpare.takeIf { it.size == bw * bh } ?: IntArray(bw * bh)
        res.bitmap.getPixels(px, 0, bw, 0, 0, bw, bh)
        val prev = presPrev
        val why = when {
            prev == null || prev.gen != gen -> "first frame"
            res.inset != null || res.videoOnly -> "wide search"
            prev.fr.w != res.w || prev.fr.h != res.h || prev.px.size != px.size -> "size changed"
            gapMs !in 1f..INTERP_MAX_GAP_MS -> "gap %.0f ms".format(gapMs)
            else -> null
        }
        var mid: FrameResult? = null
        if (why == null && prev != null) {
            val out = interp.interpolate(prev.field, field, res.w, res.h, res.scaleLoC,
                                         res.scaleHiC, prev.px, px, bw, bh)
            val st = interp.stats
            for (i in 0..1) interpMs[i] += STAGE_EMA * (st[i] - interpMs[i])
            interpNote = "interp ×2 · flow %.1f · warp %.1f ms · occl %.0f%% · |F| %.1f px · display %.1f fps"
                .format(interpMs[0], interpMs[1], st[2] * 100f, st[3], displayFps) +
                (if (out == null) " · skipped (cut)" else "")
            if (out != null) {
                mid = prev.fr.copy(
                    bitmap = android.graphics.Bitmap.createBitmap(
                        out, bw, bh, android.graphics.Bitmap.Config.ARGB_8888),
                    interpolated = true)
            }
        } else {
            interpNote = "interp ×2 · off this frame: $why · display %.1f fps".format(displayFps)
        }
        pxSpare = prev?.px ?: IntArray(0)          // the older buffer is free again
        presPrev = Shown(res, field, px, gen)
        if (mid == null) { show(res, real = true); return }
        show(mid, real = false)
        // the real frame half a period later, so frames land evenly spaced
        val waitUs = ((presPeriodMs / 2f) * 1000f).toLong() - (System.nanoTime() - now) / 1000L
        if (waitUs < 1000L) { show(res, real = true); return }
        presPendingFrame = res
        presPendingGen = gen
        presPending = presentExec.schedule({ flushPending() }, waitUs,
                                           java.util.concurrent.TimeUnit.MICROSECONDS)
    }

    /**
     * One frame as stage A hands it to stage B: everything up to the display range, with
     * arrays of its own — the temporal filter and DDE reuse their buffers, so [dn] and
     * [shown] are this frame's copies.
     */
    private class Prepared(
        val gen: Int, val fc: Long, val t0: Long, val prepMs: Float,
        /** Oriented °C before any smoothing (SPOT, .mgt). */
        val raw: FloatArray,
        /** After the temporal/spatial denoisers (EDGES gate, fusion dump). */
        val dn: FloatArray,
        /** What gets upscaled: [dn], or its DDE. */
        val shown: FloatArray,
        /** The [shown] fields of the frames before this one, newest first (multi-frame SR). */
        val history: List<FloatArray>,
        val ow: Int, val oh: Int, val lo: Float, val hi: Float,
        val mn: Float, val mx: Float, val mnI: Int, val mxI: Int,
        val fpa: Long?, val emissivity: Float,
    )

    /**
     * SDK values are already absolute temperature, so the whole domain here is °C.
     *
     * min/max are taken BEFORE any smoothing — the denoisers pull in the extremes, and
     * on this path the reading is the point.
     *
     * Stage A (processing loop): up to the display range; [finish] does the rest on the
     * render thread.
     */
    private fun prepare(tempMilliC: IntArray, fc: Long, gen: Int): Prepared {
        val t0 = System.nanoTime()
        var t = t0
        val w = sdk.width; val h = sdk.height
        val degC = FloatArray(tempMilliC.size) { MagDeviceWrapper.degC(tempMilliC[it]) }
        // the lens ring: learnt from the uncorrected frames, then taken off before anything
        // reads them (SPOT, the range, .mgt)
        if (flatCapture != null) flatCaptureStep(degC)
        if (flatFieldOn) flatField?.apply(degC, w, h)

        val raw = orient(degC, w, h)          // absolute °C, what SPOT and .mgt read
        var oriented = raw
        val ow: Int; val oh: Int
        if (rotation % 180 == 0) { ow = w; oh = h } else { ow = h; oh = w }

        var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE
        var mnI = 0; var mxI = 0
        val autoGain = gainMode == GainMode.AUTO && gainSpans.isNotEmpty()
        var above = 0; var below = 0
        for (i in oriented.indices) {
            val v = oriented[i]
            if (v < mn) { mn = v; mnI = i }
            if (v > mx) { mx = v; mxI = i }
            if (autoGain) {
                if (v > GAIN_UP_C) above++
                if (v < GAIN_DOWN_C) below++
            }
        }
        if (autoGain) autoGainStep(above, below, oriented.size)
        if (canFocus && autoFocus && connected) autoFocusStep(raw, ow, oh)
        if (debugOsd) {
            // frame-to-frame change: ~0 means the camera keeps sending the same picture
            prevRaw?.takeIf { it.size == raw.size }?.let { p ->
                var s = 0f
                for (i in raw.indices) s += abs(raw[i] - p[i])
                frameDiffC = s / raw.size
            }
            prevRaw = raw
        }
        t = lap(ST_IN, t)

        oriented = temporal(oriented)
        // the camera's own shutter (auto-FFC) or a jump of the whole scene: a multi-frame
        // upscaler must not mix the frames before it in either
        if (temporalDenoise && temporalFilter.lastSceneCut) srHistoryReset = true
        if (spatialDenoise && !thermalSrActive) {
            // sigmaColor is in °C — 80 counts of range tolerance would be 80 °C here
            // and would flatten the whole scene.
            oriented = ImageOps.bilateral(oriented, ow, oh, 5, 0.5f, 5f)
        }
        t = lap(ST_DN, t)

        val slo: Float; val shi: Float
        if (autoScale) {
            // one histogram pass for both percentiles — the sorted version's two
            // copies + two sorts per frame were the dominant cost of this stage;
            // no narrower than [minSpan], or a flat scene shows the sensor's noise
            val (p1, tHi) = ImageOps.autoRange(oriented, minSpan)
            // glide toward it: a per-frame jump makes the whole picture pulse when
            // something warm enters or leaves the frame
            val (gLo, gHi) = rangeGlide.step(p1, tHi, scaleLo, scaleHi)
            scaleLo = gLo; scaleHi = gHi
            slo = scaleLo
            shi = maxOf(scaleHi, slo + 0.1f)
        } else {
            slo = scaleLo; shi = scaleHi
        }
        // the readouts and the EDGES gate keep using the denoised field; only the picture
        // changes. A copy: the temporal filter hands back its own buffer, and the render
        // thread reads this one while the next frame is being prepared.
        val dn = if (oriented === raw) raw else oriented.copyOf()
        val shown = if (detailEnhance) detailFilter.apply(dn, ow, oh, slo, shi) else dn
        if (autoGamma) updateAutoGamma(shown, slo, shi)

        lap(ST_RNG, t)
        return Prepared(
            gen = gen, fc = fc, t0 = t0, prepMs = (System.nanoTime() - t0) / 1e6f,
            raw = raw, dn = dn, shown = shown, history = pushHistory(shown, ow, oh),
            ow = ow, oh = oh, lo = slo, hi = shi,
            mn = mn, mx = mx, mnI = mnI, mxI = mxI,
            fpa = sdk.sensorTemp()?.toLong(), emissivity = emissivity,
        )
    }

    // Multi-frame SR history (processing loop): the last frames' upscaler inputs, newest
    // first. Every frame passes through here even when the render thread skips some, so a
    // multi-frame model always gets consecutive frames. Each array is a frame's own copy
    // and is never written again, so the render thread can read it while this goes on.
    private val srHistory = ArrayDeque<FloatArray>()
    private var srHistoryKey = 0
    /** Set on a new stream, after the shutter (ours or the camera's own, see [prepare]) and
     *  a gain change: the next frame starts a fresh history. */
    @Volatile private var srHistoryReset = true

    /** The history before [shown] (newest first), then [shown] joins it. */
    private fun pushHistory(shown: FloatArray, ow: Int, oh: Int): List<FloatArray> {
        // DDE on/off changes what the fields are (°C vs. a remapped picture): never mix them
        val key = (((ow * 31 + oh) * 31 + rotation) * 2 + (if (mirror) 1 else 0)) * 2 +
            (if (detailEnhance) 1 else 0)
        if (srHistoryReset || key != srHistoryKey) {
            srHistoryReset = false
            srHistoryKey = key
            srHistory.clear()
        }
        val before = srHistory.toList()
        srHistory.addFirst(shown)
        while (srHistory.size > SR_HISTORY_MAX) srHistory.removeLast()
        return before
    }

    /** Stage B (render thread): upscale + palette, fusion, the frame's Bitmap. */
    private fun finish(p: Prepared): FrameResult {
        if (guidedBenchReq) { guidedBenchReq = false; runGuidedBench() }
        var t = System.nanoTime()
        val ow = p.ow; val oh = p.oh; val slo = p.lo; val shi = p.hi
        // wide search's AI colouring replaces the upscaler; null = off, no visible frame
        // yet, no model for this size or a failure — the plain path draws
        val gd = if (fusionOn && wideAi && fusionMode == Fusion.Mode.SEARCH) guidedRender(p) else null
        // AI 對齊: update the image distance / offset; SR still runs in render() below.
        // Leaving the mode drops both — the next entry starts from the distance source
        if (gd == null && imageRanging()) alignRender(p)
        else if (imgInvZ != null || alignOffX != 0f || alignOffY != 0f || alignC0 != 0f || alignC1 != 0f ||
                 alignInFlight != null) {
            imgInvZ = null; alignOffX = 0f; alignOffY = 0f; alignC0 = 0f; alignC1 = 0f
            alignLow = 0; alignProbe = null; alignLock = false
            // an answer still on its way belongs to the old run: dropped when it lands
            if (alignInFlight?.let { alignDone.compareAndSet(it, null) } == true) alignInFlight = null
            alignGen++
        }
        var img = gd?.res?.img ?: render(p.shown, ow, oh, slo, shi, p.history)
        t = lap(ST_UP, t)
        var inset: android.graphics.RectF? = null
        var afWindow: android.graphics.RectF? = null
        var afHal: List<android.graphics.RectF>? = null
        if (fusionOn) {
            // EDGES: gate the overlay by the thermal gradient so visible structure
            // only fills flat thermal areas (fusion is display-only; the readouts
            // came from the raw field above)
            val gate = if (fusionMode == Fusion.Mode.EDGES)
                thermalGate(p.dn, ow, oh, shi - slo) else null
            fuse(img, gate, ow, oh, gd)?.let { (i, r) -> img = i; inset = r }
            afWindow = afBoxOut
            afHal = afHalBoxesOut
            if (fusionDumpLeft > 0) dumpFusion(p.raw, p.dn, ow, oh, slo, shi, gd, img)
        }
        t = lap(ST_FUSE, t)
        // the one copy of the frame: every stage above worked on reused pixel buffers
        val bitmap = android.graphics.Bitmap.createBitmap(img.px, img.w, img.h,
                                                          android.graphics.Bitmap.Config.ARGB_8888)
        lap(ST_BMP, t)

        return FrameResult(
            bitmap = bitmap, w = ow, h = oh,
            tempMin = p.mn, tempMax = p.mx,
            minPos = p.mnI, maxPos = p.mxI,
            fpa = p.fpa,
            scaleLoC = slo, scaleHiC = shi,
            emissivity = p.emissivity,
            temps = p.raw,
            inset = inset,
            wide = if (inset != null) fusedWide else null,
            afBox = afWindow,
            afHalBoxes = afHal,
        )
    }

    /** [ThermalSource.videoFrame] turned the way the thermal grid would be (rotation, then
     *  mirror, as [orient]); the grid size stays the camera's, for taps and the layout. */
    private fun videoResult(src: android.graphics.Bitmap): FrameResult {
        val m = android.graphics.Matrix()
        if (rotation != 0) m.postRotate(rotation.toFloat())
        if (mirror) m.postScale(-1f, 1f)
        val bmp = if (m.isIdentity) src
                  else android.graphics.Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val (ow, oh) = if (rotation % 180 == 0) sdk.width to sdk.height else sdk.height to sdk.width
        return FrameResult(bitmap = bmp, w = ow, h = oh, tempMin = Float.NaN, tempMax = Float.NaN,
                           minPos = 0, maxPos = 0, fpa = null, scaleLoC = Float.NaN,
                           scaleHiC = Float.NaN, emissivity = emissivity, temps = FloatArray(0),
                           videoOnly = true)
    }

    /**
     * Upscale the (still scalar) field, then palette-map into display pixels — all on
     * the render thread, so the UI only draws. Interpolating before colouring keeps
     * edges clean instead of blending palette colours. The pixels live in a reused
     * buffer (the upscaler's, or [pixBuf]); [finish] turns them into the frame's Bitmap.
     * [history]: the fields before this one, newest first, for a multi-frame model.
     * [lut]: the palette (playback passes its own; the live γ may be AUTO's).
     */
    private fun render(field: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
                       history: List<FloatArray> = emptyList(),
                       lut: IntArray = displayLut()): ArgbImage {
        if (ncnnReload) {                  // a model was imported/removed: reopen it
            ncnnReload = false
            runCatching { ncnn?.close() }
            ncnn = null; ncnnSize = 0 to 0
        }
        val k = upscale.coerceIn(1, 4)
        srRendered = false
        if (k > 1 && upscaler == Upscaler.NCNN) {
            try {
                // one model per input size: the exported graph has a static shape
                val u = ncnn?.takeIf { ncnnSize == w to h }
                    ?: openSr(w, h)?.also {
                        ncnn?.close(); ncnn = it; ncnnSize = w to h
                        notice = str(R.string.n_ncnn_loaded,
                                     srBackend(it) + " · " + str(srTierLabel(it.tier)))
                    }
                if (u != null) {
                    val img = u.render(field, w, h, lo, hi, lut, history)
                    noteSrTimings(u)
                    srRendered = true
                    renderPath = "Thermal SR ${img.w}×${img.h}"
                    return img
                }
                upscaler = Upscaler.ANIME4K
                notice = str(R.string.n_no_ncnn, NcnnUpscaler.modelDir(getApplication()).name)
            } catch (e: Throwable) {
                Log.e(TAG, "ncnn failed — falling back to Anime4K", e)
                runCatching { ncnn?.close() }
                ncnn = null
                upscaler = Upscaler.ANIME4K
                notice = str(R.string.n_ncnn_failed, e.message ?: "")
            }
        }
        showSrBadge(if (srRendered) ncnn else null)
        if (k > 1 && upscaler == Upscaler.ANIME4K) {
            try {
                val gpu = anime4k ?: Anime4kGpu(getApplication()).also { anime4k = it }
                return gpu.render(field, w, h, lo, hi, if (k >= 4) 2 else 1, lut)
                    .also { renderPath = "Anime4K ${it.w}×${it.h}" }
            } catch (e: Throwable) {
                Log.e(TAG, "Anime4K GPU failed — falling back to bicubic", e)
                runCatching { anime4k?.close() }
                anime4k = null
                upscaler = Upscaler.BICUBIC
                notice = str(R.string.n_anime4k_failed, e.message ?: "")
            }
        }
        val src = if (k > 1) ImageOps.resizeBicubic(field, w, h, w * k, h * k) else field
        val pal = lut
        if (pixBuf.size != src.size) pixBuf = IntArray(src.size)
        val img = pixBuf
        val inv = 255f / (hi - lo)
        for (i in src.indices) {
            var t = (src[i] - lo) * inv
            if (t < 0f) t = 0f else if (t > 255f) t = 255f
            img[i] = pal[(t + 0.5f).toInt()]
        }
        renderPath = "bicubic ${w * k}×${h * k}"
        return ArgbImage(img, w * k, h * k)
    }

    /** Bicubic-path display pixels, reused per frame. */
    private var pixBuf = IntArray(0)

    // debug overlay: which path drew the frame, and the mean per-pixel change since the
    // previous one (the path: render thread; the change: processing loop)
    private var renderPath = ""
    /** CPU / GPU load for the debug overlay (sampled ≤ 1/s, render thread only). */
    private val systemLoad = SystemLoad(app)
    private var prevRaw: FloatArray? = null
    private var frameDiffC = 0f

    /** The readout's "SR NPU / GPU / CPU": what upscaled the last frame, null when Thermal SR did not. */
    var srBadge by mutableStateOf<String?>(null); private set

    private fun showSrBadge(u: NcnnUpscaler?) {
        val b = u?.let { if (it.npu) "NPU" else if (it.vulkan) "GPU" else "CPU" }
        if (srBadge != b) srBadge = b
    }

    // Thermal SR diagnostics for the status line: which backend/model ran this frame and
    // where its time went (smoothed like the stage split; render thread)
    private var srFrame = false
    private var srLabel = ""
    private var srVulkan = false
    private val srMs = FloatArray(3)

    // Thermal SR speed guard (render thread)
    private var srRendered = false             // the last frame came out of Thermal SR
    private var srCheckFrames = 0
    private var srFrameMs = 0f
    @Volatile private var srSwitchedForSpeed = false
    /** The guard picked a lighter model size (see [chooseSrTier]). */
    @Volatile private var srSteppedForSpeed = false

    /**
     * Thermal SR costs per input pixel, so a bigger sensor (a Tiny2C's 256×192 is 2.56×
     * the MAG160's) can take longer than the camera's frame period — and the serial loop
     * then runs at that rate (12–15 fps reported on a Tiny2C). When SR keeps the loop under
     * [SR_MIN_RATE_SHARE] of the camera's rate, step to the next lighter model size that is
     * installed (measured afresh), and past the lightest switch to Anime4K once; each time
     * say why. Picking Thermal SR or a size again sets [srKeepSlow] and the guard stays off
     * from then on.
     */
    private fun checkSrSpeed(frameMs: Float) {
        if (!srRendered || srKeepSlow || srSwitchedForSpeed) { srCheckFrames = 0; return }
        val camFps = sdk.fps.takeIf { it > 0 } ?: return
        srCheckFrames++
        if (srCheckFrames <= SR_WARMUP_FRAMES) { srFrameMs = frameMs; return }
        srFrameMs += STAGE_EMA * (frameMs - srFrameMs)
        if (srCheckFrames < SR_WARMUP_FRAMES + SR_CHECK_FRAMES) return
        if (srFrameMs > 1000f / (camFps * SR_MIN_RATE_SHARE)) {
            val cur = ncnn?.tier ?: srTier
            val lighter = SrTier.entries.drop(cur.ordinal + 1).firstOrNull { it in srTiers }
            if (lighter != null) {
                Log.w(TAG, "Thermal SR %.0f ms/frame vs %d fps camera — %s model"
                    .format(srFrameMs, camFps, lighter.name))
                srSteppedForSpeed = true
                srTier = lighter
                srCheckFrames = 0
                notice = str(R.string.n_sr_tier_down, srFrameMs, 1000f / srFrameMs,
                             str(srTierLabel(lighter)))
                return
            }
            Log.w(TAG, "Thermal SR %.0f ms/frame vs %d fps camera — switching to Anime4K"
                .format(srFrameMs, camFps))
            srSwitchedForSpeed = true
            upscaler = Upscaler.ANIME4K
            notice = str(R.string.n_sr_too_slow, srFrameMs, 1000f / srFrameMs)
        }
    }

    private fun noteSrTimings(u: NcnnUpscaler) {
        val t = u.lastTimings()
        for (i in 0..2) srMs[i] += STAGE_EMA * (t[i] - srMs[i])
        srVulkan = u.vulkan && !u.npu
        srLabel = "SR ${srBackend(u)} · ${u.tier.name.lowercase()} · " +
            (if (u.frames > 1) "${u.frames}-frame " else "${u.inChannels}-ch ") +
            (if (u.fromFiles) "imported" else "built-in")
        srFrame = true
    }

    private fun srBackend(u: NcnnUpscaler) = if (u.npu) "NPU ${u.npuModel}" else if (u.vulkan) "Vulkan" else "CPU"

    private var anime4k: Anime4kGpu? = null
    private var ncnn: NcnnUpscaler? = null
    private var ncnnSize = 0 to 0

    // ---- wide search's AI colouring (render thread; PLAN_WIDE_COLORIZE.md, C3) ---------

    // AI 對齊 (approach A) + image ranging; SR still runs. Closed loop: the net measures
    // what is still off against the registration in effect. Along the calibration's
    // parallax line that moves [imgInvZ] — the image's own distance, which then replaces
    // the focus reading; across it [alignC0] + [alignC1]·(1/Z) (calibration error, slow).
    // The net itself runs on [alignExec]; the loop's state stays on the render thread.
    /** Align thread only. */
    private var alignNet: NcnnAlignNet? = null
    /** Align thread only: the encoders on the NPU once they passed [LiteRtAlign.compare]
     *  against [alignNet] (which stays loaded to fall back on); tried once per process. */
    private var alignNpu: LiteRtAlign? = null
    private var alignNpuTried = false
    /** The answers come from the NPU (Debug overlay, fusion dump). */
    @Volatile private var alignOnNpu = false
    @Volatile private var alignFailed = false
    /** 1/Z from the image (m⁻¹); null = no lock, the distance source rules. */
    @Volatile private var imgInvZ: Float? = null
    /** The 2-D correction when the calibration has no parallax line (one distance). */
    private var alignOffX = 0f; private var alignOffY = 0f
    /** Across the parallax line, along its normal: c0 + c1·(1/Z), fitted as answers come in. */
    private var alignC0 = 0f; private var alignC1 = 0f
    /** A match was taken (≥ [ALIGN_CONF_ACQ]) and holds (≥ [ALIGN_CONF_LO]); lost after
     *  [ALIGN_SCAN] unmatched answers. */
    private var alignLock = false

    /** The parallax line's unit normal, (−ky, kx)/|k|; zero without a line. */
    private fun alignNormal(): Pair<Float, Float> {
        val f = calibFit
        val kk = f.kx * f.kx + f.ky * f.ky
        if (!f.usable || kk <= 1e-6f) return 0f to 0f
        val l = kotlin.math.sqrt(kk)
        return -f.ky / l to f.kx / l
    }
    /** The AI 對齊 correction added to the calibration's registration at [invZ]. */
    private fun alignOffXAt(invZ: Float) = alignOffX + alignNormal().first * (alignC0 + alignC1 * invZ)
    private fun alignOffYAt(invZ: Float) = alignOffY + alignNormal().second * (alignC0 + alignC1 * invZ)
    /** Where the net looks while nothing matches (1/Z off [ALIGN_LADDER]); null = at the overlay. */
    private var alignProbe: Float? = null

    /** One run of the align net: its inputs, the 1/Z and geometry its crop was placed
     *  with, its answer. Two, used in turn: one on [alignExec], the other the last answer
     *  (the fusion dump saves its inputs). */
    private class AlignJob {
        val t = FloatArray(NcnnAlignNet.T_W * NcnnAlignNet.T_H)
        val v = FloatArray(NcnnAlignNet.V_W * NcnnAlignNet.V_H)
        val out = FloatArray(3)
        var ok = false
        var invZ = 0f; var z = 1f; var tr = false
        /** [alignGen] at submit: an older one's answer is dropped. */
        var gen = 0
        /** Net time on the align thread; render frames from submit to use. */
        var ms = 0f; var frames = 0
    }
    private val alignJobs = arrayOf(AlignJob(), AlignJob())
    private var alignNextJob = 0
    /** Render thread: the job on [alignExec] whose answer is not used yet. */
    private var alignInFlight: AlignJob? = null
    /** Render thread: the last answer used (dumped). */
    private var alignLast: AlignJob? = null
    private var alignGen = 0
    /** The align thread hands its finished job over here. */
    private val alignDone = java.util.concurrent.atomic.AtomicReference<AlignJob?>(null)
    /** The align net's own thread: the bigger net (~2× search24) no longer holds up the
     *  frame — the loop updates whenever an answer is in, one job at a time. */
    private val alignExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "align")
    }
    /** Last prediction in upright visible-normalised units; whether the net ran transposed. */
    private val alignPred = FloatArray(2)
    private var alignTransposed = false
    /** Last answer's confidence (softmax peak); answers in a row below [ALIGN_CONF_LO]. */
    private var alignConf = 0f
    private var alignLow = 0
    /** Net answers dropped for being NaN / Inf (dumped). */
    private var alignBad = 0

    private var guided: NcnnGuidedSr? = null
    private var guidedSize = 0 to 0
    /** [guided] was opened for the GPU (asked for: it may have none and run on the CPU). */
    private var guidedGpu = false
    /** The GPU put out NaN / Inf: the CPU until the switch is flipped again. */
    @Volatile private var guidedCpu = false
    /** The thermal frame size with no model or a failure: the plain path draws it, until
     *  the switch is flipped again (said once, not per frame). */
    @Volatile private var guidedSkip: Pair<Int, Int>? = null

    /** The AI speed test's last result (drawer), empty before the first. */
    var guidedBenchText by mutableStateOf(""); private set
    @Volatile private var guidedBenchReq = false

    /** Drawer → AI speed test: the render thread runs it before its next frame, so nothing
     *  else is on the GPU meanwhile (the picture stops for those seconds). */
    fun requestGuidedBench() {
        guidedBenchReq = true
        notice = str(R.string.n_guided_bench_running)
    }

    /** Render thread. Also saved into the fusion dump folder, so "share" sends it along. */
    private fun runGuidedBench() {
        runCatching { guided?.close() }                 // its GPU memory; reopened next frame
        guided = null; guidedSize = 0 to 0
        val ctx = getApplication<Application>()
        val dir = java.io.File(ctx.getExternalFilesDir(null), "fusion_dump")
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val guidedText = try {
            NcnnGuidedSr.bench(ctx)
        } catch (e: Throwable) {
            Log.e(TAG, "AI speed test failed", e)
            "failed: ${e.message}"
        }
        // Thermal SR on the NPU (PLAN_NPU_SR.md stage 0): each line is written out at once —
        // should the vendor's NPU library take the app down, the file keeps the last step
        val npu = StringBuilder()
        val npuFile = runCatching { dir.mkdirs(); java.io.File(dir, "bench_npu_$stamp.txt") }.getOrNull()
        try {
            LiteRtSrProbe.run(ctx) { line ->
                Log.i(TAG, "NPU probe: $line")
                npu.append(line).append('\n')
                runCatching { npuFile?.appendText(line + "\n") }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "NPU probe failed", e)
            npu.append("NPU probe failed: ${e.message}\n")
        }
        val text = guidedText + "\n" + npu.toString().trimEnd()
        guidedBenchText = text
        notice = str(R.string.n_guided_bench_done)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                dir.mkdirs()
                java.io.File(dir, "bench_$stamp.txt").writeText(text)
            }
        }
    }

    /** One AI colouring run: its pixels and coverage, and the visible frame, registration
     *  and 1/Z it ran with — [fuse] draws exactly those, so the base is the frame the
     *  network lined the thermal image up with. */
    private class Guided(
        val res: NcnnGuidedSr.Result, val fr: RgbCamera.LumaFrame, val reg: Registration,
        val invZ: Float, val crop: FloatArray, val transpose: Boolean,
        val kept: NcnnGuidedSr.Kept?,
        /** The thermal frame's arrival (Prepared.t0) and the lag setting [fr] was picked with. */
        val tThermal: Long, val lagMs: Int,
    )

    /**
     * AI 對齊 + image ranging (approach A): runs the net on the thermal frame and a visible
     * search window around where the overlay is drawn now, turns what is still off into
     * registration units and splits it: along the calibration's parallax line it moves
     * [imgInvZ] (the distance), across it [alignC0] + [alignC1]·(1/Z); gain by confidence.
     * The existing render() / Thermal SR / frame interp are unaffected.
     *
     * Render thread. The net runs on [alignExec]: this frame uses the answer that came in
     * (if any) and then hands the next crop over, placed with the state that answer left —
     * so each answer is measured against what the loop drew, as when it ran inline.
     */
    private fun alignRender(p: Prepared) {
        if (alignFailed) return
        alignInFlight?.let { j ->
            j.frames++
            if (!alignDone.compareAndSet(j, null)) return        // still running
            alignInFlight = null
            if (j.gen == alignGen && j.ok) { alignLast = j; alignApply(j) }
        }
        val fr = rgbCamera.nearest(p.t0 - wideAiLagMs * 1_000_000L) ?: return
        val j = alignJobs[alignNextJob]
        // closed loop: the crop sits where the overlay is drawn (image distance + off-line
        // offset), so the net measures what is still off — near zero, where it is sharpest.
        // While nothing matches it sits at a probe distance instead (see the scan below);
        // never nearer than IMG_MAX_INVZ — a focus reading of ~10 cm put it off the frame (test9)
        val invZ = (alignProbe ?: currentInvZ()).coerceIn(0f, IMG_MAX_INVZ)
        val reg = registration(invZ).let { it.copy(dx = it.dx + alignOffXAt(invZ), dy = it.dy + alignOffYAt(invZ)) }
        val rot = fusionRotation
        val lw = fr.width; val lh = fr.height
        val uw = if (rot == 90 || rot == 270) lh else lw
        val uh = if (rot == 90 || rot == 270) lw else lh
        val z = reg.zoom.coerceAtLeast(0.05f)
        // the net is landscape: a portrait frame goes in transposed (net x = upright y)
        val tr = p.oh > p.ow
        // its visible input is a search window: the footprint grown by the net's margins
        val mx = if (tr) NcnnAlignNet.MARGIN_Y else NcnnAlignNet.MARGIN_X
        val my = if (tr) NcnnAlignNet.MARGIN_X else NcnnAlignNet.MARGIN_Y
        val cropW = uw / z * (1 + 2 * mx); val cropH = uh / z * (1 + 2 * my)
        val cropL = (0.5f + reg.dx) * uw - cropW / 2; val cropT = (0.5f + reg.dy) * uh - cropH / 2
        val range = (p.hi - p.lo).coerceAtLeast(0.01f)
        // each net axis's sub-samples → its part of the source index (transposed: net x
        // runs along upright y)
        val ow = p.ow; val oh = p.oh
        fun tCol(f: Float) = (f * ow).toInt().coerceIn(0, ow - 1)
        fun tRow(f: Float) = (f * oh).toInt().coerceIn(0, oh - 1) * ow
        val tXs = axisParts(NcnnAlignNet.T_W) { if (tr) tRow(it) else tCol(it) }
        val tYs = axisParts(NcnnAlignNet.T_H) { if (tr) tCol(it) else tRow(it) }
        val shown = p.shown; val lo = p.lo
        boxCells(NcnnAlignNet.T_W, NcnnAlignNet.T_H, j.t, tXs, tYs) { ((shown[it] - lo) / range).coerceIn(0f, 1f) }
        // upright (ux, uy) → sensor index: rowPart(uy) + colPart(ux), as uprightLuma
        fun vCol(f: Float) = Fusion.colPart((cropL + f * cropW).toInt().coerceIn(0, uw - 1), rot, lw, lh)
        fun vRow(f: Float) = Fusion.rowPart((cropT + f * cropH).toInt().coerceIn(0, uh - 1), rot, lw, lh)
        val vXs = axisParts(NcnnAlignNet.V_W) { if (tr) vRow(it) else vCol(it) }
        val vYs = axisParts(NcnnAlignNet.V_H) { if (tr) vCol(it) else vRow(it) }
        val luma = fr.data
        boxCells(NcnnAlignNet.V_W, NcnnAlignNet.V_H, j.v, vXs, vYs) { (luma[it].toInt() and 0xFF) / 255f }
        j.invZ = invZ; j.z = z; j.tr = tr; j.gen = alignGen; j.frames = 0; j.ok = false
        alignNextJob = 1 - alignNextJob
        alignInFlight = j
        try {
            alignExec.execute { alignRun(j) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            alignInFlight = null                                 // closing
        }
    }

    /** Align thread: run the net on [j] and hand it back through [alignDone]. */
    private fun alignRun(j: AlignJob) {
        try {
            val ctx = getApplication<Application>()
            val net = alignNet ?: NcnnAlignNet.open(ctx)?.also { alignNet = it }
            if (net == null) { alignFailed = true; return }
            if (!alignNpuTried) { alignNpuTried = true; alignNpu = alignNpuCheck(ctx, net) }
            alignNpu?.let { npu ->
                val r = runCatching { npu.run(j.t, j.v) }.onFailure { Log.e(TAG, "align NPU failed", it) }.getOrNull()
                if (r != null) { r.copyInto(j.out); j.ok = true; j.ms = npu.lastMs(); return }
                // a failure in use: ncnn from now on (this answer too)
                LiteRtAlign.verdict = "dropped — failed while in use; ncnn since"
                npu.close(); alignNpu = null; alignOnNpu = false
            }
            val r = net.run(j.t, j.v)
            if (r != null) { r.copyInto(j.out); j.ok = true }
            j.ms = net.lastMs()
        } catch (e: Throwable) {
            Log.e(TAG, "align net failed", e)
        } finally {
            alignDone.set(j)
        }
    }

    /** Align thread: the NPU encoders when this phone has them and they agree with ncnn
     *  ([LiteRtAlign.compare]: same answer, faster), else null; the verdict goes to the AI
     *  speed test. Compiling and the check take about a second, once per process. */
    private fun alignNpuCheck(ctx: Context, net: NcnnAlignNet): LiteRtAlign? {
        var why = ""
        val npu = LiteRtAlign.open(ctx) { why = it } ?: run {
            LiteRtAlign.verdict = "not used — $why"; return null
        }
        var note = ""
        val refused = runCatching { LiteRtAlign.compare(npu, net) { note = it } }.getOrElse { "check failed: ${it.message}" }
        if (refused != null) {
            npu.close()
            LiteRtAlign.verdict = "not used — $refused ($note)"
            Log.w(TAG, "align on the NPU: $refused ($note)")
            return null
        }
        LiteRtAlign.verdict = "in use — $note"
        Log.i(TAG, "align on the NPU: $note")
        alignOnNpu = true
        return npu
    }

    /** Render thread: one answer of the net into the image distance and the offset. */
    private fun alignApply(j: AlignJob) {
        val pred = j.out
        // a non-finite answer would stick in the EMA and blank the whole wide view: skip it
        if (!pred[0].isFinite() || !pred[1].isFinite()) { alignBad++; return }
        val invZ = j.invZ; val z = j.z; val tr = j.tr
        // net: where thermal content sits from the footprint, in footprint fractions of its
        // own axes; the footprint is 1/zoom of the visible frame → registration moves pred / zoom
        val lim = 0.4f
        val px = (if (tr) pred[1] else pred[0]).coerceIn(-lim, lim) / z
        val py = (if (tr) pred[0] else pred[1]).coerceIn(-lim, lim) / z
        val c = pred[2]
        alignPred[0] = px; alignPred[1] = py; alignTransposed = tr; alignConf = c
        if (fusionAligning) return                     // the sliders rule while aligning
        // nothing matched: hold what is drawn, and look at other distances in turn — the
        // focus reading the loop starts from can be far off. Long enough → the source's again
        // a lock is taken only from ALIGN_CONF_ACQ (a wrong match reaches ~0.27) and kept
        // down to ALIGN_CONF_LO; while nothing matches the cross-line correction fades
        if (c < (if (alignLock) ALIGN_CONF_LO else ALIGN_CONF_ACQ)) {
            if (++alignLow >= ALIGN_LOST) imgInvZ = null
            if (alignLow >= ALIGN_SCAN) alignLock = false
            if (alignLow % ALIGN_SCAN == 0)
                alignProbe = ALIGN_LADDER[(alignLow / ALIGN_SCAN - 1) % ALIGN_LADDER.size]
            alignC0 *= ALIGN_DECAY; alignC1 *= ALIGN_DECAY
            alignOffX *= ALIGN_DECAY; alignOffY *= ALIGN_DECAY
            return
        }
        alignLow = 0; alignProbe = null; alignLock = true
        val g = ALIGN_GAIN * ((c - ALIGN_CONF_LO) / (ALIGN_CONF_HI - ALIGN_CONF_LO)).coerceIn(0f, 1f)
        val f = calibFit
        val kk = f.kx * f.kx + f.ky * f.ky
        if (f.usable && kk > 1e-6f) {
            // parallax is linear in 1/Z along (kx, ky): that part of the residual is distance
            val du = (px * f.kx + py * f.ky) / kk
            imgInvZ = (invZ + g * du).coerceIn(0f, IMG_MAX_INVZ)
            // across it: calibration error, c0 + c1·(1/Z) along the normal — NLMS on [1, 1/Z],
            // so close up (large 1/Z) mostly the slope learns, far off the constant
            val (nx, ny) = alignNormal()
            val e = px * nx + py * ny
            val go = g / ALIGN_GAIN * ALIGN_OFF_GAIN
            val w = 1f + invZ * invZ
            alignC0 = (alignC0 + go * e / w).coerceIn(-ALIGN_C0_MAX, ALIGN_C0_MAX)
            alignC1 = (alignC1 + go * e * invZ / w).coerceIn(-ALIGN_C1_MAX, ALIGN_C1_MAX)
        } else {
            // a single calibrated distance: no parallax line, a plain 2-D correction
            alignOffX = (alignOffX + g * px).coerceIn(-lim / z, lim / z)
            alignOffY = (alignOffY + g * py).coerceIn(-lim / z, lim / z)
        }
    }

    /** AI 對齊 in wide search: the net's distance replaces the distance source once locked. */
    private fun imageRanging() =
        fusionOn && wideAiAlign && !wideAi && fusionMode == Fusion.Mode.SEARCH

    /** One net axis of n cells, 4 point samples each at (k + 0.5) / 4n: [part] of the
     *  source index there. */
    private inline fun axisParts(n: Int, part: (Float) -> Int) = IntArray(n * 4) { part((it + 0.5f) / (n * 4)) }

    /** Box-filter into an nw×nh net input, 4×4 point samples per cell (training: area
     *  resize); sample (i, j) reads source index xs[i] + ys[j]. */
    private inline fun boxCells(nw: Int, nh: Int, out: FloatArray, xs: IntArray, ys: IntArray,
                                value: (Int) -> Float) {
        for (ny in 0 until nh) for (nx in 0 until nw) {
            var s = 0f
            for (j in 0 until 4) {
                val y = ys[ny * 4 + j]
                for (i in 0 until 4) s += value(xs[nx * 4 + i] + y)
            }
            out[ny * nw + nx] = s / 16
        }
    }

    /**
     * AI colouring of this frame: the thermal field and the visible frame over the
     * footprint the registration predicts (the same rect [Fusion.composeWide] draws the
     * inset into) → the thermal image at 4× in that rect, lined up with the visible. Null
     * when it cannot run; the caller then draws the plain way.
     */
    private fun guidedRender(p: Prepared): Guided? {
        val size = p.ow to p.oh
        if (guidedSkip == size) return null
        // the visible frame of the moment this thermal frame was taken: it reached prepare()
        // (p.t0) wideAiLagMs after that; the newest visible frame is later still
        val lagMs = wideAiLagMs
        val fr = rgbCamera.nearest(p.t0 - lagMs * 1_000_000L) ?: return null
        val invZ = currentInvZ()
        val reg = registration(invZ)
        val rot = fusionRotation
        val uw = if (rot == 90 || rot == 270) fr.height else fr.width
        val uh = if (rot == 90 || rot == 270) fr.width else fr.height
        val z = reg.zoom.coerceAtLeast(0.05f)
        // the thermal [0,1] square in upright visible pixels: centre (0.5+dx, 0.5+dy),
        // half-size 0.5/zoom of each axis — composeWide's rect
        val crop = floatArrayOf((0.5f + reg.dx - 0.5f / z) * uw, (0.5f + reg.dy - 0.5f / z) * uh,
                                uw / z, uh / z)
        // the network corrects parallax along its y (the cameras one above the other); the
        // calibration's parallax slope says when they sit side by side instead
        val f = calibFit
        val transpose = f.usable && abs(f.kx * uw) > abs(f.ky * uh)
        val nw = if (transpose) p.oh else p.ow
        val nh = if (transpose) p.ow else p.oh
        srRendered = false              // not Thermal SR: keep its speed guard out of this
        showSrBadge(null)
        val wantGpu = wideAiGpu && !guidedCpu
        try {
            val g = guided?.takeIf { guidedSize == nw to nh && guidedGpu == wantGpu }
                ?: NcnnGuidedSr.open(getApplication<Application>(), nw, nh, wantGpu)?.also {
                    runCatching { guided?.close() }
                    guided = it; guidedSize = nw to nh; guidedGpu = wantGpu
                    notice = str(R.string.n_guided_loaded, if (it.vulkan) "Vulkan" else if (it.int8) "CPU int8" else "CPU")
                }
            if (g == null) {
                guidedSkip = size
                notice = str(R.string.n_guided_missing, "${p.ow}×${p.oh}")
                return null
            }
            val keep = fusionDumpLeft > 0
            val r = g.render(p.shown, p.ow, p.oh, p.lo, p.hi, fr.data, fr.width, fr.height, rot,
                             crop, transpose, displayLut(), keep)
            noteGuidedTimings(g)
            renderPath = "AI colour ${r.img.w}×${r.img.h} · visible %+.0f ms".format((fr.tNs - p.t0) / 1e6)
            return Guided(r, fr, reg, invZ, crop, transpose, if (keep) g.kept(nw, nh) else null,
                          p.t0, lagMs)
        } catch (e: Throwable) {
            val gpu = guided?.vulkan == true
            runCatching { guided?.close() }
            guided = null; guidedSize = 0 to 0
            if (e is NcnnGuidedSr.NonFiniteException && gpu) {
                Log.w(TAG, "AI colouring: non-finite GPU output — CPU from now on")
                guidedCpu = true
                notice = str(R.string.n_guided_cpu)
            } else {
                Log.e(TAG, "AI colouring failed — plain wide view", e)
                guidedSkip = size
                notice = str(R.string.n_guided_failed, e.message ?: "")
            }
            return null
        }
    }

    private fun noteGuidedTimings(g: NcnnGuidedSr) {
        val t = g.lastTimings()
        for (i in 0..2) srMs[i] += STAGE_EMA * (t[i] - srMs[i])
        srLabel = "AI colour ${if (g.vulkan) "Vulkan" else if (g.int8) "CPU int8" else "CPU"} · " +
            (if (g.fromFiles) "imported" else "built-in")
        srVulkan = g.vulkan
        srFrame = true
    }

    /** The picked size's model, else the full one; the full one on the NPU when there is
     *  one (PLAN_NPU_SR.md). */
    private fun openSr(w: Int, h: Int): NcnnUpscaler? {
        val ctx = getApplication<Application>()
        val tier = srTier
        return NcnnUpscaler.open(ctx, w, h, tier, useNpu = true)
            ?: if (tier != SrTier.FULL) NcnnUpscaler.open(ctx, w, h, SrTier.FULL, useNpu = true) else null
    }

    /** True when a converted model for the current frame size is present on the device. */
    fun ncnnModelInstalled(): Boolean {
        val fr = lastFrame ?: return false
        val ctx = getApplication<Application>()
        return NcnnUpscaler.isInstalled(ctx, fr.w, fr.h, srTier) ||
            NcnnUpscaler.isInstalled(ctx, fr.w, fr.h, SrTier.FULL)
    }

    /** Where to adb-push the .param/.bin — shown in the drawer. */
    fun ncnnModelDir(): String = NcnnUpscaler.modelDir(getApplication()).absolutePath

    /** Set from any thread; the processing loop drops its model before the next frame, so
     *  an import takes effect without closing a net that is mid-inference. */
    @Volatile private var ncnnReload = false

    fun refreshSrModelInfo() {
        viewModelScope.launch(Dispatchers.IO) { loadSrModelInfo() }
    }

    /** Blocking (file listing): [srImported] and [srTiers] from what is on disk. */
    private fun loadSrModelInfo() {
        val ctx = getApplication<Application>()
        srImported = SrTier.entries.associateWith { NcnnUpscaler.importedSizes(ctx, it) }
            .filterValues { it.isNotEmpty() }
        srTiers = NcnnUpscaler.availableTiers(ctx)
    }

    /** "Lite · 256x192, 192x256" for a notice. */
    private fun srModelText(tier: SrTier, sizes: List<String>) =
        str(srTierLabel(tier)) + " · " + sizes.joinToString()

    /** Install a model package (zip of thermal_<w>x<h>_fp16.param/.bin) picked in the drawer;
     *  its size ([SrTier]) becomes the one in use — it is the model you meant to try. */
    fun importSrModel(uri: android.net.Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            notice = try {
                val got = ctx.contentResolver.openInputStream(uri)
                    ?.use { NcnnUpscaler.importPackage(ctx, it) }
                    ?: error("cannot open the file")
                loadSrModelInfo()
                srTier = got.tier
                ncnnReload = true
                str(R.string.n_sr_imported, srModelText(got.tier, got.sizes))
            } catch (e: Throwable) {
                Log.e(TAG, "SR model import failed", e)
                str(R.string.n_sr_import_failed, e.message ?: "")
            }
        }
    }

    /** Back to the model built into the APK (every imported size is removed). */
    fun removeSrModel() {
        viewModelScope.launch(Dispatchers.IO) {
            NcnnUpscaler.removeImported(getApplication())
            loadSrModelInfo()
            srTier = SrTier.FULL
            ncnnReload = true
            notice = str(R.string.n_using_builtin)
        }
    }

    /** The `sr-models` package to offer for the current frame size (newer than the one
     *  downloaded, or than the built-in weights); null when there is nothing to offer. */
    var srRemote by mutableStateOf<SrModelDownloader.Package?>(null); private set
    /** Bytes done / total of the running model download; null when none runs. */
    var srDownload by mutableStateOf<Pair<Long, Long>?>(null); private set
    @Volatile private var srManifest: List<SrModelDownloader.Package>? = null
    private var srDownloadJob: Job? = null

    /** Look up the current frame size in `models.json` (fetched once per run; a failure,
     *  e.g. offline, is retried on the next call). Network only — nothing is downloaded. */
    fun checkSrRemote() {
        val fr = lastFrame ?: return
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val list = srManifest ?: runCatching { SrModelDownloader.fetchManifest() }
                .onFailure { Log.i(TAG, "sr-models manifest: ${it.message}") }
                .getOrNull()?.also { srManifest = it } ?: return@launch
            srRemote = list.filter { "${fr.w}x${fr.h}" in it.sizes }.firstOrNull { pkg ->
                val have = SrTier.entries.maxOf {
                    SrModelDownloader.installedVersion(NcnnUpscaler.modelDir(ctx, it), pkg.file)
                }
                pkg.version > maxOf(have, SrModelDownloader.BUILTIN_VERSION)
            }
        }
    }

    fun downloadSrModel() {
        val pkg = srRemote ?: return
        if (srDownloadJob?.isActive == true) return
        val ctx = getApplication<Application>()
        srDownload = 0L to pkg.bytes
        srDownloadJob = viewModelScope.launch(Dispatchers.IO) {
            notice = try {
                val got = SrModelDownloader.download(
                    ctx.cacheDir, pkg,
                    onProgress = { done, total -> srDownload = done to total },
                    isCancelled = { !isActive },
                    dirFor = { NcnnUpscaler.modelDir(ctx, it) })
                loadSrModelInfo()
                srTier = got.tier
                ncnnReload = true
                srRemote = null
                str(R.string.n_sr_imported, srModelText(got.tier, got.sizes))
            } catch (e: java.util.concurrent.CancellationException) {
                str(R.string.n_sr_download_cancelled)
            } catch (e: Throwable) {
                Log.e(TAG, "SR model download failed", e)
                str(R.string.n_sr_download_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                srDownload = null
            }
        }
    }

    fun cancelSrDownload() {
        srDownloadJob?.cancel()
    }
    private val temporalFilter = TemporalDenoise()
    private val detailFilter = DetailEnhance()

    // auto range glide state (processing thread); snapped on each new stream
    private val rangeGlide = RangeGlide()

    /** AUTO γ: the median's place m in the range gets the middle colour, m^(1/γ) = ½ →
     *  γ = ln m / ln ½ (the bar's knob then sits on the median). m is held to 0.25..0.71
     *  (γ 2 … ½) so a nearly empty scene is not pushed to an extreme. */
    private fun updateAutoGamma(a: FloatArray, lo: Float, hi: Float) {
        val q = autoGammaCalc.update(a, lo, hi)
        if (q != autoGammaValue) autoGammaValue = q
    }

    /** Motion-adaptive temporal IIR on the display field (history resets on orientation
     *  change). The returned array is the filter's buffer — read-only. */
    private fun temporal(field: FloatArray): FloatArray {
        if (!temporalDenoise) { temporalFilter.reset(); return field }
        temporalFilter.strength = temporalStrength
        return temporalFilter.apply(field, rotation * 2 + (if (mirror) 1 else 0))
    }

    // ---- per-stage timing (both pipeline threads, each its own stages) -----------------------------------

    private val stageMs = FloatArray(STAGES.size)
    private var totalMs = 0f

    /** Fold the time since [since] into [stage]'s smoothed ms; returns now for the next lap. */
    private fun lap(stage: Int, since: Long): Long {
        val now = System.nanoTime()
        stageMs[stage] += STAGE_EMA * ((now - since) / 1e6f - stageMs[stage])
        return now
    }

    /** Status line: size, frame count and the smoothed per-frame total. */
    private fun frameStatus(fc: Long, t0: Long): String {
        totalMs += STAGE_EMA * ((System.nanoTime() - t0) / 1e6f - totalMs)
        return "${sdk.width}×${sdk.height} · frames=$fc · " + "%.1f ms".format(totalMs)
    }

    /** Debug overlay: the per-stage split in ms (in: convert+orient+stats · dn: denoise ·
     *  rng: display range + DDE · up: upscale+palette · fuse: visible fusion · bmp: the frame's
     *  Bitmap · rec: video/.mgt while recording), plus the Thermal SR breakdown when it
     *  produced this frame. */
    private fun debugText(): String {
        val sb = StringBuilder()
        sb.append("%.1f fps · %.1f ms/frame · dropped %d\n".format(fps, totalMs, renderDropped))
        // what the bottom line no longer shows: camera, loop status, FPA
        sb.append("USB ${connectedUsb ?: "—"} · FPA ${lastFrame?.fpa}\n$status\n")
        STAGES.indices.forEach { i ->
            sb.append("%s %.1f".format(STAGES[i], stageMs[i]))
            sb.append(if (i == 3) "\n" else if (i < STAGES.size - 1) " · " else "")
        }
        if (srFrame) {
            sb.append("\n").append(srLabel)
                .append("\nnet %.1f · pre %.1f · post %.1f ms".format(srMs[1], srMs[0], srMs[2]))
        }
        interpNote.takeIf { it.isNotEmpty() }?.let { sb.append("\n").append(it) }
        // AI 對齊: where its net runs, its time per answer, how sure the last one was
        if (wideAiAlign) alignLast?.let { j ->
            sb.append("\nalign ${if (alignOnNpu) "NPU" else "CPU"} %.1f ms · conf %.2f${if (alignLock) " · lock" else ""}"
                .format(j.ms, alignConf))
        }
        sb.append("\n").append(systemLoad.text())
        // this app's GPU share, from its own GPU stage time × frame rate: there whatever the
        // phone lets an app read (Vulkan SR: the net time; Anime4K: the upscale stage)
        val gpuMs = when {
            srFrame && srVulkan -> srMs[1]
            renderPath.startsWith("Anime4K") -> stageMs[ST_UP]
            else -> null
        }
        gpuMs?.let { sb.append(" · app GPU ≈%.0f%%".format(minOf(100f, it * fps / 10f))) }
        srFrame = false
        // what the frame is made of: enough to tell a frozen or flat stream from a
        // display problem in a user's screenshot
        sb.append("\n$paletteName γ%.2f${if (autoGamma) " AUTO" else ""} · ${upscaler.name}".format(shownGamma) + " ×$upscale → $renderPath")
        lastFrame?.let {
            sb.append("\nT %.2f..%.2f °C · scale %.2f..%.2f · Δ %.3f °C"
                .format(it.tempMin, it.tempMax, it.scaleLoC, it.scaleHiC, frameDiffC))
        }
        sb.append("\nsrc frames=${sdk.frameCount}")
        sdk.diag()?.let { sb.append("\n").append(it) }
        return sb.toString()
    }

    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0

    /** Render thread: count delivered frames, publish the rate once per second. */
    private fun tickFps() {
        val now = System.nanoTime()
        if (fpsWindowFrames == 0 && fpsWindowStart == 0L) fpsWindowStart = now
        fpsWindowFrames++
        val dt = now - fpsWindowStart
        if (dt >= 1_000_000_000L) {
            fps = fpsWindowFrames * 1e9f / dt
            fpsWindowStart = now; fpsWindowFrames = 0
        }
    }

    // ---- screenshot / video ---------------------------------------------------

    // Set and cleared from any thread; written to only from their own executor (recExec /
    // thermalExec), which also runs their stop / close — so no lock, and the render thread
    // never waits for an encoder or a file.
    @Volatile private var recorder: VideoRecorder? = null
    @Volatile private var thermalWriter: ThermalStream.Writer? = null

    private fun composite(fr: FrameResult) = FrameComposer.compose(
        fr, displayLut(), showMaxRoi, showMinRoi, spot, roiBox, roiCelsius(fr),
        if (showCenter) centerCelsius(fr) else null)

    fun takeScreenshot() {
        val fr = lastRealFrame ?: return
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val loc = captureLocation()
            notice = try {
                MediaSaver.savePng(ctx, composite(fr), loc)
                    ?.let { (_, tagged) ->
                        str(R.string.n_snapshot_saved) + geoSuffix(loc, tagged) +
                            thermalSuffix(fr)
                    }
                    ?: str(R.string.n_snapshot_failed)
            } catch (e: Throwable) {
                Log.e(TAG, "screenshot failed", e); str(R.string.n_snapshot_failed_msg, e.message ?: "")
            }
        }
    }

    /** Companion .mgt for a snapshot, when the option is on: the field behind the PNG. */
    private fun thermalSuffix(fr: FrameResult): String {
        if (!saveThermalData || fr.videoOnly) return ""
        val name = ThermalStream.writeSingle(getApplication(), fr.temps, fr.w, fr.h,
                                             fr.emissivity)
        return if (name != null) " + $name" else " " + str(R.string.n_temp_file_failed)
    }

    fun toggleRecording() {
        if (recording) { stopRecording(); return }
        val fr = lastFrame ?: return
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val (w, h) = FrameComposer.outSize(fr)
            try {
                val loc = captureLocation()
                val r = VideoRecorder(ctx, w, h, loc)
                // a failed temperature file must not cost the video
                thermalWriter = if (saveThermalData)
                    runCatching { ThermalStream.Writer(ctx, fr.w, fr.h, emissivity) }
                        .onFailure { Log.e(TAG, "thermal stream start failed", it) }
                        .getOrNull()
                else null
                recorder = r                    // last: frames start flowing from here
                if (geotag && loc == null) notice = str(R.string.n_rec_no_geotag)
                recordStartMs = System.currentTimeMillis()
                recording = true
            } catch (e: Throwable) {
                Log.e(TAG, "recorder start failed", e)
                notice = str(R.string.n_rec_start_failed, e.message ?: "")
            }
        }
    }

    private fun geoSuffix(loc: Location?, tagged: Boolean) = when {
        !geotag -> ""
        loc == null -> " " + str(R.string.n_geo_no_fix)
        tagged -> " " + str(R.string.n_geo_tagged)
        else -> " " + str(R.string.n_geo_failed)
    }

    fun stopRecording() {
        val r = recorder; val t = thermalWriter
        recorder = null; thermalWriter = null
        // queued behind the frames already handed to each executor, so a stop / close never
        // runs while a write is still in progress
        val closed = t?.let { w ->
            runCatching {
                thermalExec.submit<String?> {
                    closedWriter = w
                    if (w.close() != null) w.displayName else null
                }
            }.getOrNull()
        }
        if (r == null) return
        recording = false
        runCatching {
            recExec.execute {
                val uri = r.stop()
                val temps = runCatching { closed?.get() }.getOrNull()
                notice = if (uri != null)
                             plural(if (r.geoTagged) R.plurals.n_video_saved_geo
                                    else R.plurals.n_video_saved, r.frames, r.codecName, r.frames) +
                                 (temps?.let { " + $it" } ?: "")
                         else str(R.string.n_rec_failed)
            }
        }
    }

    /** One encoder thread: composing + encoding a 480×712 frame took ~30 ms on the
     *  processing loop and halved the live fps. A frame arriving while the last one is
     *  still encoding is skipped (the video gets fewer frames, the live view keeps its rate). */
    private val recExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val recBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** The .mgt writer's thread: every temperature frame, in order — the file write used to
     *  run on the render thread. A backlog beyond [THERMAL_BACKLOG_MAX] frames (storage
     *  stalled) drops frames instead of piling them up in memory. */
    private val thermalExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val thermalBacklog = java.util.concurrent.atomic.AtomicInteger(0)
    /** thermalExec only: the writer its close task already ran for (frames queued after
     *  the close are dropped, the ones before it still land in the file). */
    private var closedWriter: ThermalStream.Writer? = null

    /** Called on the render thread right after a frame is built; never blocks. */
    private fun feedRecorder(fr: FrameResult) {
        val r = recorder ?: return
        val (w, h) = FrameComposer.outSize(fr)
        if (w != r.width || h != r.height) return     // rotated mid-recording: skip
        // fr.temps is this frame's own array and never written again
        val t = thermalWriter?.takeIf { !fr.videoOnly && it.width == fr.w && it.height == fr.h }
        if (t != null && thermalBacklog.get() < THERMAL_BACKLOG_MAX) {
            thermalBacklog.incrementAndGet()
            runCatching {
                thermalExec.execute {
                    try {
                        if (closedWriter !== t) t.addFrame(fr.temps)
                    } catch (e: Throwable) {
                        Log.e(TAG, "temperature frame failed", e)
                    } finally { thermalBacklog.decrementAndGet() }
                }
            }.onFailure { thermalBacklog.decrementAndGet() }
        }
        if (!recBusy.compareAndSet(false, true)) return
        recExec.execute {
            var broke = false
            try {
                val bmp = composite(fr)
                val cur = recorder
                if (cur === r && bmp.width == r.width && bmp.height == r.height) r.addFrame(bmp)
            } catch (e: Throwable) {
                Log.e(TAG, "video frame failed", e)
                notice = str(R.string.n_rec_stopped, e.message ?: "")
                broke = true
            } finally { recBusy.set(false) }
            if (broke) stopRecording()   // encoder broke — finalise what we have
        }
    }

    // ---- saved temperature captures --------------------------------------------

    /** Open a .mgt capture for review; the live stream keeps running underneath. */
    fun openPlayback(uri: android.net.Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val name = runCatching {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                                          null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: uri.lastPathSegment ?: "capture"
            val opened = runCatching { ThermalStream.Reader(ctx, uri) }
            withContext(Dispatchers.Main) {
                opened.onSuccess { r ->
                    playback?.close()
                    playback = ThermalPlayback(r, name)
                }.onFailure {
                    Log.e(TAG, "playback open failed", it)
                    notice = str(R.string.n_cannot_read_capture, it.message ?: "")
                }
            }
        }
    }

    fun closePlayback() {
        playback?.close()
        playback = null
    }

    /**
     * Playback (.mgt): [field] through the live view's upscaler (the button's mode, model
     * and size) on the render thread, coloured with [lut]. Returns the frame's own Bitmap —
     * the upscaler reuses its pixel buffers.
     */
    suspend fun renderForPlayback(field: FloatArray, w: Int, h: Int, lo: Float, hi: Float,
                                  history: List<FloatArray>, lut: IntArray): android.graphics.Bitmap =
        kotlinx.coroutines.suspendCancellableCoroutine { c ->
            val queued = runCatching {
                renderExec.execute {
                    if (!c.isActive) return@execute           // superseded by a newer frame
                    c.resumeWith(runCatching {
                        val img = render(field, w, h, lo, hi, history, lut)
                        android.graphics.Bitmap.createBitmap(img.px, 0, img.w, img.w, img.h,
                            android.graphics.Bitmap.Config.ARGB_8888)
                    })
                }
            }
            queued.exceptionOrNull()?.let { c.resumeWith(Result.failure(it)) }
        }

    // ---- measurement ----------------------------------------------------------

    fun spotCelsius(fr: FrameResult? = lastFrame): Float? {
        fr ?: return null
        val (x, y) = spot ?: return null
        if (x < 0 || y < 0 || x >= fr.w || y >= fr.h) return null
        return fr.temps.getOrNull(y * fr.w + x)
    }

    /** The ROI's reading: SPOT's pixel, or the mean of the dragged area. Raw °C. */
    fun roiCelsius(fr: FrameResult? = lastFrame): Float? {
        fr ?: return null
        val r = roiBox ?: return if (spot != null) spotCelsius(fr) else null
        return ImageOps.boxMean(fr.temps, fr.w, fr.h, r)
    }

    /** CTR: mean of the pixels at the grid's geometric centre — the 2×2 block on an even
     *  size, the middle pixel on an odd one. Raw °C, like SPOT. */
    fun centerCelsius(fr: FrameResult? = lastFrame): Float? {
        fr ?: return null
        val t = fr.temps
        if (t.size < fr.w * fr.h || fr.w == 0 || fr.h == 0) return null
        val x0 = (fr.w - 1) / 2; val x1 = fr.w / 2
        val y0 = (fr.h - 1) / 2; val y1 = fr.h / 2
        return (t[y0 * fr.w + x0] + t[y0 * fr.w + x1] + t[y1 * fr.w + x0] + t[y1 * fr.w + x1]) / 4f
    }

    private var gateBuf: FloatArray? = null

    /**
     * Per-frame gating field for the EDGES overlay (w×h, 1 = thermally flat, the
     * visible edge shows fully; →0 where the thermal gradient already carries
     * structure, suppressing double edges). Gradients are measured against the
     * display range so the gate is independent of the palette scale.
     */
    private fun thermalGate(field: FloatArray, w: Int, h: Int, range: Float): FloatArray {
        val g = gateBuf?.takeIf { it.size == field.size }
            ?: FloatArray(field.size).also { gateBuf = it }
        val inv = 1f / (range.coerceAtLeast(0.1f) * GATE_GRAD_REL)
        for (y in 0 until h) {
            val ym = (if (y > 0) y - 1 else 0) * w
            val yp = (if (y < h - 1) y + 1 else h - 1) * w
            val row = y * w
            for (x in 0 until w) {
                val xm = if (x > 0) x - 1 else 0
                val xp = if (x < w - 1) x + 1 else w - 1
                val i = row + x
                // horizontal taps use the ROW base + neighbour column — i already
                // contains x, so field[i + xp] would run past the row end
                val mag = abs(field[row + xp] - field[row + xm]) +
                          abs(field[yp + x] - field[ym + x])
                val t = mag * inv
                g[i] = if (t >= 1f) 0f else 1f - t
            }
        }
        return g
    }

    /** rotate then mirror, applied at input so markers/stats stay consistent. */
    private fun orient(src: FloatArray, w: Int, h: Int): FloatArray = ImageOps.orient(src, w, h, rotation, mirror)

    // ---- HIK 4117 diagnostic ------------------------------------------------------

    /**
     * The 4117 diagnostic build's stream experiment ([Hik4117Source.runStreamTest], ~1 min).
     * The camera stays connected; its temperature snapshots pause meanwhile, and the
     * report in [sdkLog] fills in as the test goes.
     */
    fun runHik4117Test() {
        val src = sdk as? Hik4117Source ?: return
        if (sdkBusy || !connected) return
        sdkBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val ticker = launch { while (isActive) { sdkLog = src.report(); delay(500) } }
            try {
                src.runStreamTest()
            } catch (e: Throwable) {
                Log.e(TAG, "4117 stream test failed", e)
            } finally {
                ticker.cancel()
                sdkLog = src.report()
                sdkBusy = false
            }
        }
    }

    /** [sdkLog] plus the camera's live diagnostics — what the Copy report button copies. */
    fun reportText(): String =
        listOfNotNull(sdkLog, sdk.diagDump()?.takeIf { connected }).joinToString("\n")

    // ---- factory SDK smoke test -----------------------------------------------

    /**
     * One-shot check of the SDK path (`lib/arm64-v8a/libcoresdk.so`), kept deliberately
     * separate from the live stream: it tears the stream down, runs init → link →
     * prepare → stream → read, writes a transcript to [sdkLog], then closes its own
     * MagDevice so the normal 2 s poll can reconnect.
     */
    fun runSdkSmokeTest() {
        if (sdkBusy) return
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            sdkBusy = true
            val log = StringBuilder()
            fun say(line: String) {
                Log.i(TAG, "[sdk] $line")
                log.append(line).append('\n')
                sdkLog = log.toString()
            }

            val wrapper = MagDeviceWrapper()
            try {
                // The live path holds the device through `sdk`, and USB is exclusive.
                if (connected) {
                    say("… disconnecting live stream first")
                    disconnect()
                    delay(1200)
                }
                val loadErr = MagDeviceWrapper.probeNativeLib()
                if (loadErr != null) {
                    say("FAIL dlopen libcoresdk.so: ${loadErr.message}")
                    return@launch
                }
                say("OK  libcoresdk.so loaded")

                val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
                val dev = usb.deviceList.values.firstOrNull { MagDeviceWrapper.isMagnity(it) }
                if (dev == null) { say("FAIL camera not present"); return@launch }
                if (!usb.hasPermission(dev)) {
                    say("FAIL no USB permission — grant it once via Connect, then retry")
                    return@launch
                }
                loop?.cancel()
                connected = false
                retryNotBefore = System.currentTimeMillis() + 60_000   // keep the poll off USB
                status = str(R.string.st_sdk_test)
                delay(750)

                wrapper.open(ctx) { p -> status = str(R.string.st_cali_download, p) }
                say("OK  link + prepare" +
                    if (wrapper.caliDownloaded) " (calibration downloaded from the camera)" else "")
                say("    fpa=${wrapper.width}x${wrapper.height} " +
                    "bmp=${wrapper.bmpWidth}x${wrapper.bmpHeight} fps=${wrapper.fps}")
                say("    name='${wrapper.cameraName}' type='${wrapper.cameraType}'")

                wrapper.start()
                val temp = wrapper.awaitTemperatureData(8000)
                if (temp == null) {
                    say("FAIL no getTemperatureData within 8 s (frames=${wrapper.frameCount})")
                    return@launch
                }
                say("OK  ${wrapper.frameCount} frames, ${temp.size} px")

                val cx = wrapper.width / 2
                val cy = wrapper.height / 2
                val centre = temp[cy * wrapper.width + cx]
                say("    centre[$cx,$cy] = $centre = %.2f°C".format(MagDeviceWrapper.degC(centre)))
                say("    frame min/max = ${temp.min()} / ${temp.max()} = %.2f / %.2f°C".format(
                    MagDeviceWrapper.degC(temp.min()), MagDeviceWrapper.degC(temp.max())))
                wrapper.probe(cx, cy)?.let {
                    say("    probe = $it = %.2f°C".format(MagDeviceWrapper.degC(it)))
                }
                wrapper.getFrameStats()?.let {
                    say("    stats min/ave/max = %.2f / %.2f / %.2f°C  netd=${it.aveNETDt}".format(
                        MagDeviceWrapper.degC(it.minTemperature),
                        MagDeviceWrapper.degC(it.aveTemperature),
                        MagDeviceWrapper.degC(it.maxTemperature)))
                }
                wrapper.sensorTemp()?.let {
                    say("    innerTemp = $it = %.2f°C".format(MagDeviceWrapper.degC(it)))
                }
                say("DONE — SDK path works")
            } catch (e: Throwable) {
                say("FAIL ${e.javaClass.simpleName}: ${e.message}")
                Log.e(TAG, "sdk smoke test failed", e)
            } finally {
                runCatching { wrapper.close() }
                retryNotBefore = System.currentTimeMillis() + 2000   // let the poll take over
                status = str(R.string.st_sdk_test_done)
                sdkBusy = false
            }
        }
    }
}

/** The drawer's name for a Thermal SR model size. */
@StringRes
fun gainLabel(g: Gain): Int = when (g) {
    Gain.HIGH -> R.string.gain_high
    Gain.LOW -> R.string.gain_low
}

fun srTierLabel(t: SrTier): Int = when (t) {
    SrTier.FULL -> R.string.sr_tier_full
    SrTier.MEDIUM -> R.string.sr_tier_medium
    SrTier.LITE -> R.string.sr_tier_lite
}
