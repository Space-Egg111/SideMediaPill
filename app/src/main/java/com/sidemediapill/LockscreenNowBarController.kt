package com.sidemediapill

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
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.Transition
import android.transition.TransitionManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnAttach
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.lang.reflect.Method
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Renders and manages a compact, centered `38dp` single-line frosted glass Lockscreen Now Bar
 * pill inside SystemUI's `NotificationShadeWindowView` (`Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL`).
 * Visible only while on the lockscreen (`isKeyguardLocked && !isKeyguardOccluded`) and hides
 * immediately upon unlock.
 */
class LockscreenNowBarController private constructor(
    private val context: Context,
    private val shadeRootView: ViewGroup,
    private val lockscreenHost: FrameLayout,
    private val pillContainer: MaxWidthFrameLayout,
    private val contentRow: LinearLayout,
    private val artView: ImageView,
    private val titleView: TextView,
    private val readoutView: TextView,
    private val equalizerView: LockscreenEqualizerView,
    private val stackCountView: TextView,
    private val glassOverlay: View,
    private val frostedSheenDrawable: GradientDrawable,
    private val specularBorderDrawable: Material3ThemeHelper.SpecularGlassBorderDrawable
) : LiveActivityManager.Listener, PillPreferences.Listener, LyricsRepository.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

    private var expandedCard: ExpandedMediaCard? = null
    private var settings: PillPreferences.Snapshot = PillPreferences.current
    private var currentActivities: List<LiveActivityManager.LiveActivity> = emptyList()
    private var currentSelected: LiveActivityManager.LiveActivity? = null

    private var backgroundBlurDrawable: Drawable? = null
    private var fallbackGlassDrawable: GradientDrawable? = null
    private var blurSetRadiusMethod: Method? = null
    private var blurSetColorMethod: Method? = null
    private var viewSetBackgroundBlurRadiusMethod: Method? = null
    private var usingPlatformBlurDrawable = false
    private var crossWindowBlurEnabled = false
    private var blurEnabledListener: Any? = null
    private var lastAppliedBlurRadius = -1
    private var lastAppliedFrostColor = 0

    private var lastActivityId: String? = null
    private var lastTrackIdentity: String? = null
    private var lastDisplayKey: String? = null
    private var currentPillLyricLine: String? = LyricsRepository.currentActivePillLine
    private var isLockscreenVisible = false
    private var receiverRegistered = false
    private var lastSyncedWidthPx = -1
    private var lastSyncedHeightPx = -1
    private var boundsSyncPreDrawActive = false

    private val boundsSyncPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        val w = pillContainer.width
        val h = pillContainer.height
        if (w > 0 && h > 0 && (w != lastSyncedWidthPx || h != lastSyncedHeightPx)) {
            syncPillVisualBounds(w, h)
        }
        true
    }

    private val keyguardStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            evaluateLockscreenState()
            StatusBarMediaPillController.onKeyguardStateChanged()
        }
    }

    private val timerTickRunnable = object : Runnable {
        override fun run() {
            val active = currentSelected ?: return
            if (!isLockscreenVisible || active.type == LiveActivityManager.ActivityType.MEDIA || !active.hasLiveTimer()) {
                return
            }
            val readout = active.formatCompactReadout()
            val prevText = readoutView.text?.toString()
            if (prevText != readout) {
                if (prevText != null && prevText.length != readout.length) {
                    beginPillBoundsTransition()
                }
                readoutView.text = readout
                updateTitleMaxWidth(computeUserMaxPillWidthPx(settings))
            }
            if (active.hasLiveTimer() && pillContainer.isAttachedToWindow) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    init {
        crossWindowBlurEnabled = isSystemCrossWindowBlurEnabled()
        setupTouchInteractions()
        applyLayoutPreferences(settings)

        pillContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (newW > 0 && newH > 0 && (newW != oldW || newH != oldH || newW != lastSyncedWidthPx || newH != lastSyncedHeightPx)) {
                syncPillVisualBounds(newW, newH)
            }
        }

        pillContainer.doOnAttach { root ->
            setupPillBlur(root)
        }

        pillContainer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                registerReceiversAndListeners()
                LiveActivityManager.init(context)
                LiveActivityManager.addListener(this@LockscreenNowBarController, notifyImmediately = true)
                PillPreferences.addListener(this@LockscreenNowBarController, notifyImmediately = true)
                LyricsRepository.addListener(this@LockscreenNowBarController, notifyImmediately = true)
                evaluateLockscreenState()
            }

            override fun onViewDetachedFromWindow(v: View) {
                mainHandler.removeCallbacks(timerTickRunnable)
                setBoundsSyncPreDrawActive(false)
                TransitionManager.endTransitions(lockscreenHost)
                unregisterReceiversAndListeners()
                LiveActivityManager.removeListener(this@LockscreenNowBarController)
                PillPreferences.removeListener(this@LockscreenNowBarController)
                LyricsRepository.removeListener(this@LockscreenNowBarController)
                expandedCard?.dismissImmediate()
                expandedCard = null
            }
        })

        if (pillContainer.isAttachedToWindow) {
            registerReceiversAndListeners()
            LiveActivityManager.init(context)
            LiveActivityManager.addListener(this, notifyImmediately = true)
            PillPreferences.addListener(this, notifyImmediately = true)
            LyricsRepository.addListener(this, notifyImmediately = true)
            evaluateLockscreenState()
        }
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        settings = snapshot
        beginPillBoundsTransition()
        applyLayoutPreferences(snapshot)
        renderCurrentState(animateBounds = false)
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        currentActivities = activities
        currentSelected = selectedActivity
        renderCurrentState(animateBounds = true)
    }

    override fun onLyricsUpdated(
        trackKey: String?,
        lines: List<LyricsRepository.LyricLine>,
        activeLine: String?
    ) {
        currentPillLyricLine = LyricsRepository.currentActivePillLine
        val active = currentSelected ?: return
        if (active.type != LiveActivityManager.ActivityType.MEDIA) return
        if (isLockscreenVisible) {
            renderCurrentState(animateBounds = true)
        }
    }

    private fun canShowSyncedLyrics(activity: LiveActivityManager.LiveActivity): Boolean {
        return settings.enabled &&
            settings.lockscreenPillEnabled &&
            settings.showSyncedLyrics &&
            isLockscreenVisible &&
            activity.type == LiveActivityManager.ActivityType.MEDIA &&
            activity.isPlaying &&
            LyricsRepository.hasLyrics()
    }

    fun evaluateLockscreenState() {
        val prev = isLockscreenVisible
        val next = computeIsOnLockscreen()
        isLockscreenVisible = next
        if (prev != next) {
            if (!next) {
                expandedCard?.dismissImmediate()
                expandedCard = null
            }
            renderCurrentState(animateBounds = false)
        } else if (!next && pillContainer.visibility != View.GONE) {
            setBoundsSyncPreDrawActive(false)
            TransitionManager.endTransitions(lockscreenHost)
            pillContainer.visibility = View.GONE
            lockscreenHost.visibility = View.GONE
        }
    }

    private fun computeIsOnLockscreen(): Boolean {
        val kmLocked = keyguardManager?.isKeyguardLocked == true
        if (!kmLocked) return false

        val ksc = keyguardStateControllerRef
        if (ksc != null) {
            val showing = invokeBooleanMethod(ksc, "isShowing") ?: true
            val occluded = invokeBooleanMethod(ksc, "isOccluded") ?: false
            val goingAway = invokeBooleanMethod(ksc, "isKeyguardGoingAway") ?: false
            val fadingAway = invokeBooleanMethod(ksc, "isKeyguardFadingAway") ?: false
            return showing && !occluded && !goingAway && !fadingAway
        }
        return true
    }

    private fun computeUserMaxPillWidthPx(snapshot: PillPreferences.Snapshot = settings): Int {
        val screenMaxPx = (context.resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(160))
        return dp(snapshot.lockscreenPillMaxWidthDp).coerceAtMost(screenMaxPx)
    }

    private fun applyLayoutPreferences(snapshot: PillPreferences.Snapshot) {
        val hostLp = lockscreenHost.layoutParams as? FrameLayout.LayoutParams
        val desiredBottom = dp(snapshot.lockscreenBottomOffsetDp)
        if (hostLp != null && hostLp.bottomMargin != desiredBottom) {
            hostLp.bottomMargin = desiredBottom
            lockscreenHost.layoutParams = hostLp
        }

        val desiredHeightPx = dp(snapshot.lockscreenPillHeightDp)
        (pillContainer.layoutParams as? FrameLayout.LayoutParams)?.let { pillLp ->
            if (pillLp.height != desiredHeightPx) {
                pillLp.height = desiredHeightPx
                pillContainer.layoutParams = pillLp
            }
        }

        val artSizePx = dp((snapshot.lockscreenPillHeightDp * 0.58f).roundToInt().coerceIn(18, 28))
        (artView.layoutParams as? LinearLayout.LayoutParams)?.let { artLp ->
            if (artLp.width != artSizePx || artLp.height != artSizePx) {
                artLp.width = artSizePx
                artLp.height = artSizePx
                artView.layoutParams = artLp
            }
        }

        val vertPad = if (snapshot.lockscreenPillHeightDp <= 34) dp(3) else dp(4)
        if (contentRow.paddingTop != vertPad || contentRow.paddingBottom != vertPad) {
            contentRow.setPaddingRelative(dp(10), vertPad, dp(10), vertPad)
        }

        val cornerRadiusPx = dpF(snapshot.lockscreenPillHeightDp / 2f)
        frostedSheenDrawable.cornerRadius = cornerRadiusPx
        specularBorderDrawable.setCornerRadius(cornerRadiusPx)
        fallbackGlassDrawable?.cornerRadius = cornerRadiusPx
        backgroundBlurDrawable?.let { invokeBlurCornerRadius(it, cornerRadiusPx) }
        pillContainer.invalidateOutline()
        glassOverlay.invalidateOutline()

        val userMaxPillWidthPx = computeUserMaxPillWidthPx(snapshot)
        pillContainer.maxWidthPx = userMaxPillWidthPx
        (contentRow.layoutParams as? FrameLayout.LayoutParams)?.let { rowLp ->
            if (rowLp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                rowLp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                contentRow.layoutParams = rowLp
            }
        }
        updateTitleMaxWidth(userMaxPillWidthPx)

        equalizerView.waveSpeed = snapshot.waveSpeed

        if (snapshot.showMarqueeTitle) {
            titleView.ellipsize = TextUtils.TruncateAt.MARQUEE
            titleView.marqueeRepeatLimit = -1
            titleView.isSelected = true
        } else {
            titleView.ellipsize = TextUtils.TruncateAt.END
            titleView.isSelected = false
        }
        pillContainer.requestLayout()
    }

    private fun updateChildMargins() {
        val orderedChildren = arrayOf(artView, titleView, readoutView, equalizerView, stackCountView)
        var prevVisible: View? = null
        for (child in orderedChildren) {
            if (child.visibility != View.VISIBLE) continue
            val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            val desiredMarginStart = when {
                prevVisible == null -> 0
                prevVisible === artView -> dp(8)
                else -> dp(6)
            }
            if (lp.marginStart != desiredMarginStart || lp.marginEnd != 0) {
                lp.marginStart = desiredMarginStart
                lp.marginEnd = 0
                child.layoutParams = lp
            }
            prevVisible = child
        }
    }

    private fun measureWrapWidth(view: View): Int {
        if (view.visibility != View.VISIBLE) return 0
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(spec, spec)
        return view.measuredWidth
    }

    private fun updateTitleMaxWidth(userMaxPillWidthPx: Int) {
        val horizontalPaddings = contentRow.paddingStart + contentRow.paddingEnd
        val iconWidth = if (artView.visibility == View.VISIBLE) {
            val artLp = artView.layoutParams as? ViewGroup.MarginLayoutParams
            val w = artLp?.width?.takeIf { it > 0 } ?: dp(22)
            val gapAfterArt = if (titleView.visibility == View.VISIBLE) {
                (titleView.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: dp(8)
            } else {
                0
            }
            w + gapAfterArt
        } else {
            0
        }
        val equalizerWidth = if (equalizerView.visibility == View.VISIBLE) {
            val eqLp = equalizerView.layoutParams as? ViewGroup.MarginLayoutParams
            val w = eqLp?.width?.takeIf { it > 0 } ?: dp(12)
            w + (eqLp?.marginStart ?: 0)
        } else {
            0
        }
        val readoutWidth = if (readoutView.visibility == View.VISIBLE) {
            val readoutLp = readoutView.layoutParams as? ViewGroup.MarginLayoutParams
            measureWrapWidth(readoutView) + (readoutLp?.marginStart ?: 0)
        } else {
            0
        }
        val stackBadgeWidth = if (stackCountView.visibility == View.VISIBLE) {
            val stackLp = stackCountView.layoutParams as? ViewGroup.MarginLayoutParams
            measureWrapWidth(stackCountView) + (stackLp?.marginStart ?: 0)
        } else {
            0
        }

        val availableTextWidth = (userMaxPillWidthPx -
            iconWidth -
            equalizerWidth -
            readoutWidth -
            stackBadgeWidth -
            horizontalPaddings).coerceAtLeast(dp(48))

        if (titleView.maxWidth != availableTextWidth) {
            titleView.maxWidth = availableTextWidth
        }
        val titleLp = titleView.layoutParams as? LinearLayout.LayoutParams
        if (titleLp != null && titleLp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
            titleLp.width = ViewGroup.LayoutParams.WRAP_CONTENT
            titleView.layoutParams = titleLp
        }
    }

    private fun isGenericTimerTitle(title: String): Boolean {
        return title.equals("Stopwatch", ignoreCase = true) ||
            title.equals("Timer", ignoreCase = true) ||
            title.equals("Clock", ignoreCase = true)
    }

    private fun renderCurrentState(animateBounds: Boolean = true) {
        mainHandler.removeCallbacks(timerTickRunnable)
        val selected = currentSelected
        val shouldShow = settings.enabled &&
            settings.lockscreenPillEnabled &&
            isLockscreenVisible &&
            selected != null

        if (!shouldShow || selected == null) {
            setBoundsSyncPreDrawActive(false)
            TransitionManager.endTransitions(lockscreenHost)
            if (pillContainer.visibility != View.GONE) {
                pillContainer.animate().cancel()
                pillContainer.visibility = View.GONE
            }
            if (lockscreenHost.visibility != View.GONE) {
                lockscreenHost.visibility = View.GONE
            }
            equalizerView.isPlaying = false
            lastActivityId = null
            lastTrackIdentity = null
            lastDisplayKey = null
            return
        }

        val becomingVisible = pillContainer.visibility != View.VISIBLE
        if (lockscreenHost.visibility != View.VISIBLE) {
            lockscreenHost.visibility = View.VISIBLE
        }
        if (becomingVisible) {
            pillContainer.alpha = 0f
            pillContainer.translationY = dp(8).toFloat()
            pillContainer.visibility = View.VISIBLE
            lockscreenHost.bringToFront()
            pillContainer.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()
        } else {
            lockscreenHost.bringToFront()
            if (animateBounds) {
                beginPillBoundsTransition()
            }
        }

        updateGlassStyling(selected)

        val iconSizePx = dp((settings.lockscreenPillHeightDp * 0.58f).roundToInt().coerceIn(18, 28))
        val iconBitmap = when {
            selected.type == LiveActivityManager.ActivityType.MEDIA && selected.mediaArt != null ->
                Bitmap.createScaledBitmap(selected.mediaArt, iconSizePx, iconSizePx, true)
            selected.appIcon != null ->
                Bitmap.createScaledBitmap(selected.appIcon, iconSizePx, iconSizePx, true)
            else ->
                createFallbackIconBitmap(iconSizePx, selected)
        }

        val isNav = selected.type == LiveActivityManager.ActivityType.NAVIGATION
        artView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (isNav) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpF(6f))
                } else {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
        }
        artView.invalidateOutline()
        artView.visibility = if (settings.showAlbumArt) View.VISIBLE else View.GONE

        val readout = when (selected.type) {
            LiveActivityManager.ActivityType.MEDIA,
            LiveActivityManager.ActivityType.NAVIGATION -> ""
            LiveActivityManager.ActivityType.BLUETOOTH_AUDIO ->
                if (selected.bluetoothBatteryPercent in 0..100) "${selected.bluetoothBatteryPercent}%" else ""
            LiveActivityManager.ActivityType.CHARGING ->
                if (selected.chargingBatteryPercent in 0..100) "${selected.chargingBatteryPercent}%" else ""
            else -> selected.formatCompactReadout()
        }

        if (selected.type == LiveActivityManager.ActivityType.MEDIA) {
            equalizerView.visibility = View.VISIBLE
            equalizerView.isPlaying = selected.isPlaying
            equalizerView.accentColor = if (settings.dynamicColors) {
                selected.vibrantAccent
            } else {
                Material3ThemeHelper.getPalette(context).accent1_200
            }
            readoutView.visibility = View.GONE
        } else {
            equalizerView.isPlaying = false
            equalizerView.visibility = View.GONE
            if (readout.isNotBlank()) {
                readoutView.visibility = View.VISIBLE
                readoutView.text = readout
                readoutView.setTextColor(
                    if (settings.dynamicColors) selected.vibrantAccent
                    else Material3ThemeHelper.getPalette(context).accent1_200
                )
            } else {
                readoutView.visibility = View.GONE
            }
            if (selected.hasLiveTimer()) {
                mainHandler.postDelayed(timerTickRunnable, 1000L)
            }
        }

        if (currentActivities.size >= 2) {
            stackCountView.visibility = View.VISIBLE
            stackCountView.text = "+${currentActivities.size - 1}"
        } else {
            stackCountView.visibility = View.GONE
        }

        val pillTitle: String
        val trackIdentity: String
        if (selected.type == LiveActivityManager.ActivityType.MEDIA) {
            val activeLyric = if (canShowSyncedLyrics(selected)) {
                val pos = LyricsRepository.computePlaybackPositionMs(selected.playbackState)
                LyricsRepository.getPillLineAt(pos) ?: currentPillLyricLine.takeIf { pos >= 3000L && LyricsRepository.getPillLineAt(pos) != null }
            } else {
                null
            }
            pillTitle = if (!activeLyric.isNullOrBlank()) activeLyric else selected.title
            trackIdentity = "media:${selected.title}:${selected.subtitle}"
        } else {
            pillTitle = when {
                isNav -> selected.shortPillText.ifBlank { selected.title }
                selected.type == LiveActivityManager.ActivityType.HOTSPOT ->
                    if (selected.hotspotClientCount > 0) "Hotspot (${selected.hotspotClientCount})" else "Hotspot"
                selected.type == LiveActivityManager.ActivityType.TIMER_STOPWATCH &&
                    readout.isNotBlank() &&
                    isGenericTimerTitle(selected.title) -> ""
                else -> selected.title
            }
            trackIdentity = "act:${selected.id}"
        }
        titleView.visibility = if (pillTitle.isNotBlank()) View.VISIBLE else View.GONE

        updateChildMargins()
        val userMaxPillWidthPx = computeUserMaxPillWidthPx(settings)
        pillContainer.maxWidthPx = userMaxPillWidthPx
        updateTitleMaxWidth(userMaxPillWidthPx)

        val displayKey = "${selected.id}:$pillTitle"
        val trackChanged = lastActivityId != null && (lastActivityId != selected.id || lastTrackIdentity != trackIdentity)
        val textChanged = lastDisplayKey != null && lastDisplayKey != displayKey
        when {
            trackChanged -> crossfadePillContent(pillTitle, iconBitmap)
            textChanged -> {
                crossfadeTitleOnly(pillTitle)
                artView.setImageBitmap(iconBitmap)
            }
            else -> {
                if (titleView.text?.toString() != pillTitle) {
                    titleView.text = pillTitle
                }
                if (titleView.isSelected != settings.showMarqueeTitle) {
                    titleView.isSelected = settings.showMarqueeTitle
                }
                artView.setImageBitmap(iconBitmap)
            }
        }

        lastActivityId = selected.id
        lastTrackIdentity = trackIdentity
        lastDisplayKey = displayKey
    }

    private fun updateGlassStyling(activity: LiveActivityManager.LiveActivity) {
        val palette = Material3ThemeHelper.getPalette(context)
        val extraTint = if (settings.dynamicColors) activity.dominantColor else null
        val blurActive = isBlurActive()
        val targetBlur = if (blurActive) settings.glassBlurRadiusPx.coerceAtLeast(60) else 0
        val frostColor = Material3ThemeHelper.computeExpandedGlassBaseColor(
            palette = palette,
            tintStrengthPercent = settings.m3TintStrength,
            blurActive = blurActive,
            extraTintColor = extraTint,
            extraTintRatio = if (extraTint != null) 0.24f else 0f
        )

        val borderAccent = if (settings.dynamicColors) {
            activity.vibrantAccent
        } else {
            palette.accent1_100
        }
        specularBorderDrawable.setAccentColor(borderAccent)
        frostedSheenDrawable.alpha = 255
        updatePillBlur(targetBlur, frostColor)
    }

    private fun setupPillBlur(root: View) {
        val cornerRadiusPx = dpF(settings.lockscreenPillHeightDp / 2f)
        val blurActive = isBlurActive()
        val initialBlur = if (blurActive) settings.glassBlurRadiusPx.coerceAtLeast(60) else 0
        val palette = Material3ThemeHelper.getPalette(context)
        val initialColor = Material3ThemeHelper.computeExpandedGlassBaseColor(
            palette = palette,
            tintStrengthPercent = settings.m3TintStrength,
            blurActive = blurActive
        )

        root.clipToOutline = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val viewRootImpl = View::class.java.getMethod("getViewRootImpl").invoke(root)
                if (viewRootImpl != null) {
                    val createMethod = viewRootImpl.javaClass.getMethod("createBackgroundBlurDrawable")
                    val blurDrawable = createMethod.invoke(viewRootImpl) as? Drawable
                    if (blurDrawable != null) {
                        val setBlurRadius = blurDrawable.javaClass.getMethod(
                            "setBlurRadius",
                            Int::class.javaPrimitiveType
                        )
                        val setColor = blurDrawable.javaClass.getMethod(
                            "setColor",
                            Int::class.javaPrimitiveType
                        )
                        setBlurRadius.invoke(blurDrawable, initialBlur)
                        invokeBlurCornerRadius(blurDrawable, cornerRadiusPx)
                        setColor.invoke(blurDrawable, initialColor)

                        backgroundBlurDrawable = blurDrawable
                        fallbackGlassDrawable = null
                        blurSetRadiusMethod = setBlurRadius
                        blurSetColorMethod = setColor
                        usingPlatformBlurDrawable = true
                        lastAppliedBlurRadius = initialBlur
                        lastAppliedFrostColor = initialColor
                        root.background = blurDrawable
                        syncPillVisualBounds(root.width, root.height)
                        root.invalidate()
                        return
                    }
                }
            } catch (t: Throwable) {
                Log.w(ModuleMain.TAG, "Lockscreen pill BackgroundBlurDrawable unavailable: ${t.message}")
            }
        }

        usingPlatformBlurDrawable = false
        val fallback = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(initialColor)
        }
        fallbackGlassDrawable = fallback
        root.background = fallback

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val method = View::class.java.getMethod(
                    "setBackgroundBlurRadius",
                    Int::class.javaPrimitiveType
                )
                viewSetBackgroundBlurRadiusMethod = method
                method.invoke(root, initialBlur)
            } catch (_: Throwable) {
            }
        }
        lastAppliedBlurRadius = initialBlur
        lastAppliedFrostColor = initialColor
        syncPillVisualBounds(root.width, root.height)
    }

    private fun syncPillVisualBounds(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        lastSyncedWidthPx = widthPx
        lastSyncedHeightPx = heightPx

        backgroundBlurDrawable?.let { blur ->
            blur.setBounds(0, 0, widthPx, heightPx)
            blur.invalidateSelf()
        }
        fallbackGlassDrawable?.let { fallback ->
            fallback.setBounds(0, 0, widthPx, heightPx)
            fallback.invalidateSelf()
        }

        val overlayW = glassOverlay.width.takeIf { it > 0 } ?: widthPx
        val overlayH = glassOverlay.height.takeIf { it > 0 } ?: heightPx
        frostedSheenDrawable.setBounds(0, 0, overlayW, overlayH)
        frostedSheenDrawable.invalidateSelf()
        specularBorderDrawable.setBounds(0, 0, overlayW, overlayH)
        specularBorderDrawable.invalidateSelf()
        glassOverlay.background?.let { bg ->
            bg.setBounds(0, 0, overlayW, overlayH)
            bg.invalidateSelf()
        }

        pillContainer.invalidateOutline()
        glassOverlay.invalidateOutline()
        pillContainer.invalidate()
        glassOverlay.invalidate()
    }

    private fun setBoundsSyncPreDrawActive(active: Boolean) {
        if (boundsSyncPreDrawActive == active) return
        val vto = pillContainer.viewTreeObserver
        if (active) {
            if (vto.isAlive) {
                vto.addOnPreDrawListener(boundsSyncPreDrawListener)
                boundsSyncPreDrawActive = true
            }
        } else {
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(boundsSyncPreDrawListener)
            }
            boundsSyncPreDrawActive = false
        }
    }

    private fun beginPillBoundsTransition() {
        if (!lockscreenHost.isLaidOut || pillContainer.visibility != View.VISIBLE) return
        try {
            TransitionManager.endTransitions(lockscreenHost)
            val transition = ChangeBounds().apply {
                duration = 200L
                addListener(object : Transition.TransitionListener {
                    override fun onTransitionStart(transition: Transition) {
                        setBoundsSyncPreDrawActive(true)
                    }

                    override fun onTransitionEnd(transition: Transition) {
                        setBoundsSyncPreDrawActive(false)
                        syncPillVisualBounds(pillContainer.width, pillContainer.height)
                    }

                    override fun onTransitionCancel(transition: Transition) {
                        setBoundsSyncPreDrawActive(false)
                        syncPillVisualBounds(pillContainer.width, pillContainer.height)
                    }

                    override fun onTransitionPause(transition: Transition) {}

                    override fun onTransitionResume(transition: Transition) {}
                })
            }
            TransitionManager.beginDelayedTransition(lockscreenHost, transition)
        } catch (_: Throwable) {
        }
    }

    private fun updatePillBlur(blurRadiusPx: Int, frostColor: Int) {
        val clamped = blurRadiusPx.coerceAtLeast(0)
        val radiusChanged = clamped != lastAppliedBlurRadius
        val colorChanged = frostColor != lastAppliedFrostColor
        if (!radiusChanged && !colorChanged) return

        if (usingPlatformBlurDrawable && backgroundBlurDrawable != null) {
            val blurDrawable = backgroundBlurDrawable!!
            try {
                if (radiusChanged) blurSetRadiusMethod?.invoke(blurDrawable, clamped)
                if (colorChanged) blurSetColorMethod?.invoke(blurDrawable, frostColor)
                blurDrawable.invalidateSelf()
                pillContainer.invalidate()
            } catch (_: Throwable) {
            }
        } else {
            if (colorChanged) {
                fallbackGlassDrawable?.setColor(frostColor)
            }
            if (radiusChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pillContainer.isAttachedToWindow) {
                try {
                    val method = viewSetBackgroundBlurRadiusMethod ?: View::class.java.getMethod(
                        "setBackgroundBlurRadius",
                        Int::class.javaPrimitiveType
                    ).also { viewSetBackgroundBlurRadiusMethod = it }
                    method.invoke(pillContainer, clamped)
                } catch (_: Throwable) {
                }
            }
            pillContainer.invalidate()
        }

        lastAppliedBlurRadius = clamped
        lastAppliedFrostColor = frostColor
    }

    private fun invokeBlurCornerRadius(blurDrawable: Drawable, radiusPx: Float) {
        try {
            blurDrawable.javaClass
                .getMethod("setCornerRadius", Float::class.javaPrimitiveType)
                .invoke(blurDrawable, radiusPx)
        } catch (_: Throwable) {
            try {
                blurDrawable.javaClass.getMethod(
                    "setCornerRadius",
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType
                ).invoke(blurDrawable, radiusPx, radiusPx, radiusPx, radiusPx)
            } catch (_: Throwable) {
            }
        }
    }

    private fun isSystemCrossWindowBlurEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            windowManager.isCrossWindowBlurEnabled
        } catch (_: Throwable) {
            false
        }
    }

    private fun isBlurActive(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            crossWindowBlurEnabled &&
            settings.glassBlurRadiusPx > 0
    }

    private fun crossfadeTitleOnly(newTitle: String) {
        val slideOffset = dp(4).toFloat()
        titleView.animate().cancel()
        titleView.text = newTitle
        titleView.isSelected = settings.showMarqueeTitle
        if (titleView.visibility == View.VISIBLE) {
            titleView.alpha = 0f
            titleView.translationY = slideOffset
            titleView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()
        } else {
            titleView.alpha = 1f
            titleView.translationY = 0f
        }
    }

    private fun crossfadePillContent(newTitle: String, newIcon: Bitmap) {
        val slideOffset = dp(4).toFloat()
        titleView.animate().cancel()
        artView.animate().cancel()

        // Apply updated text and icon immediately so ChangeBounds captures the new width synchronously
        titleView.text = newTitle
        titleView.isSelected = settings.showMarqueeTitle
        if (titleView.visibility == View.VISIBLE) {
            titleView.alpha = 0f
            titleView.translationY = slideOffset
            titleView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()
        } else {
            titleView.alpha = 1f
            titleView.translationY = 0f
        }

        artView.setImageBitmap(newIcon)
        if (artView.visibility == View.VISIBLE) {
            artView.alpha = 0f
            artView.translationY = slideOffset
            artView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()
        } else {
            artView.alpha = 1f
            artView.translationY = 0f
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchInteractions() {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val swipeThreshold = dp(26).toFloat()
        var downX = 0f
        var downY = 0f
        var draggingHorizontally = false

        pillContainer.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    downX = event.rawX
                    downY = event.rawY
                    draggingHorizontally = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!draggingHorizontally && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        draggingHorizontally = true
                    }
                    if (draggingHorizontally) {
                        v.translationX = (dx * 0.35f).coerceIn(-dp(36).toFloat(), dp(36).toFloat())
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (draggingHorizontally) {
                        if (abs(dx) > swipeThreshold) {
                            performHorizontalSwipe(dx)
                        }
                        SpringAnimation(v, DynamicAnimation.TRANSLATION_X, 0f).apply {
                            spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                            spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
                        }.start()
                    } else if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                        toggleExpandedCard()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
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

    private fun performHorizontalSwipe(dx: Float) {
        val selected = currentSelected ?: return
        val list = currentActivities
        if (selected.type == LiveActivityManager.ActivityType.MEDIA &&
            settings.swipeAction != PillPreferences.SWIPE_DISABLED
        ) {
            val ctrl = MediaSessionStateHolder.activeController
            if (ctrl != null) {
                val controls = ctrl.transportControls
                when (settings.swipeAction) {
                    PillPreferences.SWIPE_SKIP_TRACK -> {
                        HapticHelper.clockTick(pillContainer)
                        if (dx < 0f) controls.skipToNext() else controls.skipToPrevious()
                        return
                    }
                    PillPreferences.SWIPE_PLAY_PAUSE -> {
                        val willPlay = ctrl.playbackState?.state != PlaybackState.STATE_PLAYING
                        HapticHelper.toggle(pillContainer, willPlay)
                        if (willPlay) {
                            controls.play()
                        } else {
                            controls.pause()
                        }
                        return
                    }
                }
            }
        }

        if (list.size > 1) {
            HapticHelper.clockTick(pillContainer)
            val idx = list.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
            val nextIdx = if (dx < 0f) (idx + 1) % list.size else (idx - 1 + list.size) % list.size
            LiveActivityManager.setSelectedActivityId(list[nextIdx].id)
        }
    }

    private fun toggleExpandedCard() {
        HapticHelper.contextClick(pillContainer)
        val existing = expandedCard
        if (existing != null && existing.isShowing) {
            existing.dismiss()
            return
        }
        MediaSessionStateHolder.refreshActiveSessions()
        val card = ExpandedMediaCard(
            context = context,
            windowToken = pillContainer.windowToken ?: shadeRootView.windowToken,
            showWhenLocked = true,
            anchorBottom = true,
            bottomAnchorOffsetDp = settings.lockscreenBottomOffsetDp + settings.lockscreenPillHeightDp + 10
        ) {
            if (expandedCard != null && !expandedCard!!.isShowing) {
                expandedCard = null
            }
        }
        expandedCard = card
        card.show()
    }

    private fun registerReceiversAndListeners() {
        if (!receiverRegistered) {
            receiverRegistered = true
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            try {
                context.registerReceiver(keyguardStateReceiver, filter, Context.RECEIVER_EXPORTED)
            } catch (_: Throwable) {
                try {
                    context.registerReceiver(keyguardStateReceiver, filter)
                } catch (_: Throwable) {
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurEnabledListener == null) {
            try {
                val listener = Consumer<Boolean> { enabled ->
                    crossWindowBlurEnabled = enabled
                    currentSelected?.let { updateGlassStyling(it) }
                }
                blurEnabledListener = listener
                windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
            } catch (_: Throwable) {
                blurEnabledListener = null
            }
        }
    }

    private fun unregisterReceiversAndListeners() {
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                context.unregisterReceiver(keyguardStateReceiver)
            } catch (_: Throwable) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = blurEnabledListener as? Consumer<Boolean> ?: return
            try {
                windowManager.removeCrossWindowBlurEnabledListener(listener)
            } catch (_: Throwable) {
            } finally {
                blurEnabledListener = null
            }
        }
    }

    private fun createFallbackIconBitmap(size: Int, activity: LiveActivityManager.LiveActivity): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val accent = if (settings.dynamicColors) {
            activity.vibrantAccent
        } else {
            Material3ThemeHelper.getPalette(context).accent1_200
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ColorExtractor.blendOverDark(accent, 0.35f, 0xFF1A1C24.toInt())
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)
        val glyph = when (activity.type) {
            LiveActivityManager.ActivityType.MEDIA -> "♪"
            LiveActivityManager.ActivityType.CALL -> "☎"
            LiveActivityManager.ActivityType.NAVIGATION -> "➤"
            LiveActivityManager.ActivityType.TIMER_STOPWATCH -> "⏱"
            LiveActivityManager.ActivityType.LIVE_UPDATE -> "●"
            LiveActivityManager.ActivityType.DOWNLOAD_RECORDING -> "↓"
            LiveActivityManager.ActivityType.FLASHLIGHT -> "☀"
            LiveActivityManager.ActivityType.BLUETOOTH_AUDIO -> "♫"
            LiveActivityManager.ActivityType.CHARGING -> "⚡"
            LiveActivityManager.ActivityType.HOTSPOT -> "◎"
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.54f
            textAlign = Paint.Align.CENTER
        }
        val y = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(glyph, size / 2f, y, textPaint)
        return bmp
    }

    private fun invokeBooleanMethod(target: Any?, methodName: String): Boolean? {
        if (target == null) return null
        return try {
            target.javaClass.getMethod(methodName).invoke(target) as? Boolean
        } catch (_: Throwable) {
            null
        }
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

    private fun pxToDp(px: Int): Int {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        return (px / density).toInt()
    }

    private class MaxWidthFrameLayout(context: Context) : FrameLayout(context) {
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

    private class LockscreenEqualizerView(context: Context) : View(context) {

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

        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val barRect = RectF()

        private val frameRunnable = object : Runnable {
            override fun run() {
                loopScheduled = false
                if (!isAttachedToWindow) return

                val now = SystemClock.uptimeMillis()
                val dtSec = if (lastUptimeMs == 0L) 0.016f else ((now - lastUptimeMs).coerceIn(1L, 64L)) / 1000f
                lastUptimeMs = now

                val target = if (isPlaying) 1f else 0f
                val diff = target - activeLevel
                if (abs(diff) > 0.005f) {
                    val step = dtSec / 0.25f
                    activeLevel = if (diff > 0f) (activeLevel + step).coerceAtMost(1f) else (activeLevel - step).coerceAtLeast(0f)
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
                if (lastUptimeMs == 0L) lastUptimeMs = SystemClock.uptimeMillis()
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
            val minH = dpF(3f)
            val maxH = (h - dpF(1f)).coerceAtLeast(minH + 1f)

            val alpha = (170 + (85 * activeLevel).toInt()).coerceIn(0, 255)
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
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
    }

    companion object {
        private const val LOCKSCREEN_PILL_TAG = "side_media_lockscreen_now_bar"
        private const val PILL_HEIGHT_DP = 38
        private const val PILL_CORNER_RADIUS_DP = 19

        @Volatile
        private var activeController: LockscreenNowBarController? = null

        @Volatile
        private var keyguardStateControllerRef: Any? = null

        fun setKeyguardStateController(controller: Any?) {
            if (controller == null) return
            keyguardStateControllerRef = controller
            Handler(Looper.getMainLooper()).post {
                activeController?.evaluateLockscreenState()
                StatusBarMediaPillController.onKeyguardStateChanged()
            }
        }

        fun onKeyguardStateChanged() {
            Handler(Looper.getMainLooper()).post {
                activeController?.evaluateLockscreenState()
                StatusBarMediaPillController.onKeyguardStateChanged()
            }
        }

        fun onKeyguardBottomAreaInflated(view: View) {
            var current: View? = view
            while (current != null) {
                if (current is ViewGroup &&
                    current.javaClass.name.endsWith("NotificationShadeWindowView")
                ) {
                    attachIfNeeded(current)
                    break
                }
                current = current.parent as? View
            }
            onKeyguardStateChanged()
        }

        fun attachIfNeeded(shadeRootView: ViewGroup) {
            if (shadeRootView.findViewWithTag<View>(LOCKSCREEN_PILL_TAG) != null) {
                activeController?.evaluateLockscreenState()
                return
            }

            val ctx = shadeRootView.context
            val res = ctx.resources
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

            val initHeightDp = PillPreferences.current.lockscreenPillHeightDp
            val cornerRadiusPx = dpF(initHeightDp / 2f)
            val defaultMaxWidthDp = PillPreferences.current.lockscreenPillMaxWidthDp

            val lockscreenHost = FrameLayout(ctx).apply {
                visibility = View.GONE
                clipChildren = false
                clipToPadding = false
                isClickable = false
                isFocusable = false
            }

            val pillContainer = MaxWidthFrameLayout(ctx).apply {
                tag = LOCKSCREEN_PILL_TAG
                visibility = View.GONE
                elevation = dp(10).toFloat()
                maxWidthPx = dp(defaultMaxWidthDp)
                isClickable = true
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val r = (view.height / 2f).coerceAtLeast(dpF(12f))
                        outline.setRoundRect(0, 0, view.width, view.height, r)
                    }
                }
            }

            val contentRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val vPad = if (initHeightDp <= 34) dp(3) else dp(4)
                setPaddingRelative(dp(10), vPad, dp(10), vPad)
            }

            val initArtSizePx = dp((initHeightDp * 0.58f).roundToInt().coerceIn(18, 28))
            val artView = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
            }
            contentRow.addView(artView, LinearLayout.LayoutParams(initArtSizePx, initArtSizePx))

            val titleView = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxWidth = dp((defaultMaxWidthDp - 78).coerceAtLeast(48))
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MARQUEE
                marqueeRepeatLimit = -1
                isSelected = true
                setPadding(0, 0, 0, 0)
            }
            contentRow.addView(
                titleView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(8)
                }
            )

            val readoutView = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                fontFeatureSettings = "tnum"
                isSingleLine = true
                visibility = View.GONE
            }
            contentRow.addView(
                readoutView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(6)
                }
            )

            val eqView = LockscreenEqualizerView(ctx).apply {
                visibility = View.GONE
            }
            contentRow.addView(
                eqView,
                LinearLayout.LayoutParams(dp(12), dp(13)).apply {
                    marginStart = dp(6)
                }
            )

            val stackCountView = TextView(ctx).apply {
                setTextColor(0xE6FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(8f)
                    setColor(0x28FFFFFF)
                }
                visibility = View.GONE
            }
            contentRow.addView(
                stackCountView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(6)
                }
            )

            pillContainer.addView(
                contentRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            // Layer 3: Frosted sheen + 1.2dp specular top-edge rim
            val sheenDrawable = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x33FFFFFF, 0x08FFFFFF, 0x14FFFFFF)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerRadiusPx
            }
            val palette = Material3ThemeHelper.getPalette(ctx)
            val specularBorder = Material3ThemeHelper.SpecularGlassBorderDrawable(
                cornerRadiusPx = cornerRadiusPx,
                strokeWidthPx = dpF(1.2f).coerceAtLeast(1f),
                accentColor = palette.accent1_100
            )
            val glassOverlay = View(ctx).apply {
                isClickable = false
                isFocusable = false
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val r = (view.height / 2f).coerceAtLeast(dpF(12f))
                        outline.setRoundRect(0, 0, view.width, view.height, r)
                    }
                }
                background = LayerDrawable(arrayOf(sheenDrawable, specularBorder))
            }
            pillContainer.addView(
                glassOverlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            val pillLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(initHeightDp)
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            lockscreenHost.addView(pillContainer, pillLp)

            val hostLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(PillPreferences.current.lockscreenBottomOffsetDp)
            }

            shadeRootView.addView(lockscreenHost, hostLp)
            Log.i(ModuleMain.TAG, "Injected compact LockscreenNowBar pill in ${shadeRootView.javaClass.simpleName}")

            activeController = LockscreenNowBarController(
                context = ctx,
                shadeRootView = shadeRootView,
                lockscreenHost = lockscreenHost,
                pillContainer = pillContainer,
                contentRow = contentRow,
                artView = artView,
                titleView = titleView,
                readoutView = readoutView,
                equalizerView = eqView,
                stackCountView = stackCountView,
                glassOverlay = glassOverlay,
                frostedSheenDrawable = sheenDrawable,
                specularBorderDrawable = specularBorder
            )
        }
    }
}
