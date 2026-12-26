package com.sidemediapill

import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.Volatile
import kotlin.math.roundToLong

/**
 * Coordinates event-triggered auto-expansion previews (`none`, `inline`, `full`) for
 * track changes, Bluetooth connections, charger plug-ins, and newly started timers/navigation.
 */
object AutoExpandController : LiveActivityManager.Listener, PillPreferences.Listener {

    enum class EventType {
        TRACK_CHANGE,
        BLUETOOTH_CONNECT,
        CHARGING_PLUG_IN,
        TIMER_NAV_START
    }

    data class InlineExpansionState(
        val active: Boolean = false,
        val eventType: EventType? = null,
        val activityId: String? = null,
        val inlineText: String? = null,
        val maxWidthDp: Int = INLINE_EXPAND_WIDTH_DP
    )

    interface Listener {
        fun onInlineExpansionChanged(state: InlineExpansionState)
        fun onRequestFullCardAutoExpand(activityId: String, durationMs: Long)
        fun onRequestFullCardAutoDismiss()
    }

    const val INLINE_EXPAND_WIDTH_DP = 240
    private const val STARTUP_GRACE_MS = 2500L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val knownTimerNavIds = HashSet<String>()

    @Volatile
    private var initialized = false

    @Volatile
    private var initElapsedMs = 0L

    @Volatile
    private var keyguardManager: KeyguardManager? = null

    @Volatile
    private var lastMediaTrackKey: String? = null

    @Volatile
    private var hasObservedInitialMedia = false

    @Volatile
    var inlineState: InlineExpansionState = InlineExpansionState()
        private set

    @Volatile
    var isFullCardAutoExpanded: Boolean = false
        private set

    private var inlineCollapseRunnable: Runnable? = null
    private var fullCardAutoDismissRunnable: Runnable? = null

    fun init(context: Context) {
        val appCtx = context.applicationContext ?: context
        keyguardManager = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (initialized) return
        initialized = true
        initElapsedMs = SystemClock.elapsedRealtime()
        LiveActivityManager.addListener(this, notifyImmediately = true)
        PillPreferences.addListener(this, notifyImmediately = false)
    }

    fun addListener(listener: Listener, notifyImmediately: Boolean = true) {
        listeners.add(listener)
        if (notifyImmediately) {
            listener.onInlineExpansionChanged(inlineState)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun isEventEnabled(eventType: EventType, prefs: PillPreferences.Snapshot = PillPreferences.current): Boolean {
        if (!prefs.enabled || !prefs.autoExpandEnabled) return false
        return when (eventType) {
            EventType.TRACK_CHANGE -> prefs.autoExpandTrackChange
            EventType.BLUETOOTH_CONNECT -> prefs.autoExpandBluetooth
            EventType.CHARGING_PLUG_IN -> prefs.autoExpandCharging
            EventType.TIMER_NAV_START -> prefs.autoExpandTimerNav
        }
    }

    fun getEffectivePopInDurationMs(eventType: EventType, defaultDurationMs: Long): Long {
        val prefs = PillPreferences.current
        if (!isEventEnabled(eventType, prefs)) return defaultDurationMs
        if (prefs.autoExpandStyle == PillPreferences.AUTO_EXPAND_NONE) return defaultDurationMs
        val configuredMs = (prefs.autoExpandDurationSec * 1000f).roundToLong().coerceIn(2000L, 8000L)
        return maxOf(defaultDurationMs, configuredMs)
    }

    fun onBluetoothConnected(activity: LiveActivityManager.LiveActivity) {
        runOnMain {
            triggerEvent(EventType.BLUETOOTH_CONNECT, activity)
        }
    }

    fun onChargerPluggedIn(activity: LiveActivityManager.LiveActivity) {
        runOnMain {
            triggerEvent(EventType.CHARGING_PLUG_IN, activity)
        }
    }

    fun onUserInteractedWithExpandedCard() {
        cancelFullCardAutoDismiss()
    }

    fun onExpandedCardClosed() {
        fullCardAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        fullCardAutoDismissRunnable = null
        isFullCardAutoExpanded = false
    }

    fun cancelFullCardAutoDismiss() {
        fullCardAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        fullCardAutoDismissRunnable = null
        isFullCardAutoExpanded = false
    }

    fun clearInlineExpansion() {
        inlineCollapseRunnable?.let { mainHandler.removeCallbacks(it) }
        inlineCollapseRunnable = null
        if (inlineState.active) {
            inlineState = InlineExpansionState(active = false)
            notifyInlineChanged()
        }
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        if (!snapshot.enabled || !snapshot.autoExpandEnabled || snapshot.autoExpandStyle == PillPreferences.AUTO_EXPAND_NONE) {
            clearInlineExpansion()
            cancelFullCardAutoDismiss()
        } else if (snapshot.autoExpandStyle != PillPreferences.AUTO_EXPAND_INLINE) {
            clearInlineExpansion()
        }
    }

    override fun onLiveActivitiesChanged(
        activities: List<LiveActivityManager.LiveActivity>,
        selectedActivity: LiveActivityManager.LiveActivity?
    ) {
        val now = SystemClock.elapsedRealtime()
        val withinStartupGrace = now - initElapsedMs < STARTUP_GRACE_MS

        // 1. Track Change detection
        val media = activities.firstOrNull { it.type == LiveActivityManager.ActivityType.MEDIA }
        if (media != null) {
            val trackKey = "${media.title.trim()}|${media.subtitle.trim()}"
            if (!hasObservedInitialMedia && withinStartupGrace) {
                hasObservedInitialMedia = true
                lastMediaTrackKey = trackKey
            } else if (trackKey != lastMediaTrackKey) {
                hasObservedInitialMedia = true
                lastMediaTrackKey = trackKey
                if (media.title.isNotBlank() && !media.title.equals("Playing", ignoreCase = true)) {
                    triggerEvent(EventType.TRACK_CHANGE, media)
                }
            }
        } else {
            lastMediaTrackKey = null
            hasObservedInitialMedia = true
        }

        // 2. Timer / Navigation Start detection
        val currentTimerNav = activities.filter {
            it.type == LiveActivityManager.ActivityType.TIMER_STOPWATCH ||
                it.type == LiveActivityManager.ActivityType.NAVIGATION
        }
        val currentIds = currentTimerNav.mapTo(HashSet()) { it.id }
        knownTimerNavIds.retainAll(currentIds)

        if (withinStartupGrace) {
            knownTimerNavIds.addAll(currentIds)
        } else {
            for (act in currentTimerNav) {
                if (knownTimerNavIds.add(act.id)) {
                    triggerEvent(EventType.TIMER_NAV_START, act)
                }
            }
        }

        // If an inline-expanded activity disappeared, collapse immediately
        val activeInlineId = inlineState.activityId
        if (inlineState.active && activeInlineId != null && activities.none { it.id == activeInlineId }) {
            clearInlineExpansion()
        }
    }

    private fun triggerEvent(eventType: EventType, activity: LiveActivityManager.LiveActivity) {
        val prefs = PillPreferences.current
        if (!isEventEnabled(eventType, prefs)) return
        if (keyguardManager?.isKeyguardLocked == true) return

        val durationMs = (prefs.autoExpandDurationSec * 1000f).roundToLong().coerceIn(2000L, 8000L)

        when (prefs.autoExpandStyle) {
            PillPreferences.AUTO_EXPAND_NONE -> {
                // Quiet in-place update without resizing or opening popup
                return
            }

            PillPreferences.AUTO_EXPAND_INLINE -> {
                cancelFullCardAutoDismiss()
                inlineCollapseRunnable?.let { mainHandler.removeCallbacks(it) }

                if (eventType == EventType.TIMER_NAV_START || eventType == EventType.TRACK_CHANGE) {
                    LiveActivityManager.spotlightActivity(activity.id, durationMs)
                }

                val inlineText = buildInlineText(eventType, activity)
                inlineState = InlineExpansionState(
                    active = true,
                    eventType = eventType,
                    activityId = activity.id,
                    inlineText = inlineText,
                    maxWidthDp = maxOf(prefs.maxWidthDp, INLINE_EXPAND_WIDTH_DP)
                )
                notifyInlineChanged()

                val collapse = Runnable {
                    inlineCollapseRunnable = null
                    inlineState = InlineExpansionState(active = false)
                    notifyInlineChanged()
                }
                inlineCollapseRunnable = collapse
                mainHandler.postDelayed(collapse, durationMs)
            }

            PillPreferences.AUTO_EXPAND_FULL -> {
                clearInlineExpansion()
                // Do not hijack a card the user manually opened
                if (LiveActivityManager.isExpandedCardOpen && !isFullCardAutoExpanded) {
                    return
                }
                if (eventType == EventType.TIMER_NAV_START || eventType == EventType.TRACK_CHANGE) {
                    LiveActivityManager.spotlightActivity(activity.id, durationMs)
                } else {
                    LiveActivityManager.setSelectedActivityId(activity.id, clearSpotlight = false)
                }

                isFullCardAutoExpanded = true
                fullCardAutoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
                val dismissTask = Runnable {
                    fullCardAutoDismissRunnable = null
                    if (isFullCardAutoExpanded) {
                        isFullCardAutoExpanded = false
                        for (listener in listeners) {
                            listener.onRequestFullCardAutoDismiss()
                        }
                    }
                }
                fullCardAutoDismissRunnable = dismissTask
                mainHandler.postDelayed(dismissTask, durationMs)

                for (listener in listeners) {
                    listener.onRequestFullCardAutoExpand(activity.id, durationMs)
                }
            }
        }
    }

    private fun buildInlineText(
        eventType: EventType,
        activity: LiveActivityManager.LiveActivity
    ): String {
        return when (eventType) {
            EventType.TRACK_CHANGE -> {
                if (activity.subtitle.isNotBlank()) {
                    "${activity.title} · ${activity.subtitle}"
                } else {
                    activity.title
                }
            }

            EventType.BLUETOOTH_CONNECT -> {
                if (activity.bluetoothBatteryPercent in 0..100) {
                    "${activity.title} · ${activity.bluetoothBatteryPercent}%"
                } else {
                    "${activity.title} · Connected"
                }
            }

            EventType.CHARGING_PLUG_IN -> {
                activity.shortPillText.ifBlank {
                    activity.subtitle.ifBlank { activity.title }
                }
            }

            EventType.TIMER_NAV_START -> {
                if (activity.type == LiveActivityManager.ActivityType.NAVIGATION) {
                    val primary = activity.shortPillText.ifBlank { activity.title }
                    val eta = activity.statusBadgeText?.takeIf { it.isNotBlank() }
                    if (eta != null && !primary.contains(eta, ignoreCase = true)) {
                        "$primary · $eta"
                    } else {
                        primary
                    }
                } else {
                    val readout = activity.formatCompactReadout()
                    if (readout.isNotBlank() && !activity.title.equals(readout, ignoreCase = true)) {
                        "${activity.title} · $readout"
                    } else {
                        activity.title
                    }
                }
            }
        }
    }

    private fun notifyInlineChanged() {
        val snapshot = inlineState
        for (listener in listeners) {
            listener.onInlineExpansionChanged(snapshot)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
