package com.sidemediapill

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Full Top-Bar Takeover mode for SideMediaPill.
 *
 * Replaces `PhoneStatusBarView`'s visible contents with a cutout-aware full-width capsule
 * featuring live system telemetry (Wi-Fi, cellular/5G/LTE, VPN, Bluetooth, DND/silent, alarm,
 * and battery capsule), animated border shimmer, opposite-wing synced lyrics, stack switcher
 * dots, a seamless bottom progress line, and taps that open [CommandCenterOverlay] (exclusive
 * to Full Top-Bar mode; Compact Side Pill continues using [ExpandedMediaCard]).
 */
class FullTopBarController private constructor(
    private val context: Context,
    private val statusBarView: ViewGroup,
    private val overlayRoot: FrameLayout,
    private val capsuleView: LinearLayout,
    private val capsuleDrawable: FullBarCapsuleDrawable,
    private val leftWing: LinearLayout,
    private val idleClockView: TextView,
    private val idleDateView: TextView,
    private val artView: ImageView,
    private val titleView: TextView,
    private val equalizerView: EqualizerBarView,
    private val cutoutSpacer: Space,
    private val rightWing: LinearLayout,
    private val rightContextView: TextView,
    private val stackDotsView: StackDotsView,
    private val systemInfoGroup: LinearLayout,
    private val activeClockView: TextView,
    private val statusIconsView: TopBarStatusIconsView
) : LiveActivityManager.Listener,
    TopBarTelemetryMonitor.Listener,
    PillPreferences.Listener,
    LyricsRepository.Listener,
    AutoExpandController.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private var commandCenter: CommandCenterOverlay? = null

    private var settings: PillPreferences.Snapshot = PillPreferences.current
    private var telemetry: TopBarTelemetryMonitor.Snapshot = TopBarTelemetryMonitor.current
    private var lastActivities: List<LiveActivityManager.LiveActivity> = emptyList()
    private var lastSelectedActivity: LiveActivityManager.LiveActivity? = null
    private var inlineExpansionState: AutoExpandController.InlineExpansionState =
        AutoExpandController.inlineState
    private var currentPillLyricLine: String? = LyricsRepository.currentActivePillLine

    private var lastActivityId: String? = null
    private var lastTrackIdentity: String? = null
    private var lastTitleKey: String? = null
    private var lastRightContextText: String? = null
    private var lastArtCacheKey: String? = null
    private var isBarVisible = false
    private var receiversRegistered = false

    private val savedStockChildState = WeakHashMap<View, Pair<Float, Int>>()
    private var stockHidden = false
    private var savedClipToPadding: Boolean? = null
    private var lastBarPadL = -1
    private var lastBarPadT = -1
    private var lastBarPadR = -1
    private var lastBarPadB = -1

    private var currentFillColor: Int = defaultIdleFillColor()
    private var currentBorderColor: Int = 0xFFFFFFFF.toInt()
    private var currentProgressColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var targetFillColor: Int = currentFillColor
    private var targetBorderColor: Int = currentBorderColor
    private var targetProgressColor: Int = currentProgressColor
    private var hasAppliedInitialColors = false

    private var fillAnimator: ValueAnimator? = null
    private var borderAnimator: ValueAnimator? = null
    private var progressColorAnimator: ValueAnimator? = null
    private var shimmerAnimator: ValueAnimator? = null

    private val animationPolicyListener = { enabled: Boolean ->
        if (enabled) syncShimmerState() else stopShimmer()
    }

    private val keyguardReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            renderState()
        }
    }

    private val barLayoutListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        val sizeChanged = r - l != or - ol || b - t != ob - ot
        val paddingChanged = statusBarView.paddingLeft != lastBarPadL ||
            statusBarView.paddingTop != lastBarPadT ||
            statusBarView.paddingRight != lastBarPadR ||
            statusBarView.paddingBottom != lastBarPadB
        if (sizeChanged || paddingChanged) {
            applyCutoutLayout()
        }
        if (stockHidden) {
            enforceStockChildrenHidden()
        }
    }

    private val overlayLayoutListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (l != ol || t != ot || r != or || b != ob) {
            applyCutoutLayout()
        }
    }

    private val timerTickRunnable = object : Runnable {
        override fun run() {
            val active = lastSelectedActivity ?: return
            if (!isBarVisible || active.type == LiveActivityManager.ActivityType.MEDIA || !active.hasLiveTimer()) {
                return
            }
            val readout = active.formatCompactReadout()
            if (readout.isNotEmpty() && rightContextView.text?.toString() != readout) {
                rightContextView.text = readout
            }
            updateProgressBar(active)
            if (overlayRoot.isAttachedToWindow) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val progressTickRunnable = object : Runnable {
        override fun run() {
            val active = lastSelectedActivity ?: return
            if (!isBarVisible ||
                !settings.fullBarShowProgress ||
                active.type != LiveActivityManager.ActivityType.MEDIA ||
                !active.isPlaying
            ) {
                return
            }
            updateProgressBar(active)
            if (overlayRoot.isAttachedToWindow) {
                mainHandler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    init {
        capsuleDrawable.setColors(currentFillColor, currentBorderColor, currentProgressColor, idle = true)
        equalizerView.accentColor = currentProgressColor
        stackDotsView.accentColor = currentProgressColor

        setupTouchInteractions()
        stackDotsView.setOnClickListener { cycleToNextActivity() }

        statusBarView.addOnLayoutChangeListener(barLayoutListener)
        overlayRoot.addOnLayoutChangeListener(overlayLayoutListener)
        overlayRoot.setOnApplyWindowInsetsListener { v, insets ->
            val res = v.onApplyWindowInsets(insets)
            applyCutoutLayout()
            res
        }

        overlayRoot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                registerReceivers()
                AnimationPolicy.register(animationPolicyListener)
                syncTelemetrySubscription()
                LiveActivityManager.addListener(this@FullTopBarController, notifyImmediately = true)
                PillPreferences.addListener(this@FullTopBarController, notifyImmediately = true)
                LyricsRepository.addListener(this@FullTopBarController, notifyImmediately = true)
                AutoExpandController.addListener(this@FullTopBarController, notifyImmediately = true)
                applyCutoutLayout()
                renderState()
            }

            override fun onViewDetachedFromWindow(v: View) {
                AnimationPolicy.unregister(animationPolicyListener)
                unregisterReceivers()
                TopBarTelemetryMonitor.release(this@FullTopBarController)
                stopTickers()
                stopShimmer()
                cancelColorAnimators()
                setStockChildrenHidden(false)
                LiveActivityManager.removeListener(this@FullTopBarController)
                PillPreferences.removeListener(this@FullTopBarController)
                LyricsRepository.removeListener(this@FullTopBarController)
                AutoExpandController.removeListener(this@FullTopBarController)
                commandCenter?.dismissImmediate()
                commandCenter = null
            }
        })

        registerReceivers()
        syncTelemetrySubscription()
        LiveActivityManager.init(context)
        LiveActivityManager.addListener(this, notifyImmediately = true)
        PillPreferences.addListener(this, notifyImmediately = true)
        LyricsRepository.addListener(this, notifyImmediately = true)
        AutoExpandController.addListener(this, notifyImmediately = true)
        overlayRoot.post { applyCutoutLayout() }
    }

    private fun syncTelemetrySubscription() {
        val wantTelemetry = settings.enabled &&
            settings.statusBarMode == PillPreferences.STATUS_BAR_MODE_FULL_BAR &&
            overlayRoot.isAttachedToWindow
        if (wantTelemetry) {
            TopBarTelemetryMonitor.acquire(context, this)
        } else {
            TopBarTelemetryMonitor.release(this)
        }
    }

    private fun registerReceivers() {
        if (receiversRegistered) return
        receiversRegistered = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(keyguardReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(keyguardReceiver, filter)
            }
        } catch (t: Throwable) {
            Reflect.warnOnce("fullTopBar.registerReceiver", "FullTopBar receiver registration failed: ${t.message}")
        }
    }

    private fun unregisterReceivers() {
        if (!receiversRegistered) return
        receiversRegistered = false
        try {
            context.unregisterReceiver(keyguardReceiver)
        } catch (_: Throwable) {
        }
    }

    override fun onTelemetryChanged(snapshot: TopBarTelemetryMonitor.Snapshot) {
        telemetry = snapshot
        applyTelemetryViews()
        syncShimmerState()
    }

    private fun applyTelemetryViews() {
        val snap = telemetry
        if (snap.timeText.isNotEmpty()) {
            if (idleClockView.text?.toString() != snap.timeText) idleClockView.text = snap.timeText
            if (activeClockView.text?.toString() != snap.timeText) activeClockView.text = snap.timeText
        }
        if (snap.dateText.isNotEmpty() && idleDateView.text?.toString() != snap.dateText) {
            idleDateView.text = snap.dateText
        }
        statusIconsView.snapshot = snap
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        settings = snapshot
        equalizerView.waveSpeed = snapshot.waveSpeed
        titleView.ellipsize = if (snapshot.showMarqueeTitle) {
            TextUtils.TruncateAt.MARQUEE
        } else {
            TextUtils.TruncateAt.END
        }
        titleView.isSelected = snapshot.showMarqueeTitle
        syncTelemetrySubscription()
        renderState()
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        lastActivities = activities
        lastSelectedActivity = selectedActivity
        renderState()
    }

    override fun onLyricsUpdated(
        trackKey: String?,
        lines: List<LyricsRepository.LyricLine>,
        activeLine: String?
    ) {
        currentPillLyricLine = LyricsRepository.currentActivePillLine
        if (!isBarVisible) return
        val active = lastSelectedActivity ?: return
        if (active.type != LiveActivityManager.ActivityType.MEDIA) return
        renderState()
    }

    override fun onInlineExpansionChanged(state: AutoExpandController.InlineExpansionState) {
        inlineExpansionState = state
        if (isBarVisible) {
            renderState()
        }
    }

    override fun onRequestFullCardAutoExpand(activityId: String, durationMs: Long) {
        if (settings.statusBarMode != PillPreferences.STATUS_BAR_MODE_FULL_BAR) return
        if (!settings.enabled || keyguardManager?.isKeyguardLocked == true) return
        val existing = commandCenter
        if (existing != null && existing.isShowing) return
        showCommandCenter()
    }

    override fun onRequestFullCardAutoDismiss() {
        if (settings.statusBarMode != PillPreferences.STATUS_BAR_MODE_FULL_BAR) return
        val existing = commandCenter
        if (existing != null && existing.isShowing) {
            existing.dismiss(fromAutoDismiss = true)
        }
    }

    private fun stopTickers() {
        mainHandler.removeCallbacks(timerTickRunnable)
        mainHandler.removeCallbacks(progressTickRunnable)
    }

    private fun syncShimmerState() {
        val active = lastSelectedActivity
        val shouldShimmer = AnimationPolicy.animationsEnabled && isBarVisible && (
            telemetry.isCharging ||
                (active != null && (active.isPlaying || active.hasLiveTimer()))
            )
        if (shouldShimmer) {
            val anim = shimmerAnimator ?: ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 3600L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { a ->
                    capsuleDrawable.setShimmer(true, a.animatedValue as Float)
                }
                shimmerAnimator = this
            }
            if (!anim.isStarted) {
                anim.start()
            } else if (anim.isPaused) {
                anim.resume()
            }
        } else {
            stopShimmer()
        }
    }

    private fun stopShimmer() {
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        capsuleDrawable.setShimmer(false, 0f)
    }

    private fun renderState() {
        stopTickers()

        val modeActive = settings.enabled &&
            settings.statusBarMode == PillPreferences.STATUS_BAR_MODE_FULL_BAR
        val isLocked = keyguardManager?.isKeyguardLocked == true
        val selected = lastSelectedActivity
        val shouldShow = modeActive && !isLocked && (selected != null || !settings.fullBarRestoreWhenIdle)

        if (!shouldShow) {
            hideFullBar(isLocked = isLocked)
            return
        }

        if (!isBarVisible) {
            isBarVisible = true
            overlayRoot.visibility = View.VISIBLE
            overlayRoot.animate().cancel()
            overlayRoot.alpha = 0f
            overlayRoot.scaleY = 0.86f
            overlayRoot.animate().alpha(1f).scaleY(1f).setDuration(240L).start()
            applyCutoutLayout()
        }
        setStockChildrenHidden(true)
        applyTelemetryViews()

        if (selected == null) {
            renderIdleState()
        } else {
            renderActiveState(selected)
        }
        syncShimmerState()
    }

    private fun hideFullBar(isLocked: Boolean) {
        if (isBarVisible) {
            isBarVisible = false
            overlayRoot.animate().cancel()
            overlayRoot.visibility = View.GONE
            overlayRoot.alpha = 0f
        }
        stopShimmer()
        setStockChildrenHidden(false)
        equalizerView.isPlaying = false
        capsuleDrawable.setProgress(false, 0f)
        lastActivityId = null
        lastTrackIdentity = null
        lastTitleKey = null
        lastRightContextText = null
        lastArtCacheKey = null
        if (isLocked) {
            commandCenter?.dismissImmediate()
            commandCenter = null
        } else if (settings.statusBarMode != PillPreferences.STATUS_BAR_MODE_FULL_BAR) {
            commandCenter?.dismiss(fromAutoDismiss = true)
        }
    }

    private fun renderIdleState() {
        idleClockView.visibility = View.VISIBLE
        idleDateView.visibility = if (leftWing.width == 0 || leftWing.width >= dp(135)) View.VISIBLE else View.GONE
        artView.visibility = View.GONE
        titleView.visibility = View.GONE
        equalizerView.visibility = View.GONE
        equalizerView.isPlaying = false

        rightContextView.visibility = View.GONE
        stackDotsView.visibility = View.GONE
        activeClockView.visibility = View.GONE

        val showSysInfo = settings.fullBarShowSystemInfo
        systemInfoGroup.visibility = if (showSysInfo) View.VISIBLE else View.GONE
        statusIconsView.compact = false
        statusIconsView.visibility = if (showSysInfo) View.VISIBLE else View.GONE

        capsuleDrawable.setProgress(false, 0f)
        val idleBorder = if (telemetry.isCharging) {
            0xFF34D399.toInt()
        } else if (telemetry.vpnActive) {
            0xFF38BDF8.toInt()
        } else {
            0xFFFFFFFF.toInt()
        }
        animateCapsuleColors(
            fill = defaultIdleFillColor(),
            border = idleBorder,
            progress = ColorExtractor.DEFAULT_COLORS.vibrantAccent,
            idle = true
        )
        lastActivityId = null
        lastTrackIdentity = null
        lastTitleKey = null
        lastRightContextText = null
    }

    private fun renderActiveState(selected: LiveActivityManager.LiveActivity) {
        idleClockView.visibility = View.GONE
        idleDateView.visibility = View.GONE
        titleView.visibility = View.VISIBLE

        val inlineOverride = inlineExpansionState.takeIf {
            it.active && it.activityId == selected.id && !it.inlineText.isNullOrBlank()
        }

        val showArt = settings.showAlbumArt
        artView.visibility = if (showArt) View.VISIBLE else View.GONE
        val isNav = selected.type == LiveActivityManager.ActivityType.NAVIGATION
        artView.outlineProvider = if (isNav) ROUNDED_ICON_OUTLINE else OVAL_ICON_OUTLINE
        artView.invalidateOutline()

        val artSizePx = computeArtSizePx()
        val palette = Material3ThemeHelper.getPalette(context)
        val accent = if (settings.dynamicColors) selected.vibrantAccent else palette.accent1_200

        val isMedia = selected.type == LiveActivityManager.ActivityType.MEDIA
        val titleText = inlineOverride?.inlineText ?: selected.title
        val titleKey = if (inlineOverride != null) "inline:$titleText" else "${selected.id}:$titleText"
        val trackIdentity = if (isMedia) "media:${selected.title}:${selected.subtitle}" else "act:${selected.id}"
        val artKey = if (isMedia) {
            "media:${selected.mediaArt?.hashCode() ?: 0}:$artSizePx"
        } else {
            "act:${selected.id}:${selected.appIcon?.hashCode() ?: 0}:$accent:$artSizePx"
        }

        val trackChanged = (lastActivityId != null && lastActivityId != selected.id) ||
            (lastTrackIdentity != null && lastTrackIdentity != trackIdentity)

        if (artKey != lastArtCacheKey) {
            val bmp = if (isMedia) {
                if (selected.mediaArt != null) {
                    Bitmap.createScaledBitmap(selected.mediaArt, artSizePx, artSizePx, true)
                } else {
                    createFallbackNoteBitmap(artSizePx)
                }
            } else {
                if (selected.appIcon != null) {
                    Bitmap.createScaledBitmap(selected.appIcon, artSizePx, artSizePx, true)
                } else {
                    createFallbackClockBitmap(artSizePx, accent)
                }
            }
            artView.setImageBitmap(bmp)
            lastArtCacheKey = artKey
        }

        if (trackChanged && lastTitleKey != titleKey) {
            slideCrossfadeText(titleView, titleText, slideDp = 4f)
        } else if (titleView.text?.toString() != titleText) {
            titleView.text = titleText
        }
        titleView.isSelected = settings.showMarqueeTitle

        val eqActive = if (isMedia) {
            selected.isPlaying
        } else {
            selected.hasLiveTimer() ||
                selected.type == LiveActivityManager.ActivityType.CALL ||
                selected.type == LiveActivityManager.ActivityType.CHARGING ||
                selected.type == LiveActivityManager.ActivityType.HOTSPOT
        }
        equalizerView.visibility = if (isMedia || eqActive) View.VISIBLE else View.GONE
        equalizerView.isPlaying = eqActive

        // Right wing contextual slot: synced lyrics (media) -> artist (media) -> live readout (activity)
        val (rightText, showingLyric) = resolveRightContextText(selected, isMedia)
        if (!rightText.isNullOrBlank()) {
            rightContextView.visibility = View.VISIBLE
            if (lastRightContextText != null && lastRightContextText != rightText) {
                slideCrossfadeText(rightContextView, rightText, slideDp = if (showingLyric) 6f else 3.5f)
            } else if (rightContextView.text?.toString() != rightText) {
                rightContextView.text = rightText
            }
            rightContextView.isSelected = settings.showMarqueeTitle
            rightContextView.setTextColor(
                if (showingLyric) {
                    ColorExtractor.withAlpha(accent, 238)
                } else {
                    0xCCFFFFFF.toInt()
                }
            )
            lastRightContextText = rightText
        } else {
            rightContextView.visibility = View.GONE
            lastRightContextText = null
        }

        val stackCount = lastActivities.size
        val showDots = settings.fullBarShowStackDots && stackCount > 1
        stackDotsView.visibility = if (showDots) View.VISIBLE else View.GONE
        if (showDots) {
            stackDotsView.count = stackCount
            stackDotsView.selectedIndex = lastActivities.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
            stackDotsView.accentColor = accent
        }

        val showSysInfo = settings.fullBarShowSystemInfo
        systemInfoGroup.visibility = if (showSysInfo) View.VISIBLE else View.GONE
        activeClockView.visibility = if (showSysInfo) View.VISIBLE else View.GONE
        statusIconsView.compact = true
        statusIconsView.visibility = if (showSysInfo) View.VISIBLE else View.GONE

        val fill = if (settings.dynamicColors) {
            val blended = ColorExtractor.blendOverDark(selected.dominantColor, 0.30f, 0xFF0E1016.toInt())
            ColorExtractor.withAlpha(blended, 0xF0)
        } else {
            defaultIdleFillColor()
        }
        animateCapsuleColors(fill = fill, border = accent, progress = accent, idle = false)
        updateProgressBar(selected)

        if (isMedia && selected.isPlaying && settings.fullBarShowProgress) {
            mainHandler.postDelayed(progressTickRunnable, PROGRESS_TICK_MS)
        } else if (!isMedia && selected.hasLiveTimer()) {
            mainHandler.postDelayed(timerTickRunnable, 1000L)
        }

        lastActivityId = selected.id
        lastTrackIdentity = trackIdentity
        lastTitleKey = titleKey
    }

    private fun currentActiveLyricLine(activity: LiveActivityManager.LiveActivity): String? {
        val pos = LyricsRepository.computePlaybackPositionMs(activity.playbackState)
        return LyricsRepository.getPillLineAt(pos)
            ?: currentPillLyricLine.takeIf { pos >= 3000L && LyricsRepository.getPillLineAt(pos) != null }
    }

    private fun resolveRightContextText(
        activity: LiveActivityManager.LiveActivity,
        isMedia: Boolean
    ): Pair<String?, Boolean> {
        if (isMedia) {
            if (settings.fullBarShowLyrics && settings.showSyncedLyrics && activity.isPlaying && LyricsRepository.hasLyrics()) {
                val lyric = currentActiveLyricLine(activity)
                if (!lyric.isNullOrBlank()) return lyric to true
            }
            return activity.subtitle.takeIf { it.isNotBlank() } to false
        }
        val compact = activity.formatCompactReadout()
        val text = when {
            compact.isNotEmpty() -> compact
            !activity.statusBadgeText.isNullOrBlank() -> activity.statusBadgeText
            activity.subtitle.isNotBlank() -> activity.subtitle
            else -> null
        }
        return text to false
    }

    private fun updateProgressBar(activity: LiveActivityManager.LiveActivity) {
        if (!settings.fullBarShowProgress) {
            capsuleDrawable.setProgress(false, 0f)
            return
        }
        if (activity.type == LiveActivityManager.ActivityType.MEDIA) {
            val durationMs = activity.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            if (durationMs <= 0L) {
                capsuleDrawable.setProgress(false, 0f)
                return
            }
            val posMs = LyricsRepository.computePlaybackPositionMs(activity.playbackState)
            val fraction = (posMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            capsuleDrawable.setProgress(true, fraction)
            return
        }
        if (activity.progressMax > 0 || activity.progressSegments.isNotEmpty()) {
            val maxVal = activity.progressMax.coerceAtLeast(1)
            val fraction = (activity.progressValue.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
            capsuleDrawable.setProgress(true, fraction, activity.progressSegments)
        } else {
            capsuleDrawable.setProgress(false, 0f)
        }
    }

    private fun animateCapsuleColors(fill: Int, border: Int, progress: Int, idle: Boolean) {
        if (!hasAppliedInitialColors) {
            hasAppliedInitialColors = true
            currentFillColor = fill
            currentBorderColor = border
            currentProgressColor = progress
            targetFillColor = fill
            targetBorderColor = border
            targetProgressColor = progress
            capsuleDrawable.setColors(fill, border, progress, idle)
            equalizerView.accentColor = progress
            stackDotsView.accentColor = progress
            return
        }
        if (fill != targetFillColor) {
            targetFillColor = fill
            fillAnimator?.cancel()
            fillAnimator = ColorExtractor.animateColor(currentFillColor, fill, 320L) { c ->
                currentFillColor = c
                capsuleDrawable.setColors(currentFillColor, currentBorderColor, currentProgressColor, idle)
            }
        }
        if (border != targetBorderColor) {
            targetBorderColor = border
            borderAnimator?.cancel()
            borderAnimator = ColorExtractor.animateColor(currentBorderColor, border, 320L) { c ->
                currentBorderColor = c
                capsuleDrawable.setColors(currentFillColor, currentBorderColor, currentProgressColor, idle)
            }
        }
        if (progress != targetProgressColor) {
            targetProgressColor = progress
            progressColorAnimator?.cancel()
            progressColorAnimator = ColorExtractor.animateColor(currentProgressColor, progress, 320L) { c ->
                currentProgressColor = c
                capsuleDrawable.setColors(currentFillColor, currentBorderColor, currentProgressColor, idle)
                equalizerView.accentColor = c
                stackDotsView.accentColor = c
            }
        }
        capsuleDrawable.setColors(currentFillColor, currentBorderColor, currentProgressColor, idle)
    }

    private fun cancelColorAnimators() {
        fillAnimator?.cancel()
        borderAnimator?.cancel()
        progressColorAnimator?.cancel()
        fillAnimator = null
        borderAnimator = null
        progressColorAnimator = null
    }

    private fun slideCrossfadeText(view: TextView, newText: String, slideDp: Float) {
        val offsetPx = dpF(slideDp)
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(-offsetPx)
            .setDuration(110L)
            .withEndAction {
                view.text = newText
                view.translationY = offsetPx
                view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(190L)
                    .start()
            }
            .start()
    }

    private fun applyCutoutLayout() {
        val barH = statusBarView.height
        val barW = statusBarView.width
        if (barH <= 0 || barW <= 0) return

        val padL = statusBarView.paddingLeft
        val padT = statusBarView.paddingTop
        val padR = statusBarView.paddingRight
        val padB = statusBarView.paddingBottom
        lastBarPadL = padL
        lastBarPadT = padT
        lastBarPadR = padR
        lastBarPadB = padB

        val hasBarPadding = padL != 0 || padT != 0 || padR != 0 || padB != 0
        if (isBarVisible && hasBarPadding) {
            if (savedClipToPadding == null) {
                savedClipToPadding = statusBarView.clipToPadding
            }
            if (statusBarView.clipToPadding) {
                statusBarView.clipToPadding = false
            }
        }

        // Expand overlayRoot across the full unpadded PhoneStatusBarView so top-only or
        // asymmetric status bar padding never shifts the capsule off-center.
        val overlayLp = overlayRoot.layoutParams as? ViewGroup.MarginLayoutParams
        if (overlayLp != null &&
            (overlayLp.leftMargin != -padL ||
                overlayLp.topMargin != -padT ||
                overlayLp.rightMargin != -padR ||
                overlayLp.bottomMargin != -padB)
        ) {
            overlayLp.leftMargin = -padL
            overlayLp.topMargin = -padT
            overlayLp.rightMargin = -padR
            overlayLp.bottomMargin = -padB
            overlayRoot.layoutParams = overlayLp
        }

        val maxSideInset = (barW / 4).coerceAtLeast(0)
        val horizMargin = maxOf(dp(6), maxOf(padL, padR)).coerceAtMost(maxSideInset)
        val capsuleH = (barH - dp(10)).coerceIn(dp(26).coerceAtMost(barH), dp(38))
        val metrics = FullBarCutoutHelper.resolveTopCutoutMetrics(
            statusBarView = statusBarView,
            minGapPx = dp(10),
            extraPaddingPx = dp(6)
        )

        val centerY = metrics.cutoutCenterYPx ?: (barH / 2)
        val maxTopMargin = (barH - capsuleH - dp(2)).coerceAtLeast(0)
        val minTopMargin = dp(2).coerceAtMost(maxTopMargin)
        val topMargin = (centerY - capsuleH / 2).coerceIn(minTopMargin, maxTopMargin)

        val capsuleLp = capsuleView.layoutParams as? FrameLayout.LayoutParams
        if (capsuleLp != null &&
            (capsuleLp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                capsuleLp.height != capsuleH ||
                capsuleLp.leftMargin != horizMargin ||
                capsuleLp.rightMargin != horizMargin ||
                capsuleLp.topMargin != topMargin ||
                capsuleLp.bottomMargin != 0 ||
                capsuleLp.gravity != Gravity.TOP)
        ) {
            capsuleLp.width = ViewGroup.LayoutParams.MATCH_PARENT
            capsuleLp.height = capsuleH
            capsuleLp.leftMargin = horizMargin
            capsuleLp.rightMargin = horizMargin
            capsuleLp.topMargin = topMargin
            capsuleLp.bottomMargin = 0
            capsuleLp.gravity = Gravity.TOP
            capsuleView.layoutParams = capsuleLp
        }

        val innerPadLeft = dp(10)
        val innerPadRight = dp(10)
        if (capsuleView.paddingLeft != innerPadLeft ||
            capsuleView.paddingTop != 0 ||
            capsuleView.paddingRight != innerPadRight ||
            capsuleView.paddingBottom != 0
        ) {
            capsuleView.setPadding(innerPadLeft, 0, innerPadRight, 0)
        }

        val innerLeft = horizMargin + innerPadLeft
        val usableW = (barW - innerLeft - horizMargin - innerPadRight).coerceAtLeast(0)
        val rawGapStart = (metrics.gapLeftPx - innerLeft).coerceIn(0, usableW)
        val rawGapEnd = (metrics.gapRightPx - innerLeft).coerceIn(rawGapStart, usableW)
        val gapW = (rawGapEnd - rawGapStart).coerceIn(dp(8).coerceAtMost(usableW), usableW)
        val gapStartInInner = rawGapStart.coerceAtMost((usableW - gapW).coerceAtLeast(0))

        val leftLp = leftWing.layoutParams as? LinearLayout.LayoutParams
        if (leftLp != null && (leftLp.width != gapStartInInner || leftLp.weight != 0f)) {
            leftLp.width = gapStartInInner
            leftLp.weight = 0f
            leftWing.layoutParams = leftLp
        }
        if (lastSelectedActivity == null) {
            idleDateView.visibility = if (gapStartInInner >= dp(135)) View.VISIBLE else View.GONE
        }

        val spacerLp = cutoutSpacer.layoutParams as? LinearLayout.LayoutParams
        if (spacerLp != null && (spacerLp.width != gapW || spacerLp.weight != 0f)) {
            spacerLp.width = gapW
            spacerLp.weight = 0f
            cutoutSpacer.layoutParams = spacerLp
        }

        val rightW = (usableW - gapStartInInner - gapW).coerceAtLeast(0)
        val rightLp = rightWing.layoutParams as? LinearLayout.LayoutParams
        if (rightLp != null && (rightLp.width != rightW || rightLp.weight != 0f)) {
            rightLp.width = rightW
            rightLp.weight = 0f
            rightWing.layoutParams = rightLp
        }

        val artPx = computeArtSizePx()
        (artView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != artPx || lp.height != artPx) {
                lp.width = artPx
                lp.height = artPx
                artView.layoutParams = lp
            }
        }
    }

    private fun computeArtSizePx(): Int {
        val barH = if (statusBarView.height > 0) statusBarView.height else dp(38)
        val capsuleH = (barH - dp(10)).coerceIn(dp(26), dp(38))
        return (capsuleH - dp(10)).coerceIn(dp(16), dp(24))
    }

    private fun setStockChildrenHidden(hide: Boolean) {
        if (hide) {
            stockHidden = true
            enforceStockChildrenHidden()
        } else if (stockHidden) {
            stockHidden = false
            for (i in 0 until statusBarView.childCount) {
                val child = statusBarView.getChildAt(i) ?: continue
                if (child === overlayRoot) continue
                val saved = savedStockChildState.remove(child)
                if (saved != null) {
                    child.alpha = saved.first
                    child.importantForAccessibility = saved.second
                }
            }
            savedStockChildState.clear()
            savedClipToPadding?.let { prev ->
                statusBarView.clipToPadding = prev
                savedClipToPadding = null
            }
        }
    }

    private fun enforceStockChildrenHidden() {
        for (i in 0 until statusBarView.childCount) {
            val child = statusBarView.getChildAt(i) ?: continue
            if (child === overlayRoot) continue
            if (!savedStockChildState.containsKey(child)) {
                savedStockChildState[child] = child.alpha to child.importantForAccessibility
            }
            if (child.alpha != 0f) {
                child.alpha = 0f
            }
            if (child.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
                child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchInteractions() {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val swipeThreshold = dp(28).toFloat()
        var downX = 0f
        var downY = 0f
        var draggingHorizontally = false

        val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!draggingHorizontally) {
                        toggleCommandCenter()
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!settings.doubleTapPlayPause || draggingHorizontally || lastSelectedActivity == null) {
                        return false
                    }
                    performDoubleTapPlayPause()
                    return true
                }
            }
        )

        // Vertical drags intentionally release to SystemUI so native shade/QS pull-down stays intact.
        capsuleView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    draggingHorizontally = false
                    v.animate().scaleX(0.975f).scaleY(0.94f).setDuration(80L).start()
                    gestureDetector.onTouchEvent(event)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!draggingHorizontally &&
                        lastSelectedActivity != null &&
                        settings.swipeAction != PillPreferences.SWIPE_DISABLED &&
                        abs(dx) > touchSlop &&
                        abs(dx) > abs(dy)
                    ) {
                        draggingHorizontally = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        val cancelEv = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        gestureDetector.onTouchEvent(cancelEv)
                        cancelEv.recycle()
                    }
                    if (draggingHorizontally) {
                        v.translationX = (dx * 0.25f).coerceIn(-dp(24).toFloat(), dp(24).toFloat())
                        true
                    } else if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        springRelease(v)
                        false
                    } else {
                        gestureDetector.onTouchEvent(event)
                        true
                    }
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    springRelease(v)
                    if (draggingHorizontally) {
                        if (abs(dx) > swipeThreshold) {
                            performHorizontalSwipeAction(dx)
                        }
                        springBackX(v)
                    } else if (settings.doubleTapPlayPause && lastSelectedActivity != null) {
                        gestureDetector.onTouchEvent(event)
                    } else if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                        toggleCommandCenter()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    gestureDetector.onTouchEvent(event)
                    springRelease(v)
                    springBackX(v)
                    true
                }

                else -> false
            }
        }
    }

    private fun springRelease(v: View) {
        SpringAnimation(v, DynamicAnimation.SCALE_X, 1f).apply {
            spring.stiffness = 480f
            spring.dampingRatio = 0.58f
        }.start()
        SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f).apply {
            spring.stiffness = 480f
            spring.dampingRatio = 0.58f
        }.start()
    }

    private fun springBackX(v: View) {
        SpringAnimation(v, DynamicAnimation.TRANSLATION_X, 0f).apply {
            spring.stiffness = SpringForce.STIFFNESS_MEDIUM
            spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
        }.start()
    }

    private fun cycleToNextActivity() {
        val list = lastActivities
        val selected = lastSelectedActivity ?: return
        if (list.size <= 1) return
        HapticHelper.clockTick(stackDotsView)
        val idx = list.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
        val nextIdx = (idx + 1) % list.size
        LiveActivityManager.setSelectedActivityId(list[nextIdx].id)
    }

    private fun performDoubleTapPlayPause() {
        val ctrl = MediaSessionStateHolder.activeController ?: return
        val state = ctrl.playbackState?.state
        val willPlay = state != PlaybackState.STATE_PLAYING && state != PlaybackState.STATE_BUFFERING
        HapticHelper.clockTick(capsuleView)
        if (willPlay) ctrl.transportControls.play() else ctrl.transportControls.pause()
    }

    private fun performHorizontalSwipeAction(dx: Float) {
        val selected = lastSelectedActivity ?: return
        if (selected.type != LiveActivityManager.ActivityType.MEDIA) {
            val list = lastActivities
            if (list.size > 1) {
                HapticHelper.clockTick(capsuleView)
                val idx = list.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
                val nextIdx = if (dx < 0f) (idx + 1) % list.size else (idx - 1 + list.size) % list.size
                LiveActivityManager.setSelectedActivityId(list[nextIdx].id)
            }
            return
        }
        val ctrl = MediaSessionStateHolder.activeController ?: return
        when (settings.swipeAction) {
            PillPreferences.SWIPE_SKIP_TRACK -> {
                HapticHelper.clockTick(capsuleView)
                if (dx < 0f) ctrl.transportControls.skipToNext() else ctrl.transportControls.skipToPrevious()
            }
            PillPreferences.SWIPE_PLAY_PAUSE -> {
                val willPlay = ctrl.playbackState?.state != PlaybackState.STATE_PLAYING
                HapticHelper.toggle(capsuleView, willPlay)
                if (willPlay) ctrl.transportControls.play() else ctrl.transportControls.pause()
            }
            PillPreferences.SWIPE_DISABLED -> Unit
        }
    }

    private fun toggleCommandCenter() {
        HapticHelper.contextClick(capsuleView)
        AutoExpandController.cancelFullCardAutoDismiss()
        val existing = commandCenter
        if (existing != null && existing.isShowing) {
            existing.dismiss()
            return
        }
        showCommandCenter()
    }

    private fun showCommandCenter() {
        MediaSessionStateHolder.refreshActiveSessions()
        val panel = CommandCenterOverlay(
            context = context,
            windowToken = overlayRoot.windowToken,
            onUserInteraction = { AutoExpandController.onUserInteractedWithExpandedCard() }
        ) {
            AutoExpandController.onExpandedCardClosed()
            if (commandCenter != null && !commandCenter!!.isShowing) {
                commandCenter = null
            }
        }
        commandCenter = panel
        panel.show()
    }

    private fun defaultIdleFillColor(): Int = 0xEB0E1016.toInt()

    private fun createFallbackNoteBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3F3F4E.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)
        val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.62f
            textAlign = Paint.Align.CENTER
        }
        val y = size / 2f - (notePaint.descent() + notePaint.ascent()) / 2f
        canvas.drawText("♪", size / 2f, y, notePaint)
        return bmp
    }

    private fun createFallbackClockBitmap(size: Int, accent: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ColorExtractor.blendOverDark(accent, 0.35f, 0xFF1A1C24.toInt())
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = size * 0.11f
            color = accent
        }
        canvas.drawCircle(size / 2f, size / 2f, size * 0.34f, ringPaint)
        val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = size * 0.1f
            color = Color.WHITE
        }
        canvas.drawLine(size / 2f, size / 2f, size / 2f, size * 0.30f, handPaint)
        canvas.drawLine(size / 2f, size / 2f, size * 0.66f, size / 2f, handPaint)
        return bmp
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )

    companion object {
        private const val FULL_BAR_TAG = "side_media_full_top_bar"
        private const val PROGRESS_TICK_MS = 250L

        private val OVAL_ICON_OUTLINE = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }

        private val ROUNDED_ICON_OUTLINE = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    6f,
                    view.resources.displayMetrics
                )
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }

        @Volatile
        private var activeController: FullTopBarController? = null

        fun onKeyguardStateChanged() {
            Handler(Looper.getMainLooper()).post {
                activeController?.renderState()
            }
        }

        fun attachIfNeeded(statusBarView: ViewGroup) {
            if (statusBarView.findViewWithTag<View>(FULL_BAR_TAG) != null) return

            val ctx = statusBarView.context
            val res = ctx.resources
            val dp = { v: Int ->
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), res.displayMetrics).toInt()
            }
            val dpF = { v: Float ->
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, res.displayMetrics)
            }

            val overlayRoot = FrameLayout(ctx).apply {
                tag = FULL_BAR_TAG
                visibility = View.GONE
                alpha = 0f
                clipChildren = false
                clipToPadding = false
            }

            val capsuleDrawable = FullBarCapsuleDrawable(
                strokeWidthPx = dpF(1f).coerceAtLeast(1f),
                progressHeightPx = dpF(2.5f).coerceAtLeast(2f)
            )
            val capsule = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                gravity = Gravity.CENTER_VERTICAL
                background = capsuleDrawable
                setPadding(dp(10), 0, dp(10), 0)
            }

            val leftWing = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val idleClockView = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                fontFeatureSettings = "tnum"
                isSingleLine = true
            }
            val idleDateView = TextView(ctx).apply {
                setTextColor(0xA8FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setPaddingRelative(dp(7), 0, 0, 0)
            }
            val artView = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = OVAL_ICON_OUTLINE
                visibility = View.GONE
            }
            val titleView = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
                setPaddingRelative(dp(7), 0, dp(6), 0)
                visibility = View.GONE
            }
            val eqView = EqualizerBarView(
                context = ctx,
                minBarHeightDp = 2.6f,
                baseAlpha = 170,
                activeAlphaRange = 85
            ).apply {
                visibility = View.GONE
            }

            leftWing.addView(idleClockView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            leftWing.addView(idleDateView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            leftWing.addView(artView, LinearLayout.LayoutParams(dp(20), dp(20)))
            leftWing.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            leftWing.addView(eqView, LinearLayout.LayoutParams(dp(11), dp(12)))

            val cutoutSpacer = Space(ctx)

            val rightWing = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            val rightContextView = TextView(ctx).apply {
                setTextColor(0xCCFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPaddingRelative(0, 0, dp(6), 0)
                visibility = View.GONE
            }
            val stackDotsView = StackDotsView(ctx).apply {
                visibility = View.GONE
                setPadding(dp(2), dp(4), dp(2), dp(4))
            }
            val systemInfoGroup = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val activeClockView = TextView(ctx).apply {
                setTextColor(0xE6FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                fontFeatureSettings = "tnum"
                isSingleLine = true
                setPaddingRelative(dp(4), 0, dp(5), 0)
                visibility = View.GONE
            }
            val statusIconsView = TopBarStatusIconsView(ctx)
            systemInfoGroup.addView(activeClockView)
            systemInfoGroup.addView(statusIconsView)

            rightWing.addView(rightContextView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            rightWing.addView(stackDotsView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            rightWing.addView(systemInfoGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            capsule.addView(leftWing, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            capsule.addView(cutoutSpacer, LinearLayout.LayoutParams(dp(12), ViewGroup.LayoutParams.MATCH_PARENT))
            capsule.addView(rightWing, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

            overlayRoot.addView(
                capsule,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(34)
                ).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    leftMargin = dp(6)
                    rightMargin = dp(6)
                }
            )

            statusBarView.addView(
                overlayRoot,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            Log.i(ModuleMain.TAG, "Attached FullTopBarController overlay to ${statusBarView.javaClass.simpleName}")
            activeController = FullTopBarController(
                context = ctx,
                statusBarView = statusBarView,
                overlayRoot = overlayRoot,
                capsuleView = capsule,
                capsuleDrawable = capsuleDrawable,
                leftWing = leftWing,
                idleClockView = idleClockView,
                idleDateView = idleDateView,
                artView = artView,
                titleView = titleView,
                equalizerView = eqView,
                cutoutSpacer = cutoutSpacer,
                rightWing = rightWing,
                rightContextView = rightContextView,
                stackDotsView = stackDotsView,
                systemInfoGroup = systemInfoGroup,
                activeClockView = activeClockView,
                statusIconsView = statusIconsView
            )
        }
    }
}
