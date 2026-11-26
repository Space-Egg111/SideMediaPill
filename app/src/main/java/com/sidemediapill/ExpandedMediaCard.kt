package com.sidemediapill

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaRouter
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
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
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnAttach
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import java.lang.reflect.Method
import java.util.Locale
import java.util.function.Consumer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Compact `176dp` expandable Samsung Now Bar-style card stack displayed in a non-blocking
 * [WindowManager] overlay (`FLAG_NOT_TOUCH_MODAL`, `FLAG_WATCH_OUTSIDE_TOUCH`) with horizontal
 * swipeable paging between Media (Page 0) and active Timer/Stopwatch/Live Update cards (Page 1+).
 */
class ExpandedMediaCard(
    private val context: Context,
    private val windowToken: IBinder?,
    private val showWhenLocked: Boolean = false,
    private val anchorBottom: Boolean = false,
    private val bottomAnchorOffsetDp: Int = 92,
    private val onUserInteraction: (() -> Unit)? = null,
    private val onDismissed: () -> Unit
) : LiveActivityManager.Listener, PillPreferences.Listener, LyricsRepository.Listener {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var cardContainer: FrameLayout? = null
    private var backgroundBlurDrawable: Drawable? = null
    private var fallbackGlassDrawable: GradientDrawable? = null
    private var glassOverlayView: View? = null
    private var frostedSheenDrawable: GradientDrawable? = null
    private var blurSetRadiusMethod: Method? = null
    private var blurSetColorMethod: Method? = null
    private var viewSetBackgroundBlurRadiusMethod: Method? = null
    private var usingPlatformBlurDrawable: Boolean = false
    private var specularBorderDrawable: Material3ThemeHelper.SpecularGlassBorderDrawable? = null
    private var windowLayoutParams: WindowManager.LayoutParams? = null
    private var backdropArtView: ImageView? = null
    private var scrimView: View? = null
    private var ambientGlowView: AmbientGlowView? = null
    private var cardPager: SnapCardPager? = null
    private var pageIndicator: PageIndicatorView? = null
    private var volumeOverlayView: VolumeOverlayView? = null

    // Media page (Page 0) view references
    private var mediaPageView: LinearLayout? = null
    private var artContainer: FrameLayout? = null
    private var artView: ImageView? = null
    private var vinylOverlay: VinylOverlayView? = null
    private var titleView: TextView? = null
    private var artistView: TextView? = null
    private var lyricView: TextView? = null
    private var outputChipView: LinearLayout? = null
    private var outputChipIconDrawable: OutputRouteIconDrawable? = null
    private var outputChipLabelView: TextView? = null
    private var wavySeekView: WavySeekView? = null
    private var elapsedView: TextView? = null
    private var durationView: TextView? = null
    private var playPauseBtn: ImageView? = null
    private var playPauseBgDrawable: GradientDrawable? = null
    private var playPauseIconDrawable: TransportIconDrawable? = null

    private var audioDeviceCallback: AudioDeviceCallback? = null
    private val hideVolumeOverlayRunnable = Runnable {
        volumeOverlayView?.animate()
            ?.alpha(0f)
            ?.scaleX(0.92f)
            ?.scaleY(0.92f)
            ?.setDuration(180L)
            ?.withEndAction { volumeOverlayView?.visibility = View.GONE }
            ?.start()
    }

    // Non-media activity page holders keyed by LiveActivity.id
    private val activityPages = LinkedHashMap<String, ActivityPageHolder>()
    private var currentActivities: List<LiveActivityManager.LiveActivity> = emptyList()

    private var activeScaleXAnim: SpringAnimation? = null
    private var activeScaleYAnim: SpringAnimation? = null
    private var activeTransYAnim: SpringAnimation? = null
    private var kenBurnsAnimator: AnimatorSet? = null
    private var vinylSpinAnimator: ObjectAnimator? = null
    private var backCallback: Any? = null

    private var settings: PillPreferences.Snapshot = PillPreferences.current
    private var currentPalette: Material3ThemeHelper.Material3Palette =
        Material3ThemeHelper.getPalette(context)
    private var crossWindowBlurEnabled: Boolean = false
    private var blurEnabledListener: Any? = null
    private var lastAppliedBlurRadius: Int = -1
    private var lastAppliedFrostColor: Int = 0
    private var lastRawArt: Bitmap? = null
    private var lastMetadataTitle: String? = null
    private var lastDisplayedLyric: String? = null
    private var currentDurationMs = 0L
    private var isUserSeeking = false
    private var isDismissing = false
    private var isMediaPlaying = false

    private var currentDominantColor = ColorExtractor.DEFAULT_COLORS.dominantColor
    private var currentVibrantAccent = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var currentOnAccentColor = ColorExtractor.DEFAULT_COLORS.onAccentColor

    private var targetDominantColor = currentDominantColor
    private var targetVibrantAccent = currentVibrantAccent
    private var targetOnAccentColor = currentOnAccentColor

    private var dominantColorAnim: ValueAnimator? = null
    private var accentColorAnim: ValueAnimator? = null
    private var onAccentColorAnim: ValueAnimator? = null
    private var hasBoundInitialColors = false

    var isShowing: Boolean = false
        private set

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isShowing) return
            val mediaAct = currentActivities.firstOrNull {
                it.type == LiveActivityManager.ActivityType.MEDIA
            }
            if (mediaAct != null) {
                updateMediaProgressFromState(mediaAct.playbackState)
            }
            var hasRunningTimer = false
            val nowElapsed = SystemClock.elapsedRealtime()
            for (activity in currentActivities) {
                if (activity.type != LiveActivityManager.ActivityType.MEDIA && activity.hasLiveTimer()) {
                    val holder = activityPages[activity.id]
                    holder?.readoutView?.text = activity.formatTimerReadout(nowElapsed)
                    hasRunningTimer = true
                }
            }
            if (isMediaPlaying || hasRunningTimer) {
                mainHandler.postDelayed(this, 250L)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (isShowing || isDismissing) return

        settings = PillPreferences.current
        currentPalette = Material3ThemeHelper.getPalette(context)
        crossWindowBlurEnabled = isSystemCrossWindowBlurEnabled()
        val cardHeightPx = dp(computeCardHeightDp(settings.expandedArtworkSizeDp))
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val dismissDragThreshold = dp(32).toFloat()

        // Tightly sized card root clipped to 24dp rounded corners
        val root = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    dismiss()
                    return false
                }
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    onUserInteraction?.invoke()
                }
                return super.dispatchTouchEvent(ev)
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(24).toFloat())
                }
            }
            isFocusableInTouchMode = true
        }

        // Compact card container clipped to 24dp rounded corners with swipe-up dismissal (left/center) & volume drag (right half)
        val card = object : FrameLayout(context) {
            private var downX = 0f
            private var downY = 0f
            private var downLocalX = 0f
            private var draggingVertically = false
            private var draggingVolume = false
            private var startVolFraction = 0f
            private var lastSetVol = -1
            private var volMin = 0
            private var volMax = 15
            private var velocityTracker: VelocityTracker? = null

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        downLocalX = ev.x
                        draggingVertically = false
                        draggingVolume = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(ev)
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                            if (settings.volumeSwipeGesture && width > 0 && downLocalX >= width * 0.5f) {
                                beginVolumeGesture()
                                return true
                            }
                            val dismissDir = if (anchorBottom) dy > touchSlop else dy < -touchSlop
                            if (dismissDir) {
                                draggingVertically = true
                                return true
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.recycle()
                        velocityTracker = null
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            private fun beginVolumeGesture() {
                draggingVolume = true
                val am = audioManager
                volMax = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                volMin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    am?.getStreamMinVolume(AudioManager.STREAM_MUSIC) ?: 0
                } else {
                    0
                }
                val cur = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                lastSetVol = cur
                val span = (volMax - volMin).coerceAtLeast(1).toFloat()
                startVolFraction = ((cur - volMin) / span).coerceIn(0f, 1f)
                showVolumeOverlay(startVolFraction)
            }

            private fun applyVolumeDrag(dy: Float) {
                val dragRange = (height * 0.85f).coerceAtLeast(dp(120).toFloat())
                val targetFraction = (startVolFraction + (-dy / dragRange)).coerceIn(0f, 1f)
                val span = (volMax - volMin).coerceAtLeast(1)
                val targetVol = (volMin + (targetFraction * span).roundToInt()).coerceIn(volMin, volMax)
                if (targetVol != lastSetVol) {
                    lastSetVol = targetVol
                    try {
                        audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                    } catch (_: Throwable) {
                    }
                    HapticHelper.clockTick(this)
                }
                showVolumeOverlay(targetFraction)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        downLocalX = event.x
                        draggingVertically = false
                        draggingVolume = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dy = event.rawY - downY
                        if (draggingVolume) {
                            applyVolumeDrag(dy)
                            return true
                        }
                        if (!draggingVertically && abs(dy) > touchSlop) {
                            if (settings.volumeSwipeGesture && width > 0 && downLocalX >= width * 0.5f) {
                                beginVolumeGesture()
                                applyVolumeDrag(dy)
                                return true
                            }
                            draggingVertically = true
                        }
                        if (draggingVertically) {
                            if (anchorBottom) {
                                if (dy > 0f) {
                                    translationY = dy
                                    alpha = (1f - dy / dp(140)).coerceIn(0.25f, 1f)
                                } else {
                                    translationY = dy * 0.2f
                                }
                            } else {
                                if (dy < 0f) {
                                    translationY = dy
                                    alpha = (1f + dy / dp(140)).coerceIn(0.25f, 1f)
                                } else {
                                    translationY = dy * 0.2f
                                }
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vy = velocityTracker?.yVelocity ?: 0f
                        velocityTracker?.recycle()
                        velocityTracker = null

                        if (draggingVolume) {
                            draggingVolume = false
                            scheduleHideVolumeOverlay()
                            return true
                        }

                        val dy = event.rawY - downY
                        val shouldDismiss = if (anchorBottom) {
                            dy > dismissDragThreshold || vy > 650f
                        } else {
                            dy < -dismissDragThreshold || vy < -650f
                        }
                        if (draggingVertically && shouldDismiss) {
                            HapticHelper.contextClick(this)
                            dismiss()
                        } else if (draggingVertically) {
                            animate().alpha(1f).setDuration(140L).start()
                            springTo(
                                this,
                                DynamicAnimation.TRANSLATION_Y,
                                0f,
                                STIFFNESS_MEDIUM_LOW,
                                SpringForce.DAMPING_RATIO_LOW_BOUNCY
                            )
                        }
                        draggingVertically = false
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            elevation = dp(12).toFloat()
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(24).toFloat())
                }
            }
            isClickable = true
        }

        // Layer 1a: Pre-attach contrast backing; replaced directly with BackgroundBlurDrawable on attach
        val cornerRadiusPx = dp(24).toFloat()
        val initialSelectedIsMedia = LiveActivityManager.getSelectedActivity()?.type ==
            LiveActivityManager.ActivityType.MEDIA
        val initialGlassBaseColor = computeFrostOverlayColor(
            mediaVisibility = if (initialSelectedIsMedia) 1f else 0f,
            hasMediaPage = LiveActivityManager.activities.any { it.type == LiveActivityManager.ActivityType.MEDIA }
        )
        val preAttachBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(initialGlassBaseColor)
        }
        fallbackGlassDrawable = preAttachBg
        card.background = preAttachBg
        card.doOnAttach { cardRoot ->
            setupViewScopedBlur(cardRoot)
        }

        // Layer 1b: Full-bleed blurred album art backdrop explicitly constrained to 176dp
        val bgArt = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRenderEffect(
                    RenderEffect.createBlurEffect(45f, 45f, Shader.TileMode.CLAMP)
                )
            }
        }
        card.addView(bgArt, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardHeightPx))

        // Layer 1c: Adaptive scrim for text contrast (lighter when frosted glass is active)
        val scrim = View(context).apply {
            setBackgroundColor(computeMediaScrimColor())
        }
        card.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardHeightPx))

        // Layer 1d: Ambient pulse / top-edge accent glow overlay
        val glowView = AmbientGlowView(context)
        card.addView(glowView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardHeightPx))

        // Layer 2: Horizontal swipeable pager constrained to 176dp
        val pager = SnapCardPager(context, cardHeightPx).apply {
            onScrollFractionListener = { offset ->
                updateBackdropForPagerScroll(offset)
            }
            onPageSelectedListener = { pageIndex ->
                onPagerPageSettled(pageIndex)
            }
        }
        card.addView(pager, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cardHeightPx))

        // Page indicator dots at bottom center when 2+ activities exist
        val dots = PageIndicatorView(context).apply {
            visibility = View.GONE
        }
        val dotsLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(10)
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(5)
        }
        card.addView(dots, dotsLp)

        // Sleek frosted vertical volume level pill overlay shown while dragging right half
        val volOverlay = VolumeOverlayView(context).apply {
            visibility = View.GONE
            alpha = 0f
            accentColor = currentVibrantAccent
        }
        val volLp = FrameLayout.LayoutParams(dp(34), dp(116)).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            marginEnd = dp(12)
        }
        card.addView(volOverlay, volLp)

        // Top foreground overlay: Frosted Sheen Gradient + 1.2dp Beveled Glass Rim (system_accent1_100 / #80FFFFFF -> #1FFFFFFF)
        val sheenDrawable = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x33FFFFFF, 0x08FFFFFF, 0x14FFFFFF)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
        }
        val specularBorder = Material3ThemeHelper.SpecularGlassBorderDrawable(
            cornerRadiusPx = cornerRadiusPx,
            strokeWidthPx = dpF(1.2f).coerceAtLeast(1f),
            accentColor = currentPalette.accent1_100
        )
        val glassOverlay = View(context).apply {
            isClickable = false
            isFocusable = false
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            background = LayerDrawable(arrayOf(sheenDrawable, specularBorder))
        }
        card.addView(
            glassOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        root.addView(card, cardLp)

        rootContainer = root
        cardContainer = card
        glassOverlayView = glassOverlay
        frostedSheenDrawable = sheenDrawable
        specularBorderDrawable = specularBorder
        backdropArtView = bgArt
        scrimView = scrim
        ambientGlowView = glowView
        cardPager = pager
        pageIndicator = dots
        volumeOverlayView = volOverlay

        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                LiveActivityManager.addListener(this@ExpandedMediaCard, notifyImmediately = true)
                PillPreferences.addListener(this@ExpandedMediaCard, notifyImmediately = true)
                LyricsRepository.addListener(this@ExpandedMediaCard, notifyImmediately = true)
                registerCrossWindowBlurListener()
                registerAudioDeviceCallback()
                registerBackInvokedCallback(v)
            }

            override fun onViewDetachedFromWindow(v: View) {
                unregisterBackInvokedCallback(v)
                unregisterAudioDeviceCallback()
                unregisterCrossWindowBlurListener()
                LiveActivityManager.removeListener(this@ExpandedMediaCard)
                PillPreferences.removeListener(this@ExpandedMediaCard)
                LyricsRepository.removeListener(this@ExpandedMediaCard)
                mainHandler.removeCallbacks(progressTicker)
                mainHandler.removeCallbacks(hideVolumeOverlayRunnable)
                stopBackdropAndColorAnimations()
            }
        })

        val params = createWindowParams()
        windowLayoutParams = params
        isShowing = true
        LiveActivityManager.isExpandedCardOpen = true
        try {
            windowManager.addView(root, params)
        } catch (t: Throwable) {
            if (showWhenLocked && params.type == 2017) {
                try {
                    params.type = WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG
                    params.token = null
                    windowManager.addView(root, params)
                } catch (t2: Throwable) {
                    isShowing = false
                    LiveActivityManager.isExpandedCardOpen = false
                    Log.e(ModuleMain.TAG, "Failed to add lockscreen expanded media card window", t2)
                    return
                }
            } else {
                isShowing = false
                LiveActivityManager.isExpandedCardOpen = false
                Log.e(ModuleMain.TAG, "Failed to add expanded media card window", t)
                return
            }
        }

        // Bind immediately to current stack & selected page
        onLiveActivitiesChanged(
            LiveActivityManager.activities,
            LiveActivityManager.getSelectedActivity()
        )
        applyBackdropAndSeekPreferences()

        // SpringAnimation entrance anchored near pill position
        if (anchorBottom) {
            card.pivotX = (params.width / 2f).coerceAtLeast(dp(64).toFloat())
            card.pivotY = cardHeightPx.toFloat()
            card.scaleX = 0.86f
            card.scaleY = 0.86f
            card.translationY = dp(22).toFloat()
        } else {
            card.pivotX = dp(32).toFloat()
            card.pivotY = 0f
            card.scaleX = 0.82f
            card.scaleY = 0.82f
            card.translationY = -dp(20).toFloat()
        }
        card.alpha = 0f

        card.animate().alpha(1f).setDuration(150L).start()
        activeScaleXAnim = springTo(
            card,
            DynamicAnimation.SCALE_X,
            1.0f,
            STIFFNESS_MEDIUM_LOW,
            SpringForce.DAMPING_RATIO_LOW_BOUNCY
        )
        activeScaleYAnim = springTo(
            card,
            DynamicAnimation.SCALE_Y,
            1.0f,
            STIFFNESS_MEDIUM_LOW,
            SpringForce.DAMPING_RATIO_LOW_BOUNCY
        )
        activeTransYAnim = springTo(
            card,
            DynamicAnimation.TRANSLATION_Y,
            0f,
            STIFFNESS_MEDIUM_LOW,
            SpringForce.DAMPING_RATIO_LOW_BOUNCY
        )
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        settings = snapshot
        if (!isShowing) return
        currentPalette = Material3ThemeHelper.getPalette(context)
        specularBorderDrawable?.setAccentColor(currentPalette.accent1_100)
        applyExpandedArtworkSize()
        applyBackdropAndSeekPreferences()
        updateExistingPagerPages(currentActivities)
        val mediaAct = currentActivities.firstOrNull {
            it.type == LiveActivityManager.ActivityType.MEDIA
        }
        if (mediaAct != null) {
            updateCardThemeColors(mediaAct.mediaArt, mediaAct.title)
        }
        updateLyricDisplay(LyricsRepository.computePlaybackPositionMs(mediaAct?.playbackState))
    }

    override fun onLyricsUpdated(
        trackKey: String?,
        lines: List<LyricsRepository.LyricLine>,
        activeLine: String?
    ) {
        if (!isShowing) return
        val mediaAct = currentActivities.firstOrNull {
            it.type == LiveActivityManager.ActivityType.MEDIA
        }
        val pos = if (isUserSeeking) {
            wavySeekView?.progressMs ?: 0L
        } else {
            LyricsRepository.computePlaybackPositionMs(mediaAct?.playbackState)
        }
        updateLyricDisplay(pos)
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        if (!isShowing) return
        currentPalette = Material3ThemeHelper.getPalette(context)
        specularBorderDrawable?.setAccentColor(currentPalette.accent1_100)
        val prevOrder = currentActivities.map { it.id }
        val nextOrder = activities.map { it.id }
        currentActivities = activities

        val pager = cardPager ?: return
        if (prevOrder != nextOrder || pager.childCount == 0) {
            rebuildPagerPages(activities, selectedActivity)
        } else {
            updateExistingPagerPages(activities)
        }

        val targetIndex = if (selectedActivity != null) {
            activities.indexOfFirst { it.id == selectedActivity.id }.coerceAtLeast(0)
        } else {
            0
        }
        if (pager.currentPage != targetIndex && !pager.isDragging) {
            pager.setCurrentPage(targetIndex, smooth = false)
        }
        updatePageIndicator(activities, pager.currentPage)
        updateBackdropForPagerScroll(pager.currentPage.toFloat())
        restartTickerIfNeeded()
    }

    private fun rebuildPagerPages(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        val pager = cardPager ?: return
        pager.removeAllViews()
        activityPages.clear()

        if (activities.isEmpty()) {
            val mediaView = getOrCreateMediaPageView()
            pager.addView(mediaView)
            bindEmptyMediaPage()
            return
        }

        for (activity in activities) {
            when (activity.type) {
                LiveActivityManager.ActivityType.MEDIA -> {
                    val mediaView = getOrCreateMediaPageView()
                    pager.addView(mediaView)
                    bindMediaActivity(activity)
                }

                else -> {
                    val holder = createActivityPage(activity)
                    activityPages[activity.id] = holder
                    pager.addView(holder.root)
                }
            }
        }

        val targetIndex = if (selectedActivity != null) {
            activities.indexOfFirst { it.id == selectedActivity.id }.coerceAtLeast(0)
        } else {
            0
        }
        pager.setCurrentPage(targetIndex, smooth = false)
    }

    private fun updateExistingPagerPages(activities: List<LiveActivityManager.LiveActivity>) {
        for (activity in activities) {
            when (activity.type) {
                LiveActivityManager.ActivityType.MEDIA -> bindMediaActivity(activity)
                else -> {
                    activityPages[activity.id]?.let { bindActivityHolder(it, activity) }
                }
            }
        }
    }

    private fun onPagerPageSettled(pageIndex: Int) {
        val activity = currentActivities.getOrNull(pageIndex) ?: return
        LiveActivityManager.setSelectedActivityId(activity.id)
        updatePageIndicator(currentActivities, pageIndex)
        updateBackdropForPagerScroll(pageIndex.toFloat())
    }

    private fun updatePageIndicator(
        activities: List<LiveActivityManager.LiveActivity>,
        activeIndex: Int
    ) {
        val dots = pageIndicator ?: return
        if (activities.size <= 1) {
            dots.visibility = View.GONE
            return
        }
        dots.visibility = View.VISIBLE
        dots.pageCount = activities.size
        dots.currentPage = activeIndex.coerceIn(0, activities.size - 1)
        val active = activities.getOrNull(dots.currentPage)
        dots.activeColor = when {
            active == null -> currentPalette.accent1_200
            active.type == LiveActivityManager.ActivityType.MEDIA -> active.vibrantAccent
            settings.dynamicColors -> active.vibrantAccent
            else -> currentPalette.accent1_200
        }
    }

    private fun updateBackdropForPagerScroll(pageOffset: Float) {
        val bgArt = backdropArtView ?: return
        val scrim = scrimView ?: return
        val glow = ambientGlowView ?: return

        val mediaIndex = currentActivities.indexOfFirst { it.type == LiveActivityManager.ActivityType.MEDIA }
        val hasMediaPage = mediaIndex >= 0
        if (!hasMediaPage) {
            val nearestIdx = pageOffset.roundToInt().coerceIn(0, currentActivities.lastIndex.coerceAtLeast(0))
            val nearest = currentActivities.getOrNull(nearestIdx)
            val actDominant = if (settings.dynamicColors && nearest != null) {
                nearest.dominantColor
            } else {
                currentPalette.accent1_400
            }
            val actAccent = if (settings.dynamicColors && nearest != null) {
                nearest.vibrantAccent
            } else {
                currentPalette.accent1_200
            }
            frostedSheenDrawable?.alpha = 255
            updateViewBlur(
                blurRadiusPx = computeTargetBlurRadiusPx(mediaVisibility = 0f, hasMediaPage = false),
                frostOverlayColor = computeFrostOverlayColor(
                    mediaVisibility = 0f,
                    hasMediaPage = false,
                    nonMediaTintColor = if (settings.dynamicColors) nearest?.dominantColor else null
                )
            )
            bgArt.alpha = 0f
            scrim.alpha = 0f
            glow.dominantColor = actDominant
            glow.accentColor = actAccent
            glow.mode = AmbientGlowView.Mode.SOLID_DARK_TOP_EDGE
            glow.visibility = View.VISIBLE
            glow.alpha = 0.55f
            return
        }

        // Smoothly interpolate between Media (at mediaIndex) and frosted Material 3 Non-Media cards
        val mediaVisibility = (1f - abs(pageOffset - mediaIndex)).coerceIn(0f, 1f)
        val style = settings.cardBackdropStyle
        val nearestIdx = pageOffset.roundToInt().coerceIn(0, currentActivities.lastIndex.coerceAtLeast(0))
        val nearest = currentActivities.getOrNull(nearestIdx)
        val nonMediaTint = if (settings.dynamicColors && nearest != null && nearest.type != LiveActivityManager.ActivityType.MEDIA) {
            nearest.dominantColor
        } else {
            null
        }

        frostedSheenDrawable?.alpha = if (settings.glassMediaCard) {
            255
        } else {
            ((1f - mediaVisibility * 0.75f) * 255f).roundToInt().coerceIn(0, 255)
        }
        updateViewBlur(
            blurRadiusPx = computeTargetBlurRadiusPx(mediaVisibility = mediaVisibility, hasMediaPage = true),
            frostOverlayColor = computeFrostOverlayColor(
                mediaVisibility = mediaVisibility,
                hasMediaPage = true,
                nonMediaTintColor = nonMediaTint
            )
        )

        if (style == PillPreferences.BACKDROP_SOLID_DARK) {
            bgArt.alpha = 0f
            scrim.alpha = 0f
            glow.visibility = View.VISIBLE
            glow.mode = AmbientGlowView.Mode.SOLID_DARK_TOP_EDGE
            glow.dominantColor = ColorUtils.blendARGB(
                currentPalette.accent1_400,
                currentDominantColor,
                mediaVisibility
            )
            glow.accentColor = ColorUtils.blendARGB(
                currentPalette.accent1_200,
                currentVibrantAccent,
                mediaVisibility
            )
            glow.alpha = 0.65f + 0.35f * mediaVisibility
        } else {
            val maxArtAlpha = if (settings.glassMediaCard) 0.28f else 1.0f
            bgArt.alpha = maxArtAlpha * mediaVisibility
            scrim.setBackgroundColor(computeMediaScrimColor())
            scrim.alpha = mediaVisibility
            if (mediaVisibility < 0.99f) {
                if (nearest != null && nearest.type != LiveActivityManager.ActivityType.MEDIA) {
                    glow.dominantColor = if (settings.dynamicColors) nearest.dominantColor else currentPalette.accent1_400
                    glow.accentColor = if (settings.dynamicColors) nearest.vibrantAccent else currentPalette.accent1_200
                    glow.mode = AmbientGlowView.Mode.SOLID_DARK_TOP_EDGE
                    glow.visibility = View.VISIBLE
                    glow.alpha = (1f - mediaVisibility) * 0.65f
                } else {
                    glow.alpha = if (settings.glassMediaCard) 0.65f else 1f
                }
            } else {
                glow.alpha = if (settings.glassMediaCard) 0.65f else 1f
                if (style == PillPreferences.BACKDROP_AMBIENT_PULSE) {
                    glow.mode = AmbientGlowView.Mode.AMBIENT_PULSE
                    glow.dominantColor = currentDominantColor
                    glow.accentColor = currentVibrantAccent
                    glow.visibility = View.VISIBLE
                } else {
                    glow.visibility = View.GONE
                }
            }
        }
    }

    private fun getOrCreateMediaPageView(): View {
        mediaPageView?.let { return it }

        val artSizeDp = settings.expandedArtworkSizeDp
        val vertPadPx = dp(computeMediaVerticalPaddingDp(artSizeDp))
        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16), vertPadPx, dp(16), vertPadPx)
        }

        // Top row: album art (or vinyl disc) + title/artist + top-right audio output switcher chip
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        val artHost = FrameLayout(context).apply {
            clipToOutline = true
            setBackgroundColor(0xFF2B2B36.toInt())
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (settings.cardBackdropStyle == PillPreferences.BACKDROP_VINYL_ART) {
                        outline.setOval(0, 0, view.width, view.height)
                    } else {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                    }
                }
            }
        }
        val art = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        artHost.addView(
            art,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val vinyl = VinylOverlayView(context).apply {
            visibility = View.GONE
        }
        artHost.addView(
            vinyl,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val artSizePx = dp(artSizeDp)
        headerRow.addView(artHost, LinearLayout.LayoutParams(artSizePx, artSizePx))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val title = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val artist = TextView(context).apply {
            setTextColor(0xC2FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(title)
        textCol.addView(artist)
        headerRow.addView(
            textCol,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val routeIconDrawable = OutputRouteIconDrawable(OutputRouteIconDrawable.RouteKind.PHONE, Color.WHITE)
        val routeIconView = ImageView(context).apply {
            setImageDrawable(routeIconDrawable)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val routeLabelView = TextView(context).apply {
            setTextColor(0xF2FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(86)
            setPadding(dp(4), 0, 0, 0)
            text = "Phone"
        }
        val chipPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(0x2BFFFFFF)
                setStroke(dp(1).coerceAtLeast(1), 0x45FFFFFF)
            }
            addView(routeIconView, LinearLayout.LayoutParams(dp(12), dp(12)))
            addView(
                routeLabelView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            setOnClickListener { view ->
                HapticHelper.contextClick(view)
                HardwareActivityController.openMediaOutputDialog(context)
                dismiss()
            }
        }
        headerRow.addView(
            chipPill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
            }
        )
        contentLayout.addView(headerRow)

        val lyric = TextView(context).apply {
            setTextColor(0xEBFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        contentLayout.addView(
            lyric,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        )

        // Custom Interactive WavySeekView + timestamps
        val seekView = WavySeekView(context).apply {
            setPadding(dp(2), dp(3), dp(2), dp(1))
            progressStyle = settings.progressBarStyle
            waveSpeed = settings.waveSpeed
            accentColor = currentVibrantAccent
            onSeekListener = object : WavySeekView.OnSeekListener {
                override fun onStartTrackingTouch() {
                    isUserSeeking = true
                }

                override fun onProgressChanged(positionMs: Long, fromUser: Boolean) {
                    if (fromUser && currentDurationMs > 0L) {
                        elapsedView?.text = formatTime(positionMs)
                        updateLyricDisplay(positionMs)
                    }
                }

                override fun onStopTrackingTouch(positionMs: Long) {
                    isUserSeeking = false
                    if (currentDurationMs > 0L) {
                        elapsedView?.text = formatTime(positionMs)
                        MediaSessionStateHolder.activeController?.transportControls?.seekTo(positionMs)
                        LyricsRepository.syncPlaybackPosition(positionMs)
                        updateLyricDisplay(positionMs)
                    }
                }
            }
        }
        contentLayout.addView(
            seekView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(22)
            )
        )

        val timeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        val elapsed = TextView(context).apply {
            setTextColor(0xAAFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            text = "0:00"
        }
        val duration = TextView(context).apply {
            setTextColor(0xAAFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
            text = "0:00"
        }
        timeRow.addView(elapsed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(duration, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        contentLayout.addView(timeRow)

        // Transport controls
        val controlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }

        val prevIcon = TransportIconDrawable(TransportIconDrawable.Kind.PREV, Color.WHITE)
        val prevBtn = createControlButton(prevIcon) {
            MediaSessionStateHolder.activeController?.transportControls?.skipToPrevious()
        }

        val playIcon = TransportIconDrawable(TransportIconDrawable.Kind.PLAY, currentOnAccentColor)
        val playBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(currentVibrantAccent)
        }
        val playBtn = createPrimaryControlButton(playBg, playIcon) { btn ->
            val ctrl = MediaSessionStateHolder.activeController ?: return@createPrimaryControlButton
            val state = ctrl.playbackState?.state
            val willPlay = state != PlaybackState.STATE_PLAYING
            HapticHelper.toggle(btn, willPlay)
            if (willPlay) {
                ctrl.transportControls.play()
            } else {
                ctrl.transportControls.pause()
            }
        }

        val nextIcon = TransportIconDrawable(TransportIconDrawable.Kind.NEXT, Color.WHITE)
        val nextBtn = createControlButton(nextIcon) {
            MediaSessionStateHolder.activeController?.transportControls?.skipToNext()
        }

        controlsRow.addView(prevBtn)
        controlsRow.addView(playBtn)
        controlsRow.addView(nextBtn)
        contentLayout.addView(controlsRow)

        mediaPageView = contentLayout
        artContainer = artHost
        artView = art
        vinylOverlay = vinyl
        titleView = title
        artistView = artist
        lyricView = lyric
        outputChipView = chipPill
        outputChipIconDrawable = routeIconDrawable
        outputChipLabelView = routeLabelView
        wavySeekView = seekView
        elapsedView = elapsed
        durationView = duration
        playPauseBtn = playBtn
        playPauseBgDrawable = playBg
        playPauseIconDrawable = playIcon
        refreshOutputSwitcherChip()

        return contentLayout
    }

    private fun createActivityPage(activity: LiveActivityManager.LiveActivity): ActivityPageHolder {
        val pageRoot = FrameLayout(context)

        // Transparent host so the root card's frosted Material 3 glass & backgroundBlurRadius shine through
        val tintedBg = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        pageRoot.addView(
            tintedBg,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }

        // Header row: App/Turn/Caller icon + Title + Subtitle (clickable to open app)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        headerRow.addView(iconView, LinearLayout.LayoutParams(dp(38), dp(38)))

        val labelCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        val titleTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(context).apply {
            setTextColor(0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        labelCol.addView(titleTv)
        labelCol.addView(subTv)
        headerRow.addView(labelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(headerRow)

        // Middle area: Live readout (mm:ss / ETA / %) + optional SegmentedProgressView
        val middleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val readoutTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        middleCol.addView(
            readoutTv,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val progressBar = SegmentedProgressView(context).apply {
            visibility = View.GONE
        }
        middleCol.addView(
            progressBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply {
                topMargin = dp(6)
            }
        )

        val torchSlider = TorchBrightnessSlider(context).apply {
            visibility = View.GONE
        }
        middleCol.addView(
            torchSlider,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(26)
            ).apply {
                topMargin = dp(6)
            }
        )

        content.addView(
            middleCol,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        // Action pills row wired to Notification.Action PendingIntents or hardware actions
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        content.addView(
            actionsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        pageRoot.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val holder = ActivityPageHolder(
            root = pageRoot,
            bgView = tintedBg,
            headerRow = headerRow,
            iconView = iconView,
            titleView = titleTv,
            subtitleView = subTv,
            readoutView = readoutTv,
            progressView = progressBar,
            torchSlider = torchSlider,
            actionsRow = actionsRow
        )
        bindActivityHolder(holder, activity)
        return holder
    }

    private fun bindActivityHolder(
        holder: ActivityPageHolder,
        activity: LiveActivityManager.LiveActivity
    ) {
        holder.bgView.setBackgroundColor(Color.TRANSPARENT)
        holder.headerRow.setOnClickListener {
            try {
                activity.contentIntent?.send()
                dismiss()
            } catch (_: Throwable) {
            }
        }

        val isNav = activity.type == LiveActivityManager.ActivityType.NAVIGATION
        holder.iconView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (isNav) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(10).toFloat())
                } else {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
        }
        holder.iconView.invalidateOutline()

        if (activity.appIcon != null) {
            holder.iconView.setImageBitmap(activity.appIcon)
        } else {
            holder.iconView.setImageBitmap(createFallbackArtBitmap(dp(38)))
        }

        holder.titleView.text = activity.title
        holder.subtitleView.text = activity.subtitle
        holder.subtitleView.visibility = if (activity.subtitle.isBlank()) View.GONE else View.VISIBLE

        val palette = currentPalette
        val accent = if (settings.dynamicColors) activity.vibrantAccent else palette.accent1_200

        val hasProgress = activity.progressMax > 0 || activity.progressSegments.isNotEmpty()
        val hasTimer = activity.baseElapsedRealtimeMs > 0L ||
            activity.type == LiveActivityManager.ActivityType.TIMER_STOPWATCH
        val hasTorchSlider = activity.type == LiveActivityManager.ActivityType.FLASHLIGHT &&
            activity.torchMaxStrengthLevel > 1

        when {
            hasTimer -> {
                holder.readoutView.visibility = View.VISIBLE
                val readoutSp = if (hasTorchSlider) 24f else 32f
                holder.readoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, readoutSp)
                holder.readoutView.text = activity.formatTimerReadout()
            }
            hasProgress -> {
                val pct = if (activity.progressMax > 0) {
                    ((activity.progressValue * 100f) / activity.progressMax).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                holder.readoutView.visibility = View.VISIBLE
                holder.readoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                holder.readoutView.text = activity.statusBadgeText ?: "$pct%"
            }
            !activity.statusBadgeText.isNullOrBlank() -> {
                holder.readoutView.visibility = View.VISIBLE
                holder.readoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                holder.readoutView.text = activity.statusBadgeText
            }
            else -> {
                holder.readoutView.visibility = View.GONE
            }
        }

        if (hasProgress) {
            holder.progressView.visibility = View.VISIBLE
            holder.progressView.progress = activity.progressValue
            holder.progressView.progressMax = activity.progressMax
            holder.progressView.segments = activity.progressSegments
            holder.progressView.accentColor = accent
        } else {
            holder.progressView.visibility = View.GONE
        }

        if (hasTorchSlider) {
            holder.torchSlider.visibility = View.VISIBLE
            holder.torchSlider.maxLevel = activity.torchMaxStrengthLevel
            holder.torchSlider.accentColor = accent
            if (!holder.torchSlider.isDragging) {
                holder.torchSlider.level = activity.torchStrengthLevel
            }
            holder.torchSlider.onLevelChangedListener = { newLevel ->
                HardwareActivityController.setTorchStrength(activity.torchCameraId, newLevel)
            }
        } else {
            holder.torchSlider.visibility = View.GONE
            holder.torchSlider.onLevelChangedListener = null
        }

        holder.actionsRow.removeAllViews()
        when (activity.type) {
            LiveActivityManager.ActivityType.FLASHLIGHT -> {
                val btn = createActionPillButton(
                    label = "Turn Off",
                    bgColor = accent,
                    textColor = if (settings.dynamicColors) activity.onAccentColor else palette.neutral1_900
                ) { view ->
                    HapticHelper.toggle(view, false)
                    HardwareActivityController.turnOffTorch(activity.torchCameraId)
                }
                holder.actionsRow.addView(btn)
            }

            LiveActivityManager.ActivityType.HOTSPOT -> {
                val btn = createActionPillButton(
                    label = "Turn Off",
                    bgColor = accent,
                    textColor = if (settings.dynamicColors) activity.onAccentColor else palette.neutral1_900
                ) { view ->
                    HapticHelper.toggle(view, false)
                    HardwareActivityController.turnOffHotspot()
                }
                holder.actionsRow.addView(btn)
            }

            LiveActivityManager.ActivityType.BLUETOOTH_AUDIO -> {
                val outputBtn = createActionPillButton(
                    label = "Audio Output",
                    bgColor = accent,
                    textColor = if (settings.dynamicColors) activity.onAccentColor else palette.neutral1_900
                ) { view ->
                    HapticHelper.contextClick(view)
                    HardwareActivityController.openMediaOutputDialog(context)
                    dismiss()
                }
                val disconnectBtn = createActionPillButton(
                    label = "Disconnect",
                    bgColor = Material3ThemeHelper.secondaryActionFill(palette),
                    textColor = palette.neutral1_900
                ) { view ->
                    HapticHelper.toggle(view, false)
                    HardwareActivityController.disconnectBluetoothDevice(activity.bluetoothDeviceAddress)
                }
                holder.actionsRow.addView(outputBtn)
                holder.actionsRow.addView(
                    disconnectBtn,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = dp(8)
                    }
                )
            }

            else -> {
                activity.actions.forEachIndexed { idx, action ->
                    val pillBgColor = if (idx == 0) {
                        if (settings.dynamicColors) activity.vibrantAccent else palette.accent1_200
                    } else {
                        Material3ThemeHelper.secondaryActionFill(palette)
                    }
                    val textColor = if (idx == 0 && settings.dynamicColors) {
                        activity.onAccentColor
                    } else {
                        palette.neutral1_900
                    }
                    val btn = createActionPillButton(
                        label = action.label,
                        bgColor = pillBgColor,
                        textColor = textColor
                    ) {
                        try {
                            action.pendingIntent.send()
                        } catch (t: Throwable) {
                            Log.w(ModuleMain.TAG, "Failed to fire action ${action.label}: ${t.message}")
                        }
                    }
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) marginStart = dp(8)
                    }
                    holder.actionsRow.addView(btn, lp)
                }
            }
        }
    }

    private fun bindEmptyMediaPage() {
        titleView?.text = "No Active Media"
        artistView?.visibility = View.GONE
        lyricView?.visibility = View.GONE
        lastDisplayedLyric = null
        val artPx = dp(settings.expandedArtworkSizeDp) * 2
        artView?.setImageBitmap(createFallbackArtBitmap(artPx))
        backdropArtView?.setImageDrawable(null)
        wavySeekView?.maxDurationMs = 0L
        elapsedView?.text = "0:00"
        durationView?.text = "--:--"
        isMediaPlaying = false
        playPauseIconDrawable?.kind = TransportIconDrawable.Kind.PLAY
        playPauseBtn?.invalidate()
        refreshOutputSwitcherChip()
    }

    private fun bindMediaActivity(activity: LiveActivityManager.LiveActivity) {
        val metadata = activity.metadata
        val metaTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val title = activity.title
        val artist = activity.subtitle

        val rawArt = activity.mediaArt
        lastRawArt = rawArt

        val artSizePx = dp(settings.expandedArtworkSizeDp) * 2
        val artBitmap = if (rawArt != null) {
            Bitmap.createScaledBitmap(rawArt, artSizePx, artSizePx, true)
        } else {
            createFallbackArtBitmap(artSizePx)
        }
        val backdropBitmap = if (rawArt != null) prepareBackdropBitmap(rawArt) else null
        refreshOutputSwitcherChip()

        val currentKey = metaTitle ?: title
        val titleChanged = lastMetadataTitle != null && lastMetadataTitle != currentKey
        if (titleChanged) {
            crossfadeCardMetadata(title, artist, artBitmap, backdropBitmap)
        } else {
            titleView?.text = title
            artistView?.text = artist
            artistView?.visibility = if (artist.isEmpty()) View.GONE else View.VISIBLE
            artView?.setImageBitmap(artBitmap)
            if (backdropBitmap != null) {
                backdropArtView?.setImageBitmap(backdropBitmap)
            } else {
                backdropArtView?.setImageDrawable(null)
            }
        }
        lastMetadataTitle = currentKey

        updateCardThemeColors(rawArt, currentKey)

        currentDurationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        if (currentDurationMs > 0L) {
            wavySeekView?.maxDurationMs = currentDurationMs
            durationView?.text = formatTime(currentDurationMs)
        } else {
            wavySeekView?.maxDurationMs = 0L
            elapsedView?.text = "0:00"
            durationView?.text = "--:--"
        }

        val state = activity.playbackState
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING
        isMediaPlaying = isPlaying

        playPauseIconDrawable?.kind = if (isPlaying) {
            TransportIconDrawable.Kind.PAUSE
        } else {
            TransportIconDrawable.Kind.PLAY
        }
        playPauseBtn?.invalidate()

        wavySeekView?.isPlaying = isPlaying
        ambientGlowView?.isPlaying = isPlaying

        if (settings.cardBackdropStyle == PillPreferences.BACKDROP_KEN_BURNS) {
            startOrSyncKenBurns()
        } else if (settings.cardBackdropStyle == PillPreferences.BACKDROP_VINYL_ART) {
            startOrSyncVinylSpin()
        }

        updateMediaProgressFromState(state)
        if (state == null) {
            updateLyricDisplay(0L)
        }
    }

    private fun restartTickerIfNeeded() {
        mainHandler.removeCallbacks(progressTicker)
        val hasRunningTimer = currentActivities.any {
            it.type != LiveActivityManager.ActivityType.MEDIA && it.hasLiveTimer()
        }
        if (isShowing && (isMediaPlaying || hasRunningTimer)) {
            mainHandler.postDelayed(progressTicker, 250L)
        }
    }

    private fun applyBackdropAndSeekPreferences() {
        wavySeekView?.progressStyle = settings.progressBarStyle
        wavySeekView?.waveSpeed = settings.waveSpeed

        val style = settings.cardBackdropStyle
        val bgArt = backdropArtView
        val scrim = scrimView
        val glow = ambientGlowView
        val artHost = artContainer
        val vinyl = vinylOverlay

        when (style) {
            PillPreferences.BACKDROP_SOLID_DARK -> {
                bgArt?.visibility = View.GONE
                scrim?.visibility = View.GONE
                stopKenBurns()
                glow?.mode = AmbientGlowView.Mode.SOLID_DARK_TOP_EDGE
                glow?.visibility = View.VISIBLE
                glow?.isPlaying = isMediaPlaying
            }

            PillPreferences.BACKDROP_AMBIENT_PULSE -> {
                bgArt?.visibility = View.VISIBLE
                bgArt?.scaleX = 1.06f
                bgArt?.scaleY = 1.06f
                bgArt?.translationX = 0f
                bgArt?.translationY = 0f
                scrim?.visibility = View.VISIBLE
                stopKenBurns()
                glow?.mode = AmbientGlowView.Mode.AMBIENT_PULSE
                glow?.visibility = View.VISIBLE
                glow?.isPlaying = isMediaPlaying
            }

            PillPreferences.BACKDROP_VINYL_ART -> {
                bgArt?.visibility = View.VISIBLE
                bgArt?.scaleX = 1.06f
                bgArt?.scaleY = 1.06f
                bgArt?.translationX = 0f
                bgArt?.translationY = 0f
                scrim?.visibility = View.VISIBLE
                stopKenBurns()
                glow?.visibility = View.GONE
                glow?.isPlaying = false
            }

            else -> {
                bgArt?.visibility = View.VISIBLE
                scrim?.visibility = View.VISIBLE
                glow?.visibility = View.GONE
                glow?.isPlaying = false
                startOrSyncKenBurns()
            }
        }

        if (style == PillPreferences.BACKDROP_VINYL_ART) {
            vinyl?.visibility = View.VISIBLE
            artHost?.invalidateOutline()
            startOrSyncVinylSpin()
        } else {
            vinyl?.visibility = View.GONE
            stopVinylSpin()
            artHost?.invalidateOutline()
        }

        cardPager?.let { updateBackdropForPagerScroll(it.currentPage.toFloat()) }
    }

    private fun startOrSyncKenBurns() {
        val bgArt = backdropArtView ?: return
        if (settings.cardBackdropStyle != PillPreferences.BACKDROP_KEN_BURNS) return

        val anim = kenBurnsAnimator ?: run {
            bgArt.scaleX = 1.08f
            bgArt.scaleY = 1.08f
            val sx = ObjectAnimator.ofFloat(bgArt, View.SCALE_X, 1.08f, 1.22f).apply {
                duration = 10000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val sy = ObjectAnimator.ofFloat(bgArt, View.SCALE_Y, 1.08f, 1.22f).apply {
                duration = 10000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val tx = ObjectAnimator.ofFloat(
                bgArt,
                View.TRANSLATION_X,
                -dp(8).toFloat(),
                dp(8).toFloat()
            ).apply {
                duration = 12500L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            val ty = ObjectAnimator.ofFloat(
                bgArt,
                View.TRANSLATION_Y,
                -dp(4).toFloat(),
                dp(4).toFloat()
            ).apply {
                duration = 9000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
            AnimatorSet().apply {
                playTogether(sx, sy, tx, ty)
                kenBurnsAnimator = this
            }
        }

        if (isMediaPlaying) {
            if (!anim.isStarted) {
                anim.start()
            } else if (anim.isPaused) {
                anim.resume()
            }
        } else if (anim.isStarted && !anim.isPaused) {
            anim.pause()
        }
    }

    private fun stopKenBurns() {
        kenBurnsAnimator?.cancel()
        kenBurnsAnimator = null
    }

    private fun startOrSyncVinylSpin() {
        val host = artContainer ?: return
        if (settings.cardBackdropStyle != PillPreferences.BACKDROP_VINYL_ART) return

        val anim = vinylSpinAnimator ?: ObjectAnimator.ofFloat(
            host,
            View.ROTATION,
            host.rotation,
            host.rotation + 360f
        ).apply {
            duration = 11000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            vinylSpinAnimator = this
        }

        if (isMediaPlaying) {
            if (!anim.isStarted) {
                anim.start()
            } else if (anim.isPaused) {
                anim.resume()
            }
        } else if (anim.isStarted && !anim.isPaused) {
            anim.pause()
        }
    }

    private fun stopVinylSpin() {
        vinylSpinAnimator?.cancel()
        vinylSpinAnimator = null
        artContainer?.rotation = 0f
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
                if (cb != null) {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
                }
            } catch (_: Throwable) {
            } finally {
                backCallback = null
            }
        }
    }

    private fun prepareBackdropBitmap(raw: Bitmap): Bitmap {
        val targetMax = 200
        val w = raw.width
        val h = raw.height
        val scaled = if (w > targetMax || h > targetMax) {
            val scale = targetMax.toFloat() / max(w, h).toFloat()
            Bitmap.createScaledBitmap(
                raw,
                (w * scale).toInt().coerceAtLeast(1),
                (h * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            raw
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            scaled
        } else {
            val tiny = Bitmap.createScaledBitmap(scaled, 24, 24, true)
            val blurred = Bitmap.createScaledBitmap(tiny, 180, 180, true)
            tiny.recycle()
            if (scaled !== raw) scaled.recycle()
            blurred
        }
    }

    private fun updateCardThemeColors(rawArt: Bitmap?, cacheHint: String?) {
        val target = if (settings.dynamicColors && rawArt != null) {
            ColorExtractor.extract(rawArt, cacheHint)
        } else {
            ColorExtractor.DEFAULT_COLORS
        }

        if (!hasBoundInitialColors) {
            hasBoundInitialColors = true
            currentDominantColor = target.dominantColor
            currentVibrantAccent = target.vibrantAccent
            currentOnAccentColor = target.onAccentColor
            targetDominantColor = target.dominantColor
            targetVibrantAccent = target.vibrantAccent
            targetOnAccentColor = target.onAccentColor

            applyColorsToViews()
            return
        }

        if (target.dominantColor != targetDominantColor) {
            targetDominantColor = target.dominantColor
            dominantColorAnim?.cancel()
            dominantColorAnim = ColorExtractor.animateColor(
                currentDominantColor,
                target.dominantColor,
                350L
            ) { c ->
                currentDominantColor = c
                ambientGlowView?.dominantColor = c
            }
        }

        if (target.vibrantAccent != targetVibrantAccent) {
            targetVibrantAccent = target.vibrantAccent
            accentColorAnim?.cancel()
            accentColorAnim = ColorExtractor.animateColor(
                currentVibrantAccent,
                target.vibrantAccent,
                350L
            ) { c ->
                currentVibrantAccent = c
                playPauseBgDrawable?.setColor(c)
                wavySeekView?.accentColor = c
                ambientGlowView?.accentColor = c
                volumeOverlayView?.accentColor = c
            }
        }

        if (target.onAccentColor != targetOnAccentColor) {
            targetOnAccentColor = target.onAccentColor
            onAccentColorAnim?.cancel()
            onAccentColorAnim = ColorExtractor.animateColor(
                currentOnAccentColor,
                target.onAccentColor,
                350L
            ) { c ->
                currentOnAccentColor = c
                playPauseIconDrawable?.tintColor = c
                playPauseBtn?.invalidate()
            }
        }
    }

    private fun applyColorsToViews() {
        ambientGlowView?.dominantColor = currentDominantColor
        ambientGlowView?.accentColor = currentVibrantAccent
        playPauseBgDrawable?.setColor(currentVibrantAccent)
        playPauseIconDrawable?.tintColor = currentOnAccentColor
        playPauseBtn?.invalidate()
        wavySeekView?.accentColor = currentVibrantAccent
        volumeOverlayView?.accentColor = currentVibrantAccent
        cardPager?.let { updateBackdropForPagerScroll(it.currentPage.toFloat()) }
    }

    private fun crossfadeCardMetadata(
        newTitle: String,
        newArtist: String,
        newArt: Bitmap,
        newBackdrop: Bitmap?
    ) {
        val slideOffset = dp(6).toFloat()
        val tv = titleView
        val av = artistView
        val iv = artView
        val bg = backdropArtView

        tv?.animate()?.cancel()
        av?.animate()?.cancel()
        iv?.animate()?.cancel()
        bg?.animate()?.cancel()

        tv?.animate()
            ?.alpha(0f)
            ?.translationY(-slideOffset)
            ?.setDuration(90L)
            ?.withEndAction {
                tv.text = newTitle
                tv.translationY = slideOffset
                tv.animate().alpha(1f).translationY(0f).setDuration(150L).start()
            }
            ?.start()

        av?.animate()
            ?.alpha(0f)
            ?.translationY(-slideOffset)
            ?.setDuration(90L)
            ?.withEndAction {
                av.text = newArtist
                av.visibility = if (newArtist.isEmpty()) View.GONE else View.VISIBLE
                av.translationY = slideOffset
                av.animate().alpha(1f).translationY(0f).setDuration(150L).start()
            }
            ?.start()

        iv?.animate()
            ?.alpha(0f)
            ?.translationY(-slideOffset)
            ?.setDuration(90L)
            ?.withEndAction {
                iv.setImageBitmap(newArt)
                iv.translationY = slideOffset
                iv.animate().alpha(1f).translationY(0f).setDuration(150L).start()
            }
            ?.start()

        if (bg != null) {
            bg.animate()
                .alpha(0.35f)
                .setDuration(120L)
                .withEndAction {
                    if (newBackdrop != null) {
                        bg.setImageBitmap(newBackdrop)
                    } else {
                        bg.setImageDrawable(null)
                    }
                    bg.animate().alpha(1f).setDuration(220L).start()
                }
                .start()
        }
    }

    private fun updateMediaProgressFromState(state: PlaybackState?) {
        if (isUserSeeking || state == null) return
        val basePos = state.position
        val computedPos = if (state.state == PlaybackState.STATE_PLAYING && state.lastPositionUpdateTime > 0L) {
            val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            (basePos + (elapsed * state.playbackSpeed).toLong()).coerceAtLeast(0L)
        } else {
            basePos.coerceAtLeast(0L)
        }
        val pos = if (currentDurationMs > 0L) computedPos.coerceIn(0L, currentDurationMs) else computedPos
        LyricsRepository.syncPlaybackPosition(pos)
        updateLyricDisplay(pos)
        if (currentDurationMs <= 0L) return
        wavySeekView?.progressMs = pos
        elapsedView?.text = formatTime(pos)
    }

    private fun updateLyricDisplay(positionMs: Long) {
        val lv = lyricView ?: return
        val hasMedia = currentActivities.any { it.type == LiveActivityManager.ActivityType.MEDIA }
        if (!hasMedia || !settings.showSyncedLyrics || !LyricsRepository.hasLyrics()) {
            if (lv.visibility != View.GONE) {
                lv.animate().cancel()
                lv.visibility = View.GONE
            }
            lastDisplayedLyric = null
            return
        }

        if (lv.visibility != View.VISIBLE) {
            lv.visibility = View.VISIBLE
        }
        val line = LyricsRepository.getLineAt(positionMs)
        val displayLine = line ?: "♪"
        val targetAlpha = if (line != null) 1f else 0.48f
        if (displayLine != lastDisplayedLyric) {
            lastDisplayedLyric = displayLine
            lv.animate().cancel()
            lv.alpha = 0.25f
            lv.text = displayLine
            lv.isSelected = settings.showMarqueeTitle
            lv.animate().alpha(targetAlpha).setDuration(140L).start()
        } else if (lv.alpha != targetAlpha) {
            lv.alpha = targetAlpha
        }
    }

    fun dismiss() {
        if (!isShowing || isDismissing) return
        isDismissing = true
        isShowing = false
        LiveActivityManager.isExpandedCardOpen = false
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(hideVolumeOverlayRunnable)
        unregisterAudioDeviceCallback()
        LiveActivityManager.removeListener(this)
        PillPreferences.removeListener(this)
        LyricsRepository.removeListener(this)
        stopBackdropAndColorAnimations()

        val card = cardContainer
        val root = rootContainer
        if (card == null || root == null) {
            isDismissing = false
            onDismissed()
            return
        }

        activeScaleXAnim?.cancel()
        activeScaleYAnim?.cancel()
        activeTransYAnim?.cancel()
        card.animate().cancel()

        if (anchorBottom) {
            card.pivotX = (card.width / 2f).coerceAtLeast(dp(64).toFloat())
            card.pivotY = card.height.toFloat()
        } else {
            card.pivotX = dp(32).toFloat()
            card.pivotY = 0f
        }

        val exitTransY = if (anchorBottom) dp(20).toFloat() else -dp(20).toFloat()
        card.animate()
            .scaleX(0.85f)
            .scaleY(0.85f)
            .translationY(exitTransY)
            .alpha(0f)
            .setDuration(140L)
            .withEndAction {
                removeRootSafely(root)
                rootContainer = null
                cardContainer = null
                clearBlurState()
                specularBorderDrawable = null
                windowLayoutParams = null
                isDismissing = false
                onDismissed()
            }
            .start()
    }

    fun dismissImmediate() {
        isShowing = false
        isDismissing = false
        LiveActivityManager.isExpandedCardOpen = false
        mainHandler.removeCallbacks(progressTicker)
        mainHandler.removeCallbacks(hideVolumeOverlayRunnable)
        activeScaleXAnim?.cancel()
        activeScaleYAnim?.cancel()
        activeTransYAnim?.cancel()
        stopBackdropAndColorAnimations()
        unregisterAudioDeviceCallback()
        unregisterCrossWindowBlurListener()
        LiveActivityManager.removeListener(this)
        PillPreferences.removeListener(this)
        LyricsRepository.removeListener(this)
        rootContainer?.let { removeRootSafely(it) }
        rootContainer = null
        cardContainer = null
        clearBlurState()
        specularBorderDrawable = null
        windowLayoutParams = null
    }

    private fun clearBlurState() {
        backgroundBlurDrawable = null
        fallbackGlassDrawable = null
        glassOverlayView = null
        frostedSheenDrawable = null
        blurSetRadiusMethod = null
        blurSetColorMethod = null
        viewSetBackgroundBlurRadiusMethod = null
        usingPlatformBlurDrawable = false
        lastAppliedBlurRadius = -1
        lastAppliedFrostColor = 0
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

    private fun computeTargetBlurRadiusPx(mediaVisibility: Float, hasMediaPage: Boolean): Int {
        if (!isBlurActive()) return 0
        return if (!hasMediaPage || settings.glassMediaCard) {
            settings.glassBlurRadiusPx
        } else {
            (settings.glassBlurRadiusPx * (1f - mediaVisibility)).roundToInt()
        }.coerceAtLeast(0)
    }

    private fun computeFrostOverlayColor(
        mediaVisibility: Float,
        hasMediaPage: Boolean,
        nonMediaTintColor: Int? = null
    ): Int {
        val blurActive = isBlurActive()
        if (!hasMediaPage) {
            return Material3ThemeHelper.computeExpandedGlassBaseColor(
                palette = currentPalette,
                tintStrengthPercent = settings.m3TintStrength,
                blurActive = blurActive,
                extraTintColor = nonMediaTintColor,
                extraTintRatio = if (nonMediaTintColor != null) 0.22f else 0f
            )
        }
        return if (settings.glassMediaCard) {
            val extraTint = if (settings.dynamicColors) {
                if (mediaVisibility >= 0.5f) currentDominantColor else (nonMediaTintColor ?: currentDominantColor)
            } else {
                null
            }
            val ratio = if (mediaVisibility >= 0.5f) 0.20f * mediaVisibility else 0.20f * (1f - mediaVisibility)
            Material3ThemeHelper.computeExpandedGlassBaseColor(
                palette = currentPalette,
                tintStrengthPercent = settings.m3TintStrength,
                blurActive = blurActive,
                extraTintColor = extraTint,
                extraTintRatio = ratio
            )
        } else {
            val glassColor = Material3ThemeHelper.computeExpandedGlassBaseColor(
                palette = currentPalette,
                tintStrengthPercent = settings.m3TintStrength,
                blurActive = blurActive,
                extraTintColor = nonMediaTintColor,
                extraTintRatio = if (nonMediaTintColor != null) 0.18f else 0f
            )
            ColorUtils.blendARGB(glassColor, 0xFF14141A.toInt(), mediaVisibility.coerceIn(0f, 1f))
        }
    }

    private fun setupViewScopedBlur(cardRoot: View) {
        val cornerRadiusPx = dp(24).toFloat()
        val mediaIndex = currentActivities.indexOfFirst { it.type == LiveActivityManager.ActivityType.MEDIA }
        val hasMediaPage = mediaIndex >= 0
        val pageOffset = cardPager?.currentPage?.toFloat() ?: 0f
        val mediaVisibility = if (hasMediaPage) (1f - abs(pageOffset - mediaIndex)).coerceIn(0f, 1f) else 0f
        val rawBlurRadiusPx = computeTargetBlurRadiusPx(mediaVisibility, hasMediaPage)
        val initialBlurRadiusPx = if (rawBlurRadiusPx > 0) rawBlurRadiusPx.coerceAtLeast(80) else 0
        val nearest = currentActivities.getOrNull(pageOffset.roundToInt().coerceIn(0, currentActivities.lastIndex.coerceAtLeast(0)))
        val nonMediaTint = if (settings.dynamicColors && nearest != null && nearest.type != LiveActivityManager.ActivityType.MEDIA) {
            nearest.dominantColor
        } else {
            null
        }
        val glassBaseColor = computeFrostOverlayColor(mediaVisibility, hasMediaPage, nonMediaTint)

        cardRoot.clipToOutline = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val viewRootImpl = View::class.java.getMethod("getViewRootImpl").invoke(cardRoot)
                if (viewRootImpl == null) {
                    Log.e(ModuleMain.TAG, "cardRoot.viewRootImpl was null inside doOnAttach")
                } else {
                    val createMethod = viewRootImpl.javaClass.getMethod("createBackgroundBlurDrawable")
                    val blurDrawable = createMethod.invoke(viewRootImpl) as? Drawable
                    if (blurDrawable == null) {
                        Log.e(ModuleMain.TAG, "createBackgroundBlurDrawable() returned null")
                    } else {
                        val setBlurRadius = blurDrawable.javaClass.getMethod(
                            "setBlurRadius",
                            Int::class.javaPrimitiveType
                        )
                        val setColor = blurDrawable.javaClass.getMethod(
                            "setColor",
                            Int::class.javaPrimitiveType
                        )
                        setBlurRadius.invoke(blurDrawable, initialBlurRadiusPx)
                        invokeBlurCornerRadius(blurDrawable, cornerRadiusPx)
                        setColor.invoke(blurDrawable, glassBaseColor)

                        backgroundBlurDrawable = blurDrawable
                        fallbackGlassDrawable = null
                        blurSetRadiusMethod = setBlurRadius
                        blurSetColorMethod = setColor
                        usingPlatformBlurDrawable = true
                        lastAppliedBlurRadius = initialBlurRadiusPx
                        lastAppliedFrostColor = glassBaseColor

                        cardRoot.background = blurDrawable
                        cardRoot.invalidate()
                        return
                    }
                }
            } catch (t: Throwable) {
                Log.e(ModuleMain.TAG, "Failed to initialize BackgroundBlurDrawable via reflection", t)
            }
        }

        // Fallback when createBackgroundBlurDrawable() is unavailable
        usingPlatformBlurDrawable = false
        backgroundBlurDrawable = null
        blurSetRadiusMethod = null
        blurSetColorMethod = null

        val fallbackBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(glassBaseColor)
        }
        fallbackGlassDrawable = fallbackBg
        cardRoot.background = fallbackBg
        cardRoot.clipToOutline = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val setBgBlurMethod = View::class.java.getMethod(
                    "setBackgroundBlurRadius",
                    Int::class.javaPrimitiveType
                )
                viewSetBackgroundBlurRadiusMethod = setBgBlurMethod
                setBgBlurMethod.invoke(cardRoot, initialBlurRadiusPx)
            } catch (t: Throwable) {
                Log.e(ModuleMain.TAG, "Failed to invoke setBackgroundBlurRadius fallback", t)
            }
        }
        lastAppliedBlurRadius = initialBlurRadiusPx
        lastAppliedFrostColor = glassBaseColor
    }

    private fun invokeBlurCornerRadius(blurDrawable: Drawable, cornerRadiusPx: Float) {
        try {
            blurDrawable.javaClass
                .getMethod("setCornerRadius", Float::class.javaPrimitiveType)
                .invoke(blurDrawable, cornerRadiusPx)
        } catch (t: Throwable) {
            try {
                blurDrawable.javaClass.getMethod(
                    "setCornerRadius",
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType
                ).invoke(blurDrawable, cornerRadiusPx, cornerRadiusPx, cornerRadiusPx, cornerRadiusPx)
            } catch (t2: Throwable) {
                Log.e(ModuleMain.TAG, "Failed to invoke setCornerRadius on BackgroundBlurDrawable", t2)
            }
        }
    }

    private fun updateViewBlur(blurRadiusPx: Int, frostOverlayColor: Int) {
        val cardRoot = cardContainer ?: return
        val clamped = blurRadiusPx.coerceAtLeast(0)
        val radiusChanged = clamped != lastAppliedBlurRadius
        val frostChanged = frostOverlayColor != lastAppliedFrostColor
        if (!radiusChanged && !frostChanged) return

        if (usingPlatformBlurDrawable && backgroundBlurDrawable != null) {
            val blurDrawable = backgroundBlurDrawable!!
            try {
                if (radiusChanged) {
                    blurSetRadiusMethod?.invoke(blurDrawable, clamped)
                }
                if (frostChanged) {
                    blurSetColorMethod?.invoke(blurDrawable, frostOverlayColor)
                }
                blurDrawable.invalidateSelf()
                cardRoot.invalidate()
            } catch (t: Throwable) {
                Log.e(ModuleMain.TAG, "Failed to update BackgroundBlurDrawable", t)
            }
        } else {
            if (frostChanged) {
                fallbackGlassDrawable?.setColor(frostOverlayColor)
            }
            if (radiusChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cardRoot.isAttachedToWindow) {
                try {
                    val method = viewSetBackgroundBlurRadiusMethod ?: View::class.java.getMethod(
                        "setBackgroundBlurRadius",
                        Int::class.javaPrimitiveType
                    ).also { viewSetBackgroundBlurRadiusMethod = it }
                    method.invoke(cardRoot, clamped)
                } catch (t: Throwable) {
                    Log.e(ModuleMain.TAG, "Failed to update setBackgroundBlurRadius", t)
                }
            }
            cardRoot.invalidate()
        }

        lastAppliedBlurRadius = clamped
        lastAppliedFrostColor = frostOverlayColor
    }

    private fun computeMediaScrimColor(): Int {
        return if (settings.glassMediaCard) {
            ColorExtractor.withAlpha(currentPalette.neutral1_900, 0x1A)
        } else {
            0x8C0C0C10.toInt()
        }
    }

    private fun registerCrossWindowBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || blurEnabledListener != null) return
        try {
            val listener = Consumer<Boolean> { enabled ->
                crossWindowBlurEnabled = enabled
                if (isShowing) {
                    cardPager?.let { updateBackdropForPagerScroll(it.currentPage.toFloat()) }
                }
            }
            blurEnabledListener = listener
            windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        } catch (_: Throwable) {
            blurEnabledListener = null
        }
    }

    private fun unregisterCrossWindowBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = blurEnabledListener as? Consumer<Boolean> ?: return
        try {
            windowManager.removeCrossWindowBlurEnabledListener(listener)
        } catch (_: Throwable) {
        } finally {
            blurEnabledListener = null
        }
    }

    private fun stopBackdropAndColorAnimations() {
        stopKenBurns()
        stopVinylSpin()
        dominantColorAnim?.cancel()
        accentColorAnim?.cancel()
        onAccentColorAnim?.cancel()
        dominantColorAnim = null
        accentColorAnim = null
        onAccentColorAnim = null
    }

    private fun removeRootSafely(root: View) {
        try {
            if (root.isAttachedToWindow) {
                windowManager.removeViewImmediate(root)
            }
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun createWindowParams(): WindowManager.LayoutParams {
        val type = when {
            windowToken != null -> 2017 // WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL
            showWhenLocked -> WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG
            else -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val screenWidthPx = getScreenWidthPx()
        val cardWidthPx = (screenWidthPx - dp(32)).coerceAtLeast(dp(200))
        val cardHeightPx = dp(computeCardHeightDp(settings.expandedArtworkSizeDp))
        var windowFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (showWhenLocked) {
            windowFlags = windowFlags or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        }

        return WindowManager.LayoutParams(
            cardWidthPx,
            cardHeightPx,
            type,
            windowFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = if (anchorBottom) {
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            } else {
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
            x = 0
            y = if (anchorBottom) {
                dp(bottomAnchorOffsetDp)
            } else {
                getStatusBarHeightPx() + dp(8)
            }
            if (windowToken != null) {
                token = windowToken
            }
        }
    }

    private fun getScreenWidthPx(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                windowManager.currentWindowMetrics.bounds.width()
            } catch (_: Throwable) {
                context.resources.displayMetrics.widthPixels
            }
        } else {
            context.resources.displayMetrics.widthPixels
        }
    }

    @SuppressLint("InternalInsetResource", "DiscouragedApi")
    private fun getStatusBarHeightPx(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) context.resources.getDimensionPixelSize(resId) else dp(32)
    }

    private fun createControlButton(
        icon: TransportIconDrawable,
        onClick: () -> Unit
    ): ImageView {
        val size = dp(36)
        val pad = dp(9)
        return ImageView(context).apply {
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginStart = dp(12)
                marginEnd = dp(12)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createPrimaryControlButton(
        bg: GradientDrawable,
        icon: TransportIconDrawable,
        onClick: (View) -> Unit
    ): ImageView {
        val size = dp(44)
        val pad = dp(11)
        return ImageView(context).apply {
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pad, pad, pad, pad)
            background = bg
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginStart = dp(12)
                marginEnd = dp(12)
            }
            setOnClickListener { onClick(it) }
        }
    }

    private fun createActionPillButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        onClick: (View) -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(bgColor)
            }
            setOnClickListener { onClick(it) }
        }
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
    ): SpringAnimation {
        return SpringAnimation(view, property, target).apply {
            spring.stiffness = stiffness
            spring.dampingRatio = dampingRatio
            start()
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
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

    private data class ActivityPageHolder(
        val root: FrameLayout,
        val bgView: View,
        val headerRow: LinearLayout,
        val iconView: ImageView,
        val titleView: TextView,
        val subtitleView: TextView,
        val readoutView: TextView,
        val progressView: SegmentedProgressView,
        val torchSlider: TorchBrightnessSlider,
        val actionsRow: LinearLayout
    )

    /**
     * Interactive Material 3 discrete brightness slider for multi-level camera torches.
     */
    private class TorchBrightnessSlider(context: Context) : View(context) {
        var maxLevel: Int = 1
            set(value) {
                val clamped = value.coerceAtLeast(1)
                if (field == clamped) return
                field = clamped
                level = level.coerceIn(1, field)
                invalidate()
            }

        var level: Int = 1
            set(value) {
                val clamped = value.coerceIn(1, maxLevel)
                if (field == clamped) return
                field = clamped
                invalidate()
            }

        var accentColor: Int = 0xFFFFB74D.toInt()
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var isDragging: Boolean = false
            private set

        var onLevelChangedListener: ((Int) -> Unit)? = null

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (maxLevel <= 1) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    isDragging = true
                    updateLevelFromX(event.x, initialDown = true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDragging) {
                        updateLevelFromX(event.x, initialDown = false)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        updateLevelFromX(event.x, initialDown = false)
                        isDragging = false
                        invalidate()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun updateLevelFromX(rawX: Float, initialDown: Boolean) {
            val pad = dpF(8f)
            val usableW = (width - pad * 2f).coerceAtLeast(1f)
            val fraction = ((rawX - pad) / usableW).coerceIn(0f, 1f)
            val nextLevel = (1 + (fraction * (maxLevel - 1)).roundToInt()).coerceIn(1, maxLevel)
            if (nextLevel != level) {
                level = nextLevel
                HapticHelper.clockTick(this)
                onLevelChangedListener?.invoke(nextLevel)
            } else if (initialDown) {
                HapticHelper.clockTick(this)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val pad = dpF(8f)
            val trackH = dpF(8f)
            val cy = h * 0.5f
            val left = pad
            val right = (w - pad).coerceAtLeast(left + 1f)
            val radius = trackH * 0.5f

            rect.set(left, cy - trackH * 0.5f, right, cy + trackH * 0.5f)
            trackPaint.color = 0x38FFFFFF
            canvas.drawRoundRect(rect, radius, radius, trackPaint)

            val denom = (maxLevel - 1).coerceAtLeast(1).toFloat()
            val fraction = ((level - 1) / denom).coerceIn(0f, 1f)
            val activeX = left + (right - left) * fraction

            if (activeX > left) {
                rect.set(left, cy - trackH * 0.5f, activeX, cy + trackH * 0.5f)
                trackPaint.color = accentColor
                canvas.drawRoundRect(rect, radius, radius, trackPaint)
            }

            // Subtle step tick dots for discrete strength levels
            if (maxLevel in 2..12) {
                val dotR = dpF(1.4f)
                for (step in 1..maxLevel) {
                    val stepFrac = (step - 1) / denom
                    val dx = left + (right - left) * stepFrac
                    thumbPaint.color = if (step <= level) 0x8018181B.toInt() else 0x55FFFFFF
                    canvas.drawCircle(dx, cy, dotR, thumbPaint)
                }
            }

            val thumbR = if (isDragging) dpF(9f) else dpF(7.5f)
            thumbPaint.color = ColorExtractor.withAlpha(accentColor, 95)
            canvas.drawCircle(activeX, cy, thumbR + dpF(2.5f), thumbPaint)
            thumbPaint.color = Color.WHITE
            canvas.drawCircle(activeX, cy, thumbR, thumbPaint)
        }

        private fun dpF(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    }

    /**
     * Renders either Android 16/17 `Notification.ProgressStyle` multi-color segments or
     * a standard smooth Material 3 determinate progress bar.
     */
    private class SegmentedProgressView(context: Context) : View(context) {
        var progress: Int = 0
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var progressMax: Int = 0
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var segments: List<LiveActivityManager.ProgressSegment> = emptyList()
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val barH = dpF(5f).coerceAtMost(h)
            val top = (h - barH) * 0.5f
            val bottom = top + barH
            val radius = barH * 0.5f
            val maxVal = progressMax.coerceAtLeast(1)
            val fraction = (progress.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)

            if (segments.isEmpty()) {
                paint.color = 0x38FFFFFF
                rect.set(0f, top, w, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)

                val fillW = (w * fraction).coerceAtLeast(if (fraction > 0f) barH else 0f)
                if (fillW > 0f) {
                    paint.color = accentColor
                    rect.set(0f, top, fillW, bottom)
                    canvas.drawRoundRect(rect, radius, radius, paint)
                }
            } else {
                val totalLen = segments.sumOf { it.length.coerceAtLeast(1) }.toFloat().coerceAtLeast(1f)
                val gap = dpF(2.5f)
                val usableW = (w - gap * (segments.size - 1)).coerceAtLeast(1f)
                var curX = 0f
                var consumed = 0f
                val targetProgressLen = fraction * totalLen

                for (seg in segments) {
                    val segLen = seg.length.coerceAtLeast(1).toFloat()
                    val segW = usableW * (segLen / totalLen)
                    val segColor = if (seg.color != 0) seg.color else accentColor

                    // Unfilled track for this segment
                    paint.color = ColorExtractor.withAlpha(segColor, 65)
                    rect.set(curX, top, curX + segW, bottom)
                    canvas.drawRoundRect(rect, radius, radius, paint)

                    // Filled portion of this segment
                    val segFillFrac = ((targetProgressLen - consumed) / segLen).coerceIn(0f, 1f)
                    if (segFillFrac > 0f) {
                        paint.color = segColor
                        rect.set(curX, top, curX + segW * segFillFrac, bottom)
                        canvas.drawRoundRect(rect, radius, radius, paint)
                    }
                    consumed += segLen
                    curX += segW + gap
                }
            }

            // Tracker dot
            val dotR = dpF(4.2f).coerceAtMost(h * 0.5f)
            val dotX = (w * fraction).coerceIn(dotR, (w - dotR).coerceAtLeast(dotR))
            thumbPaint.color = Color.WHITE
            canvas.drawCircle(dotX, h * 0.5f, dotR, thumbPaint)
        }

        private fun dpF(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    }

    /**
     * Horizontal snap pager constrained to `fixedHeightPx`, arbitrating smoothly between
     * child horizontal scrubbers (`requestDisallowInterceptTouchEvent`), vertical dismiss drags,
     * and page swipes.
     */
    private class SnapCardPager(
        context: Context,
        var fixedHeightPx: Int
    ) : ViewGroup(context) {

        var onPageSelectedListener: ((Int) -> Unit)? = null
        var onScrollFractionListener: ((Float) -> Unit)? = null

        var currentPage: Int = 0
            private set

        var isDragging: Boolean = false
            private set

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val minFlingVel = ViewConfiguration.get(context).scaledMinimumFlingVelocity
        private val scroller = OverScroller(context)
        private var velocityTracker: VelocityTracker? = null
        private var lastX = 0f
        private var downX = 0f
        private var downY = 0f

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val childWSpec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            val childHSpec = MeasureSpec.makeMeasureSpec(fixedHeightPx, MeasureSpec.EXACTLY)
            for (i in 0 until childCount) {
                getChildAt(i)?.measure(childWSpec, childHSpec)
            }
            setMeasuredDimension(w, fixedHeightPx)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val pageW = r - l
            val pageH = b - t
            for (i in 0 until childCount) {
                val child = getChildAt(i) ?: continue
                child.layout(i * pageW, 0, (i + 1) * pageW, pageH)
            }
            val targetX = currentPage * pageW
            if (scrollX != targetX && !isDragging && scroller.isFinished) {
                scrollTo(targetX, 0)
            }
        }

        fun setCurrentPage(index: Int, smooth: Boolean) {
            val clamped = index.coerceIn(0, (childCount - 1).coerceAtLeast(0))
            currentPage = clamped
            if (width <= 0) return
            val targetX = clamped * width
            if (smooth) {
                scroller.abortAnimation()
                val dx = targetX - scrollX
                scroller.startScroll(scrollX, 0, dx, 0, 260)
                postInvalidateOnAnimation()
            } else {
                scroller.abortAnimation()
                scrollTo(targetX, 0)
                onScrollFractionListener?.invoke(clamped.toFloat())
            }
        }

        override fun computeScroll() {
            if (scroller.computeScrollOffset()) {
                scrollTo(scroller.currX, 0)
                if (width > 0) {
                    onScrollFractionListener?.invoke(scrollX / width.toFloat())
                }
                postInvalidateOnAnimation()
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (childCount <= 1) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    lastX = ev.rawX
                    isDragging = false
                    if (!scroller.isFinished) {
                        scroller.abortAnimation()
                    }
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        isDragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (childCount <= 1 || width <= 0) return false
            velocityTracker = velocityTracker ?: VelocityTracker.obtain()
            velocityTracker?.addMovement(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    lastX = event.rawX
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val deltaX = lastX - event.rawX
                    lastX = event.rawX
                    val maxScroll = ((childCount - 1) * width).toFloat()
                    val nextScroll = (scrollX + deltaX).coerceIn(0f, maxScroll)
                    scrollTo(nextScroll.roundToInt(), 0)
                    onScrollFractionListener?.invoke(nextScroll / width.toFloat())
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null
                    isDragging = false

                    val prevPage = currentPage
                    val targetPage = when {
                        vx < -minFlingVel * 2 -> (currentPage + 1).coerceAtMost(childCount - 1)
                        vx > minFlingVel * 2 -> (currentPage - 1).coerceAtLeast(0)
                        else -> ((scrollX + width * 0.5f) / width).toInt().coerceIn(0, childCount - 1)
                    }
                    if (targetPage != prevPage) {
                        HapticHelper.clockTick(this)
                    }
                    setCurrentPage(targetPage, smooth = true)
                    onPageSelectedListener?.invoke(targetPage)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    /**
     * Compact pill-shaped page indicator dots shown at the bottom of stacked cards.
     */
    private class PageIndicatorView(context: Context) : View(context) {
        var pageCount: Int = 1
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
                invalidate()
            }

        var currentPage: Int = 0
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        var activeColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val dotSize = dpF(4.5f)
            val activeW = dpF(13f)
            val gap = dpF(5f)
            val totalW = if (pageCount <= 1) {
                0
            } else {
                (activeW + (pageCount - 1) * dotSize + (pageCount - 1) * gap).toInt() + dpF(4f).toInt()
            }
            setMeasuredDimension(resolveSize(totalW, widthMeasureSpec), resolveSize(dpF(8f).toInt(), heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (pageCount <= 1) return

            val dotSize = dpF(4.5f)
            val activeW = dpF(13f)
            val gap = dpF(5f)
            val totalW = activeW + (pageCount - 1) * dotSize + (pageCount - 1) * gap
            var x = (width - totalW) / 2f
            val cy = height / 2f
            val r = dotSize / 2f

            for (i in 0 until pageCount) {
                val w = if (i == currentPage) activeW else dotSize
                paint.color = if (i == currentPage) activeColor else 0x55FFFFFF
                rect.set(x, cy - r, x + w, cy + r)
                canvas.drawRoundRect(rect, r, r, paint)
                x += w + gap
            }
        }

        private fun dpF(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    }

    /**
     * Draws either a slow breathing radial color-glow (`AMBIENT_PULSE`) or a subtle
     * top-edge `vibrantAccent` glow (`SOLID_DARK_TOP_EDGE`).
     */
    private class AmbientGlowView(context: Context) : View(context) {

        enum class Mode {
            AMBIENT_PULSE,
            SOLID_DARK_TOP_EDGE
        }

        var mode: Mode = Mode.AMBIENT_PULSE
            set(value) {
                if (field == value) return
                field = value
                ensureLoop()
                invalidate()
            }

        var dominantColor: Int = ColorExtractor.DEFAULT_COLORS.dominantColor
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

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

        private var pulseTimeSec = 0f
        private var lastUptimeMs = 0L
        private var loopScheduled = false

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        private val frameRunnable = object : Runnable {
            override fun run() {
                loopScheduled = false
                if (!isAttachedToWindow) return

                val now = SystemClock.uptimeMillis()
                val dt = if (lastUptimeMs == 0L) 0.016f else ((now - lastUptimeMs).coerceIn(1L, 64L)) / 1000f
                lastUptimeMs = now

                if (isPlaying && mode == Mode.AMBIENT_PULSE) {
                    pulseTimeSec = (pulseTimeSec + dt) % (2f * PI.toFloat() * 100f)
                    invalidate()
                    scheduleNext()
                } else {
                    lastUptimeMs = 0L
                }
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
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
            if (isPlaying && mode == Mode.AMBIENT_PULSE && visibility == VISIBLE && !loopScheduled) {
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

            if (mode == Mode.SOLID_DARK_TOP_EDGE) {
                val radius = max(w, h) * 0.72f
                glowPaint.shader = RadialGradient(
                    w * 0.5f,
                    -h * 0.18f,
                    radius,
                    intArrayOf(
                        ColorExtractor.withAlpha(accentColor, 62),
                        ColorExtractor.withAlpha(dominantColor, 24),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, w, h, glowPaint)
                glowPaint.shader = null
                return
            }

            val breathA = (sin(pulseTimeSec * 1.15f) + 1f) * 0.5f
            val breathB = (sin(pulseTimeSec * 0.85f + 1.9f) + 1f) * 0.5f

            val domAlpha = (70 + (55 * breathA).toInt()).coerceIn(0, 255)
            val domRadius = max(w, h) * (0.62f + 0.14f * breathA)
            glowPaint.shader = RadialGradient(
                w * (0.24f + 0.08f * breathA),
                h * 0.35f,
                domRadius,
                intArrayOf(
                    ColorExtractor.withAlpha(dominantColor, domAlpha),
                    Color.TRANSPARENT
                ),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, glowPaint)

            val accAlpha = (52 + (58 * breathB).toInt()).coerceIn(0, 255)
            val accRadius = max(w, h) * (0.52f + 0.15f * breathB)
            glowPaint.shader = RadialGradient(
                w * (0.78f - 0.08f * breathB),
                h * 0.65f,
                accRadius,
                intArrayOf(
                    ColorExtractor.withAlpha(accentColor, accAlpha),
                    Color.TRANSPARENT
                ),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, glowPaint)
            glowPaint.shader = null
        }
    }

    /**
     * Subtle vinyl record groove & spindle overlay rendered over the circular cover art in `vinyl_art` mode.
     */
    private class VinylOverlayView(context: Context) : View(context) {
        private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x3AFFFFFF
        }
        private val spindleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xCCFFFFFF.toInt()
        }
        private val spindleHolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xE6121216.toInt()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(cx, cy)
            if (r <= 0f) return

            groovePaint.strokeWidth = r * 0.03f
            canvas.drawCircle(cx, cy, r * 0.84f, groovePaint)
            canvas.drawCircle(cx, cy, r * 0.66f, groovePaint)

            spindleRingPaint.strokeWidth = r * 0.055f
            canvas.drawCircle(cx, cy, r * 0.22f, spindleRingPaint)
            canvas.drawCircle(cx, cy, r * 0.15f, spindleHolePaint)
        }
    }

    /**
     * Crisp vector-style geometric media transport icon drawable with live tint support.
     */
    private class TransportIconDrawable(
        var kind: Kind,
        var tintColor: Int
    ) : Drawable() {

        enum class Kind {
            PLAY,
            PAUSE,
            PREV,
            NEXT
        }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val ox = b.left.toFloat()
            val oy = b.top.toFloat()
            paint.color = tintColor

            when (kind) {
                Kind.PLAY -> {
                    path.reset()
                    path.moveTo(ox + w * 0.28f, oy + h * 0.16f)
                    path.lineTo(ox + w * 0.84f, oy + h * 0.50f)
                    path.lineTo(ox + w * 0.28f, oy + h * 0.84f)
                    path.close()
                    canvas.drawPath(path, paint)
                }

                Kind.PAUSE -> {
                    val barW = w * 0.20f
                    val top = oy + h * 0.18f
                    val bottom = oy + h * 0.82f
                    val rad = barW * 0.35f
                    canvas.drawRoundRect(ox + w * 0.24f, top, ox + w * 0.24f + barW, bottom, rad, rad, paint)
                    canvas.drawRoundRect(ox + w * 0.56f, top, ox + w * 0.56f + barW, bottom, rad, rad, paint)
                }

                Kind.PREV -> {
                    val barW = w * 0.12f
                    canvas.drawRoundRect(
                        ox + w * 0.18f,
                        oy + h * 0.22f,
                        ox + w * 0.18f + barW,
                        oy + h * 0.78f,
                        barW * 0.4f,
                        barW * 0.4f,
                        paint
                    )
                    path.reset()
                    path.moveTo(ox + w * 0.80f, oy + h * 0.20f)
                    path.lineTo(ox + w * 0.36f, oy + h * 0.50f)
                    path.lineTo(ox + w * 0.80f, oy + h * 0.80f)
                    path.close()
                    canvas.drawPath(path, paint)
                }

                Kind.NEXT -> {
                    val barW = w * 0.12f
                    canvas.drawRoundRect(
                        ox + w * 0.70f,
                        oy + h * 0.22f,
                        ox + w * 0.70f + barW,
                        oy + h * 0.78f,
                        barW * 0.4f,
                        barW * 0.4f,
                        paint
                    )
                    path.reset()
                    path.moveTo(ox + w * 0.20f, oy + h * 0.20f)
                    path.lineTo(ox + w * 0.64f, oy + h * 0.50f)
                    path.lineTo(ox + w * 0.20f, oy + h * 0.80f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun computeCardHeightDp(artSizeDp: Int): Int {
        val clamped = artSizeDp.coerceIn(
            PillPreferences.MIN_EXPANDED_ARTWORK_SIZE_DP,
            PillPreferences.MAX_EXPANDED_ARTWORK_SIZE_DP
        )
        return if (clamped <= 52) CARD_HEIGHT_DP else CARD_HEIGHT_DP + (clamped - 52)
    }

    private fun computeMediaVerticalPaddingDp(artSizeDp: Int): Int {
        return if (artSizeDp >= 64) 12 else 10
    }

    private fun applyExpandedArtworkSize() {
        val artSizeDp = settings.expandedArtworkSizeDp
        val artSizePx = dp(artSizeDp)
        val vertPadPx = dp(computeMediaVerticalPaddingDp(artSizeDp))
        mediaPageView?.setPadding(dp(16), vertPadPx, dp(16), vertPadPx)

        artContainer?.let { host ->
            val lp = host.layoutParams
            if (lp != null && (lp.width != artSizePx || lp.height != artSizePx)) {
                lp.width = artSizePx
                lp.height = artSizePx
                host.layoutParams = lp
                host.invalidateOutline()
            }
        }

        val targetCardHeightPx = dp(computeCardHeightDp(artSizeDp))
        backdropArtView?.let { bg ->
            val lp = bg.layoutParams
            if (lp != null && lp.height != targetCardHeightPx) {
                lp.height = targetCardHeightPx
                bg.layoutParams = lp
            }
        }
        scrimView?.let { scrim ->
            val lp = scrim.layoutParams
            if (lp != null && lp.height != targetCardHeightPx) {
                lp.height = targetCardHeightPx
                scrim.layoutParams = lp
            }
        }
        ambientGlowView?.let { glow ->
            val lp = glow.layoutParams
            if (lp != null && lp.height != targetCardHeightPx) {
                lp.height = targetCardHeightPx
                glow.layoutParams = lp
            }
        }
        cardPager?.let { pager ->
            pager.fixedHeightPx = targetCardHeightPx
            val lp = pager.layoutParams
            if (lp != null && lp.height != targetCardHeightPx) {
                lp.height = targetCardHeightPx
                pager.layoutParams = lp
            }
            pager.requestLayout()
        }
        val params = windowLayoutParams
        val root = rootContainer
        if (params != null && root != null && root.isAttachedToWindow && params.height != targetCardHeightPx) {
            params.height = targetCardHeightPx
            try {
                windowManager.updateViewLayout(root, params)
            } catch (_: Throwable) {
            }
        }
    }

    private fun showVolumeOverlay(fraction: Float) {
        val overlay = volumeOverlayView ?: return
        mainHandler.removeCallbacks(hideVolumeOverlayRunnable)
        overlay.accentColor = currentVibrantAccent
        overlay.volumeFraction = fraction.coerceIn(0f, 1f)
        if (overlay.visibility != View.VISIBLE) {
            overlay.visibility = View.VISIBLE
            overlay.alpha = 0f
            overlay.scaleX = 0.92f
            overlay.scaleY = 0.92f
            overlay.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(110L)
                .start()
        } else {
            overlay.animate().cancel()
            overlay.alpha = 1f
            overlay.scaleX = 1f
            overlay.scaleY = 1f
        }
    }

    private fun scheduleHideVolumeOverlay() {
        mainHandler.removeCallbacks(hideVolumeOverlayRunnable)
        mainHandler.postDelayed(hideVolumeOverlayRunnable, 450L)
    }

    private fun registerAudioDeviceCallback() {
        val am = audioManager ?: return
        if (audioDeviceCallback != null) return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                refreshOutputSwitcherChip()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                refreshOutputSwitcherChip()
            }
        }
        audioDeviceCallback = cb
        try {
            am.registerAudioDeviceCallback(cb, mainHandler)
        } catch (_: Throwable) {
            audioDeviceCallback = null
        }
    }

    private fun unregisterAudioDeviceCallback() {
        val am = audioManager ?: return
        val cb = audioDeviceCallback ?: return
        audioDeviceCallback = null
        try {
            am.unregisterAudioDeviceCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun refreshOutputSwitcherChip() {
        val (kind, label) = resolveActiveAudioRoute()
        outputChipIconDrawable?.let { icon ->
            icon.kind = kind
            outputChipView?.invalidate()
        }
        outputChipLabelView?.text = label
    }

    private fun resolveActiveAudioRoute(): Pair<OutputRouteIconDrawable.RouteKind, String> {
        val controller = MediaSessionStateHolder.activeController
        if (controller?.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
            return OutputRouteIconDrawable.RouteKind.CAST to "Cast"
        }

        val am = audioManager
        if (am != null) {
            // 1. Prefer AudioManager.getDevicesForAttributes (SystemApi available in SystemUI on API 33+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                    val method = AudioManager::class.java.getMethod(
                        "getDevicesForAttributes",
                        AudioAttributes::class.java
                    )
                    val routed = method.invoke(am, attrs) as? List<*>
                    val info = routed?.firstOrNull { it is AudioDeviceInfo } as? AudioDeviceInfo
                    if (info != null) {
                        return mapAudioDeviceInfoToRoute(info)
                    }
                } catch (_: Throwable) {
                }
            }

            // 2. Fallback to MediaRouter selected route
            try {
                @Suppress("DEPRECATION")
                val mr = context.getSystemService(Context.MEDIA_ROUTER_SERVICE) as? MediaRouter
                @Suppress("DEPRECATION")
                val route = mr?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
                val routeName = route?.getName(context)?.toString()?.trim()
                if (route != null && !routeName.isNullOrBlank()) {
                    val deviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        route.deviceType
                    } else {
                        0
                    }
                    when (deviceType) {
                        MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH -> {
                            return OutputRouteIconDrawable.RouteKind.BLUETOOTH to routeName
                        }
                        MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER -> {
                            // Check if USB or wired output is active even if router says speaker
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            // 3. Fallback to connected AudioDeviceInfo scan
            val outputs = try {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            } catch (_: Throwable) {
                emptyArray()
            }
            val btDev = outputs.firstOrNull { isBluetoothAudioType(it.type) }
            if (btDev != null) {
                return mapAudioDeviceInfoToRoute(btDev)
            }
            val usbDev = outputs.firstOrNull { isUsbAudioType(it.type) }
            if (usbDev != null) {
                return mapAudioDeviceInfoToRoute(usbDev)
            }
            val wiredDev = outputs.firstOrNull { isWiredAudioType(it.type) }
            if (wiredDev != null) {
                return mapAudioDeviceInfoToRoute(wiredDev)
            }
        }

        return OutputRouteIconDrawable.RouteKind.PHONE to "Phone"
    }

    private fun isBluetoothAudioType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_BLE_BROADCAST))
    }

    private fun isUsbAudioType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    private fun isWiredAudioType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG
    }

    private fun mapAudioDeviceInfoToRoute(info: AudioDeviceInfo): Pair<OutputRouteIconDrawable.RouteKind, String> {
        val rawName = info.productName?.toString()?.trim()?.takeIf {
            it.isNotBlank() && !it.equals(Build.MODEL, ignoreCase = true)
        }
        return when {
            isBluetoothAudioType(info.type) -> {
                val label = rawName ?: HardwareActivityController.getActiveBluetoothDeviceName() ?: "Bluetooth"
                OutputRouteIconDrawable.RouteKind.BLUETOOTH to label
            }
            isUsbAudioType(info.type) -> {
                val label = rawName ?: "USB"
                OutputRouteIconDrawable.RouteKind.USB to label
            }
            isWiredAudioType(info.type) -> {
                val label = rawName ?: "Headphones"
                OutputRouteIconDrawable.RouteKind.WIRED to label
            }
            info.type == AudioDeviceInfo.TYPE_HDMI ||
                info.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                info.type == AudioDeviceInfo.TYPE_HDMI_EARC -> {
                OutputRouteIconDrawable.RouteKind.CAST to (rawName ?: "HDMI")
            }
            else -> OutputRouteIconDrawable.RouteKind.PHONE to "Phone"
        }
    }

    /**
     * Sleek frosted vertical volume level pill overlay rendered during right-half vertical drags.
     */
    private class VolumeOverlayView(context: Context) : View(context) {

        var volumeFraction: Float = 0.5f
            set(value) {
                val clamped = value.coerceIn(0f, 1f)
                if (field == clamped) return
                field = clamped
                invalidate()
            }

        var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xD412141C.toInt()
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x55FFFFFF
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x33FFFFFF
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val corner = w * 0.5f
            val strokeW = dpF(1f).coerceAtLeast(1f)
            borderPaint.strokeWidth = strokeW

            rect.set(strokeW * 0.5f, strokeW * 0.5f, w - strokeW * 0.5f, h - strokeW * 0.5f)
            canvas.drawRoundRect(rect, corner, corner, bgPaint)
            canvas.drawRoundRect(rect, corner, corner, borderPaint)

            // Percentage label at bottom
            val pct = (volumeFraction * 100f).roundToInt().coerceIn(0, 100)
            textPaint.textSize = dpF(9.5f)
            val labelY = h - dpF(9f)
            canvas.drawText("$pct%", w * 0.5f, labelY, textPaint)

            // Vertical bar track
            val trackW = dpF(8f)
            val trackLeft = (w - trackW) * 0.5f
            val trackTop = dpF(12f)
            val trackBottom = (h - dpF(24f)).coerceAtLeast(trackTop + dpF(16f))
            val trackRadius = trackW * 0.5f

            rect.set(trackLeft, trackTop, trackLeft + trackW, trackBottom)
            canvas.drawRoundRect(rect, trackRadius, trackRadius, trackPaint)

            val fillH = (trackBottom - trackTop) * volumeFraction
            if (fillH > 0.5f) {
                fillPaint.color = accentColor
                rect.set(
                    trackLeft,
                    (trackBottom - fillH).coerceAtLeast(trackTop),
                    trackLeft + trackW,
                    trackBottom
                )
                canvas.drawRoundRect(rect, trackRadius, trackRadius, fillPaint)
            }
        }

        private fun dpF(v: Float): Float =
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    }

    /**
     * Crisp vector icon drawable for the active audio output route chip.
     */
    private class OutputRouteIconDrawable(
        var kind: RouteKind,
        private val tintColor: Int
    ) : Drawable() {

        enum class RouteKind {
            PHONE,
            BLUETOOTH,
            USB,
            WIRED,
            CAST
        }

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tintColor
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tintColor
        }
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val ox = b.left.toFloat()
            val oy = b.top.toFloat()
            strokePaint.strokeWidth = (minOf(w, h) * 0.12f).coerceAtLeast(1.5f)

            when (kind) {
                RouteKind.BLUETOOTH -> {
                    path.reset()
                    path.moveTo(ox + w * 0.30f, oy + h * 0.30f)
                    path.lineTo(ox + w * 0.72f, oy + h * 0.68f)
                    path.lineTo(ox + w * 0.50f, oy + h * 0.86f)
                    path.lineTo(ox + w * 0.50f, oy + h * 0.14f)
                    path.lineTo(ox + w * 0.72f, oy + h * 0.32f)
                    path.lineTo(ox + w * 0.30f, oy + h * 0.70f)
                    canvas.drawPath(path, strokePaint)
                }

                RouteKind.USB -> {
                    canvas.drawLine(ox + w * 0.50f, oy + h * 0.16f, ox + w * 0.50f, oy + h * 0.84f, strokePaint)
                    canvas.drawLine(ox + w * 0.34f, oy + h * 0.30f, ox + w * 0.50f, oy + h * 0.14f, strokePaint)
                    canvas.drawLine(ox + w * 0.66f, oy + h * 0.30f, ox + w * 0.50f, oy + h * 0.14f, strokePaint)
                    canvas.drawCircle(ox + w * 0.50f, oy + h * 0.84f, w * 0.11f, fillPaint)
                    canvas.drawLine(ox + w * 0.50f, oy + h * 0.58f, ox + w * 0.24f, oy + h * 0.42f, strokePaint)
                    canvas.drawLine(ox + w * 0.50f, oy + h * 0.48f, ox + w * 0.76f, oy + h * 0.34f, strokePaint)
                }

                RouteKind.WIRED -> {
                    val arcRect = RectF(ox + w * 0.16f, oy + h * 0.16f, ox + w * 0.84f, oy + h * 0.84f)
                    canvas.drawArc(arcRect, 180f, 180f, false, strokePaint)
                    canvas.drawRoundRect(
                        RectF(ox + w * 0.14f, oy + h * 0.50f, ox + w * 0.32f, oy + h * 0.82f),
                        w * 0.08f,
                        w * 0.08f,
                        fillPaint
                    )
                    canvas.drawRoundRect(
                        RectF(ox + w * 0.68f, oy + h * 0.50f, ox + w * 0.86f, oy + h * 0.82f),
                        w * 0.08f,
                        w * 0.08f,
                        fillPaint
                    )
                }

                RouteKind.CAST -> {
                    canvas.drawRoundRect(
                        RectF(ox + w * 0.14f, oy + h * 0.18f, ox + w * 0.86f, oy + h * 0.74f),
                        w * 0.10f,
                        w * 0.10f,
                        strokePaint
                    )
                    canvas.drawCircle(ox + w * 0.24f, oy + h * 0.80f, w * 0.08f, fillPaint)
                }

                RouteKind.PHONE -> {
                    canvas.drawRoundRect(
                        RectF(ox + w * 0.28f, oy + h * 0.12f, ox + w * 0.72f, oy + h * 0.88f),
                        w * 0.10f,
                        w * 0.10f,
                        strokePaint
                    )
                    canvas.drawLine(ox + w * 0.43f, oy + h * 0.76f, ox + w * 0.57f, oy + h * 0.76f, strokePaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val CARD_HEIGHT_DP = 176
        private const val STIFFNESS_MEDIUM_LOW = 400f
    }
}
