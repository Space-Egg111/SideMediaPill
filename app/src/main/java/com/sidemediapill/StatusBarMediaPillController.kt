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
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Injects and manages a rounded media/live-activity pill right after `clock` in SystemUI's
 * left-side status bar container (`status_bar_start_side_except_heads_up` on LineageOS 24 /
 * Android 17, with fallback to `status_bar_left_side`). Supports synced multi-activity stacking
 * and optional suppression of duplicate native status bar ongoing/timer chips.
 */
class StatusBarMediaPillController private constructor(
    private val context: Context,
    private val statusBarView: ViewGroup,
    private val leftSideContainer: ViewGroup,
    private val pillView: MaxWidthLinearLayout,
    private val pillBgDrawable: PillBackgroundDrawable,
    private val artView: ImageView,
    private val titleView: TextView,
    private val equalizerView: MiniEqualizerView
) : LiveActivityManager.Listener,
    PillPreferences.Listener,
    LyricsRepository.Listener,
    AutoExpandController.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private var expandedCard: ExpandedMediaCard? = null
    private var lastActivityId: String? = null
    private var lastTrackIdentity: String? = null
    private var lastDisplayKey: String? = null
    private var currentPillLyricLine: String? = LyricsRepository.currentActivePillLine
    private var pendingCrossfadeText: String? = null
    private var inlineExpansionState: AutoExpandController.InlineExpansionState =
        AutoExpandController.inlineState
    private var lastArtCacheKey: String? = null
    private var lastActivities: List<LiveActivityManager.LiveActivity> = emptyList()
    private var lastSelectedActivity: LiveActivityManager.LiveActivity? = null
    private var settings: PillPreferences.Snapshot = PillPreferences.current
    private var keyguardReceiverRegistered = false

    private val keyguardReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            renderSelectedActivity(lastActivities, lastSelectedActivity)
        }
    }

    private var currentFillColor: Int = defaultFillColor()
    private var currentBorderAccent: Int = defaultBorderColor()
    private var currentEqAccent: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var currentStackFillColor: Int = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)

    private var targetFillColor: Int = currentFillColor
    private var targetBorderAccent: Int = currentBorderAccent
    private var targetEqAccent: Int = currentEqAccent

    private var fillAnimator: ValueAnimator? = null
    private var borderAnimator: ValueAnimator? = null
    private var eqAnimator: ValueAnimator? = null
    private var hasAppliedInitialColors = false
    private var loggedHierarchyOnce = false

    private val suppressedChipViews = HashSet<View>()
    private val trackedContainers = HashSet<ViewGroup>()

    private val timerTickRunnable = object : Runnable {
        override fun run() {
            val active = lastSelectedActivity ?: return
            if (!settings.enabled || active.type == LiveActivityManager.ActivityType.MEDIA || !active.hasLiveTimer()) {
                return
            }
            val text = formatPillNonMediaText(active)
            if (titleView.text?.toString() != text) {
                titleView.text = text
            }
            if (active.hasLiveTimer() && pillView.isAttachedToWindow) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    init {
        pillBgDrawable.setColors(currentFillColor, currentBorderAccent)
        equalizerView.accentColor = currentEqAccent

        setupTouchInteractions()
        applySettings(settings, animateLayout = false)
        LiveActivityManager.init(context)
        LiveActivityManager.addListener(this, notifyImmediately = true)
        PillPreferences.addListener(this, notifyImmediately = true)
        LyricsRepository.addListener(this, notifyImmediately = true)
        AutoExpandController.addListener(this, notifyImmediately = true)

        pillView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                registerKeyguardReceiver()
                LiveActivityManager.addListener(
                    this@StatusBarMediaPillController,
                    notifyImmediately = true
                )
                PillPreferences.addListener(
                    this@StatusBarMediaPillController,
                    notifyImmediately = true
                )
                LyricsRepository.addListener(
                    this@StatusBarMediaPillController,
                    notifyImmediately = true
                )
                AutoExpandController.addListener(
                    this@StatusBarMediaPillController,
                    notifyImmediately = true
                )
                syncNativeChipSuppression()
                renderSelectedActivity(lastActivities, lastSelectedActivity)
            }

            override fun onViewDetachedFromWindow(v: View) {
                unregisterKeyguardReceiver()
                mainHandler.removeCallbacks(timerTickRunnable)
                cancelColorAnimators()
                LiveActivityManager.removeListener(this@StatusBarMediaPillController)
                PillPreferences.removeListener(this@StatusBarMediaPillController)
                LyricsRepository.removeListener(this@StatusBarMediaPillController)
                AutoExpandController.removeListener(this@StatusBarMediaPillController)
                AutoExpandController.onExpandedCardClosed()
                expandedCard?.dismissImmediate()
                expandedCard = null
            }
        })
        registerKeyguardReceiver()
    }

    private fun registerKeyguardReceiver() {
        if (keyguardReceiverRegistered) return
        keyguardReceiverRegistered = true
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
        } catch (_: Throwable) {
            try {
                context.registerReceiver(keyguardReceiver, filter)
            } catch (_: Throwable) {
            }
        }
    }

    private fun unregisterKeyguardReceiver() {
        if (!keyguardReceiverRegistered) return
        keyguardReceiverRegistered = false
        try {
            context.unregisterReceiver(keyguardReceiver)
        } catch (_: Throwable) {
        }
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        settings = snapshot
        applySettings(snapshot, animateLayout = true)
        renderSelectedActivity(lastActivities, lastSelectedActivity)
        syncNativeChipSuppression()
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        lastActivities = activities
        lastSelectedActivity = selectedActivity
        renderSelectedActivity(activities, selectedActivity)
        syncNativeChipSuppression()
    }

    override fun onLyricsUpdated(
        trackKey: String?,
        lines: List<LyricsRepository.LyricLine>,
        activeLine: String?
    ) {
        currentPillLyricLine = LyricsRepository.currentActivePillLine
        val active = lastSelectedActivity ?: return
        if (active.type != LiveActivityManager.ActivityType.MEDIA) return
        renderSelectedActivity(lastActivities, active)
    }

    override fun onInlineExpansionChanged(state: AutoExpandController.InlineExpansionState) {
        inlineExpansionState = state
        beginStatusBarTransition(durationMs = 260L)
        applyEffectivePillWidth(settings)
        renderSelectedActivity(lastActivities, lastSelectedActivity)
    }

    override fun onRequestFullCardAutoExpand(activityId: String, durationMs: Long) {
        if (keyguardManager?.isKeyguardLocked == true || !settings.enabled) return
        val existing = expandedCard
        if (existing != null && existing.isShowing) {
            return
        }
        MediaSessionStateHolder.refreshActiveSessions()
        val card = ExpandedMediaCard(
            context = context,
            windowToken = pillView.windowToken,
            onUserInteraction = { AutoExpandController.onUserInteractedWithExpandedCard() }
        ) {
            AutoExpandController.onExpandedCardClosed()
            if (expandedCard != null && !expandedCard!!.isShowing) {
                expandedCard = null
            }
        }
        expandedCard = card
        card.show()
    }

    override fun onRequestFullCardAutoDismiss() {
        val existing = expandedCard
        if (existing != null && existing.isShowing) {
            existing.dismiss()
        }
    }

    private fun canShowSyncedLyrics(activity: LiveActivityManager.LiveActivity): Boolean {
        return settings.enabled &&
            settings.showSyncedLyrics &&
            activity.type == LiveActivityManager.ActivityType.MEDIA &&
            activity.isPlaying &&
            LyricsRepository.hasLyrics()
    }

    private fun effectiveMaxWidthDp(snapshot: PillPreferences.Snapshot = settings): Int {
        return if (inlineExpansionState.active) {
            maxOf(snapshot.maxWidthDp, inlineExpansionState.maxWidthDp)
        } else {
            snapshot.maxWidthDp
        }
    }

    private fun applyEffectivePillWidth(snapshot: PillPreferences.Snapshot) {
        val maxDp = effectiveMaxWidthDp(snapshot)
        pillView.maxWidthPx = dp(maxDp)
        updateTitleMaxWidth(snapshot, maxDp)
        pillView.requestLayout()
    }

    private fun applySettings(snapshot: PillPreferences.Snapshot, animateLayout: Boolean) {
        if (animateLayout) {
            beginStatusBarTransition()
        }

        val scale = snapshot.statusBarPillScalePct / 100f
        val pillHeightPx = dp(snapshot.statusBarPillHeightDp)
        (pillView.layoutParams as? ViewGroup.LayoutParams)?.let { lp ->
            if (lp.height != pillHeightPx) {
                lp.height = pillHeightPx
                pillView.layoutParams = lp
            }
        }

        val artSizePx = computeScaledArtSizePx(snapshot)
        (artView.layoutParams as? ViewGroup.LayoutParams)?.let { lp ->
            if (lp.width != artSizePx || lp.height != artSizePx) {
                lp.width = artSizePx
                lp.height = artSizePx
                artView.layoutParams = lp
            }
        }

        val eqW = dpF(11f * scale).roundToInt().coerceAtLeast(dp(7))
        val eqH = dpF(12f * scale).roundToInt().coerceAtLeast(dp(8))
        (equalizerView.layoutParams as? ViewGroup.LayoutParams)?.let { lp ->
            if (lp.width != eqW || lp.height != eqH) {
                lp.width = eqW
                lp.height = eqH
                equalizerView.layoutParams = lp
            }
        }

        pillBgDrawable.setCornerRadius(dp(snapshot.cornerRadiusDp).toFloat())
        equalizerView.waveSpeed = snapshot.waveSpeed
        val maxDp = effectiveMaxWidthDp(snapshot)
        pillView.maxWidthPx = dp(maxDp)

        val desiredArtVis = if (snapshot.showAlbumArt) View.VISIBLE else View.GONE
        if (artView.visibility != desiredArtVis) {
            artView.visibility = desiredArtVis
        }
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * scale)
        val titlePadStart = dpF((if (snapshot.showAlbumArt) 5f else 2f) * scale).roundToInt()
        val titlePadEnd = dpF(5f * scale).roundToInt()
        titleView.setPadding(titlePadStart, 0, titlePadEnd, 0)

        applyPillPadding(snapshot, lastActivities.size)
        updateTitleMaxWidth(snapshot, maxDp)

        if (snapshot.showMarqueeTitle) {
            titleView.ellipsize = TextUtils.TruncateAt.MARQUEE
            titleView.marqueeRepeatLimit = -1
            if (!titleView.isSelected) titleView.isSelected = true
        } else {
            titleView.ellipsize = TextUtils.TruncateAt.END
            if (titleView.isSelected) titleView.isSelected = false
        }

        if (!snapshot.enabled) {
            if (pillView.visibility != View.GONE) {
                pillView.visibility = View.GONE
            }
            expandedCard?.dismiss()
        }
        pillView.requestLayout()
    }

    private fun computeScaledArtSizePx(snapshot: PillPreferences.Snapshot): Int {
        val scale = snapshot.statusBarPillScalePct / 100f
        val pillHeightPx = dp(snapshot.statusBarPillHeightDp)
        val maxFitPx = (pillHeightPx - dp(2)).coerceAtLeast(dp(10))
        return dpF(16f * scale).roundToInt().coerceIn(dp(10), maxFitPx)
    }

    private fun applyPillPadding(snapshot: PillPreferences.Snapshot, stackCount: Int) {
        val scale = snapshot.statusBarPillScalePct / 100f
        val startPad = dpF(5f * scale).roundToInt()
        val endPad = dpF((if (stackCount >= 2) 10f else 7f) * scale).roundToInt()
        val vertPad = if (snapshot.statusBarPillHeightDp <= 22) dp(1) else dp(2)
        if (pillView.paddingStart != startPad ||
            pillView.paddingEnd != endPad ||
            pillView.paddingTop != vertPad
        ) {
            pillView.setPaddingRelative(startPad, vertPad, endPad, vertPad)
        }
    }

    private fun updateTitleMaxWidth(
        snapshot: PillPreferences.Snapshot,
        overrideMaxWidthDp: Int = effectiveMaxWidthDp(snapshot)
    ) {
        val scale = snapshot.statusBarPillScalePct / 100f
        val artWidthPx = if (snapshot.showAlbumArt) computeScaledArtSizePx(snapshot) else 0
        val titlePadStart = dpF((if (snapshot.showAlbumArt) 5f else 2f) * scale).roundToInt()
        val titlePadEnd = dpF(5f * scale).roundToInt()
        val eqWidthPx = dpF(11f * scale).roundToInt().coerceAtLeast(dp(7))
        val pillPadStart = dpF(5f * scale).roundToInt()
        val pillPadEnd = dpF((if (lastActivities.size >= 2) 10f else 7f) * scale).roundToInt()
        val stackExtraPx = if (lastActivities.size >= 2) dp(3) else 0
        val reservedPx = artWidthPx + titlePadStart + titlePadEnd + eqWidthPx + pillPadStart + pillPadEnd + stackExtraPx
        val titleMaxWidthPx = (dp(overrideMaxWidthDp) - reservedPx).coerceAtLeast(dp(20))
        if (titleView.maxWidth != titleMaxWidthPx) {
            titleView.maxWidth = titleMaxWidthPx
        }
    }

    private fun renderSelectedActivity(
        activities: List<LiveActivityManager.LiveActivity>,
        selected: LiveActivityManager.LiveActivity?
    ) {
        mainHandler.removeCallbacks(timerTickRunnable)

        val isLocked = keyguardManager?.isKeyguardLocked == true
        if (!settings.enabled || selected == null || isLocked) {
            pendingCrossfadeText = null
            lastArtCacheKey = null
            if (pillView.visibility != View.GONE) {
                beginStatusBarTransition()
                pillView.visibility = View.GONE
            }
            if (isLocked) {
                AutoExpandController.onExpandedCardClosed()
                expandedCard?.dismissImmediate()
                expandedCard = null
            }
            equalizerView.isPlaying = false
            lastActivityId = null
            lastTrackIdentity = null
            lastDisplayKey = null
            return
        }

        val effectiveMaxDp = effectiveMaxWidthDp(settings)
        pillView.maxWidthPx = dp(effectiveMaxDp)
        updateTitleMaxWidth(settings, effectiveMaxDp)

        val stackCount = activities.size
        pillBgDrawable.setStackCount(stackCount)
        applyPillPadding(settings, stackCount)

        val becomingVisible = pillView.visibility != View.VISIBLE
        val activitySwitched = lastActivityId != null && lastActivityId != selected.id
        val artSizePx = computeScaledArtSizePx(settings)
        val inlineOverride = inlineExpansionState.takeIf {
            it.active && it.activityId == selected.id && !it.inlineText.isNullOrBlank()
        }

        val displayText: String
        val displayKey: String
        val trackIdentity: String
        val artKey: String

        when (selected.type) {
            LiveActivityManager.ActivityType.MEDIA -> {
                val activeLyric = if (inlineOverride == null && canShowSyncedLyrics(selected)) {
                    val pos = LyricsRepository.computePlaybackPositionMs(selected.playbackState)
                    LyricsRepository.getPillLineAt(pos) ?: currentPillLyricLine.takeIf { pos >= 3000L && LyricsRepository.getPillLineAt(pos) != null }
                } else {
                    null
                }
                displayText = inlineOverride?.inlineText
                    ?: if (!activeLyric.isNullOrBlank()) activeLyric else selected.title
                displayKey = if (inlineOverride != null) "inline:media:$displayText" else "media:$displayText"
                trackIdentity = "media:${selected.title}:${selected.subtitle}"
                artKey = "media:${selected.mediaArt?.hashCode() ?: 0}:$artSizePx"
                equalizerView.isPlaying = selected.isPlaying
            }

            else -> {
                displayText = inlineOverride?.inlineText ?: formatPillNonMediaText(selected)
                displayKey = if (inlineOverride != null) {
                    "inline:act:${selected.id}:$displayText"
                } else {
                    "act:${selected.type}:${selected.id}:${selected.title}:${selected.statusBadgeText}"
                }
                trackIdentity = "act:${selected.type}:${selected.id}"
                val accent = if (settings.dynamicColors) {
                    selected.vibrantAccent
                } else {
                    Material3ThemeHelper.getPalette(context).accent1_200
                }
                artKey = "act:${selected.id}:${selected.appIcon?.hashCode() ?: 0}:$accent:$artSizePx"
                equalizerView.isPlaying = selected.hasLiveTimer() ||
                    selected.type == LiveActivityManager.ActivityType.CALL ||
                    selected.type == LiveActivityManager.ActivityType.CHARGING ||
                    selected.type == LiveActivityManager.ActivityType.HOTSPOT
                if (selected.hasLiveTimer() && inlineOverride == null) {
                    mainHandler.postDelayed(timerTickRunnable, 1000L)
                }
            }
        }

        val trackChanged = activitySwitched || (lastTrackIdentity != null && lastTrackIdentity != trackIdentity)
        val textChanged = lastDisplayKey != null && lastDisplayKey != displayKey
        val artChanged = trackChanged || artKey != lastArtCacheKey
        val iconBitmap: Bitmap? = if (artChanged) {
            when (selected.type) {
                LiveActivityManager.ActivityType.MEDIA -> {
                    if (selected.mediaArt != null) {
                        Bitmap.createScaledBitmap(selected.mediaArt, artSizePx, artSizePx, true)
                    } else {
                        createFallbackNoteBitmap(artSizePx)
                    }
                }
                else -> {
                    val accent = if (settings.dynamicColors) {
                        selected.vibrantAccent
                    } else {
                        Material3ThemeHelper.getPalette(context).accent1_200
                    }
                    if (selected.appIcon != null) {
                        Bitmap.createScaledBitmap(selected.appIcon, artSizePx, artSizePx, true)
                    } else {
                        createFallbackClockBitmap(artSizePx, accent)
                    }
                }
            }
        } else {
            null
        }

        if (becomingVisible || trackChanged || textChanged) {
            beginStatusBarTransition(if (inlineOverride != null) 260L else 220L)
        }
        if (becomingVisible) {
            pillView.visibility = View.VISIBLE
        }

        updatePillThemeColors(selected)

        when {
            trackChanged && iconBitmap != null -> crossfadeTrackChange(displayText, iconBitmap)
            textChanged -> {
                crossfadeTitleOnly(displayText)
                if (iconBitmap != null) {
                    artView.setImageBitmap(iconBitmap)
                }
            }
            else -> {
                if (pendingCrossfadeText == null && titleView.text?.toString() != displayText) {
                    titleView.text = displayText
                }
                if (titleView.isSelected != settings.showMarqueeTitle) {
                    titleView.isSelected = settings.showMarqueeTitle
                }
                if (iconBitmap != null) {
                    artView.setImageBitmap(iconBitmap)
                }
            }
        }

        lastArtCacheKey = artKey
        lastActivityId = selected.id
        lastTrackIdentity = trackIdentity
        lastDisplayKey = displayKey
    }

    private fun formatPillNonMediaText(activity: LiveActivityManager.LiveActivity): String {
        val readout = activity.formatCompactReadout()
        return when (activity.type) {
            LiveActivityManager.ActivityType.TIMER_STOPWATCH -> {
                val genericLabel = activity.title.equals("Stopwatch", ignoreCase = true) ||
                    activity.title.equals("Timer", ignoreCase = true) ||
                    activity.title.equals("Clock", ignoreCase = true)
                if (genericLabel || settings.maxWidthDp < 130) {
                    readout
                } else {
                    "${activity.title} · $readout"
                }
            }
            LiveActivityManager.ActivityType.CALL -> {
                if (readout.isNotEmpty() && settings.maxWidthDp >= 120) {
                    "${activity.title} · $readout"
                } else if (readout.isNotEmpty()) {
                    readout
                } else {
                    activity.title
                }
            }
            LiveActivityManager.ActivityType.NAVIGATION -> {
                activity.shortPillText.ifBlank { activity.title }
            }
            LiveActivityManager.ActivityType.LIVE_UPDATE,
            LiveActivityManager.ActivityType.DOWNLOAD_RECORDING -> {
                if (readout.isNotEmpty() && settings.maxWidthDp >= 125) {
                    "${activity.title} · $readout"
                } else if (readout.isNotEmpty() && activity.hasLiveTimer()) {
                    readout
                } else {
                    activity.title
                }
            }
            LiveActivityManager.ActivityType.FLASHLIGHT -> {
                if (readout.isNotEmpty() && settings.maxWidthDp >= 120) {
                    "Flashlight · $readout"
                } else if (readout.isNotEmpty()) {
                    readout
                } else {
                    "Flashlight"
                }
            }
            LiveActivityManager.ActivityType.BLUETOOTH_AUDIO -> {
                activity.shortPillText.ifBlank { activity.title }
            }
            LiveActivityManager.ActivityType.CHARGING -> {
                activity.shortPillText.ifBlank { activity.title }
            }
            LiveActivityManager.ActivityType.HOTSPOT -> {
                activity.shortPillText.ifBlank { activity.title }
            }
            LiveActivityManager.ActivityType.MEDIA -> activity.title
        }
    }

    private fun updatePillThemeColors(activity: LiveActivityManager.LiveActivity) {
        val nextFill: Int
        val nextBorder: Int
        val nextEq: Int
        val nextStackFill: Int

        if (activity.type != LiveActivityManager.ActivityType.MEDIA) {
            val palette = Material3ThemeHelper.getPalette(context)
            val extraTint = if (settings.dynamicColors) activity.dominantColor else null
            nextFill = Material3ThemeHelper.computeGlassFill(
                palette = palette,
                tintStrengthPercent = settings.m3TintStrength,
                blurActive = true,
                extraTintColor = extraTint,
                extraTintRatio = if (extraTint != null) 0.25f else 0f
            )
            val accent = if (settings.dynamicColors) activity.vibrantAccent else palette.accent1_200
            nextBorder = accent
            nextEq = accent
            nextStackFill = ColorExtractor.withAlpha(palette.neutral2_800, 0xB8)
        } else if (settings.dynamicColors) {
            val blended = ColorExtractor.blendOverDark(
                activity.dominantColor,
                0.28f,
                0xFF121216.toInt()
            )
            nextFill = ColorExtractor.withAlpha(blended, 0xEC)
            nextBorder = activity.vibrantAccent
            nextEq = activity.vibrantAccent
            nextStackFill = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)
        } else {
            nextFill = defaultFillColor()
            nextBorder = defaultBorderColor()
            nextEq = ColorExtractor.DEFAULT_COLORS.vibrantAccent
            nextStackFill = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)
        }

        currentStackFillColor = nextStackFill

        if (!hasAppliedInitialColors) {
            hasAppliedInitialColors = true
            currentFillColor = nextFill
            currentBorderAccent = nextBorder
            currentEqAccent = nextEq
            targetFillColor = nextFill
            targetBorderAccent = nextBorder
            targetEqAccent = nextEq
            pillBgDrawable.setColors(currentFillColor, currentBorderAccent, currentStackFillColor)
            equalizerView.accentColor = currentEqAccent
            return
        }

        if (nextFill != targetFillColor) {
            targetFillColor = nextFill
            fillAnimator?.cancel()
            fillAnimator = ColorExtractor.animateColor(currentFillColor, nextFill, 350L) { c ->
                currentFillColor = c
                pillBgDrawable.setColors(currentFillColor, currentBorderAccent, currentStackFillColor)
            }
        }

        if (nextBorder != targetBorderAccent) {
            targetBorderAccent = nextBorder
            borderAnimator?.cancel()
            borderAnimator = ColorExtractor.animateColor(currentBorderAccent, nextBorder, 350L) { c ->
                currentBorderAccent = c
                pillBgDrawable.setColors(currentFillColor, currentBorderAccent, currentStackFillColor)
            }
        }

        if (nextEq != targetEqAccent) {
            targetEqAccent = nextEq
            eqAnimator?.cancel()
            eqAnimator = ColorExtractor.animateColor(currentEqAccent, nextEq, 350L) { c ->
                currentEqAccent = c
                equalizerView.accentColor = c
            }
        }

        pillBgDrawable.setColors(currentFillColor, currentBorderAccent, currentStackFillColor)
    }

    private fun syncNativeChipSuppression() {
        val shouldSuppress = settings.enabled &&
            settings.absorbSystemChips &&
            LiveActivityManager.hasAbsorbedSystemActivities()

        val roots = collectStartSideRoots()
        if (!loggedHierarchyOnce) {
            loggedHierarchyOnce = true
            logStartSideChildren(roots)
        }

        val candidates = ArrayList<View>()
        for (root in roots) {
            observeContainerForNewChips(root)
            collectNativeChipCandidates(root, candidates)
        }

        if (shouldSuppress) {
            for (chip in candidates) {
                if (!suppressedChipViews.contains(chip)) {
                    suppressedChipViews.add(chip)
                    Log.i(ModuleMain.TAG, "Suppressing native chip: ${chip.javaClass.simpleName}(${resolveIdEntryName(chip.id)})")
                    chip.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        val suppressNow = settings.enabled &&
                            settings.absorbSystemChips &&
                            LiveActivityManager.hasAbsorbedSystemActivities()
                        if (suppressNow && v.visibility != View.GONE) {
                            v.visibility = View.GONE
                        }
                    }
                }
                if (chip.visibility != View.GONE) {
                    chip.visibility = View.GONE
                }
            }
        } else {
            val iter = suppressedChipViews.iterator()
            while (iter.hasNext()) {
                val chip = iter.next()
                if (chip.visibility == View.GONE) {
                    chip.visibility = View.VISIBLE
                }
                iter.remove()
            }
        }
    }

    private fun collectStartSideRoots(): List<ViewGroup> {
        val res = context.resources
        val result = ArrayList<ViewGroup>(4)
        val candidateNames = arrayOf(
            "status_bar_start_side_container",
            "status_bar_start_side_content",
            "status_bar_start_side_except_heads_up",
            "start_side_notif_and_chip_container",
            "status_bar_left_side"
        )
        for (name in candidateNames) {
            val id = res.getIdentifier(name, "id", ModuleMain.SYSTEM_UI_PACKAGE)
            if (id != 0) {
                val vg = statusBarView.findViewById<ViewGroup>(id)
                if (vg != null && !result.contains(vg)) {
                    result.add(vg)
                }
            }
        }
        if (!result.contains(leftSideContainer)) {
            result.add(leftSideContainer)
        }
        return result
    }

    private fun observeContainerForNewChips(container: ViewGroup) {
        if (!trackedContainers.add(container)) return
        container.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) {
                mainHandler.post { syncNativeChipSuppression() }
            }

            override fun onChildViewRemoved(parent: View?, child: View?) {
                suppressedChipViews.remove(child)
            }
        })
    }

    private fun collectNativeChipCandidates(group: ViewGroup, out: MutableList<View>) {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) ?: continue
            if (child === pillView || child.tag == PILL_TAG) continue

            val entryName = resolveIdEntryName(child.id)
            if (isExcludedSystemView(entryName, child)) continue

            if (isNativeOngoingChipView(entryName, child)) {
                if (!out.contains(child)) {
                    out.add(child)
                }
                continue
            }

            if (child is ViewGroup) {
                collectNativeChipCandidates(child, out)
            }
        }
    }

    private fun isExcludedSystemView(entryName: String?, view: View): Boolean {
        if (entryName != null) {
            if (entryName == "clock" ||
                entryName.contains("notification_icon") ||
                entryName.contains("privacy") ||
                entryName.contains("battery") ||
                entryName.contains("system_icon") ||
                entryName.contains("heads_up") ||
                entryName.contains("operator_name")
            ) {
                return true
            }
        }
        val clsName = view.javaClass.simpleName
        return clsName == "Clock" || clsName.contains("NotificationIconContainer")
    }

    private fun isNativeOngoingChipView(entryName: String?, view: View): Boolean {
        if (entryName != null) {
            if (entryName == "ongoing_call_chip" ||
                entryName == "status_bar_ongoing_action_chip" ||
                entryName == "ongoing_activity_chip_content" ||
                entryName == "ongoing_activity_chips" ||
                entryName == "ongoing_activity_chip_primary" ||
                entryName == "ongoing_activity_chip_secondary" ||
                entryName == "notification_chips" ||
                entryName == "live_update_chip" ||
                entryName.contains("ongoing_call") ||
                entryName.contains("ongoing_action_chip") ||
                entryName.contains("ongoing_activity_chip") ||
                entryName.contains("promoted_ongoing") ||
                entryName.contains("status_bar_chip")
            ) {
                return true
            }
        }
        val className = view.javaClass.name
        return className == "androidx.compose.ui.platform.ComposeView"
    }

    private fun resolveIdEntryName(id: Int): String? {
        if (id == View.NO_ID || id == 0) return null
        return try {
            context.resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            null
        }
    }

    private fun logStartSideChildren(roots: List<ViewGroup>) {
        for (root in roots) {
            val rootName = resolveIdEntryName(root.id) ?: root.javaClass.simpleName
            val summary = StringBuilder()
            for (i in 0 until root.childCount) {
                val c = root.getChildAt(i)
                val cid = resolveIdEntryName(c.id) ?: "no_id"
                if (i > 0) summary.append(", ")
                summary.append("${c.javaClass.simpleName}($cid)")
            }
            Log.i(ModuleMain.TAG, "StatusBar start-side [$rootName]: $summary")
        }
    }

    private fun cancelColorAnimators() {
        fillAnimator?.cancel()
        borderAnimator?.cancel()
        eqAnimator?.cancel()
        fillAnimator = null
        borderAnimator = null
        eqAnimator = null
    }

    private fun defaultFillColor(): Int =
        ColorExtractor.withAlpha(
            ColorExtractor.blendOverDark(
                ColorExtractor.DEFAULT_COLORS.dominantColor,
                0.28f,
                0xFF121216.toInt()
            ),
            0xEA
        )

    private fun defaultBorderColor(): Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent

    private fun crossfadeTitleOnly(newTitle: String) {
        val slideOffset = dp(4).toFloat()
        pendingCrossfadeText = newTitle
        titleView.animate().cancel()
        titleView.animate()
            .alpha(0f)
            .translationY(-slideOffset)
            .setDuration(90L)
            .withEndAction {
                pendingCrossfadeText = null
                titleView.text = newTitle
                titleView.isSelected = settings.showMarqueeTitle
                titleView.translationY = slideOffset
                titleView.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(150L)
                    .start()
            }
            .start()
    }

    private fun crossfadeTrackChange(newTitle: String, newArt: Bitmap) {
        val slideOffset = dp(4).toFloat()
        pendingCrossfadeText = newTitle
        titleView.animate().cancel()
        artView.animate().cancel()

        titleView.animate()
            .alpha(0f)
            .translationY(-slideOffset)
            .setDuration(90L)
            .withEndAction {
                pendingCrossfadeText = null
                titleView.text = newTitle
                titleView.isSelected = settings.showMarqueeTitle
                titleView.translationY = slideOffset
                titleView.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(150L)
                    .start()
            }
            .start()

        if (artView.visibility == View.VISIBLE) {
            artView.animate()
                .alpha(0f)
                .translationY(-slideOffset)
                .setDuration(90L)
                .withEndAction {
                    artView.setImageBitmap(newArt)
                    artView.translationY = slideOffset
                    artView.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(150L)
                        .start()
                }
                .start()
        } else {
            artView.setImageBitmap(newArt)
        }
    }

    private fun beginStatusBarTransition(durationMs: Long = 220L) {
        try {
            if (leftSideContainer.isLaidOut) {
                TransitionManager.beginDelayedTransition(
                    leftSideContainer,
                    ChangeBounds().setDuration(durationMs)
                )
            }
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchInteractions() {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val swipeThreshold = dp(24).toFloat()
        var downX = 0f
        var downY = 0f
        var draggingHorizontally = false

        val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (settings.doubleTapPlayPause && !draggingHorizontally) {
                        toggleExpandedCard()
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!settings.doubleTapPlayPause || draggingHorizontally) return false
                    performDoubleTapPlayPause()
                    return true
                }
            }
        )

        pillView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    downX = event.rawX
                    downY = event.rawY
                    draggingHorizontally = false
                    if (settings.doubleTapPlayPause) {
                        gestureDetector.onTouchEvent(event)
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    var justStartedDrag = false
                    if (settings.swipeAction != PillPreferences.SWIPE_DISABLED) {
                        if (!draggingHorizontally && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                            draggingHorizontally = true
                            justStartedDrag = true
                        }
                        if (draggingHorizontally) {
                            v.translationX = (dx * 0.35f).coerceIn(-dp(28).toFloat(), dp(28).toFloat())
                        }
                    }
                    if (settings.doubleTapPlayPause) {
                        if (justStartedDrag) {
                            val cancelEv = MotionEvent.obtain(event).apply {
                                action = MotionEvent.ACTION_CANCEL
                            }
                            gestureDetector.onTouchEvent(cancelEv)
                            cancelEv.recycle()
                        } else if (!draggingHorizontally) {
                            gestureDetector.onTouchEvent(event)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (draggingHorizontally) {
                        if (abs(dx) > swipeThreshold) {
                            performHorizontalSwipeAction(dx)
                        }
                        SpringAnimation(v, DynamicAnimation.TRANSLATION_X, 0f).apply {
                            spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                            spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
                        }.start()
                    } else if (settings.doubleTapPlayPause) {
                        gestureDetector.onTouchEvent(event)
                    } else if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                        toggleExpandedCard()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (settings.doubleTapPlayPause) {
                        gestureDetector.onTouchEvent(event)
                    }
                    SpringAnimation(v, DynamicAnimation.TRANSLATION_X, 0f).apply {
                        spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                        spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
                    }.start()
                    true
                }

                else -> false
            }
        }
    }

    private fun performDoubleTapPlayPause() {
        val ctrl = MediaSessionStateHolder.activeController ?: return
        val state = ctrl.playbackState?.state
        val willPlay = state != PlaybackState.STATE_PLAYING && state != PlaybackState.STATE_BUFFERING
        HapticHelper.clockTick(pillView)
        if (willPlay) {
            ctrl.transportControls.play()
        } else {
            ctrl.transportControls.pause()
        }
    }

    private fun performHorizontalSwipeAction(dx: Float) {
        val selected = lastSelectedActivity
        if (selected != null && selected.type != LiveActivityManager.ActivityType.MEDIA) {
            // Swipe cycles between queued activities when viewing a non-media pill
            val list = lastActivities
            if (list.size > 1) {
                HapticHelper.clockTick(pillView)
                val idx = list.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
                val nextIdx = if (dx < 0f) (idx + 1) % list.size else (idx - 1 + list.size) % list.size
                LiveActivityManager.setSelectedActivityId(list[nextIdx].id)
            }
            return
        }

        val ctrl = MediaSessionStateHolder.activeController ?: return
        val controls = ctrl.transportControls
        when (settings.swipeAction) {
            PillPreferences.SWIPE_SKIP_TRACK -> {
                HapticHelper.clockTick(pillView)
                if (dx < 0f) controls.skipToNext() else controls.skipToPrevious()
            }
            PillPreferences.SWIPE_PLAY_PAUSE -> {
                val willPlay = ctrl.playbackState?.state != PlaybackState.STATE_PLAYING
                HapticHelper.toggle(pillView, willPlay)
                if (willPlay) {
                    controls.play()
                } else {
                    controls.pause()
                }
            }
            PillPreferences.SWIPE_DISABLED -> Unit
        }
    }

    private fun toggleExpandedCard() {
        HapticHelper.contextClick(pillView)
        AutoExpandController.cancelFullCardAutoDismiss()
        val existing = expandedCard
        if (existing != null && existing.isShowing) {
            existing.dismiss()
            return
        }
        MediaSessionStateHolder.refreshActiveSessions()
        val card = ExpandedMediaCard(
            context = context,
            windowToken = pillView.windowToken,
            onUserInteraction = { AutoExpandController.onUserInteractedWithExpandedCard() }
        ) {
            AutoExpandController.onExpandedCardClosed()
            if (expandedCard != null && !expandedCard!!.isShowing) {
                expandedCard = null
            }
        }
        expandedCard = card
        card.show()
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            context.resources.displayMetrics
        )

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()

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

    /**
     * Rounded pill background supporting animated dynamic fill, a 1dp gradient border
     * tinted with `vibrantAccent`, and a subtle stacked card rim when 2+ activities are active.
     */
    private class PillBackgroundDrawable(
        private var cornerRadiusPx: Float,
        private val strokeWidthPx: Float
    ) : Drawable() {

        private var fillColor: Int = 0xEA161820.toInt()
        private var borderAccentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        private var stackFillColor: Int = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)
        private var stackCount: Int = 1
        private var lastBoundsW = -1
        private var lastBoundsH = -1
        private var shaderDirty = true

        private val rect = RectF()
        private val stackRect = RectF()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }
        private val stackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val stackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }

        fun setCornerRadius(radiusPx: Float) {
            if (cornerRadiusPx == radiusPx) return
            cornerRadiusPx = radiusPx
            invalidateSelf()
        }

        fun setStackCount(count: Int) {
            val normalized = count.coerceAtLeast(1)
            if (stackCount == normalized) return
            stackCount = normalized
            shaderDirty = true
            invalidateSelf()
        }

        fun setColors(
            fill: Int,
            borderAccent: Int,
            stackFill: Int = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)
        ) {
            var changed = false
            if (fillColor != fill) {
                fillColor = fill
                changed = true
            }
            if (borderAccentColor != borderAccent) {
                borderAccentColor = borderAccent
                shaderDirty = true
                changed = true
            }
            if (stackFillColor != stackFill) {
                stackFillColor = stackFill
                changed = true
            }
            if (changed) invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return

            val stackOffset = if (stackCount >= 2) strokeWidthPx * 3.2f else 0f
            val frontRight = (b.right - stackOffset - strokeWidthPx * 0.5f).coerceAtLeast(b.left + 4f)

            if (b.width() != lastBoundsW || b.height() != lastBoundsH || shaderDirty) {
                lastBoundsW = b.width()
                lastBoundsH = b.height()
                shaderDirty = false
                strokePaint.shader = LinearGradient(
                    b.left.toFloat(),
                    b.top.toFloat(),
                    frontRight,
                    b.bottom.toFloat(),
                    intArrayOf(
                        ColorExtractor.withAlpha(borderAccentColor, 185),
                        ColorExtractor.withAlpha(borderAccentColor, 55),
                        ColorExtractor.withAlpha(borderAccentColor, 145)
                    ),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                )
            }

            if (stackCount >= 2) {
                val halfStroke = strokeWidthPx * 0.5f
                val insetY = strokeWidthPx * 1.4f
                stackRect.set(
                    b.left + stackOffset * 1.2f,
                    b.top + insetY,
                    b.right - halfStroke,
                    b.bottom - insetY
                )
                stackFillPaint.color = stackFillColor
                stackStrokePaint.color = ColorExtractor.withAlpha(borderAccentColor, 115)
                canvas.drawRoundRect(stackRect, cornerRadiusPx, cornerRadiusPx, stackFillPaint)
                canvas.drawRoundRect(stackRect, cornerRadiusPx, cornerRadiusPx, stackStrokePaint)
            }

            val halfStroke = strokeWidthPx * 0.5f
            rect.set(
                b.left + halfStroke,
                b.top + halfStroke,
                frontRight,
                b.bottom - halfStroke
            )

            fillPaint.color = fillColor
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            strokePaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Compact 3-bar equalizer indicator inside the status bar pill, tinted with `vibrantAccent`.
     */
    private class MiniEqualizerView(context: Context) : View(context) {

        var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var isPlaying: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                ensureLoop()
            }

        var waveSpeed: Float = PillPreferences.DEFAULT_WAVE_SPEED
            set(value) {
                field = value.coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
            }

        private var activeLevel = 0f
        private var timeSec = 0f
        private var lastUptimeMs = 0L
        private var loopScheduled = false

        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val barRect = RectF()

        private val frameRunnable = object : Runnable {
            override fun run() {
                loopScheduled = false
                if (!isAttachedToWindow) return

                val now = SystemClock.uptimeMillis()
                val dtSec = if (lastUptimeMs == 0L) {
                    0.016f
                } else {
                    ((now - lastUptimeMs).coerceIn(1L, 64L)) / 1000f
                }
                lastUptimeMs = now

                val target = if (isPlaying) 1f else 0f
                val diff = target - activeLevel
                if (abs(diff) > 0.005f) {
                    val step = dtSec / 0.25f
                    activeLevel = if (diff > 0f) {
                        (activeLevel + step).coerceAtMost(1f)
                    } else {
                        (activeLevel - step).coerceAtLeast(0f)
                    }
                } else {
                    activeLevel = target
                }

                if (activeLevel > 0.005f) {
                    timeSec += dtSec * waveSpeed * (0.4f + 0.6f * activeLevel)
                }

                invalidate()

                if (isPlaying || abs(target - activeLevel) > 0.005f) {
                    scheduleNext()
                } else {
                    lastUptimeMs = 0L
                }
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            activeLevel = if (isPlaying) 1f else 0f
            ensureLoop()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(frameRunnable)
            loopScheduled = false
            lastUptimeMs = 0L
            super.onDetachedFromWindow()
        }

        private fun ensureLoop() {
            if (!isAttachedToWindow) return
            val target = if (isPlaying) 1f else 0f
            if ((isPlaying || abs(target - activeLevel) > 0.005f) && !loopScheduled) {
                if (lastUptimeMs == 0L) {
                    lastUptimeMs = SystemClock.uptimeMillis()
                }
                scheduleNext()
            }
        }

        private fun scheduleNext() {
            if (loopScheduled) return
            loopScheduled = true
            postOnAnimation(frameRunnable)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val barCount = 3
            val barW = dpF(2.2f)
            val gap = ((w - barCount * barW) / (barCount - 1)).coerceAtLeast(dpF(1f))
            val radius = barW / 2f
            val minH = dpF(2.8f)
            val maxH = (h - dpF(1f)).coerceAtLeast(minH + 1f)

            val alpha = (165 + (90 * activeLevel).toInt()).coerceIn(0, 255)
            barPaint.color = ColorExtractor.withAlpha(accentColor, alpha)

            val phases = floatArrayOf(0f, 1.9f, 3.5f)
            val freqs = floatArrayOf(5.8f, 7.2f, 4.9f)
            val centerY = h / 2f

            for (i in 0 until barCount) {
                val left = i * (barW + gap)
                val norm = (sin(timeSec * freqs[i] + phases[i]) + 1f) * 0.5f
                val barH = minH + (maxH - minH) * norm * activeLevel
                barRect.set(left, centerY - barH / 2f, left + barW, centerY + barH / 2f)
                canvas.drawRoundRect(barRect, radius, radius, barPaint)
            }
        }

        private fun dpF(value: Float): Float =
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                resources.displayMetrics
            )
    }

    private class MaxWidthLinearLayout(context: Context) : LinearLayout(context) {
        var maxWidthPx: Int = 0
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedWidthSpec = if (maxWidthPx > 0) {
                val mode = MeasureSpec.getMode(widthMeasureSpec)
                val size = MeasureSpec.getSize(widthMeasureSpec)
                if (mode == MeasureSpec.UNSPECIFIED) {
                    MeasureSpec.makeMeasureSpec(maxWidthPx, MeasureSpec.AT_MOST)
                } else {
                    MeasureSpec.makeMeasureSpec(size.coerceAtMost(maxWidthPx), mode)
                }
            } else {
                widthMeasureSpec
            }
            super.onMeasure(cappedWidthSpec, heightMeasureSpec)
        }
    }

    companion object {
        private const val PILL_TAG = "side_media_pill_view"

        @Volatile
        private var activeController: StatusBarMediaPillController? = null

        fun onKeyguardStateChanged() {
            Handler(Looper.getMainLooper()).post {
                val ctrl = activeController ?: return@post
                ctrl.renderSelectedActivity(ctrl.lastActivities, ctrl.lastSelectedActivity)
            }
        }

        fun attachIfNeeded(statusBarView: ViewGroup) {
            if (statusBarView.findViewWithTag<View>(PILL_TAG) != null) return

            val ctx = statusBarView.context
            val res = ctx.resources
            val clockId = res.getIdentifier("clock", "id", ModuleMain.SYSTEM_UI_PACKAGE)
            val clockView = if (clockId != 0) statusBarView.findViewById<View>(clockId) else null

            val container: ViewGroup? = (clockView?.parent as? ViewGroup) ?: run {
                val startSideId = res.getIdentifier(
                    "status_bar_start_side_except_heads_up",
                    "id",
                    ModuleMain.SYSTEM_UI_PACKAGE
                )
                val leftSideId = res.getIdentifier(
                    "status_bar_left_side",
                    "id",
                    ModuleMain.SYSTEM_UI_PACKAGE
                )
                (if (startSideId != 0) statusBarView.findViewById<ViewGroup>(startSideId) else null)
                    ?: (if (leftSideId != 0) statusBarView.findViewById<ViewGroup>(leftSideId) else null)
            }

            if (container == null) {
                Log.w(ModuleMain.TAG, "Could not locate status bar left container or clock")
                return
            }

            val dp = { v: Int ->
                TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    v.toFloat(),
                    res.displayMetrics
                ).toInt()
            }
            val dpF = { v: Float ->
                TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    v,
                    res.displayMetrics
                )
            }

            val initScale = PillPreferences.current.statusBarPillScalePct / 100f
            val initHeightDp = PillPreferences.current.statusBarPillHeightDp
            val initArtSizePx = dpF(16f * initScale).toInt().coerceIn(dp(10), (dp(initHeightDp) - dp(2)).coerceAtLeast(dp(10)))

            val pillBg = PillBackgroundDrawable(
                cornerRadiusPx = dpF(PillPreferences.current.cornerRadiusDp.toFloat()),
                strokeWidthPx = dpF(1f).coerceAtLeast(1f)
            )

            val pill = MaxWidthLinearLayout(ctx).apply {
                tag = PILL_TAG
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
                maxWidthPx = dp(PillPreferences.current.maxWidthDp)
                setPaddingRelative(
                    dpF(5f * initScale).toInt(),
                    if (initHeightDp <= 22) dp(1) else dp(2),
                    dpF(7f * initScale).toInt(),
                    if (initHeightDp <= 22) dp(1) else dp(2)
                )
                background = pillBg
            }

            val artView = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
            }
            pill.addView(artView, LinearLayout.LayoutParams(initArtSizePx, initArtSizePx))

            val titleView = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * initScale)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxWidth = dp(PillPreferences.DEFAULT_MAX_WIDTH_DP - 50)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
                setPadding(dpF(5f * initScale).toInt(), 0, dpF(5f * initScale).toInt(), 0)
            }
            pill.addView(
                titleView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val eqView = MiniEqualizerView(ctx)
            pill.addView(
                eqView,
                LinearLayout.LayoutParams(
                    dpF(11f * initScale).toInt().coerceAtLeast(dp(7)),
                    dpF(12f * initScale).toInt().coerceAtLeast(dp(8))
                )
            )

            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(initHeightDp)
            ).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(6)
                marginEnd = dp(4)
            }

            val insertIndex = if (clockView != null && clockView.parent === container) {
                container.indexOfChild(clockView) + 1
            } else {
                0
            }

            container.addView(pill, insertIndex, lp)
            Log.i(ModuleMain.TAG, "Injected SideMediaPill at index $insertIndex in ${container.javaClass.simpleName}")
            activeController = StatusBarMediaPillController(
                ctx,
                statusBarView,
                container,
                pill,
                pillBg,
                artView,
                titleView,
                eqView
            )
        }
    }
}
