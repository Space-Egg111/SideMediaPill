package com.sidemediapill

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.Volatile

/**
 * Shared settings contract and live in-memory snapshot for SideMediaPill,
 * synchronized via libxposed RemotePreferences ("side_media_pill_prefs").
 */
object PillPreferences {

    const val PREFS_NAME = "side_media_pill_prefs"

    const val KEY_ENABLED = "pill_enabled"
    const val KEY_MAX_WIDTH_DP = "pill_max_width_dp"
    const val KEY_CORNER_RADIUS_DP = "pill_corner_radius_dp"
    const val KEY_SHOW_ALBUM_ART = "show_album_art"
    const val KEY_SHOW_MARQUEE = "show_marquee_title"
    const val KEY_SHOW_SYNCED_LYRICS = "show_synced_lyrics"
    const val KEY_IGNORED_PACKAGES = "ignored_packages"
    const val KEY_SWIPE_ACTION = "horizontal_swipe_action"
    const val KEY_DYNAMIC_COLORS = "dynamic_colors"
    const val KEY_CARD_BACKDROP_STYLE = "card_backdrop_style"
    const val KEY_PROGRESS_BAR_STYLE = "progress_bar_style"
    const val KEY_WAVE_SPEED = "wave_speed"
    const val KEY_ABSORB_SYSTEM_CHIPS = "absorb_system_chips"
    const val KEY_GLASS_BLUR_RADIUS_PX = "glass_blur_radius_px"
    const val KEY_M3_TINT_STRENGTH = "m3_tint_strength"
    const val KEY_GLASS_MEDIA_CARD = "glass_media_card"
    const val KEY_LOCKSCREEN_PILL_ENABLED = "lockscreen_pill_enabled"
    const val KEY_LOCKSCREEN_BOTTOM_OFFSET_DP = "lockscreen_bottom_offset_dp"
    const val KEY_LOCKSCREEN_PILL_MAX_WIDTH_DP = "lockscreen_pill_max_width"
    const val KEY_LOCKSCREEN_PILL_HEIGHT_DP = "lockscreen_pill_height_dp"
    const val KEY_STATUS_BAR_PILL_HEIGHT_DP = "status_bar_pill_height_dp"
    const val KEY_STATUS_BAR_PILL_SCALE_PCT = "status_bar_pill_scale_pct"
    const val KEY_HAPTIC_FEEDBACK = "haptic_feedback"
    const val KEY_HW_FLASHLIGHT = "hw_flashlight_enabled"
    const val KEY_HW_BLUETOOTH = "hw_bluetooth_enabled"
    const val KEY_HW_CHARGING = "hw_charging_enabled"
    const val KEY_HW_HOTSPOT = "hw_hotspot_enabled"
    const val KEY_CATEGORY_TIMERS = "category_timers_clocks"
    const val KEY_CATEGORY_NAVIGATION = "category_navigation"
    const val KEY_CATEGORY_LIVE_UPDATES = "category_live_updates"
    const val KEY_CATEGORY_CALLS = "category_calls"
    const val KEY_CATEGORY_DOWNLOADS_RECORDINGS = "category_downloads_recordings"
    const val KEY_EXPANDED_ARTWORK_SIZE = "expanded_artwork_size"
    const val KEY_IGNORED_BLUETOOTH_DEVICES = "ignored_bluetooth_devices"
    const val KEY_BT_ACTIVITY_TIMEOUT_SEC = "bt_activity_timeout_sec"
    const val KEY_DOUBLE_TAP_PLAY_PAUSE = "double_tap_play_pause"
    const val KEY_VOLUME_SWIPE_GESTURE = "volume_swipe_gesture"
    const val KEY_AUTO_EXPAND_ENABLED = "auto_expand_enabled"
    const val KEY_AUTO_EXPAND_STYLE = "auto_expand_style"
    const val KEY_AUTO_EXPAND_DURATION_SEC = "auto_expand_duration_sec"
    const val KEY_AUTO_EXPAND_TRACK_CHANGE = "auto_expand_track_change"
    const val KEY_AUTO_EXPAND_BLUETOOTH = "auto_expand_bluetooth"
    const val KEY_AUTO_EXPAND_CHARGING = "auto_expand_charging"
    const val KEY_AUTO_EXPAND_TIMER_NAV = "auto_expand_timer_nav"
    const val KEY_STATUS_BAR_MODE = "status_bar_mode"
    const val KEY_FULL_BAR_RESTORE_WHEN_IDLE = "full_bar_restore_when_idle"
    const val KEY_FULL_BAR_SHOW_LYRICS = "full_bar_show_lyrics"
    const val KEY_FULL_BAR_SHOW_PROGRESS = "full_bar_show_progress"
    const val KEY_FULL_BAR_SHOW_SYSTEM_INFO = "full_bar_show_system_info"
    const val KEY_FULL_BAR_SHOW_STACK_DOTS = "full_bar_show_stack_dots"

    const val STATUS_BAR_MODE_COMPACT_PILL = "compact_pill"
    const val STATUS_BAR_MODE_FULL_BAR = "full_bar"

    const val SWIPE_SKIP_TRACK = "skip_track"
    const val SWIPE_PLAY_PAUSE = "play_pause"
    const val SWIPE_DISABLED = "disabled"

    const val AUTO_EXPAND_NONE = "none"
    const val AUTO_EXPAND_INLINE = "inline"
    const val AUTO_EXPAND_FULL = "full"

    const val BACKDROP_KEN_BURNS = "ken_burns"
    const val BACKDROP_AMBIENT_PULSE = "ambient_pulse"
    const val BACKDROP_VINYL_ART = "vinyl_art"
    const val BACKDROP_SOLID_DARK = "solid_dark"
    const val BACKDROP_AURORA_DRIFT = "aurora_drift"

    const val PROGRESS_SQUIGGLY_WAVE = "squiggly_wave"
    const val PROGRESS_DOUBLE_WAVE = "double_wave"
    const val PROGRESS_EQUALIZER_BARS = "equalizer_bars"
    const val PROGRESS_CLASSIC_PILL = "classic_pill"
    const val PROGRESS_COMET_TRAIL = "comet_trail"

    const val MIN_WIDTH_DP = 70
    const val MAX_WIDTH_DP = 180
    const val DEFAULT_MAX_WIDTH_DP = 115

    const val MIN_CORNER_RADIUS_DP = 8
    const val MAX_CORNER_RADIUS_DP = 24
    const val DEFAULT_CORNER_RADIUS_DP = 20

    const val MIN_WAVE_SPEED = 0.5f
    const val MAX_WAVE_SPEED = 2.0f
    const val DEFAULT_WAVE_SPEED = 1.0f

    const val MIN_BLUR_RADIUS_PX = 0
    const val MAX_BLUR_RADIUS_PX = 120
    const val DEFAULT_BLUR_RADIUS_PX = 90

    const val MIN_M3_TINT_STRENGTH = 14
    const val MAX_M3_TINT_STRENGTH = 45
    const val DEFAULT_M3_TINT_STRENGTH = 22

    const val MIN_LOCKSCREEN_OFFSET_DP = 16
    const val MAX_LOCKSCREEN_OFFSET_DP = 96
    const val DEFAULT_LOCKSCREEN_OFFSET_DP = 36

    const val MIN_LOCKSCREEN_WIDTH_DP = 160
    const val MAX_LOCKSCREEN_WIDTH_DP = 280
    const val DEFAULT_LOCKSCREEN_WIDTH_DP = 220

    const val MIN_STATUS_BAR_PILL_HEIGHT_DP = 20
    const val MAX_STATUS_BAR_PILL_HEIGHT_DP = 34
    const val DEFAULT_STATUS_BAR_PILL_HEIGHT_DP = 26

    const val MIN_STATUS_BAR_PILL_SCALE_PCT = 80
    const val MAX_STATUS_BAR_PILL_SCALE_PCT = 130
    const val DEFAULT_STATUS_BAR_PILL_SCALE_PCT = 100

    const val MIN_LOCKSCREEN_PILL_HEIGHT_DP = 32
    const val MAX_LOCKSCREEN_PILL_HEIGHT_DP = 52
    const val DEFAULT_LOCKSCREEN_PILL_HEIGHT_DP = 38

    const val MIN_EXPANDED_ARTWORK_SIZE_DP = 44
    const val MAX_EXPANDED_ARTWORK_SIZE_DP = 76
    const val DEFAULT_EXPANDED_ARTWORK_SIZE_DP = 60

    const val MIN_BT_ACTIVITY_TIMEOUT_SEC = 0
    const val MAX_BT_ACTIVITY_TIMEOUT_SEC = 120
    const val DEFAULT_BT_ACTIVITY_TIMEOUT_SEC = 15

    const val MIN_AUTO_EXPAND_DURATION_SEC = 2.0f
    const val MAX_AUTO_EXPAND_DURATION_SEC = 8.0f
    const val DEFAULT_AUTO_EXPAND_DURATION_SEC = 3.5f

    data class Snapshot(
        val enabled: Boolean = true,
        val maxWidthDp: Int = DEFAULT_MAX_WIDTH_DP,
        val cornerRadiusDp: Int = DEFAULT_CORNER_RADIUS_DP,
        val statusBarPillHeightDp: Int = DEFAULT_STATUS_BAR_PILL_HEIGHT_DP,
        val statusBarPillScalePct: Int = DEFAULT_STATUS_BAR_PILL_SCALE_PCT,
        val showAlbumArt: Boolean = true,
        val showMarqueeTitle: Boolean = true,
        val showSyncedLyrics: Boolean = true,
        val ignoredPackages: Set<String> = emptySet(),
        val swipeAction: String = SWIPE_SKIP_TRACK,
        val dynamicColors: Boolean = true,
        val cardBackdropStyle: String = BACKDROP_KEN_BURNS,
        val progressBarStyle: String = PROGRESS_SQUIGGLY_WAVE,
        val waveSpeed: Float = DEFAULT_WAVE_SPEED,
        val absorbSystemChips: Boolean = true,
        val glassBlurRadiusPx: Int = DEFAULT_BLUR_RADIUS_PX,
        val m3TintStrength: Int = DEFAULT_M3_TINT_STRENGTH,
        val glassMediaCard: Boolean = true,
        val lockscreenPillEnabled: Boolean = true,
        val lockscreenBottomOffsetDp: Int = DEFAULT_LOCKSCREEN_OFFSET_DP,
        val lockscreenPillMaxWidthDp: Int = DEFAULT_LOCKSCREEN_WIDTH_DP,
        val lockscreenPillHeightDp: Int = DEFAULT_LOCKSCREEN_PILL_HEIGHT_DP,
        val hapticFeedback: Boolean = true,
        val hwFlashlightEnabled: Boolean = true,
        val hwBluetoothEnabled: Boolean = true,
        val hwChargingEnabled: Boolean = true,
        val hwHotspotEnabled: Boolean = true,
        val categoryTimers: Boolean = true,
        val categoryNavigation: Boolean = true,
        val categoryLiveUpdates: Boolean = true,
        val categoryCalls: Boolean = true,
        val categoryDownloadsRecordings: Boolean = true,
        val expandedArtworkSizeDp: Int = DEFAULT_EXPANDED_ARTWORK_SIZE_DP,
        val ignoredBluetoothDevices: Set<String> = emptySet(),
        val btActivityTimeoutSec: Int = DEFAULT_BT_ACTIVITY_TIMEOUT_SEC,
        val doubleTapPlayPause: Boolean = true,
        val volumeSwipeGesture: Boolean = true,
        val autoExpandEnabled: Boolean = true,
        val autoExpandStyle: String = AUTO_EXPAND_INLINE,
        val autoExpandDurationSec: Float = DEFAULT_AUTO_EXPAND_DURATION_SEC,
        val autoExpandTrackChange: Boolean = true,
        val autoExpandBluetooth: Boolean = true,
        val autoExpandCharging: Boolean = true,
        val autoExpandTimerNav: Boolean = true,
        val statusBarMode: String = STATUS_BAR_MODE_COMPACT_PILL,
        val fullBarRestoreWhenIdle: Boolean = false,
        val fullBarShowLyrics: Boolean = true,
        val fullBarShowProgress: Boolean = true,
        val fullBarShowSystemInfo: Boolean = true,
        val fullBarShowStackDots: Boolean = true
    )

    interface Listener {
        fun onPreferencesChanged(snapshot: Snapshot)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    var current: Snapshot = Snapshot()
        private set

    fun readSnapshot(prefs: SharedPreferences): Snapshot {
        val backdrop = prefs.getString(KEY_CARD_BACKDROP_STYLE, BACKDROP_KEN_BURNS)
            ?.takeIf {
                it == BACKDROP_KEN_BURNS ||
                it == BACKDROP_AMBIENT_PULSE ||
                it == BACKDROP_VINYL_ART ||
                it == BACKDROP_SOLID_DARK ||
                it == BACKDROP_AURORA_DRIFT
            } ?: BACKDROP_KEN_BURNS

        val progressStyle = prefs.getString(KEY_PROGRESS_BAR_STYLE, PROGRESS_SQUIGGLY_WAVE)
            ?.takeIf {
                it == PROGRESS_SQUIGGLY_WAVE ||
                    it == PROGRESS_DOUBLE_WAVE ||
                    it == PROGRESS_EQUALIZER_BARS ||
                    it == PROGRESS_CLASSIC_PILL ||
                    it == PROGRESS_COMET_TRAIL
            } ?: PROGRESS_SQUIGGLY_WAVE

        val autoExpandStyle = prefs.getString(KEY_AUTO_EXPAND_STYLE, AUTO_EXPAND_INLINE)
            ?.takeIf {
                it == AUTO_EXPAND_NONE ||
                    it == AUTO_EXPAND_INLINE ||
                    it == AUTO_EXPAND_FULL
            } ?: AUTO_EXPAND_INLINE

        val statusBarMode = prefs.getString(KEY_STATUS_BAR_MODE, STATUS_BAR_MODE_COMPACT_PILL)
            ?.takeIf {
                it == STATUS_BAR_MODE_COMPACT_PILL ||
                    it == STATUS_BAR_MODE_FULL_BAR
            } ?: STATUS_BAR_MODE_COMPACT_PILL

        val rawBtTimeout = prefs.getInt(KEY_BT_ACTIVITY_TIMEOUT_SEC, DEFAULT_BT_ACTIVITY_TIMEOUT_SEC)
        val btTimeoutSec = if (rawBtTimeout <= 0) 0 else rawBtTimeout.coerceIn(5, MAX_BT_ACTIVITY_TIMEOUT_SEC)

        return Snapshot(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            maxWidthDp = prefs.getInt(KEY_MAX_WIDTH_DP, DEFAULT_MAX_WIDTH_DP)
                .coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP),
            cornerRadiusDp = prefs.getInt(KEY_CORNER_RADIUS_DP, DEFAULT_CORNER_RADIUS_DP)
                .coerceIn(MIN_CORNER_RADIUS_DP, MAX_CORNER_RADIUS_DP),
            statusBarPillHeightDp = prefs.getInt(KEY_STATUS_BAR_PILL_HEIGHT_DP, DEFAULT_STATUS_BAR_PILL_HEIGHT_DP)
                .coerceIn(MIN_STATUS_BAR_PILL_HEIGHT_DP, MAX_STATUS_BAR_PILL_HEIGHT_DP),
            statusBarPillScalePct = prefs.getInt(KEY_STATUS_BAR_PILL_SCALE_PCT, DEFAULT_STATUS_BAR_PILL_SCALE_PCT)
                .coerceIn(MIN_STATUS_BAR_PILL_SCALE_PCT, MAX_STATUS_BAR_PILL_SCALE_PCT),
            showAlbumArt = prefs.getBoolean(KEY_SHOW_ALBUM_ART, true),
            showMarqueeTitle = prefs.getBoolean(KEY_SHOW_MARQUEE, true),
            showSyncedLyrics = prefs.getBoolean(KEY_SHOW_SYNCED_LYRICS, true),
            ignoredPackages = prefs.getStringSet(KEY_IGNORED_PACKAGES, null)?.toSet() ?: emptySet(),
            swipeAction = prefs.getString(KEY_SWIPE_ACTION, SWIPE_SKIP_TRACK)
                ?.takeIf { it == SWIPE_SKIP_TRACK || it == SWIPE_PLAY_PAUSE || it == SWIPE_DISABLED }
                ?: SWIPE_SKIP_TRACK,
            dynamicColors = prefs.getBoolean(KEY_DYNAMIC_COLORS, true),
            cardBackdropStyle = backdrop,
            progressBarStyle = progressStyle,
            waveSpeed = prefs.getFloat(KEY_WAVE_SPEED, DEFAULT_WAVE_SPEED)
                .coerceIn(MIN_WAVE_SPEED, MAX_WAVE_SPEED),
            absorbSystemChips = prefs.getBoolean(KEY_ABSORB_SYSTEM_CHIPS, true),
            glassBlurRadiusPx = prefs.getInt(KEY_GLASS_BLUR_RADIUS_PX, DEFAULT_BLUR_RADIUS_PX)
                .coerceIn(MIN_BLUR_RADIUS_PX, MAX_BLUR_RADIUS_PX),
            m3TintStrength = prefs.getInt(KEY_M3_TINT_STRENGTH, DEFAULT_M3_TINT_STRENGTH)
                .coerceIn(MIN_M3_TINT_STRENGTH, MAX_M3_TINT_STRENGTH),
            glassMediaCard = prefs.getBoolean(KEY_GLASS_MEDIA_CARD, true),
            lockscreenPillEnabled = prefs.getBoolean(KEY_LOCKSCREEN_PILL_ENABLED, true),
            lockscreenBottomOffsetDp = prefs.getInt(KEY_LOCKSCREEN_BOTTOM_OFFSET_DP, DEFAULT_LOCKSCREEN_OFFSET_DP)
                .coerceIn(MIN_LOCKSCREEN_OFFSET_DP, MAX_LOCKSCREEN_OFFSET_DP),
            lockscreenPillMaxWidthDp = prefs.getInt(KEY_LOCKSCREEN_PILL_MAX_WIDTH_DP, DEFAULT_LOCKSCREEN_WIDTH_DP)
                .coerceIn(MIN_LOCKSCREEN_WIDTH_DP, MAX_LOCKSCREEN_WIDTH_DP),
            lockscreenPillHeightDp = prefs.getInt(KEY_LOCKSCREEN_PILL_HEIGHT_DP, DEFAULT_LOCKSCREEN_PILL_HEIGHT_DP)
                .coerceIn(MIN_LOCKSCREEN_PILL_HEIGHT_DP, MAX_LOCKSCREEN_PILL_HEIGHT_DP),
            hapticFeedback = prefs.getBoolean(KEY_HAPTIC_FEEDBACK, true),
            hwFlashlightEnabled = prefs.getBoolean(KEY_HW_FLASHLIGHT, true),
            hwBluetoothEnabled = prefs.getBoolean(KEY_HW_BLUETOOTH, true),
            hwChargingEnabled = prefs.getBoolean(KEY_HW_CHARGING, true),
            hwHotspotEnabled = prefs.getBoolean(KEY_HW_HOTSPOT, true),
            categoryTimers = prefs.getBoolean(KEY_CATEGORY_TIMERS, true),
            categoryNavigation = prefs.getBoolean(KEY_CATEGORY_NAVIGATION, true),
            categoryLiveUpdates = prefs.getBoolean(KEY_CATEGORY_LIVE_UPDATES, true),
            categoryCalls = prefs.getBoolean(KEY_CATEGORY_CALLS, true),
            categoryDownloadsRecordings = prefs.getBoolean(KEY_CATEGORY_DOWNLOADS_RECORDINGS, true),
            expandedArtworkSizeDp = prefs.getInt(KEY_EXPANDED_ARTWORK_SIZE, DEFAULT_EXPANDED_ARTWORK_SIZE_DP)
                .coerceIn(MIN_EXPANDED_ARTWORK_SIZE_DP, MAX_EXPANDED_ARTWORK_SIZE_DP),
            ignoredBluetoothDevices = prefs.getStringSet(KEY_IGNORED_BLUETOOTH_DEVICES, null)?.toSet() ?: emptySet(),
            btActivityTimeoutSec = btTimeoutSec,
            doubleTapPlayPause = prefs.getBoolean(KEY_DOUBLE_TAP_PLAY_PAUSE, true),
            volumeSwipeGesture = prefs.getBoolean(KEY_VOLUME_SWIPE_GESTURE, true),
            autoExpandEnabled = prefs.getBoolean(KEY_AUTO_EXPAND_ENABLED, true),
            autoExpandStyle = autoExpandStyle,
            autoExpandDurationSec = prefs.getFloat(KEY_AUTO_EXPAND_DURATION_SEC, DEFAULT_AUTO_EXPAND_DURATION_SEC)
                .coerceIn(MIN_AUTO_EXPAND_DURATION_SEC, MAX_AUTO_EXPAND_DURATION_SEC),
            autoExpandTrackChange = prefs.getBoolean(KEY_AUTO_EXPAND_TRACK_CHANGE, true),
            autoExpandBluetooth = prefs.getBoolean(KEY_AUTO_EXPAND_BLUETOOTH, true),
            autoExpandCharging = prefs.getBoolean(KEY_AUTO_EXPAND_CHARGING, true),
            autoExpandTimerNav = prefs.getBoolean(KEY_AUTO_EXPAND_TIMER_NAV, true),
            statusBarMode = statusBarMode,
            fullBarRestoreWhenIdle = prefs.getBoolean(KEY_FULL_BAR_RESTORE_WHEN_IDLE, false),
            fullBarShowLyrics = prefs.getBoolean(KEY_FULL_BAR_SHOW_LYRICS, true),
            fullBarShowProgress = prefs.getBoolean(KEY_FULL_BAR_SHOW_PROGRESS, true),
            fullBarShowSystemInfo = prefs.getBoolean(KEY_FULL_BAR_SHOW_SYSTEM_INFO, true),
            fullBarShowStackDots = prefs.getBoolean(KEY_FULL_BAR_SHOW_STACK_DOTS, true)
        )
    }

    fun updateFrom(prefs: SharedPreferences) {
        val next = readSnapshot(prefs)
        if (next == current) return
        current = next
        mainHandler.post {
            for (listener in listeners) {
                listener.onPreferencesChanged(next)
            }
        }
    }

    fun addListener(listener: Listener, notifyImmediately: Boolean = true) {
        listeners.add(listener)
        if (notifyImmediately) {
            listener.onPreferencesChanged(current)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }
}
