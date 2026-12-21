package com.sidemediapill

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.doOnAttach
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Animated bento-style Command Center panel Exclusive to Full Top-Bar Takeover mode.
 *
 * Distinct from Android's Quick Settings grid:
 * - Origin-anchored spring morph emerging cleanly from the top bar with frosted blur ramp-in.
 * - Choreographed staggered section entrance + breathing ambient glow synced to album art.
 * - Live Telemetry header (clock, date, battery %, charging wattage, temperature °C).
 * - Hero media deck (art, title/artist, glowing synced lyric, animated WavySeekView, spring
 *   transport controls, and audio output route chip).
 * - Live connectivity bento deck (Wi-Fi, Cellular 5G/LTE, Bluetooth, VPN) with tactile spring
 *   squeeze and real-time updates from [TopBarTelemetryMonitor].
 * - Analog-feel interactive Brightness & Media Volume pill sliders.
 * - Quick live control strip (Torch with live multi-level brightness slider, Hotspot, Ringer, DND).
 * - Dynamic active stack chips for concurrent live activities.
 */
class CommandCenterOverlay(
    private val context: Context,
    private val windowToken: IBinder?,
    private val onUserInteraction: (() -> Unit)? = null,
    private val onDismissed: () -> Unit
) : LiveActivityManager.Listener,
    TopBarTelemetryMonitor.Listener,
    PillPreferences.Listener,
    LyricsRepository.Listener {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val wifiManager = context.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    private val btAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val glassBlur = GlassBlurEngine(context, windowManager, "Command center")
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var panelContainer: FrameLayout? = null
    private var ambientGlowView: AmbientGlowView? = null
    private var specularBorderDrawable: Material3ThemeHelper.SpecularGlassBorderDrawable? = null
    private var backCallback: Any? = null

    private var settings: PillPreferences.Snapshot = PillPreferences.current
    private var telemetry: TopBarTelemetryMonitor.Snapshot = TopBarTelemetryMonitor.current
    private var activities: List<LiveActivityManager.LiveActivity> = emptyList()
    private var selectedMedia: LiveActivityManager.LiveActivity? = null
    private var currentAccent: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var currentDominant: Int = ColorExtractor.DEFAULT_COLORS.dominantColor
    private var dismissed = false
    var isShowing: Boolean = false
        private set

    // Header refs
    private var headerClockTv: TextView? = null
    private var headerDateTv: TextView? = null
    private var headerBatteryTv: TextView? = null

    // Hero media refs
    private var heroArtView: ImageView? = null
    private var heroTitleTv: TextView? = null
    private var heroSubTv: TextView? = null
    private var heroLyricTv: TextView? = null
    private var heroSeekView: WavySeekView? = null
    private var heroElapsedTv: TextView? = null
    private var heroDurationTv: TextView? = null
    private var heroPlayBtn: ImageView? = null
    private var heroPlayBg: GradientDrawable? = null
    private var heroPlayIcon: TransportIconDrawable? = null
    private var heroOutputTv: TextView? = null
    private var heroOutputIcon: OutputRouteIconDrawable? = null
    private var heroControlsRow: LinearLayout? = null
    private var lastArtKey: String? = null
    private var lastLyricText: String? = null
    private var isUserScrubbingSeek = false

    // Connectivity bento refs
    private var wifiCard: BentoCardRefs? = null
    private var cellCard: BentoCardRefs? = null
    private var btCard: BentoCardRefs? = null
    private var vpnCard: BentoCardRefs? = null

    // Sliders
    private var brightnessSlider: PillSliderView? = null
    private var volumeSlider: PillSliderView? = null

    // Quick controls
    private var torchPill: QuickPillRefs? = null
    private var torchStrengthSlider: TorchBrightnessSlider? = null
    private var hotspotPill: QuickPillRefs? = null
    private var ringerPill: QuickPillRefs? = null
    private var dndPill: QuickPillRefs? = null

    // Active stack chips
    private var stackSectionContainer: LinearLayout? = null
    private var activeScaleX: SpringAnimation? = null
    private var activeScaleY: SpringAnimation? = null
    private var activeTransY: SpringAnimation? = null
    private var blurAnimator: ValueAnimator? = null
    private var heroArtSpin: ObjectAnimator? = null

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isShowing) return
            updateHeroProgress()
            updateHeaderTelemetry()
            mainHandler.postDelayed(this, 250L)
        }
    }

    private data class BentoCardRefs(
        val root: LinearLayout,
        val bg: GradientDrawable,
        val dot: View,
        val titleTv: TextView,
        val statusTv: TextView
    )

    private data class QuickPillRefs(
        val root: LinearLayout,
        val bg: GradientDrawable,
        val iconTv: TextView,
        val labelTv: TextView
    )

    fun show() {
        if (isShowing) return
        isShowing = true
        dismissed = false

        glassBlur.refreshCrossWindowBlurEnabled()
        val palette = Material3ThemeHelper.getPalette(context)
        val root = createRootOverlay()
        val panel = createCommandPanel(palette)

        val panelMarginH = dp(12)
        val statusBarH = resolveStatusBarHeightPx()
        val panelLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = statusBarH + dp(8)
            leftMargin = panelMarginH
            rightMargin = panelMarginH
        }
        root.addView(panel, panelLp)

        rootContainer = root
        panelContainer = panel

        // Initial pre-entrance state (anchored at the top bar)
        panel.pivotY = 0f
        panel.alpha = 0f
        panel.scaleX = 0.92f
        panel.scaleY = 0.80f
        panel.translationY = -dp(24).toFloat()

        val lp = createWindowParams()
        try {
            windowManager.addView(root, lp)
        } catch (t: Throwable) {
            Log.e(ModuleMain.TAG, "Failed to show CommandCenterOverlay: ${t.message}", t)
            isShowing = false
            rootContainer = null
            panelContainer = null
            onDismissed()
            return
        }

        registerBackInvokedCallback(root)
        panel.doOnAttach {
            val baseColor = computeGlassOverlayColor(palette, currentDominant)
            val cornerPx = dpF(28f)
            glassBlur.setup(panel, settings.glassBlurRadiusPx.coerceAtLeast(60), baseColor, cornerPx)
            panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                glassBlur.syncDrawableBounds(panel.width, panel.height)
            }
            animateBlurIn(palette)
        }

        TopBarTelemetryMonitor.acquire(context, this)
        LiveActivityManager.addListener(this, notifyImmediately = true)
        PillPreferences.addListener(this, notifyImmediately = true)
        LyricsRepository.addListener(this, notifyImmediately = true)
        mainHandler.post(progressTicker)

        // Choreographed spring entrance
        panel.animate().alpha(1f).setDuration(190L).start()
        activeScaleX = springTo(panel, DynamicAnimation.SCALE_X, 1f, 380f, 0.72f)
        activeScaleY = springTo(panel, DynamicAnimation.SCALE_Y, 1f, 340f, 0.70f)
        activeTransY = springTo(panel, DynamicAnimation.TRANSLATION_Y, 0f, 360f, 0.74f)
    }

    fun dismiss() {
        if (!isShowing || dismissed) return
        dismissed = true
        mainHandler.removeCallbacks(progressTicker)
        heroArtSpin?.cancel()
        heroArtSpin = null
        blurAnimator?.cancel()
        activeScaleX?.cancel()
        activeScaleY?.cancel()
        activeTransY?.cancel()

        val panel = panelContainer
        val root = rootContainer
        if (panel == null || root == null) {
            finishDismiss()
            return
        }
        panel.animate()
            .alpha(0f)
            .scaleX(0.93f)
            .scaleY(0.84f)
            .translationY(-dp(22).toFloat())
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { finishDismiss() }
            .start()
    }

    fun dismissImmediate() {
        if (!isShowing && rootContainer == null) return
        dismissed = true
        mainHandler.removeCallbacks(progressTicker)
        heroArtSpin?.cancel()
        blurAnimator?.cancel()
        finishDismiss()
    }

    private fun finishDismiss() {
        isShowing = false
        TopBarTelemetryMonitor.release(this)
        LiveActivityManager.removeListener(this)
        PillPreferences.removeListener(this)
        LyricsRepository.removeListener(this)
        glassBlur.clear()
        val root = rootContainer
        rootContainer = null
        panelContainer = null
        if (root != null) {
            unregisterBackInvokedCallback(root)
            try {
                windowManager.removeView(root)
            } catch (_: Throwable) {
            }
        }
        onDismissed()
    }

    private fun animateBlurIn(palette: Material3ThemeHelper.Material3Palette) {
        val target = settings.glassBlurRadiusPx.coerceAtLeast(60)
        val panel = panelContainer ?: return
        blurAnimator?.cancel()
        blurAnimator = ValueAnimator.ofInt(0, target).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val r = anim.animatedValue as Int
                val frost = computeGlassOverlayColor(palette, currentDominant)
                glassBlur.update(panel, r, frost)
            }
            start()
        }
    }

    private fun computeGlassOverlayColor(
        palette: Material3ThemeHelper.Material3Palette,
        dominant: Int
    ): Int {
        val tinted = if (settings.dynamicColors) dominant else palette.neutral1_900
        return ColorExtractor.withAlpha(
            ColorExtractor.blendOverDark(tinted, 0.24f, 0xFF0E1017.toInt()),
            if (glassBlur.isBlurActive(settings.glassBlurRadiusPx)) 0x9E else 0xEA
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createRootOverlay(): FrameLayout {
        return object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(0x38000000)
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE || event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val panel = panelContainer
                    if (panel != null) {
                        val loc = IntArray(2)
                        panel.getLocationOnScreen(loc)
                        val inside = event.rawX >= loc[0] &&
                            event.rawX <= loc[0] + panel.width &&
                            event.rawY >= loc[1] &&
                            event.rawY <= loc[1] + panel.height
                        if (!inside) {
                            dismiss()
                            return@setOnTouchListener true
                        }
                    }
                }
                false
            }
        }
    }

    private fun createCommandPanel(palette: Material3ThemeHelper.Material3Palette): FrameLayout {
        val cornerPx = dpF(28f)
        val panel = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                }
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerPx
                setColor(computeGlassOverlayColor(palette, currentDominant))
            }
        }

        // Living ambient glow layer behind content
        val glow = AmbientGlowView(context).apply {
            mode = AmbientGlowView.Mode.AMBIENT_PULSE
            dominantColor = currentDominant
            accentColor = currentAccent
            isPlaying = true
        }
        ambientGlowView = glow
        panel.addView(glow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Specular glass edge highlight
        val spec = Material3ThemeHelper.SpecularGlassBorderDrawable(cornerPx, dpF(1.2f), palette.accent1_100)
        specularBorderDrawable = spec
        val borderOverlay = View(context).apply { background = spec }
        panel.addView(borderOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val maxHeight = (context.resources.displayMetrics.heightPixels * 0.78f).roundToInt()
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }

        val sections = ArrayList<View>(6)
        buildHeaderSection().also { sections.add(it); column.addView(it) }
        buildHeroSection(palette).also { sections.add(it); column.addView(it, verticalMarginLp(topDp = 12)) }
        buildConnectivityDeck().also { sections.add(it); column.addView(it, verticalMarginLp(topDp = 10)) }
        buildSlidersDeck().also { sections.add(it); column.addView(it, verticalMarginLp(topDp = 10)) }
        buildQuickControlsDeck().also { sections.add(it); column.addView(it, verticalMarginLp(topDp = 10)) }

        val stackContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        stackSectionContainer = stackContainer
        column.addView(stackContainer, verticalMarginLp(topDp = 10))

        // Bottom pill grab handle for smooth swipe-up dismiss
        val handle = buildDragHandle(panel)
        column.addView(handle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22)).apply {
            topMargin = dp(6)
        })

        // Choreographed staggered reveal
        sections.forEachIndexed { idx, view ->
            view.alpha = 0f
            view.translationY = -dp(12).toFloat()
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(idx * 38L)
                .setDuration(260L)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }

        scroll.addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        })
        panel.addOnLayoutChangeListener { v, _, t, _, b, _, _, _, _ ->
            if (b - t > maxHeight && scroll.layoutParams.height != maxHeight) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxHeight }
                v.requestLayout()
            }
        }
        return panel
    }

    private fun buildHeaderSection(): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leftCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val clock = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            includeFontPadding = false
        }
        val date = TextView(context).apply {
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        leftCol.addView(clock)
        leftCol.addView(date)
        row.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val battPill = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(16f)
                setColor(0x28FFFFFF)
                setStroke(dp(1), 0x2FFFFFFF)
            }
        }
        attachSpringPress(battPill) {
            openSettingsIntent(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
        }
        row.addView(battPill)

        headerClockTv = clock
        headerDateTv = date
        headerBatteryTv = battPill
        return row
    }

    private fun buildHeroSection(palette: Material3ThemeHelper.Material3Palette): View {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(22f)
                setColor(0x22FFFFFF)
                setStroke(dp(1), 0x26FFFFFF)
            }
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val art = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpF(14f))
                }
            }
        }
        topRow.addView(art, LinearLayout.LayoutParams(dp(56), dp(56)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(12), 0, dp(8), 0)
        }
        val title = TextView(context).apply {
            text = "Nothing Playing"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
        }
        val sub = TextView(context).apply {
            setTextColor(0xBBFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val lyric = TextView(context).apply {
            setTextColor(currentAccent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        textCol.addView(title)
        textCol.addView(sub)
        textCol.addView(lyric)
        topRow.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Output route chip
        val outputChip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(0x2AFFFFFF)
            }
        }
        val outIcon = OutputRouteIconDrawable(OutputRouteIconDrawable.RouteKind.PHONE, Color.WHITE)
        val outIconView = ImageView(context).apply { setImageDrawable(outIcon) }
        val outLabel = TextView(context).apply {
            text = "Phone"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            maxWidth = dp(72)
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(dp(4), 0, 0, 0)
        }
        outputChip.addView(outIconView, LinearLayout.LayoutParams(dp(13), dp(13)))
        outputChip.addView(outLabel)
        attachSpringPress(outputChip) {
            HardwareActivityController.openMediaOutputDialog(context)
            dismiss()
        }
        topRow.addView(outputChip)
        card.addView(topRow)

        // Seek bar + times
        val seekRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val elapsedTv = TextView(context).apply {
            text = "0:00"
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            fontFeatureSettings = "tnum"
        }
        val seek = WavySeekView(context).apply {
            accentColor = currentAccent
            progressStyle = settings.progressBarStyle
            waveSpeed = settings.waveSpeed
            onSeekListener = object : WavySeekView.OnSeekListener {
                override fun onStartTrackingTouch() {
                    isUserScrubbingSeek = true
                    onUserInteraction?.invoke()
                }

                override fun onProgressChanged(positionMs: Long, fromUser: Boolean) {
                    if (fromUser) {
                        heroElapsedTv?.text = formatTime(positionMs)
                    }
                }

                override fun onStopTrackingTouch(positionMs: Long) {
                    isUserScrubbingSeek = false
                    MediaSessionStateHolder.activeController?.transportControls?.seekTo(positionMs)
                    onUserInteraction?.invoke()
                }
            }
        }
        val durTv = TextView(context).apply {
            text = "--:--"
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            fontFeatureSettings = "tnum"
        }
        seekRow.addView(elapsedTv)
        seekRow.addView(seek, LinearLayout.LayoutParams(0, dp(26), 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        seekRow.addView(durTv)
        card.addView(seekRow, verticalMarginLp(topDp = 10))

        // Transport controls row
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val prevBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setImageDrawable(TransportIconDrawable(TransportIconDrawable.Kind.PREV, Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x22FFFFFF)
            }
        }
        attachSpringPress(prevBtn) {
            MediaSessionStateHolder.activeController?.transportControls?.skipToPrevious()
            onUserInteraction?.invoke()
        }

        val playBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(20f)
            setColor(currentAccent)
        }
        val playIcon = TransportIconDrawable(TransportIconDrawable.Kind.PLAY, palette.neutral1_900)
        val playBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = playBg
            setImageDrawable(playIcon)
        }
        attachSpringPress(playBtn) {
            val ctrl = MediaSessionStateHolder.activeController ?: return@attachSpringPress
            val playing = ctrl.playbackState?.state == PlaybackState.STATE_PLAYING
            HapticHelper.toggle(playBtn, !playing)
            if (playing) ctrl.transportControls.pause() else ctrl.transportControls.play()
            onUserInteraction?.invoke()
        }

        val nextBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setImageDrawable(TransportIconDrawable(TransportIconDrawable.Kind.NEXT, Color.WHITE))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x22FFFFFF)
            }
        }
        attachSpringPress(nextBtn) {
            MediaSessionStateHolder.activeController?.transportControls?.skipToNext()
            onUserInteraction?.invoke()
        }

        controls.addView(prevBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        controls.addView(playBtn, LinearLayout.LayoutParams(dp(64), dp(42)).apply {
            marginStart = dp(14)
            marginEnd = dp(14)
        })
        controls.addView(nextBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        card.addView(controls, verticalMarginLp(topDp = 8))

        // Tap artwork/text to open playing app
        topRow.setOnClickListener {
            try {
                selectedMedia?.contentIntent?.send()
                dismiss()
            } catch (_: Throwable) {
            }
        }

        heroArtView = art
        heroTitleTv = title
        heroSubTv = sub
        heroLyricTv = lyric
        heroSeekView = seek
        heroElapsedTv = elapsedTv
        heroDurationTv = durTv
        heroPlayBtn = playBtn
        heroPlayBg = playBg
        heroPlayIcon = playIcon
        heroOutputTv = outLabel
        heroOutputIcon = outIcon
        heroControlsRow = controls
        return card
    }

    private fun buildConnectivityDeck(): View {
        val deck = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val wifi = createBentoCard("Wi-Fi", "Off") { toggleWifi() }.also {
            it.root.setOnLongClickListener {
                openSettingsIntent(Intent(Settings.ACTION_WIFI_SETTINGS))
                true
            }
        }
        val cell = createBentoCard("Cellular", "No SIM") {
            openInternetPanel()
        }
        row1.addView(wifi.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
        row1.addView(cell.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })

        val row2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val bt = createBentoCard("Bluetooth", "Off") {
            val active = telemetry.bluetoothConnected
            if (active) {
                HardwareActivityController.openMediaOutputDialog(context)
                dismiss()
            } else {
                toggleBluetooth()
            }
        }.also {
            it.root.setOnLongClickListener {
                openSettingsIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                true
            }
        }
        val vpn = createBentoCard("VPN", "Off") {
            openSettingsIntent(Intent(Settings.ACTION_VPN_SETTINGS))
        }
        row2.addView(bt.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
        row2.addView(vpn.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })

        deck.addView(row1)
        deck.addView(row2, verticalMarginLp(topDp = 8))

        wifiCard = wifi
        cellCard = cell
        btCard = bt
        vpnCard = vpn
        return deck
    }

    private fun createBentoCard(title: String, initialStatus: String, onClick: () -> Unit): BentoCardRefs {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(18f)
            setColor(0x20FFFFFF)
            setStroke(dp(1), 0x26FFFFFF)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = bg
        }
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66FFFFFF)
            }
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(10), 0, 0, 0)
        }
        val titleTv = TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
        }
        val statusTv = TextView(context).apply {
            text = initialStatus
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(titleTv)
        col.addView(statusTv)
        root.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)))
        root.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        attachSpringPress(root, onClick)
        return BentoCardRefs(root, bg, dot, titleTv, statusTv)
    }

    private fun buildSlidersDeck(): View {
        val deck = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val bSlider = PillSliderView(context, "☀", readBrightnessFraction()).apply {
            fillColor = 0xFFFBBF24.toInt()
            onValueChanged = { frac ->
                writeBrightnessFraction(frac)
                onUserInteraction?.invoke()
            }
        }
        val vSlider = PillSliderView(context, "♪", readVolumeFraction()).apply {
            fillColor = currentAccent
            onValueChanged = { frac ->
                writeVolumeFraction(frac)
                onUserInteraction?.invoke()
            }
        }

        deck.addView(bSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
        deck.addView(vSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
            topMargin = dp(8)
        })

        brightnessSlider = bSlider
        volumeSlider = vSlider
        return deck
    }

    private fun buildQuickControlsDeck(): View {
        val wrapper = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        val torch = createQuickPill("✦", "Torch") {
            HardwareActivityController.toggleTorch()
            mainHandler.postDelayed({ syncQuickControls() }, 120L)
        }
        val hotspot = createQuickPill("◎", "Hotspot") {
            if (HardwareActivityController.isHotspotActive()) {
                HardwareActivityController.turnOffHotspot()
                mainHandler.postDelayed({ syncQuickControls() }, 200L)
            } else {
                openSettingsIntent(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            }
        }
        val ringer = createQuickPill("♫", "Ring") {
            cycleRingerMode()
        }
        val dnd = createQuickPill("☾", "DND") {
            toggleDnd()
        }

        row.addView(torch.root, LinearLayout.LayoutParams(0, dp(46), 1f))
        row.addView(hotspot.root, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(7) })
        row.addView(ringer.root, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(7) })
        row.addView(dnd.root, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(7) })
        wrapper.addView(row)

        val torchSlider = TorchBrightnessSlider(context).apply {
            visibility = View.GONE
            onLevelChangedListener = { level ->
                HardwareActivityController.setTorchStrength(level = level)
            }
        }
        wrapper.addView(torchSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply {
            topMargin = dp(8)
        })

        torchPill = torch
        torchStrengthSlider = torchSlider
        hotspotPill = hotspot
        ringerPill = ringer
        dndPill = dnd
        return wrapper
    }

    private fun createQuickPill(glyph: String, label: String, onClick: () -> Unit): QuickPillRefs {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(16f)
            setColor(0x20FFFFFF)
            setStroke(dp(1), 0x26FFFFFF)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = bg
        }
        val iconTv = TextView(context).apply {
            text = glyph
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
        }
        val labelTv = TextView(context).apply {
            text = label
            setTextColor(0xD8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
        }
        root.addView(iconTv)
        root.addView(labelTv)
        attachSpringPress(root, onClick)
        return QuickPillRefs(root, bg, iconTv, labelTv)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildDragHandle(panel: View): View {
        val container = FrameLayout(context)
        val pill = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(3f)
                setColor(0x66FFFFFF)
            }
        }
        container.addView(pill, FrameLayout.LayoutParams(dp(44), dpF(4.5f).roundToInt(), Gravity.CENTER))

        var downY = 0f
        var tracker: VelocityTracker? = null
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        container.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = ev.rawY
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(ev)
                    val dy = (ev.rawY - downY).coerceAtMost(dp(16).toFloat())
                    panel.translationY = dy
                    val fade = (1f - (-dy / dp(140).toFloat()).coerceIn(0f, 0.7f))
                    panel.alpha = fade
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(ev)
                    tracker?.computeCurrentVelocity(1000)
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null
                    val dy = ev.rawY - downY
                    if (dy < -dp(36) || vy < -500f) {
                        dismiss()
                    } else if (abs(dy) <= slop) {
                        dismiss()
                    } else {
                        springTo(panel, DynamicAnimation.TRANSLATION_Y, 0f, 380f, 0.72f)
                        panel.animate().alpha(1f).setDuration(150L).start()
                    }
                    true
                }
                else -> false
            }
        }
        return container
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachSpringPress(view: View, onClick: () -> Unit) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(85L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    SpringAnimation(v, DynamicAnimation.SCALE_X, 1f).apply {
                        spring.stiffness = 460f
                        spring.dampingRatio = 0.56f
                    }.start()
                    SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f).apply {
                        spring.stiffness = 460f
                        spring.dampingRatio = 0.56f
                    }.start()
                }
            }
            false
        }
        view.setOnClickListener {
            HapticHelper.clockTick(it)
            onUserInteraction?.invoke()
            onClick()
        }
    }

    override fun onTelemetryChanged(snapshot: TopBarTelemetryMonitor.Snapshot) {
        telemetry = snapshot
        updateHeaderTelemetry()
        updateConnectivityCards()
        syncQuickControls()
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        settings = snapshot
        heroSeekView?.progressStyle = snapshot.progressBarStyle
        heroSeekView?.waveSpeed = snapshot.waveSpeed
        updateHeroSection()
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        this.activities = activities
        selectedMedia = activities.firstOrNull { it.type == LiveActivityManager.ActivityType.MEDIA }
        updateHeroSection()
        rebuildActiveStackSection()
        syncQuickControls()
    }

    override fun onLyricsUpdated(
        trackKey: String?,
        lines: List<LyricsRepository.LyricLine>,
        activeLine: String?
    ) {
        updateHeroLyric()
    }

    private fun updateHeaderTelemetry() {
        val snap = telemetry
        if (snap.timeText.isNotEmpty()) headerClockTv?.text = snap.timeText
        if (snap.dateText.isNotEmpty()) headerDateTv?.text = snap.dateText
        val battText = buildString {
            if (snap.isCharging) append("⚡ ")
            if (snap.batteryPercent >= 0) append("${snap.batteryPercent}%") else append("--%")
            if (snap.isCharging && snap.chargingWatts >= 1f) {
                append(String.format(Locale.US, " · %.0fW", snap.chargingWatts))
            }
            if (snap.batteryTempC >= 15f) {
                append(String.format(Locale.US, " · %.1f°C", snap.batteryTempC))
            }
        }
        headerBatteryTv?.text = battText
        headerBatteryTv?.setTextColor(
            when {
                snap.isCharging -> 0xFF34D399.toInt()
                snap.batteryPercent in 0..20 -> 0xFFFBBF24.toInt()
                else -> Color.WHITE
            }
        )
    }

    private fun updateHeroSection() {
        val media = selectedMedia
        val palette = Material3ThemeHelper.getPalette(context)
        val (routeKind, routeLabel) = AudioRouteResolver.resolve(context, audioManager)
        heroOutputIcon?.kind = routeKind
        heroOutputTv?.text = routeLabel

        if (media == null) {
            heroTitleTv?.text = "Nothing Playing"
            heroSubTv?.text = "Tap any audio app or connect Bluetooth"
            heroLyricTv?.visibility = View.GONE
            heroSeekView?.maxDurationMs = 0L
            heroElapsedTv?.text = "0:00"
            heroDurationTv?.text = "--:--"
            heroPlayIcon?.kind = TransportIconDrawable.Kind.PLAY
            heroPlayBtn?.invalidate()
            heroControlsRow?.alpha = 0.55f
            currentAccent = palette.accent1_200
            currentDominant = palette.neutral1_900
            ambientGlowView?.isPlaying = false
            return
        }

        heroControlsRow?.alpha = 1f
        val accent = if (settings.dynamicColors) media.vibrantAccent else palette.accent1_200
        val dominant = if (settings.dynamicColors) media.dominantColor else palette.neutral1_900
        currentAccent = accent
        currentDominant = dominant

        ambientGlowView?.dominantColor = dominant
        ambientGlowView?.accentColor = accent
        ambientGlowView?.isPlaying = media.isPlaying
        heroSeekView?.accentColor = accent
        volumeSlider?.fillColor = accent
        heroPlayBg?.setColor(accent)
        heroPlayIcon?.tintColor = if (settings.dynamicColors) media.onAccentColor else palette.neutral1_900
        heroPlayIcon?.kind = if (media.isPlaying) TransportIconDrawable.Kind.PAUSE else TransportIconDrawable.Kind.PLAY
        heroPlayBtn?.invalidate()

        heroTitleTv?.text = media.title
        heroSubTv?.text = media.subtitle
        heroSubTv?.visibility = if (media.subtitle.isBlank()) View.GONE else View.VISIBLE

        val artKey = "${media.mediaArt?.hashCode() ?: 0}"
        if (artKey != lastArtKey) {
            lastArtKey = artKey
            val bmp = if (media.mediaArt != null) {
                Bitmap.createScaledBitmap(media.mediaArt, dp(112), dp(112), true)
            } else {
                createFallbackArtBitmap(dp(112))
            }
            heroArtView?.setImageBitmap(bmp)
        }

        if (media.isPlaying) {
            val spin = heroArtSpin ?: heroArtView?.let { v ->
                ObjectAnimator.ofFloat(v, View.ROTATION, 0f, 360f).apply {
                    duration = 28_000L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    heroArtSpin = this
                }
            }
            if (settings.cardBackdropStyle == PillPreferences.BACKDROP_VINYL_ART) {
                if (spin != null && !spin.isStarted) spin.start()
                else if (spin != null && spin.isPaused) spin.resume()
            } else {
                spin?.cancel()
                heroArtView?.rotation = 0f
            }
        } else {
            heroArtSpin?.pause()
        }

        updateHeroLyric()
        updateHeroProgress()
    }

    private fun updateHeroLyric() {
        val media = selectedMedia ?: run {
            heroLyricTv?.visibility = View.GONE
            return
        }
        val show = settings.showSyncedLyrics && media.isPlaying && LyricsRepository.hasLyrics()
        val line = if (show) {
            val pos = LyricsRepository.computePlaybackPositionMs(media.playbackState)
            LyricsRepository.getLineAt(pos) ?: LyricsRepository.currentActiveLine
        } else {
            null
        }
        val tv = heroLyricTv ?: return
        if (!line.isNullOrBlank()) {
            tv.visibility = View.VISIBLE
            tv.setTextColor(currentAccent)
            if (lastLyricText != line) {
                lastLyricText = line
                tv.animate().cancel()
                tv.alpha = 0f
                tv.translationY = dp(4).toFloat()
                tv.text = line
                tv.animate().alpha(1f).translationY(0f).setDuration(200L).start()
            }
        } else {
            lastLyricText = null
            tv.visibility = View.GONE
        }
    }

    private fun updateHeroProgress() {
        val media = selectedMedia ?: return
        val durMs = media.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val posMs = LyricsRepository.computePlaybackPositionMs(media.playbackState).coerceIn(0L, durMs.coerceAtLeast(1L))
        heroSeekView?.maxDurationMs = durMs
        heroSeekView?.isPlaying = media.isPlaying
        if (durMs > 0L) {
            if (!isUserScrubbingSeek) {
                heroSeekView?.progressMs = posMs
                heroElapsedTv?.text = formatTime(posMs)
            }
            heroDurationTv?.text = formatTime(durMs)
        } else {
            heroElapsedTv?.text = "0:00"
            heroDurationTv?.text = "--:--"
        }
        updateHeroLyric()
    }

    private fun updateConnectivityCards() {
        val snap = telemetry
        wifiCard?.let { c ->
            val on = snap.wifiEnabled
            val status = when {
                snap.wifiConnected && snap.wifiSsid.isNotBlank() -> snap.wifiSsid
                snap.wifiConnected -> "Connected"
                on -> "Disconnected"
                else -> "Off"
            }
            applyBentoState(c, active = on && snap.wifiConnected, dimActive = on, accent = 0xFF38BDF8.toInt(), status = status)
        }
        cellCard?.let { c ->
            val status = when {
                snap.airplaneMode -> "Airplane"
                snap.cellConnected -> listOfNotNull(
                    snap.carrierName.takeIf { it.isNotBlank() },
                    snap.cellTypeLabel.takeIf { it.isNotBlank() }
                ).joinToString(" · ").ifBlank { "Connected" }
                else -> "No Signal"
            }
            applyBentoState(
                c,
                active = !snap.airplaneMode && snap.cellConnected,
                dimActive = snap.airplaneMode,
                accent = if (snap.airplaneMode) 0xFFFBBF24.toInt() else 0xFF34D399.toInt(),
                status = status
            )
        }
        btCard?.let { c ->
            val status = when {
                snap.bluetoothConnected && snap.bluetoothBatteryPct in 0..100 ->
                    "${snap.bluetoothDeviceName} · ${snap.bluetoothBatteryPct}%"
                snap.bluetoothConnected -> snap.bluetoothDeviceName
                snap.bluetoothEnabled -> "On"
                else -> "Off"
            }
            applyBentoState(
                c,
                active = snap.bluetoothConnected,
                dimActive = snap.bluetoothEnabled,
                accent = 0xFF60A5FA.toInt(),
                status = status
            )
        }
        vpnCard?.let { c ->
            applyBentoState(
                c,
                active = snap.vpnActive,
                dimActive = false,
                accent = 0xFF22D3EE.toInt(),
                status = if (snap.vpnActive) "Protected" else "Off"
            )
        }
    }

    private fun applyBentoState(
        refs: BentoCardRefs,
        active: Boolean,
        dimActive: Boolean,
        accent: Int,
        status: String
    ) {
        refs.statusTv.text = status
        val bgColor = when {
            active -> ColorExtractor.withAlpha(accent, 48)
            dimActive -> 0x26FFFFFF
            else -> 0x18FFFFFF
        }
        val strokeColor = if (active) ColorExtractor.withAlpha(accent, 145) else 0x24FFFFFF
        refs.bg.setColor(bgColor)
        refs.bg.setStroke(dp(1), strokeColor)
        (refs.dot.background as? GradientDrawable)?.setColor(
            when {
                active -> accent
                dimActive -> 0xB3FFFFFF.toInt()
                else -> 0x4DFFFFFF
            }
        )
    }

    private fun syncQuickControls() {
        val snap = telemetry
        val torchOn = HardwareActivityController.isTorchOn()
        torchPill?.let { applyQuickPillState(it, torchOn, 0xFFFBBF24.toInt(), if (torchOn) "On" else "Torch") }
        val maxTorch = HardwareActivityController.getTorchMaxStrength()
        torchStrengthSlider?.let { slider ->
            if (torchOn && maxTorch > 1) {
                slider.visibility = View.VISIBLE
                slider.maxLevel = maxTorch
                if (!slider.isDragging) slider.level = HardwareActivityController.getTorchStrength()
                slider.accentColor = 0xFFFBBF24.toInt()
            } else {
                slider.visibility = View.GONE
            }
        }

        val hotspotOn = HardwareActivityController.isHotspotActive()
        val clients = HardwareActivityController.getHotspotClientCount()
        hotspotPill?.let {
            applyQuickPillState(
                it,
                hotspotOn,
                0xFF38BDF8.toInt(),
                if (hotspotOn && clients > 0) "$clients dev" else if (hotspotOn) "On" else "Hotspot"
            )
        }

        ringerPill?.let {
            val (glyph, label, on, col) = when (snap.ringerState) {
                TopBarTelemetryMonitor.RingerState.VIBRATE -> Quad("〰", "Vibrate", true, 0xFF60A5FA.toInt())
                TopBarTelemetryMonitor.RingerState.SILENT -> Quad("⊘", "Silent", true, 0xFFF87171.toInt())
                TopBarTelemetryMonitor.RingerState.NORMAL -> Quad("♫", "Ring", false, Color.WHITE)
            }
            it.iconTv.text = glyph
            applyQuickPillState(it, on, col, label)
        }

        dndPill?.let {
            applyQuickPillState(it, snap.dndActive, 0xFFC4B5FD.toInt(), if (snap.dndActive) "DND On" else "DND")
        }
    }

    private data class Quad(val glyph: String, val label: String, val active: Boolean, val color: Int)

    private fun applyQuickPillState(refs: QuickPillRefs, active: Boolean, accent: Int, label: String) {
        refs.labelTv.text = label
        refs.bg.setColor(if (active) ColorExtractor.withAlpha(accent, 58) else 0x1CFFFFFF)
        refs.bg.setStroke(dp(1), if (active) ColorExtractor.withAlpha(accent, 160) else 0x24FFFFFF)
        refs.iconTv.setTextColor(if (active) accent else Color.WHITE)
    }

    private fun rebuildActiveStackSection() {
        val container = stackSectionContainer ?: return
        val extras = activities.filter { it.type != LiveActivityManager.ActivityType.MEDIA }
        container.removeAllViews()
        if (extras.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        extras.take(3).forEachIndexed { idx, act ->
            val chip = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(16f)
                    setColor(ColorExtractor.withAlpha(act.vibrantAccent, 38))
                    setStroke(dp(1), ColorExtractor.withAlpha(act.vibrantAccent, 110))
                }
            }
            val titleTv = TextView(context).apply {
                text = act.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val readout = act.formatCompactReadout().ifBlank { act.statusBadgeText.orEmpty() }
            val readoutTv = TextView(context).apply {
                text = readout
                setTextColor(act.vibrantAccent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setPaddingRelative(dp(8), 0, 0, 0)
            }
            chip.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            chip.addView(readoutTv)
            attachSpringPress(chip) {
                LiveActivityManager.setSelectedActivityId(act.id)
                try {
                    act.contentIntent?.send()
                    dismiss()
                } catch (_: Throwable) {
                }
            }
            container.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) topMargin = dp(6)
            })
        }
    }

    private fun toggleWifi() {
        val wm = wifiManager ?: return openInternetPanel()
        try {
            @Suppress("DEPRECATION")
            val ok = wm.setWifiEnabled(!wm.isWifiEnabled)
            if (!ok) openInternetPanel() else mainHandler.postDelayed({ TopBarTelemetryMonitor.forceRefresh() }, 250L)
        } catch (_: Throwable) {
            openInternetPanel()
        }
    }

    private fun openInternetPanel() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        openSettingsIntent(intent)
    }

    private fun toggleBluetooth() {
        val adapter = btAdapter ?: return openSettingsIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        try {
            @SuppressLint("MissingPermission")
            @Suppress("DEPRECATION")
            val ok = if (adapter.isEnabled) adapter.disable() else adapter.enable()
            if (!ok) openSettingsIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            else mainHandler.postDelayed({ TopBarTelemetryMonitor.forceRefresh() }, 300L)
        } catch (_: Throwable) {
            openSettingsIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    private fun cycleRingerMode() {
        val am = audioManager ?: return
        val next = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        try {
            am.ringerMode = next
            mainHandler.postDelayed({ TopBarTelemetryMonitor.forceRefresh() }, 120L)
        } catch (_: Throwable) {
            openSettingsIntent(Intent(Settings.ACTION_SOUND_SETTINGS))
        }
    }

    private fun toggleDnd() {
        val nm = notifManager ?: return openSettingsIntent(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        try {
            val currentlyOn = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
            nm.setInterruptionFilter(
                if (currentlyOn) NotificationManager.INTERRUPTION_FILTER_ALL
                else NotificationManager.INTERRUPTION_FILTER_PRIORITY
            )
            mainHandler.postDelayed({ TopBarTelemetryMonitor.forceRefresh() }, 120L)
        } catch (_: Throwable) {
            openSettingsIntent(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        }
    }

    private fun openSettingsIntent(intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            dismiss()
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "Command center intent failed (${intent.action}): ${t.message}")
        }
    }

    private fun readBrightnessFraction(): Float = try {
        (Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
            .coerceIn(0f, 1f)
    } catch (_: Throwable) {
        0.5f
    }

    private fun writeBrightnessFraction(fraction: Float) {
        val value = (fraction.coerceIn(0.02f, 1f) * 255f).roundToInt()
        try {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
        } catch (_: Throwable) {
            openSettingsIntent(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        }
    }

    private fun readVolumeFraction(): Float {
        val am = audioManager ?: return 0.5f
        return try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            (am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max).coerceIn(0f, 1f)
        } catch (_: Throwable) {
            0.5f
        }
    }

    private fun writeVolumeFraction(fraction: Float) {
        val am = audioManager ?: return
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (fraction * max).roundToInt().coerceIn(0, max), 0)
        } catch (_: Throwable) {
        }
    }

    private fun createWindowParams(): WindowManager.LayoutParams {
        val type = if (windowToken != null) {
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            token = windowToken
            gravity = Gravity.TOP
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun registerBackInvokedCallback(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val cb = OnBackInvokedCallback { dismiss() }
                backCallback = cb
                view.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun unregisterBackInvokedCallback(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val cb = backCallback as? OnBackInvokedCallback
                if (cb != null) view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
            } catch (_: Throwable) {
            } finally {
                backCallback = null
            }
        }
    }

    private fun resolveStatusBarHeightPx(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else dp(32)
    }

    private fun createFallbackArtBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2B2B36.toInt() }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)
        val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            textSize = size * 0.45f
            textAlign = Paint.Align.CENTER
        }
        val y = size / 2f - (notePaint.descent() + notePaint.ascent()) / 2f
        canvas.drawText("♪", size / 2f, y, notePaint)
        return bmp
    }

    private fun springTo(
        view: View,
        property: DynamicAnimation.ViewProperty,
        target: Float,
        stiffness: Float,
        dampingRatio: Float
    ): SpringAnimation = SpringAnimation(view, property, target).apply {
        spring.stiffness = stiffness
        spring.dampingRatio = dampingRatio
        start()
    }

    private fun verticalMarginLp(topDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topDp) }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    /**
     * Thick pill-shaped interactive slider with live % readout and glowing fill bar.
     */
    private class PillSliderView(
        context: Context,
        private val glyph: String,
        initialFraction: Float
    ) : View(context) {

        var fraction: Float = initialFraction.coerceIn(0f, 1f)
            set(value) {
                val clamped = value.coerceIn(0f, 1f)
                if (field == clamped) return
                field = clamped
                invalidate()
            }

        var fillColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var onValueChanged: ((Float) -> Unit)? = null

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x24FFFFFF
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x28FFFFFF
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        private val rect = RectF()
        private var lastHapticBucket = -1

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    updateFromX(event.x)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    updateFromX(event.x)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lastHapticBucket = -1
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun updateFromX(x: Float) {
            val next = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
            fraction = next
            val bucket = when {
                next <= 0.02f -> 0
                next in 0.48f..0.52f -> 1
                next >= 0.98f -> 2
                else -> -1
            }
            if (bucket != -1 && bucket != lastHapticBucket) {
                lastHapticBucket = bucket
                HapticHelper.clockTick(this)
            }
            onValueChanged?.invoke(next)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h * 0.5f

            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, trackPaint)

            val fillW = (w * fraction).coerceAtLeast(h)
            fillPaint.color = ColorExtractor.withAlpha(fillColor, 175)
            rect.set(0f, 0f, fillW.coerceAtMost(w), h)
            canvas.drawRoundRect(rect, r, r, fillPaint)

            val stroke = dpF(1f)
            borderPaint.strokeWidth = stroke
            rect.set(stroke * 0.5f, stroke * 0.5f, w - stroke * 0.5f, h - stroke * 0.5f)
            canvas.drawRoundRect(rect, r, r, borderPaint)

            textPaint.textSize = dpF(13.5f)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = Color.WHITE
            val cy = h * 0.5f - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(glyph, dpF(15f), cy, textPaint)

            textPaint.textSize = dpF(11.5f)
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = 0xE6FFFFFF.toInt()
            val pct = (fraction * 100f).roundToInt().coerceIn(0, 100)
            canvas.drawText("$pct%", w - dpF(15f), cy, textPaint)
        }

        private fun dpF(value: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
    }
}
