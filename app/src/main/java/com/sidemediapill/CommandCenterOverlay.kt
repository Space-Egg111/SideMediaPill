package com.sidemediapill

import android.animation.AnimatorSet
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
import android.graphics.RenderEffect
import android.graphics.Shader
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
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.graphics.scale
import androidx.core.view.doOnAttach
import androidx.core.view.isGone
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Compact (~218dp tall) Dynamic-Island-style Command Dock exclusive to Full Top-Bar Takeover mode.
 *
 * Intentionally NOT a Quick Settings grid:
 * - Slim top micro-chip ribbon: tappable glowing status pills (Wi-Fi, Data/5G, VPN, BT, Torch,
 *   DND/Ring) + compact battery/wattage badge.
 * - Swipeable fixed-height horizontal stage ([SnapCardPager]):
 *   - Page 0: Now Playing hero (art, title, artist, glowing synced lyric, [WavySeekView],
 *     compact transport controls, output route chip).
 *   - Page 1+: Active non-media Live Activity cards rendered via [ActivityPageBinder].
 * - Animated island morph reveal from the top bar, breathing [AmbientGlowView], specular rim,
 *   spring squeeze feedback, and swipe-up grab handle dismiss.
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
    private val glassBlur = GlassBlurEngine(context, windowManager, "Island command dock")

    /** Pauses power-hungry island loops when the system policy disables animations. */
    private val islandAnimationPolicyListener: (Boolean) -> Unit = { enabled ->
        when {
            enabled && isShowing -> {
                syncIslandAnimations()
                updateHeroSection()
            }
            !enabled -> stopPowerSensitiveAnimations()
        }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var islandContainer: FrameLayout? = null
    private var ambientGlowView: AmbientGlowView? = null
    private var pager: SnapCardPager? = null
    private var pageIndicator: PageIndicatorView? = null
    private var backCallback: Any? = null

    private var settings: PillPreferences.Snapshot = PillPreferences.current
    private var telemetry: TopBarTelemetryMonitor.Snapshot = TopBarTelemetryMonitor.current
    private var activities: List<LiveActivityManager.LiveActivity> = emptyList()
    private var selectedMedia: LiveActivityManager.LiveActivity? = null
    private val activityPageHolders = LinkedHashMap<String, ActivityPageHolder>()
    private var lastPagerActivityIds: List<String> = emptyList()
    private var lastPagerExtras: List<LiveActivityManager.LiveActivity> = emptyList()
    private var lastSyncedSelectedId: String? = null

    private var currentAccent: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var currentDominant: Int = ColorExtractor.DEFAULT_COLORS.dominantColor
    private var dismissed = false
    var isShowing: Boolean = false
        private set

    // Top micro-chip ribbon refs
    private var chipWifi: MicroChipRefs? = null
    private var chipCell: MicroChipRefs? = null
    private var chipVpn: MicroChipRefs? = null
    private var chipBt: MicroChipRefs? = null
    private var chipTorch: MicroChipRefs? = null
    private var chipRinger: MicroChipRefs? = null
    private var chipBatteryTv: TextView? = null

    // Page 0: Media refs
    private var mediaPage: View? = null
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

    private var activeScaleX: SpringAnimation? = null
    private var activeScaleY: SpringAnimation? = null
    private var activeTransY: SpringAnimation? = null
    private var blurAnimator: ValueAnimator? = null
    private var heroArtSpin: ObjectAnimator? = null
    private var heroArtKenBurns: ObjectAnimator? = null
    private var heroArtKenBurnsY: ObjectAnimator? = null
    private var chipShimmerAnimator: ValueAnimator? = null
    private val chipActiveFlags = BooleanArray(6)
    private var islandArtView: ImageView? = null
    private var islandKenBurns: AnimatorSet? = null

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isShowing) return
            updateHeroProgress()
            mainHandler.postDelayed(this, 250L)
        }
    }

    private data class MicroChipRefs(
        val tv: TextView,
        val bg: GradientDrawable
    )

    fun show() {
        if (isShowing) return
        dismissed = false

        glassBlur.refreshCrossWindowBlurEnabled()
        val palette = Material3ThemeHelper.getPalette(context)
        val root = createRootOverlay()
        val island = createIslandPanel(palette)

        val statusBarH = resolveStatusBarHeightPx()
        val panelLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = statusBarH + dp(6)
            leftMargin = dp(12)
            rightMargin = dp(12)
        }
        root.addView(island, panelLp)

        rootContainer = root
        islandContainer = island

        // Morph out of the top bar center
        island.pivotY = 0f
        island.alpha = 0f
        island.scaleX = 0.80f
        island.scaleY = 0.56f
        island.translationY = -dp(18).toFloat()

        val lp = createWindowParams()
        isShowing = true
        LiveActivityManager.isExpandedCardOpen = true
        try {
            windowManager.addView(root, lp)
        } catch (t: Throwable) {
            Log.e(ModuleMain.TAG, "Failed to show CommandCenterOverlay: ${t.message}", t)
            isShowing = false
            LiveActivityManager.isExpandedCardOpen = false
            rootContainer = null
            islandContainer = null
            onDismissed()
            return
        }

        registerBackInvokedCallback(root)
        island.doOnAttach {
            val baseColor = computeGlassOverlayColor(palette, currentDominant)
            glassBlur.setup(island, settings.glassBlurRadiusPx.coerceAtLeast(60), baseColor, dpF(30f))
            island.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                glassBlur.syncDrawableBounds(island.width, island.height)
            }
            animateBlurIn(palette)
        }

        TopBarTelemetryMonitor.acquire(context, this)
        LiveActivityManager.addListener(this, notifyImmediately = true)
        PillPreferences.addListener(this, notifyImmediately = true)
        LyricsRepository.addListener(this, notifyImmediately = true)
        mainHandler.post(progressTicker)
        AnimationPolicy.register(islandAnimationPolicyListener)
        syncIslandAnimations()

        island.animate().alpha(1f).setDuration(170L).start()
        activeScaleX = springTo(island, DynamicAnimation.SCALE_X, 1f, 400f, 0.70f)
        activeScaleY = springTo(island, DynamicAnimation.SCALE_Y, 1f, 360f, 0.68f)
        activeTransY = springTo(island, DynamicAnimation.TRANSLATION_Y, 0f, 380f, 0.74f)
    }

    fun dismiss(fromAutoDismiss: Boolean = false) {
        if (!isShowing || dismissed) return
        dismissed = true
        if (!fromAutoDismiss) {
            pager?.currentPage?.let { selectActivityForPage(it) }
        }
        mainHandler.removeCallbacks(progressTicker)
        heroArtSpin?.cancel()
        heroArtSpin = null
        stopHeroArtKenBurns()
        stopChipShimmer()
        stopIslandKenBurns()
        blurAnimator?.cancel()
        activeScaleX?.cancel()
        activeScaleY?.cancel()
        activeTransY?.cancel()

        val island = islandContainer
        if (island == null || rootContainer == null) {
            finishDismiss()
            return
        }
        island.animate()
            .alpha(0f)
            .scaleX(0.84f)
            .scaleY(0.62f)
            .translationY(-dp(18).toFloat())
            .setDuration(165L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { finishDismiss() }
            .start()
    }

    fun dismissImmediate() {
        if (!isShowing && rootContainer == null) return
        dismissed = true
        mainHandler.removeCallbacks(progressTicker)
        heroArtSpin?.cancel()
        stopHeroArtKenBurns()
        stopChipShimmer()
        stopIslandKenBurns()
        blurAnimator?.cancel()
        finishDismiss()
    }

    private fun finishDismiss() {
        isShowing = false
        LiveActivityManager.isExpandedCardOpen = false
        TopBarTelemetryMonitor.release(this)
        LiveActivityManager.removeListener(this)
        PillPreferences.removeListener(this)
        LyricsRepository.removeListener(this)
        glassBlur.clear()
        AnimationPolicy.unregister(islandAnimationPolicyListener)
        val root = rootContainer
        rootContainer = null
        islandContainer = null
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
        val island = islandContainer ?: return
        blurAnimator?.cancel()
        blurAnimator = ValueAnimator.ofInt(0, target).apply {
            duration = 230L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val r = anim.animatedValue as Int
                glassBlur.update(island, r, computeGlassOverlayColor(palette, currentDominant))
            }
            start()
        }
    }

    private fun computeGlassOverlayColor(
        palette: Material3ThemeHelper.Material3Palette,
        dominant: Int
    ): Int {
        val tinted = if (settings.dynamicColors) dominant else palette.neutral1_900
        val alpha = when {
            // Solid-dark backdrop reads as a heavier frost so the style is visibly distinct.
            settings.cardBackdropStyle == PillPreferences.BACKDROP_SOLID_DARK -> 0xD8
            glassBlur.isBlurActive(settings.glassBlurRadiusPx) -> 0x9C
            else -> 0xEC
        }
        return ColorExtractor.withAlpha(
            ColorExtractor.blendOverDark(tinted, 0.28f, 0xFF0B0D14.toInt()),
            alpha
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
            setBackgroundColor(0x28000000)
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE || event.actionMasked == MotionEvent.ACTION_DOWN) {
                    val island = islandContainer
                    if (island != null) {
                        val loc = IntArray(2)
                        island.getLocationOnScreen(loc)
                        val inside = event.rawX >= loc[0] &&
                            event.rawX <= loc[0] + island.width &&
                            event.rawY >= loc[1] &&
                            event.rawY <= loc[1] + island.height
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

    private fun createIslandPanel(palette: Material3ThemeHelper.Material3Palette): FrameLayout {
        val cornerPx = dpF(30f)
        val island = object : FrameLayout(context) {
            /**
             * The ambient glow and specular rim are MATCH_PARENT decorative
             * overlays. A plain View measured under an AT_MOST spec reports the
             * full spec size (View.getDefaultSize), so the default FrameLayout
             * measurement inflates this WRAP_CONTENT island to the entire
             * screen. Size the island from its content children only, then
             * re-measure the overlays to the island's final bounds so they
             * still fill it exactly.
             */
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                var contentW = 0
                var contentH = 0
                val overlays = mutableListOf<View>()
                for (i in 0 until childCount) {
                    val child = getChildAt(i) ?: continue
                    if (child.isGone) continue
                    val lp = child.layoutParams as FrameLayout.LayoutParams
                    measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0)
                    if (lp.height == ViewGroup.LayoutParams.MATCH_PARENT) {
                        overlays.add(child)
                    } else {
                        contentW = maxOf(contentW, child.measuredWidth + lp.leftMargin + lp.rightMargin)
                        contentH = maxOf(contentH, child.measuredHeight + lp.topMargin + lp.bottomMargin)
                    }
                }
                val w = resolveSize(contentW, widthMeasureSpec)
                val h = resolveSize(contentH, heightMeasureSpec)
                setMeasuredDimension(w, h)
                for (child in overlays) {
                    val lp = child.layoutParams as FrameLayout.LayoutParams
                    val cw = if (lp.width == ViewGroup.LayoutParams.MATCH_PARENT) {
                        maxOf(0, w - lp.leftMargin - lp.rightMargin)
                    } else {
                        child.measuredWidth
                    }
                    val ch = if (lp.height == ViewGroup.LayoutParams.MATCH_PARENT) {
                        maxOf(0, h - lp.topMargin - lp.bottomMargin)
                    } else {
                        child.measuredHeight
                    }
                    child.measure(
                        View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(ch, View.MeasureSpec.EXACTLY)
                    )
                }
            }
        }.apply {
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

        // Shared album-art backdrop intentionally persists across ALL island panels
        // (Media + Timer / Live Activities) for visual continuity.
        val islandArt = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = SHARED_ART_BACKDROP_ALPHA
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRenderEffect(
                    RenderEffect.createBlurEffect(45f, 45f, Shader.TileMode.CLAMP)
                )
            }
            visibility = if (settings.cardBackdropStyle == PillPreferences.BACKDROP_SOLID_DARK) {
                View.GONE
            } else {
                View.VISIBLE
            }
        }
        islandArtView = islandArt
        island.addView(
            islandArt,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val glow = AmbientGlowView(context).apply {
            mode = islandGlowMode(settings.cardBackdropStyle)
            dominantColor = currentDominant
            accentColor = currentAccent
            isPlaying = true
        }
        ambientGlowView = glow
        island.addView(glow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val borderOverlay = View(context).apply {
            background = Material3ThemeHelper.SpecularGlassBorderDrawable(cornerPx, dpF(1.1f), palette.accent1_100)
        }
        island.addView(borderOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }

        // 1. Slim interactive status micro-chip ribbon (NOT a QS grid)
        val ribbon = buildMicroChipRibbon()
        contentCol.addView(ribbon, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(26)))

        // 2. Compact horizontal swipeable stage (~144dp)
        val stagePager = SnapCardPager(context, fixedHeightPx = dp(STAGE_HEIGHT_DP)).apply {
            onPageSelectedListener = { idx ->
                pageIndicator?.currentPage = idx
                selectActivityForPage(idx)
                onUserInteraction?.invoke()
            }
            onScrollFractionListener = { offset ->
                // Subtle parallax fade across active stage transitions
                val frac = abs(offset - offset.roundToInt())
                alpha = 1f - (frac * 0.22f)
            }
        }
        val mPage = buildMediaStagePage(palette)
        mediaPage = mPage
        stagePager.addView(mPage)
        pager = stagePager
        contentCol.addView(stagePager, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(STAGE_HEIGHT_DP)).apply {
            topMargin = dp(8)
        })

        // 3. Bottom indicator dots + swipe-up handle
        val footer = buildFooterRow(island)
        contentCol.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18)).apply {
            topMargin = dp(2)
        })

        // Subtle entrance slide for ribbon, stage and footer
        listOf(ribbon, stagePager, footer).forEachIndexed { idx, v ->
            v.alpha = 0f
            v.translationY = -dp(8).toFloat()
            v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(idx * 45L)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator(1.5f))
                .start()
        }

        island.addView(contentCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return island
    }

    private fun buildMicroChipRibbon(): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val wifi = createMicroChip("Wi-Fi") { toggleWifi() }.also {
            it.tv.setOnLongClickListener { openSettingsIntent(Intent(Settings.ACTION_WIFI_SETTINGS)); true }
        }
        val cell = createMicroChip("Cell") { openInternetPanel() }
        val vpn = createMicroChip("VPN") { openSettingsIntent(Intent(Settings.ACTION_VPN_SETTINGS)) }
        val bt = createMicroChip("BT") {
            if (telemetry.bluetoothConnected) {
                HardwareActivityController.openMediaOutputDialog(context)
                dismiss()
            } else {
                toggleBluetooth()
            }
        }.also {
            it.tv.setOnLongClickListener { openSettingsIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); true }
        }
        val torch = createMicroChip("✦") {
            HardwareActivityController.toggleTorch()
            mainHandler.postDelayed({ syncRibbonStatus() }, 120L)
        }
        val ringer = createMicroChip("♫") { cycleRingerMode() }.also {
            it.tv.setOnLongClickListener { toggleDnd(); true }
        }

        val chips = listOf(wifi, cell, vpn, bt, torch, ringer)
        chips.forEachIndexed { idx, c ->
            row.addView(c.tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply {
                if (idx > 0) marginStart = dp(4.5f.roundToInt())
            })
        }

        val spacer = View(context)
        row.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        val batt = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(0x22FFFFFF)
                setStroke(dp(1), 0x26FFFFFF)
            }
        }
        attachSpringPress(batt) { openSettingsIntent(Intent(Intent.ACTION_POWER_USAGE_SUMMARY)) }
        row.addView(batt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)))

        chipWifi = wifi
        chipCell = cell
        chipVpn = vpn
        chipBt = bt
        chipTorch = torch
        chipRinger = ringer
        chipBatteryTv = batt
        return row
    }

    private fun createMicroChip(label: String, onClick: () -> Unit): MicroChipRefs {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(12f)
            setColor(0x1EFFFFFF)
            setStroke(dp(1), 0x22FFFFFF)
        }
        val tv = TextView(context).apply {
            text = label
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(7), 0, dp(7), 0)
            background = bg
        }
        attachSpringPress(tv, onClick)
        return MicroChipRefs(tv, bg)
    }

    private fun buildMediaStagePage(palette: Material3ThemeHelper.Material3Palette): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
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
                    outline.setRoundRect(0, 0, view.width, view.height, dpF(16f))
                }
            }
        }
        topRow.addView(art, LinearLayout.LayoutParams(dp(64), dp(64)))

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
            setTextColor(0xB8FFFFFF.toInt())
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

        // Compact audio route button on the right
        val routeChip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(0x26FFFFFF)
            }
        }
        val outIcon = OutputRouteIconDrawable(OutputRouteIconDrawable.RouteKind.PHONE, Color.WHITE)
        val outIv = ImageView(context).apply { setImageDrawable(outIcon) }
        val outTv = TextView(context).apply {
            text = "Phone"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            maxWidth = dp(60)
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(dp(4), 0, 0, 0)
        }
        routeChip.addView(outIv, LinearLayout.LayoutParams(dp(12), dp(12)))
        routeChip.addView(outTv)
        attachSpringPress(routeChip) {
            HardwareActivityController.openMediaOutputDialog(context)
            dismiss()
        }
        topRow.addView(routeChip)
        topRow.setOnClickListener {
            try {
                selectedMedia?.contentIntent?.send()
                dismiss()
            } catch (_: Throwable) {
            }
        }
        root.addView(topRow)

        // Combined seek + compact transport row
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val seekCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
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
                    if (fromUser) heroElapsedTv?.text = formatTime(positionMs)
                }

                override fun onStopTrackingTouch(positionMs: Long) {
                    isUserScrubbingSeek = false
                    MediaSessionStateHolder.activeController?.transportControls?.seekTo(positionMs)
                    onUserInteraction?.invoke()
                }
            }
        }
        val timesRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val elapsed = TextView(context).apply {
            text = "0:00"
            setTextColor(0xA6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            fontFeatureSettings = "tnum"
        }
        val dur = TextView(context).apply {
            text = "--:--"
            setTextColor(0xA6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            fontFeatureSettings = "tnum"
            gravity = Gravity.END
        }
        timesRow.addView(elapsed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timesRow.addView(dur, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        seekCol.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)))
        seekCol.addView(timesRow)
        bottomRow.addView(seekCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(10), 0, 0, 0)
        }
        val prevBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setImageDrawable(TransportIconDrawable(TransportIconDrawable.Kind.PREV, Color.WHITE))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x22FFFFFF) }
        }
        attachSpringPress(prevBtn) {
            MediaSessionStateHolder.activeController?.transportControls?.skipToPrevious()
        }
        val playBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(16f)
            setColor(currentAccent)
        }
        val playIcon = TransportIconDrawable(TransportIconDrawable.Kind.PLAY, palette.neutral1_900)
        val playBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = playBg
            setImageDrawable(playIcon)
        }
        attachSpringPress(playBtn) {
            val ctrl = MediaSessionStateHolder.activeController ?: return@attachSpringPress
            val playing = ctrl.playbackState?.state == PlaybackState.STATE_PLAYING
            HapticHelper.toggle(playBtn, !playing)
            if (playing) ctrl.transportControls.pause() else ctrl.transportControls.play()
        }
        val nextBtn = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setImageDrawable(TransportIconDrawable(TransportIconDrawable.Kind.NEXT, Color.WHITE))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x22FFFFFF) }
        }
        attachSpringPress(nextBtn) {
            MediaSessionStateHolder.activeController?.transportControls?.skipToNext()
        }
        controls.addView(prevBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        controls.addView(playBtn, LinearLayout.LayoutParams(dp(44), dp(36)).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        })
        controls.addView(nextBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        bottomRow.addView(controls)

        root.addView(bottomRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        heroArtView = art
        heroTitleTv = title
        heroSubTv = sub
        heroLyricTv = lyric
        heroSeekView = seek
        heroElapsedTv = elapsed
        heroDurationTv = dur
        heroPlayBtn = playBtn
        heroPlayBg = playBg
        heroPlayIcon = playIcon
        heroOutputTv = outTv
        heroOutputIcon = outIcon
        heroControlsRow = controls
        return root
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFooterRow(island: View): View {
        val row = FrameLayout(context)
        val dots = PageIndicatorView(context).apply {
            pageCount = 1
            currentPage = 0
            activeColor = currentAccent
            setOnClickListener {
                val p = pager ?: return@setOnClickListener
                if (p.childCount > 1) {
                    val next = (p.currentPage + 1) % p.childCount
                    p.setCurrentPage(next, smooth = true)
                    currentPage = next
                    selectActivityForPage(next)
                    onUserInteraction?.invoke()
                    HapticHelper.clockTick(this)
                }
            }
        }
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(2.5f)
                setColor(0x55FFFFFF)
            }
        }
        row.addView(dots, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(8), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(8)
        })
        row.addView(handle, FrameLayout.LayoutParams(dp(42), dpF(4f).roundToInt(), Gravity.CENTER))
        pageIndicator = dots

        var downY = 0f
        var tracker: VelocityTracker? = null
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        row.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = ev.rawY
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(ev)
                    val dy = (ev.rawY - downY).coerceAtMost(dp(12).toFloat())
                    island.translationY = dy
                    island.alpha = (1f - (-dy / dp(110).toFloat()).coerceIn(0f, 0.7f))
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(ev)
                    tracker?.computeCurrentVelocity(1000)
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null
                    val dy = ev.rawY - downY
                    if (dy < -dp(30) || vy < -450f || abs(dy) <= slop) {
                        dismiss()
                    } else {
                        springTo(island, DynamicAnimation.TRANSLATION_Y, 0f, 400f, 0.72f)
                        island.animate().alpha(1f).setDuration(140L).start()
                    }
                    true
                }
                else -> false
            }
        }
        return row
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachSpringPress(view: View, onClick: () -> Unit) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    SpringAnimation(v, DynamicAnimation.SCALE_X, 1f).apply {
                        spring.stiffness = 480f
                        spring.dampingRatio = 0.56f
                    }.start()
                    SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f).apply {
                        spring.stiffness = 480f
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
        syncRibbonStatus()
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        settings = snapshot
        heroSeekView?.progressStyle = snapshot.progressBarStyle
        heroSeekView?.waveSpeed = snapshot.waveSpeed
        ambientGlowView?.mode = islandGlowMode(snapshot.cardBackdropStyle)
        applyIslandBackdropStyle()
        refreshIslandGlassColor()
        updateHeroSection()
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        this.activities = activities
        selectedMedia = activities.firstOrNull { it.type == LiveActivityManager.ActivityType.MEDIA }
        updateHeroSection()
        syncExtraActivityPages(selectedActivity)
        syncRibbonStatus()
    }

    override fun onLyricsUpdated(
        trackKey: String?,
        lines: List<LyricsRepository.LyricLine>,
        activeLine: String?
    ) {
        updateHeroLyric()
    }

    private fun syncRibbonStatus() {
        val snap = telemetry
        chipWifi?.let {
            val active = snap.wifiConnected
            applyMicroChip(it, active = active, accent = 0xFF38BDF8.toInt(), label = if (active) "Wi-Fi" else if (snap.wifiEnabled) "Wi-Fi" else "Off")
        }
        chipCell?.let {
            val label = when {
                snap.airplaneMode -> "✈"
                snap.cellTypeLabel.isNotEmpty() -> snap.cellTypeLabel
                snap.cellConnected -> "Data"
                else -> "No SIM"
            }
            applyMicroChip(
                it,
                active = snap.cellConnected && !snap.airplaneMode,
                accent = if (snap.airplaneMode) 0xFFFBBF24.toInt() else 0xFF34D399.toInt(),
                label = label
            )
        }
        chipVpn?.let {
            it.tv.visibility = if (snap.vpnActive) View.VISIBLE else View.GONE
            applyMicroChip(it, active = snap.vpnActive, accent = 0xFF22D3EE.toInt(), label = "VPN")
        }
        chipBt?.let {
            val label = if (snap.bluetoothConnected && snap.bluetoothBatteryPct in 0..100) {
                "BT ${snap.bluetoothBatteryPct}%"
            } else {
                "BT"
            }
            applyMicroChip(it, active = snap.bluetoothConnected, accent = 0xFF60A5FA.toInt(), label = label)
        }
        val torchOn = HardwareActivityController.isTorchOn()
        chipTorch?.let { applyMicroChip(it, active = torchOn, accent = 0xFFFBBF24.toInt(), label = "✦") }
        chipRinger?.let {
            val (label, active, col) = when {
                snap.dndActive -> Triple("☾", true, 0xFFC4B5FD.toInt())
                snap.ringerState == TopBarTelemetryMonitor.RingerState.SILENT -> Triple("⊘", true, 0xFFF87171.toInt())
                snap.ringerState == TopBarTelemetryMonitor.RingerState.VIBRATE -> Triple("〰", true, 0xFF60A5FA.toInt())
                else -> Triple("♫", false, Color.WHITE)
            }
            applyMicroChip(it, active = active, accent = col, label = label)
        }

        chipBatteryTv?.let { tv ->
            val battText = buildString {
                if (snap.isCharging) append("⚡")
                if (snap.batteryPercent >= 0) append("${snap.batteryPercent}%") else append("--%")
                if (snap.isCharging && snap.chargingWatts >= 1f) {
                    append(String.format(Locale.US, " %.0fW", snap.chargingWatts))
                }
            }
            tv.text = battText
            tv.setTextColor(
                when {
                    snap.isCharging -> 0xFF34D399.toInt()
                    snap.batteryPercent in 0..20 -> 0xFFFBBF24.toInt()
                    else -> Color.WHITE
                }
            )
        }
    }

    private fun applyMicroChip(refs: MicroChipRefs, active: Boolean, accent: Int, label: String) {
        refs.tv.text = label
        refs.tv.setTextColor(if (active) accent else 0xB8FFFFFF.toInt())
        refs.bg.setColor(if (active) ColorExtractor.withAlpha(accent, 48) else 0x1AFFFFFF)
        refs.bg.setStroke(dp(1), if (active) ColorExtractor.withAlpha(accent, 145) else 0x20FFFFFF)
        val idx = chipIndex(refs)
        if (idx >= 0) chipActiveFlags[idx] = active
    }

    private fun chipIndex(refs: MicroChipRefs): Int = when (refs) {
        chipWifi -> 0
        chipCell -> 1
        chipVpn -> 2
        chipBt -> 3
        chipTorch -> 4
        chipRinger -> 5
        else -> -1
    }

    /** Maps the user's backdrop style to the island's ambient-glow mode. */
    private fun islandGlowMode(style: String): AmbientGlowView.Mode = when (style) {
        PillPreferences.BACKDROP_AURORA_DRIFT -> AmbientGlowView.Mode.AURORA_DRIFT
        PillPreferences.BACKDROP_SOLID_DARK -> AmbientGlowView.Mode.SOLID_DARK_TOP_EDGE
        else -> AmbientGlowView.Mode.AMBIENT_PULSE
    }

    /** Re-tints the island glass so dynamic colors and the backdrop style stay in sync. */
    private fun refreshIslandGlassColor() {
        val island = islandContainer ?: return
        glassBlur.update(
            island,
            settings.glassBlurRadiusPx.coerceAtLeast(60),
            computeGlassOverlayColor(Material3ThemeHelper.getPalette(context), currentDominant)
        )
    }

    /** Keeps the chip shimmer + backdrop motion aligned with the power policy. */
    private fun syncIslandAnimations() {
        if (AnimationPolicy.animationsEnabled) {
            startChipShimmer()
            applyIslandBackdropStyle()
        } else {
            stopChipShimmer()
            stopIslandKenBurns()
        }
    }

    private fun stopPowerSensitiveAnimations() {
        stopChipShimmer()
        heroArtSpin?.pause()
        stopHeroArtKenBurns()
        stopIslandKenBurns()
    }

    /**
     * Gentle staggered alpha shimmer across the micro-chip ribbon so the island
     * reads as "live" while on screen. Active chips shimmer a little deeper.
     */
    private fun startChipShimmer() {
        if (chipShimmerAnimator != null) return
        chipShimmerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val phase = (anim.animatedValue as Float) * 2f * PI.toFloat()
                shimmerChip(chipWifi, 0, phase)
                shimmerChip(chipCell, 1, phase)
                shimmerChip(chipVpn, 2, phase)
                shimmerChip(chipBt, 3, phase)
                shimmerChip(chipTorch, 4, phase)
                shimmerChip(chipRinger, 5, phase)
            }
            start()
        }
    }

    private fun shimmerChip(refs: MicroChipRefs?, index: Int, phase: Float) {
        val tv = refs?.tv ?: return
        val wave = sin(phase + index * 0.85f)
        tv.alpha = if (chipActiveFlags[index]) 0.88f + 0.12f * wave else 0.95f + 0.05f * wave
    }

    private fun stopChipShimmer() {
        chipShimmerAnimator?.cancel()
        chipShimmerAnimator = null
        chipWifi?.tv?.alpha = 1f
        chipCell?.tv?.alpha = 1f
        chipVpn?.tv?.alpha = 1f
        chipBt?.tv?.alpha = 1f
        chipTorch?.tv?.alpha = 1f
        chipRinger?.tv?.alpha = 1f
    }

    /**
     * Drives the backdrop-style hero-art animation: vinyl spin for the vinyl-art
     * style, a slow Ken-Burns breathing zoom for ken_burns while playing. Other
     * styles leave the art static.
     */
    private fun applyHeroArtAnimation(media: LiveActivityManager.LiveActivity) {
        val art = heroArtView ?: return
        val style = settings.cardBackdropStyle
        when {
            style == PillPreferences.BACKDROP_VINYL_ART && media.isPlaying && AnimationPolicy.animationsEnabled -> {
                stopHeroArtKenBurns()
                val spin = heroArtSpin ?: ObjectAnimator.ofFloat(art, View.ROTATION, 0f, 360f).apply {
                    duration = 28_000L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    heroArtSpin = this
                }
                if (!spin.isStarted) spin.start()
                else if (spin.isPaused) spin.resume()
            }
            style == PillPreferences.BACKDROP_KEN_BURNS && media.isPlaying && AnimationPolicy.animationsEnabled -> {
                heroArtSpin?.pause()
                art.rotation = 0f
                val bx = heroArtKenBurns ?: ObjectAnimator.ofFloat(art, View.SCALE_X, 1f, 1.085f).apply {
                    duration = 4200L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    heroArtKenBurns = this
                }
                val by = heroArtKenBurnsY ?: ObjectAnimator.ofFloat(art, View.SCALE_Y, 1f, 1.085f).apply {
                    duration = 4200L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    heroArtKenBurnsY = this
                }
                if (!bx.isStarted) bx.start()
                if (!by.isStarted) by.start()
            }
            else -> {
                heroArtSpin?.pause()
                stopHeroArtKenBurns()
                if (style != PillPreferences.BACKDROP_VINYL_ART) {
                    art.rotation = 0f
                }
            }
        }
    }

    private fun stopHeroArtKenBurns() {
        heroArtKenBurns?.cancel()
        heroArtKenBurns = null
        heroArtKenBurnsY?.cancel()
        heroArtKenBurnsY = null
        heroArtView?.setScaleX(1f)
        heroArtView?.setScaleY(1f)
    }

    /** Feeds the shared island art backdrop shown across Media and all Live Activity panels. */
    private fun updateIslandBackdropArt(rawArt: Bitmap?) {
        val view = islandArtView ?: return
        if (rawArt == null || rawArt.isRecycled) {
            view.setImageDrawable(null)
            return
        }
        view.alpha = SHARED_ART_BACKDROP_ALPHA
        view.setImageBitmap(prepareIslandBackdropBitmap(rawArt))
    }

    /** Downscaled backdrop copy; the heavy blur is a RenderEffect on Android 12+. */
    private fun prepareIslandBackdropBitmap(raw: Bitmap): Bitmap {
        val targetMax = 200
        val w = raw.width
        val h = raw.height
        val scaled = if (w > targetMax || h > targetMax) {
            val factor = targetMax.toFloat() / max(w, h).toFloat()
            raw.scale(
                (w * factor).toInt().coerceAtLeast(1),
                (h * factor).toInt().coerceAtLeast(1)
            )
        } else {
            raw
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return scaled
        // Pre-12: no RenderEffect — emulate blur with an extreme down/up-scale.
        val tiny = scaled.scale(24, 24)
        val blurred = tiny.scale(180, 180)
        tiny.recycle()
        if (scaled !== raw) scaled.recycle()
        return blurred
    }

    /** Applies backdrop-style visibility + motion to the island art backdrop. */
    private fun applyIslandBackdropStyle() {
        val view = islandArtView ?: return
        val style = settings.cardBackdropStyle
        if (style == PillPreferences.BACKDROP_SOLID_DARK) {
            view.visibility = View.GONE
            stopIslandKenBurns()
            return
        }
        view.visibility = View.VISIBLE
        view.alpha = SHARED_ART_BACKDROP_ALPHA
        if (style == PillPreferences.BACKDROP_KEN_BURNS) {
            startIslandKenBurns()
        } else {
            stopIslandKenBurns()
            view.scaleX = 1.06f
            view.scaleY = 1.06f
            view.translationX = 0f
            view.translationY = 0f
        }
    }

    /** Slow zoom + pan on the island backdrop art (ken_burns style), card parity. */
    private fun startIslandKenBurns() {
        val view = islandArtView ?: return
        if (settings.cardBackdropStyle != PillPreferences.BACKDROP_KEN_BURNS) return
        val anim = islandKenBurns ?: run {
            view.scaleX = 1.08f
            view.scaleY = 1.08f
            val sx = ObjectAnimator.ofFloat(view, View.SCALE_X, 1.08f, 1.22f).apply {
                duration = 10000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val sy = ObjectAnimator.ofFloat(view, View.SCALE_Y, 1.08f, 1.22f).apply {
                duration = 10000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val tx = ObjectAnimator.ofFloat(view, View.TRANSLATION_X, -dp(8).toFloat(), dp(8).toFloat()).apply {
                duration = 12500L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val ty = ObjectAnimator.ofFloat(view, View.TRANSLATION_Y, -dp(4).toFloat(), dp(4).toFloat()).apply {
                duration = 9000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            AnimatorSet().apply {
                playTogether(sx, sy, tx, ty)
                islandKenBurns = this
            }
        }
        // Decorative: keep breathing while the island is on screen, even paused
        // (consistent with the island glow policy).
        if (!anim.isStarted) anim.start() else if (anim.isPaused) anim.resume()
    }

    private fun stopIslandKenBurns() {
        islandKenBurns?.cancel()
        islandKenBurns = null
        islandArtView?.let {
            it.scaleX = 1f
            it.scaleY = 1f
            it.translationX = 0f
            it.translationY = 0f
        }
    }

    private fun activityForPage(pageIndex: Int): LiveActivityManager.LiveActivity? {
        return if (pageIndex == 0) {
            selectedMedia
        } else {
            lastPagerExtras.getOrNull(pageIndex - 1)
        }
    }

    private fun pageIndexForActivity(selected: LiveActivityManager.LiveActivity?): Int {
        if (selected == null || selected.type == LiveActivityManager.ActivityType.MEDIA) {
            return 0
        }
        val extraIdx = lastPagerExtras.indexOfFirst { it.id == selected.id }
        return if (extraIdx >= 0) extraIdx + 1 else 0
    }

    private fun selectActivityForPage(pageIndex: Int) {
        val act = activityForPage(pageIndex) ?: return
        lastSyncedSelectedId = act.id
        LiveActivityManager.setSelectedActivityId(act.id)
    }

    private fun syncExtraActivityPages(selectedActivity: LiveActivityManager.LiveActivity?) {
        val stagePager = pager ?: return
        val mPage = mediaPage ?: return
        val palette = Material3ThemeHelper.getPalette(context)
        val extras = activities.filter { it.type != LiveActivityManager.ActivityType.MEDIA }
        val ids = extras.map { it.id }

        val selectionChanged = selectedActivity?.id != lastSyncedSelectedId
        lastPagerExtras = extras

        if (ids == lastPagerActivityIds) {
            for (act in extras) {
                activityPageHolders[act.id]?.let { holder ->
                    ActivityPageBinder.bind(
                        context = context,
                        holder = holder,
                        activity = act,
                        palette = palette,
                        dynamicColors = settings.dynamicColors,
                        fallbackArtProvider = ::createFallbackArtBitmap,
                        onDismiss = ::dismiss
                    )
                }
            }
            if (selectionChanged && !stagePager.isDragging) {
                val target = pageIndexForActivity(selectedActivity).coerceIn(0, stagePager.childCount - 1)
                if (stagePager.currentPage != target) {
                    stagePager.setCurrentPage(target, smooth = false)
                }
                pageIndicator?.currentPage = target
                lastSyncedSelectedId = selectedActivity?.id
            }
            return
        }
        lastPagerActivityIds = ids

        val valid = ids.toSet()
        activityPageHolders.keys.filter { it !in valid }.forEach { activityPageHolders.remove(it) }

        val prevPage = stagePager.currentPage
        stagePager.removeAllViews()
        stagePager.addView(mPage)
        for (act in extras) {
            val holder = activityPageHolders[act.id] ?: ActivityPageBinder.createPage(
                context = context,
                activity = act,
                palette = palette,
                dynamicColors = settings.dynamicColors,
                fallbackArtProvider = ::createFallbackArtBitmap,
                onDismiss = ::dismiss
            ).also { activityPageHolders[act.id] = it }
            ActivityPageBinder.bind(
                context = context,
                holder = holder,
                activity = act,
                palette = palette,
                dynamicColors = settings.dynamicColors,
                fallbackArtProvider = ::createFallbackArtBitmap,
                onDismiss = ::dismiss
            )
            stagePager.addView(holder.root)
        }
        val target = if (selectedActivity != null) {
            pageIndexForActivity(selectedActivity)
        } else {
            prevPage
        }.coerceIn(0, stagePager.childCount - 1)
        stagePager.setCurrentPage(target, smooth = false)
        pageIndicator?.pageCount = stagePager.childCount
        pageIndicator?.currentPage = target
        lastSyncedSelectedId = selectedActivity?.id
    }

    private fun updateHeroSection() {
        val media = selectedMedia
        val palette = Material3ThemeHelper.getPalette(context)
        val (routeKind, routeLabel) = AudioRouteResolver.resolve(context, audioManager)
        heroOutputIcon?.kind = routeKind
        heroOutputTv?.text = routeLabel

        if (media == null) {
            heroTitleTv?.text = "Nothing Playing"
            val hasLiveExtras = activities.any { it.type != LiveActivityManager.ActivityType.MEDIA }
            heroSubTv?.text = if (hasLiveExtras) "Swipe → for live activities" else ""
            heroSubTv?.visibility = if (hasLiveExtras) View.VISIBLE else View.GONE
            heroLyricTv?.visibility = View.GONE
            heroSeekView?.maxDurationMs = 0L
            heroElapsedTv?.text = "0:00"
            heroDurationTv?.text = "--:--"
            heroPlayIcon?.kind = TransportIconDrawable.Kind.PLAY
            heroPlayBtn?.invalidate()
            heroControlsRow?.alpha = 0.50f
            currentAccent = palette.accent1_200
            currentDominant = palette.neutral1_900
            // Keep the island glow breathing while idle: a frozen pulse reads as
            // a "dimmer" island when the user is just looking at it.
            ambientGlowView?.isPlaying = true
            heroArtSpin?.pause()
            stopHeroArtKenBurns()
            lastArtKey = null
            islandArtView?.setImageDrawable(null)
            refreshIslandGlassColor()
            pageIndicator?.activeColor = currentAccent
            return
        }

        heroControlsRow?.alpha = 1f
        val accent = if (settings.dynamicColors) media.vibrantAccent else palette.accent1_200
        val dominant = if (settings.dynamicColors) media.dominantColor else palette.neutral1_900
        currentAccent = accent
        currentDominant = dominant

        ambientGlowView?.dominantColor = dominant
        ambientGlowView?.accentColor = accent
        // Decorative glow: keep breathing even when paused so the island never
        // looks frozen/dim while idle.
        ambientGlowView?.isPlaying = true
        heroSeekView?.accentColor = accent
        pageIndicator?.activeColor = accent
        heroPlayBg?.setColor(accent)
        refreshIslandGlassColor()
        heroPlayIcon?.tintColor = if (settings.dynamicColors) media.onAccentColor else palette.neutral1_900
        heroPlayIcon?.kind = if (media.isPlaying) TransportIconDrawable.Kind.PAUSE else TransportIconDrawable.Kind.PLAY
        heroPlayBtn?.invalidate()

        heroTitleTv?.text = media.title
        heroSubTv?.text = media.subtitle
        heroSubTv?.visibility = if (media.subtitle.isBlank()) View.GONE else View.VISIBLE

        val mediaArt = media.mediaArt?.takeUnless { it.isRecycled }
        val artKey = if (mediaArt != null) {
            "${System.identityHashCode(mediaArt)}:${mediaArt.generationId}"
        } else {
            "none"
        }
        if (artKey != lastArtKey) {
            lastArtKey = artKey
            val bmp = if (mediaArt != null) {
                Bitmap.createScaledBitmap(mediaArt, dp(128), dp(128), true)
            } else {
                createFallbackArtBitmap(dp(128))
            }
            heroArtView?.setImageBitmap(bmp)
            updateIslandBackdropArt(mediaArt)
        }

        applyHeroArtAnimation(media)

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
                tv.setShadowLayer(8f, 0f, 0f, ColorExtractor.withAlpha(currentAccent, 110))
                tv.animate().alpha(1f).translationY(0f).setDuration(190L).start()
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
            Log.w(ModuleMain.TAG, "Island dock intent failed (${intent.action}): ${t.message}")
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

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    private companion object {
        const val STAGE_HEIGHT_DP = 144
        const val SHARED_ART_BACKDROP_ALPHA = 0.45f
    }
}
