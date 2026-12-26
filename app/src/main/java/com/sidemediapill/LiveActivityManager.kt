package com.sidemediapill

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.Volatile

/**
 * Unified Samsung Now Bar-style activity stack coordinating active media sessions
 * and ongoing system/third-party live activities from SystemUI (calls, navigation,
 * timers/stopwatches/alarms, Android 16/17 ProgressStyle live updates, downloads,
 * screen/voice recordings, and hotspot).
 */
object LiveActivityManager : MediaSessionStateHolder.Listener, PillPreferences.Listener {

    enum class ActivityType {
        MEDIA,
        CALL,
        NAVIGATION,
        TIMER_STOPWATCH,
        LIVE_UPDATE,
        DOWNLOAD_RECORDING,
        FLASHLIGHT,
        BLUETOOTH_AUDIO,
        CHARGING,
        HOTSPOT
    }

    data class ActionItem(
        val label: String,
        val pendingIntent: PendingIntent
    )

    data class ProgressSegment(
        val length: Int,
        val color: Int
    )

    data class LiveActivity(
        val id: String,
        val type: ActivityType,
        val title: String,
        val subtitle: String = "",
        val isPlaying: Boolean = false,
        val dominantColor: Int = ColorExtractor.DEFAULT_COLORS.dominantColor,
        val vibrantAccent: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent,
        val onAccentColor: Int = ColorExtractor.DEFAULT_COLORS.onAccentColor,
        // Media fields
        val mediaArt: Bitmap? = null,
        val controller: MediaController? = null,
        val metadata: MediaMetadata? = null,
        val playbackState: PlaybackState? = null,
        // Notification / Live Activity fields
        val notificationKey: String? = null,
        val packageName: String? = null,
        val appIcon: Bitmap? = null,
        val baseElapsedRealtimeMs: Long = 0L,
        val isCountdown: Boolean = false,
        val isChronometerRunning: Boolean = false,
        val frozenDisplayText: String? = null,
        val progressValue: Int = 0,
        val progressMax: Int = 0,
        val isProgressIndeterminate: Boolean = false,
        val progressSegments: List<ProgressSegment> = emptyList(),
        val statusBadgeText: String? = null,
        val shortPillText: String = "",
        val postedTimeMs: Long = 0L,
        val contentIntent: PendingIntent? = null,
        val actions: List<ActionItem> = emptyList(),
        // Hardware event fields
        val torchCameraId: String? = null,
        val torchStrengthLevel: Int = 1,
        val torchMaxStrengthLevel: Int = 1,
        val bluetoothDeviceAddress: String? = null,
        val bluetoothBatteryPercent: Int = -1,
        val chargingWatts: Float = 0f,
        val chargingBatteryPercent: Int = -1,
        val hotspotClientCount: Int = 0
    ) {
        fun hasLiveTimer(): Boolean = baseElapsedRealtimeMs > 0L && isChronometerRunning

        fun formatTimerReadout(nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()): String {
            if (frozenDisplayText != null) return frozenDisplayText
            if (baseElapsedRealtimeMs <= 0L) {
                return when {
                    progressMax > 0 -> {
                        val pct = ((progressValue * 100f) / progressMax).toInt().coerceIn(0, 100)
                        "$pct%"
                    }
                    !statusBadgeText.isNullOrBlank() -> statusBadgeText
                    else -> "00:00"
                }
            }
            val diffMs = if (isCountdown) {
                (baseElapsedRealtimeMs - nowElapsedRealtimeMs).coerceAtLeast(0L)
            } else {
                (nowElapsedRealtimeMs - baseElapsedRealtimeMs).coerceAtLeast(0L)
            }
            val totalSec = diffMs / 1000L
            val hours = totalSec / 3600L
            val mins = (totalSec % 3600L) / 60L
            val secs = totalSec % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
            } else {
                String.format(Locale.US, "%02d:%02d", mins, secs)
            }
        }

        fun formatCompactReadout(nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()): String {
            if (baseElapsedRealtimeMs > 0L) {
                return formatTimerReadout(nowElapsedRealtimeMs)
            }
            if (frozenDisplayText != null) {
                return frozenDisplayText
            }
            if (!statusBadgeText.isNullOrBlank()) {
                return statusBadgeText
            }
            if (progressMax > 0) {
                val pct = ((progressValue * 100f) / progressMax).toInt().coerceIn(0, 100)
                return "$pct%"
            }
            return ""
        }
    }

    interface Listener {
        fun onLiveActivitiesChanged(
            activities: List<LiveActivity>,
            selectedActivity: LiveActivity?
        )
    }

    private const val MEDIA_ACTIVITY_ID = "media_session"
    private const val NOTIF_PREFIX = "notif:"
    private const val FLAG_PROMOTED_ONGOING = 0x00020000

    private val NAVIGATION_PACKAGES = setOf(
        "com.google.android.apps.maps",
        "com.waze",
        "net.osmand",
        "net.osmand.plus",
        "com.mapfactor.navigator",
        "com.here.app.maps",
        "com.sygic.aura"
    )

    private val RECORDER_PACKAGES = setOf(
        "com.google.android.apps.recorder",
        "com.android.soundrecorder",
        "com.lineageos.recorder",
        "com.oplus.screenrecorder",
        "com.oplus.soundrecorder"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val rawNotifications = ConcurrentHashMap<String, StatusBarNotification>()
    private val ongoingActivities = ConcurrentHashMap<String, LiveActivity>()
    private val hardwareActivities = ConcurrentHashMap<String, LiveActivity>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var mediaActivity: LiveActivity? = null

    @Volatile
    private var transientSpotlightId: String? = null

    @Volatile
    private var previousSelectedBeforeSpotlight: String? = null

    @Volatile
    var isExpandedCardOpen: Boolean = false

    private var spotlightExpiryRunnable: Runnable? = null
    private val hardwareRemovalRunnables = ConcurrentHashMap<String, Runnable>()

    @Volatile
    var activities: List<LiveActivity> = emptyList()
        private set

    @Volatile
    var selectedActivityId: String? = null
        private set

    private var initialized = false

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
        if (!initialized) {
            initialized = true
            MediaSessionStateHolder.init(appContext!!)
            MediaSessionStateHolder.addListener(this, notifyImmediately = true)
            PillPreferences.addListener(this, notifyImmediately = false)
            HardwareActivityController.init(appContext!!)
            AutoExpandController.init(appContext!!)
        }
    }

    fun addListener(listener: Listener, notifyImmediately: Boolean = true) {
        listeners.add(listener)
        if (notifyImmediately) {
            listener.onLiveActivitiesChanged(activities, getSelectedActivity())
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun getSelectedActivity(): LiveActivity? {
        val list = activities
        if (list.isEmpty()) return null
        val selectedId = selectedActivityId
        return list.firstOrNull { it.id == selectedId } ?: list.first()
    }

    fun setSelectedActivityId(id: String, clearSpotlight: Boolean = true) {
        val list = activities
        if (list.none { it.id == id }) return
        val hadSpotlight = clearSpotlight && (transientSpotlightId != null || spotlightExpiryRunnable != null)
        if (hadSpotlight) {
            spotlightExpiryRunnable?.let { mainHandler.removeCallbacks(it) }
            spotlightExpiryRunnable = null
            transientSpotlightId = null
            previousSelectedBeforeSpotlight = null
        }
        if (selectedActivityId == id && !hadSpotlight) return
        selectedActivityId = id
        if (hadSpotlight) {
            rebuildAndNotify()
            return
        }
        val selected = list.firstOrNull { it.id == id }
        mainHandler.post {
            for (listener in listeners) {
                listener.onLiveActivitiesChanged(list, selected)
            }
        }
    }

    fun spotlightActivity(id: String, durationMs: Long) {
        val applySpotlight = {
            if (activities.any { it.id == id }) {
                spotlightExpiryRunnable?.let { mainHandler.removeCallbacks(it) }
                if (transientSpotlightId == null) {
                    previousSelectedBeforeSpotlight = selectedActivityId
                }
                transientSpotlightId = id
                selectedActivityId = id

                if (durationMs > 0L) {
                    val expiry = Runnable {
                        spotlightExpiryRunnable = null
                        if (transientSpotlightId == id) {
                            transientSpotlightId = null
                        }
                        if (!(isExpandedCardOpen && selectedActivityId == id)) {
                            val prev = previousSelectedBeforeSpotlight
                            selectedActivityId = if (prev != null && prev != id) prev else null
                        }
                        previousSelectedBeforeSpotlight = null
                        rebuildAndNotify()
                    }
                    spotlightExpiryRunnable = expiry
                    mainHandler.postDelayed(expiry, durationMs)
                }
                rebuildAndNotify()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            applySpotlight()
        } else {
            mainHandler.post(applySpotlight)
        }
    }

    fun hasAbsorbedSystemActivities(): Boolean {
        return ongoingActivities.isNotEmpty()
    }

    fun upsertHardwareActivity(
        activity: LiveActivity,
        popInDurationMs: Long = 0L,
        removeOnPopInExpire: Boolean = false,
        selectOnNewAdd: Boolean = false
    ) {
        val applyUpdate = {
            val isNew = !hardwareActivities.containsKey(activity.id)
            hardwareActivities[activity.id] = activity

            if (popInDurationMs > 0L) {
                spotlightExpiryRunnable?.let { mainHandler.removeCallbacks(it) }
                if (transientSpotlightId == null) {
                    previousSelectedBeforeSpotlight = selectedActivityId
                }
                transientSpotlightId = activity.id
                selectedActivityId = activity.id

                val expiry = Runnable {
                    spotlightExpiryRunnable = null
                    if (transientSpotlightId == activity.id) {
                        transientSpotlightId = null
                    }
                    val shouldRestoreSelection = removeOnPopInExpire ||
                        !(isExpandedCardOpen && selectedActivityId == activity.id)
                    if (shouldRestoreSelection) {
                        val prev = previousSelectedBeforeSpotlight
                        selectedActivityId = if (prev != null && prev != activity.id) prev else null
                    }
                    previousSelectedBeforeSpotlight = null
                    rebuildAndNotify()
                }
                spotlightExpiryRunnable = expiry
                mainHandler.postDelayed(expiry, popInDurationMs)

                hardwareRemovalRunnables.remove(activity.id)?.let { mainHandler.removeCallbacks(it) }
                if (removeOnPopInExpire) {
                    val removal = Runnable {
                        hardwareRemovalRunnables.remove(activity.id)
                        hardwareActivities.remove(activity.id)
                        if (selectedActivityId == activity.id) {
                            selectedActivityId = null
                        }
                        rebuildAndNotify()
                    }
                    hardwareRemovalRunnables[activity.id] = removal
                    mainHandler.postDelayed(removal, popInDurationMs)
                }
            } else if (isNew && selectOnNewAdd && transientSpotlightId == null) {
                val currentlyCall = getSelectedActivity()?.type == ActivityType.CALL
                if (!currentlyCall) {
                    selectedActivityId = activity.id
                }
            }
            rebuildAndNotify()
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyUpdate()
        } else {
            mainHandler.post(applyUpdate)
        }
    }

    fun removeHardwareActivity(id: String) {
        val applyRemoval = {
            hardwareRemovalRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
            val removed = hardwareActivities.remove(id)
            if (transientSpotlightId == id) {
                spotlightExpiryRunnable?.let { mainHandler.removeCallbacks(it) }
                spotlightExpiryRunnable = null
                transientSpotlightId = null
                val prev = previousSelectedBeforeSpotlight
                selectedActivityId = if (prev != null && prev != id) prev else null
                previousSelectedBeforeSpotlight = null
            } else if (selectedActivityId == id) {
                selectedActivityId = null
            }
            if (removed != null) {
                rebuildAndNotify()
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyRemoval()
        } else {
            mainHandler.post(applyRemoval)
        }
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        reparseAllRawNotifications(snapshot)
    }

    override fun onMediaStateChanged(
        controller: MediaController?,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?
    ) {
        val nextMedia = buildMediaActivity(controller, metadata, playbackState)
        mediaActivity = nextMedia
        rebuildAndNotify()
    }

    fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val key = sbn.key ?: return
        rawNotifications[key] = sbn
        val parsed = parseOngoingActivity(sbn, PillPreferences.current)
        if (parsed != null) {
            val previous = ongoingActivities.put(key, parsed)
            if (previous == null) {
                Log.i(
                    ModuleMain.TAG,
                    "Absorbed ${parsed.type} activity: ${parsed.title} ($key)"
                )
            }
        } else {
            ongoingActivities.remove(key)
        }
        rebuildAndNotify()
    }

    fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val key = sbn.key ?: return
        rawNotifications.remove(key)
        if (ongoingActivities.remove(key) != null) {
            rebuildAndNotify()
        }
    }

    fun onNotificationKeyRemoved(key: String?) {
        if (key == null) return
        rawNotifications.remove(key)
        if (ongoingActivities.remove(key) != null) {
            rebuildAndNotify()
        }
    }

    fun syncFromCollectionEntries(entries: Collection<*>?) {
        if (entries == null) return
        val prefs = PillPreferences.current
        val seenKeys = HashSet<String>()
        for (entry in entries) {
            if (entry == null) continue
            val sbn = extractSbn(entry) ?: continue
            val key = sbn.key ?: continue
            seenKeys.add(key)
            rawNotifications[key] = sbn
            val parsed = parseOngoingActivity(sbn, prefs)
            if (parsed != null) {
                val prev = ongoingActivities.put(key, parsed)
                if (prev == null) {
                    Log.i(
                        ModuleMain.TAG,
                        "Synced ${parsed.type} activity: ${parsed.title} ($key)"
                    )
                }
            } else {
                ongoingActivities.remove(key)
            }
        }
        val rawIter = rawNotifications.keys.iterator()
        while (rawIter.hasNext()) {
            if (!seenKeys.contains(rawIter.next())) {
                rawIter.remove()
            }
        }
        val ongoingIter = ongoingActivities.keys.iterator()
        while (ongoingIter.hasNext()) {
            if (!seenKeys.contains(ongoingIter.next())) {
                ongoingIter.remove()
            }
        }
        rebuildAndNotify()
    }

    private fun reparseAllRawNotifications(prefs: PillPreferences.Snapshot) {
        for ((key, sbn) in rawNotifications) {
            val parsed = parseOngoingActivity(sbn, prefs)
            if (parsed != null) {
                ongoingActivities[key] = parsed
            } else {
                ongoingActivities.remove(key)
            }
        }
        rebuildAndNotify()
    }

    private fun extractSbn(entry: Any): StatusBarNotification? {
        if (entry is StatusBarNotification) return entry
        val getSbn = Reflect.method("notifEntry.getSbn", entry.javaClass, "getSbn")
        return Reflect.invokeForResult("notifEntry.getSbn", getSbn, entry) as? StatusBarNotification
    }

    private fun buildMediaActivity(
        controller: MediaController?,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?
    ): LiveActivity? {
        if (controller == null) return null
        val stateCode = playbackState?.state ?: PlaybackState.STATE_NONE
        val metaTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val displayTitle = metaTitle
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)

        if (displayTitle.isNullOrBlank() && stateCode == PlaybackState.STATE_NONE) {
            return null
        }

        val resolvedTitle = displayTitle ?: "Playing"
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""

        val rawArt = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

        val colors = if (PillPreferences.current.dynamicColors && rawArt != null) {
            ColorExtractor.extract(rawArt, resolvedTitle)
        } else {
            ColorExtractor.DEFAULT_COLORS
        }

        val isPlaying = stateCode == PlaybackState.STATE_PLAYING ||
            stateCode == PlaybackState.STATE_BUFFERING

        return LiveActivity(
            id = MEDIA_ACTIVITY_ID,
            type = ActivityType.MEDIA,
            title = resolvedTitle,
            subtitle = artist,
            isPlaying = isPlaying,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            mediaArt = rawArt,
            controller = controller,
            metadata = metadata,
            playbackState = playbackState,
            packageName = controller.packageName,
            postedTimeMs = System.currentTimeMillis()
        )
    }

    @Suppress("DEPRECATION")
    private fun parseOngoingActivity(
        sbn: StatusBarNotification,
        prefs: PillPreferences.Snapshot
    ): LiveActivity? {
        val notif = sbn.notification ?: return null
        val extras = notif.extras ?: return null
        val pkg = sbn.packageName ?: return null

        if (pkg == "com.sidemediapill") return null
        if (pkg in prefs.ignoredPackages) return null
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return null

        // Skip media session notifications; those are handled via MediaSessionManager
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return null

        val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notif.flags and FLAG_PROMOTED_ONGOING) != 0
        val template = extras.getString(Notification.EXTRA_TEMPLATE)
        val category = notif.category
        val showChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val isMetricStyle = template?.contains("MetricStyle", ignoreCase = true) == true ||
            extras.containsKey("android.metrics")
        val isClock = isClockPackage(pkg)

        // Allow upcoming alarms and paused timers/stopwatches even if FLAG_ONGOING_EVENT is cleared
        val isUpcomingAlarm = category == Notification.CATEGORY_ALARM ||
            (isClock && hasClockAlarmCue(notif, extras))
        val isPausedClockTimer = isClock && (
            isMetricStyle ||
                showChronometer ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && category == Notification.CATEGORY_STOPWATCH) ||
                hasResumeAction(parseActions(notif)) ||
                containsAnyKeyword(
                    listOf(
                        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                    ),
                    "paused"
                )
            )
        if (!isOngoing && !isUpcomingAlarm && !isPausedClockTimer) return null

        // 1. Active Calls (CallStyle / CATEGORY_CALL)
        val isCall = template?.contains("CallStyle", ignoreCase = true) == true ||
            category == Notification.CATEGORY_CALL
        if (isCall) {
            return if (prefs.categoryCalls) parseCallActivity(sbn, notif, extras) else null
        }

        // 2. Turn-by-Turn Navigation
        val isNavigation = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            category == Notification.CATEGORY_NAVIGATION) ||
            (isOngoing && pkg in NAVIGATION_PACKAGES && hasNavigationContent(notif, extras))
        if (isNavigation) {
            return if (prefs.categoryNavigation) parseNavigationActivity(sbn, notif, extras) else null
        }

        // 3. Android 16/17 Live Updates (Notification.ProgressStyle)
        val isProgressStyle = isProgressStyleNotification(notif, extras, template)
        if (isProgressStyle) {
            return if (prefs.categoryLiveUpdates) parseProgressStyleActivity(sbn, notif, extras) else null
        }

        // 4. Screen Recording, Voice Recording & Hotspot
        if (isOngoing && isRecordingOrHotspotNotification(sbn, notif, extras)) {
            return if (prefs.categoryDownloadsRecordings) {
                parseRecordingOrHotspotActivity(sbn, notif, extras)
            } else {
                null
            }
        }

        // 5. Timers, Stopwatches & Upcoming Alarms
        val isClockOrTimer = showChronometer ||
            isMetricStyle ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && category == Notification.CATEGORY_STOPWATCH) ||
            isUpcomingAlarm ||
            isClock

        if (isClockOrTimer) {
            return if (prefs.categoryTimers) {
                parseTimerOrAlarmActivity(sbn, notif, extras, isMetricStyle, showChronometer, isUpcomingAlarm)
            } else {
                null
            }
        }

        // 6. Determinate Progress Downloads / Installs
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val isIndeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        if (isOngoing && progressMax > 0 && !isIndeterminate) {
            return if (prefs.categoryDownloadsRecordings) {
                parseDownloadActivity(sbn, notif, extras)
            } else {
                null
            }
        }

        return null
    }

    private fun parseCallActivity(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle
    ): LiveActivity? {
        val ctx = appContext
        val pkgCtx = createPackageContextSafe(ctx, sbn.packageName)
        val appLabel = resolveAppLabel(ctx, sbn.packageName)

        val callerPerson = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getParcelableCompat(extras, Notification.EXTRA_CALL_PERSON, Person::class.java)
        } else {
            null
        }
        val callerName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callerPerson?.name?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: appLabel

        val isVideo = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            extras.getBoolean(Notification.EXTRA_CALL_IS_VIDEO, false)
        val callType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            extras.getInt(Notification.EXTRA_CALL_TYPE, -1)
        } else {
            -1
        }
        val verificationText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            extras.getCharSequence(Notification.EXTRA_VERIFICATION_TEXT)?.toString()?.trim()
        } else {
            null
        }
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()

        val isIncoming = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            callType == Notification.CallStyle.CALL_TYPE_INCOMING
        val isScreening = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            callType == Notification.CallStyle.CALL_TYPE_SCREENING

        val subtitle = when {
            !verificationText.isNullOrBlank() -> verificationText
            !extraText.isNullOrBlank() && extraText != callerName -> extraText
            isIncoming -> if (isVideo) "Incoming video call" else "Incoming call"
            isScreening -> "Screening call"
            isVideo -> "$appLabel · Video call"
            else -> "$appLabel · Ongoing call"
        }

        val showChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        var baseElapsed = 0L
        if (!isIncoming && (showChronometer || notif.`when` > 0L)) {
            val whenMs = notif.`when`
            if (whenMs > 0L) {
                baseElapsed = SystemClock.elapsedRealtime() + (whenMs - System.currentTimeMillis())
            }
        }

        val actions = parseCallActions(notif, extras)
        val avatarIcon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callerPerson?.icon
        } else {
            null
        }
        val iconBitmap = loadIconWithPriority(ctx, pkgCtx, sbn, avatarIcon)
        val colors = resolveActivityColors(notif, iconBitmap, sbn.packageName)

        return LiveActivity(
            id = "$NOTIF_PREFIX${sbn.key}",
            type = ActivityType.CALL,
            title = callerName,
            subtitle = subtitle,
            isPlaying = !isIncoming,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            appIcon = iconBitmap,
            baseElapsedRealtimeMs = baseElapsed,
            isCountdown = false,
            isChronometerRunning = baseElapsed > 0L && !isIncoming,
            frozenDisplayText = if (isIncoming) "Incoming" else null,
            statusBadgeText = if (isIncoming) "Incoming" else "Call",
            postedTimeMs = sbn.postTime,
            contentIntent = notif.contentIntent,
            actions = actions
        )
    }

    private fun parseCallActions(notif: Notification, extras: Bundle): List<ActionItem> {
        val result = ArrayList<ActionItem>(3)
        val seenIntents = HashSet<PendingIntent>()

        notif.actions?.forEach { action ->
            val label = action.title?.toString()?.trim()
            val pi = action.actionIntent
            if (!label.isNullOrBlank() && pi != null && seenIntents.add(pi)) {
                result.add(ActionItem(label, pi))
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val fallbackSlots = listOf(
                "Answer" to getParcelableCompat(extras, Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java),
                "Decline" to getParcelableCompat(extras, Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java),
                "Hang Up" to getParcelableCompat(extras, Notification.EXTRA_HANG_UP_INTENT, PendingIntent::class.java)
            )
            for ((label, pi) in fallbackSlots) {
                if (result.size >= 3) break
                if (pi != null && seenIntents.add(pi)) {
                    result.add(ActionItem(label, pi))
                }
            }
        }
        return result.take(3)
    }

    private fun parseNavigationActivity(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle
    ): LiveActivity? {
        val ctx = appContext
        val pkgCtx = createPackageContextSafe(ctx, sbn.packageName)
        val appLabel = resolveAppLabel(ctx, sbn.packageName)

        val extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()

        val title = extraTitle?.takeIf { it.isNotBlank() }
            ?: bigText?.takeIf { it.isNotBlank() }
            ?: appLabel

        val subtitle = when {
            !extraText.isNullOrBlank() && extraText != title -> extraText
            !subText.isNullOrBlank() && subText != title -> subText
            else -> "$appLabel · Navigation"
        }

        val badge = extractNavigationEtaBadge(extraText, subText)
        val conciseLabel = extractConciseNavigationLabel(title, subtitle, appLabel)
        val iconBitmap = loadIconWithPriority(ctx, pkgCtx, sbn, priorityIcon = null)
        val colors = resolveActivityColors(notif, iconBitmap, sbn.packageName)

        return LiveActivity(
            id = "$NOTIF_PREFIX${sbn.key}",
            type = ActivityType.NAVIGATION,
            title = title,
            subtitle = subtitle,
            isPlaying = true,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            appIcon = iconBitmap,
            statusBadgeText = badge,
            shortPillText = conciseLabel,
            frozenDisplayText = badge,
            postedTimeMs = sbn.postTime,
            contentIntent = notif.contentIntent,
            actions = parseActions(notif)
        )
    }

    private fun extractConciseNavigationLabel(
        title: String,
        subtitle: String,
        appLabel: String
    ): String {
        val candidates = ArrayList<String>()
        for (source in listOf(title, subtitle)) {
            if (source.isBlank()) continue
            source.split("·", "•", "|")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { candidates.add(it) }
        }

        val etaRegex = Regex("""^(arrive|eta|arriving|in\s+\d+|\d+\s*(min|hr|hrs|h|m)\b)""", RegexOption.IGNORE_CASE)
        val timeOfDayRegex = Regex("""^\d{1,2}:\d{2}\s*(am|pm)?$""", RegexOption.IGNORE_CASE)
        val pureDistanceRegex = Regex("""^\d+(\.\d+)?\s*(ft|mi|km|m|yd|yds)$""", RegexOption.IGNORE_CASE)

        val nonEta = candidates.filterNot { seg ->
            etaRegex.containsMatchIn(seg) ||
                timeOfDayRegex.containsMatchIn(seg) ||
                seg.equals("$appLabel · Navigation", ignoreCase = true)
        }

        val bestSegment = nonEta.firstOrNull { !pureDistanceRegex.matches(it) }
            ?: nonEta.firstOrNull()
            ?: title

        val prefixPatterns = listOf(
            Regex("""^(turn\s+(slight|sharp)\s+(left|right)\s+(onto|on|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(turn\s+(left|right)\s+(onto|on|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^((slight|sharp|keep|bear)\s+(left|right)\s+(onto|on|to|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(head\s+(north|south|east|west|northeast|northwest|southeast|southwest)\s+(on|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(continue\s+(straight\s+)?(onto|on|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(merge\s+(onto|with)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(exit\s+(onto|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(take\s+the\s+exit\s+(onto|toward|towards)\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(stay\s+on\s+)""", RegexOption.IGNORE_CASE),
            Regex("""^(follow\s+)""", RegexOption.IGNORE_CASE)
        )

        var cleaned = bestSegment.trim()
        for (pattern in prefixPatterns) {
            val stripped = cleaned.replace(pattern, "").trim()
            if (stripped.isNotEmpty() && stripped.length < cleaned.length) {
                cleaned = stripped
                break
            }
        }
        return cleaned.ifBlank { title }
    }

    private fun extractNavigationEtaBadge(extraText: String?, subText: String?): String? {
        val candidate = extraText?.takeIf { it.isNotBlank() }
            ?: subText?.takeIf { it.isNotBlank() }
            ?: return null
        val parts = candidate.split("·", "•", "|", "-")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return parts.firstOrNull()?.take(18) ?: candidate.take(18)
    }

    private fun isProgressStyleNotification(
        notif: Notification,
        extras: Bundle,
        template: String?
    ): Boolean {
        if (template?.contains("ProgressStyle", ignoreCase = true) == true) return true
        if (extras.containsKey("android.progressSegments") ||
            extras.containsKey("android.progressTrackerIcon")
        ) {
            return true
        }
        if ((notif.flags and FLAG_PROMOTED_ONGOING) != 0 &&
            extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0
        ) {
            return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun parseProgressStyleActivity(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle
    ): LiveActivity? {
        val ctx = appContext
        val pkgCtx = createPackageContextSafe(ctx, sbn.packageName)
        val appLabel = resolveAppLabel(ctx, sbn.packageName)

        var progress = extras.getInt(Notification.EXTRA_PROGRESS, 0)
        var progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        var indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        var trackerIcon: Icon? = getParcelableCompat(extras, "android.progressTrackerIcon", Icon::class.java)
        val segments = ArrayList<ProgressSegment>()

        if (Build.VERSION.SDK_INT >= 36) {
            try {
                val recovered = Notification.Builder.recoverBuilder(pkgCtx ?: ctx, notif)
                val style = recovered.style
                if (style is Notification.ProgressStyle) {
                    progress = style.progress
                    progressMax = style.progressMax
                    indeterminate = style.isProgressIndeterminate
                    trackerIcon = style.progressTrackerIcon ?: style.progressStartIcon ?: trackerIcon
                    for (seg in style.progressSegments) {
                        if (seg.length > 0) {
                            segments.add(ProgressSegment(seg.length, seg.color))
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (segments.isNotEmpty() && progressMax <= 0) {
            progressMax = segments.sumOf { it.length }
        }

        val extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()

        val title = extraTitle?.takeIf { it.isNotBlank() } ?: appLabel
        val subtitle = when {
            !extraText.isNullOrBlank() && extraText != title -> extraText
            !subText.isNullOrBlank() && subText != title -> subText
            else -> appLabel
        }

        val pctBadge = if (progressMax > 0 && !indeterminate) {
            val pct = ((progress * 100f) / progressMax).toInt().coerceIn(0, 100)
            "$pct%"
        } else {
            subText?.take(16)
        }

        val iconBitmap = loadIconWithPriority(ctx, pkgCtx, sbn, trackerIcon)
        val colors = resolveActivityColors(notif, iconBitmap, sbn.packageName)

        return LiveActivity(
            id = "$NOTIF_PREFIX${sbn.key}",
            type = ActivityType.LIVE_UPDATE,
            title = title,
            subtitle = subtitle,
            isPlaying = true,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            appIcon = iconBitmap,
            progressValue = progress,
            progressMax = progressMax,
            isProgressIndeterminate = indeterminate,
            progressSegments = segments,
            statusBadgeText = pctBadge,
            postedTimeMs = sbn.postTime,
            contentIntent = notif.contentIntent,
            actions = parseActions(notif)
        )
    }

    @Suppress("DEPRECATION")
    private fun parseTimerOrAlarmActivity(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle,
        isMetricStyle: Boolean,
        showChronometer: Boolean,
        isUpcomingAlarm: Boolean
    ): LiveActivity? {
        val actions = parseActions(notif)
        val hasResume = hasResumeAction(actions)
        val ctx = appContext
        val pkgCtx = createPackageContextSafe(ctx, sbn.packageName)
        var baseElapsed = 0L
        var isCountdown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        var isRunning = false
        var metricLabel: String? = null
        var frozenText: String? = null
        var parsedFromMetricApi = false
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progressVal = extras.getInt(Notification.EXTRA_PROGRESS, 0)

        // 1a. Android 17+ Notification.MetricStyle API (handles TimeDifference.pausedDuration cleanly)
        if (isMetricStyle && Build.VERSION.SDK_INT >= 37) {
            try {
                val recovered = Notification.Builder.recoverBuilder(pkgCtx ?: ctx, notif)
                val style = recovered.style
                if (style is Notification.MetricStyle) {
                    val metric = style.criticalMetric ?: style.metrics.firstOrNull()
                    if (metric != null) {
                        metricLabel = metric.label?.toString()?.takeIf { it.isNotBlank() }
                        when (val metricValue = metric.value) {
                            is Notification.Metric.TimeDifference -> {
                                isCountdown = metricValue.isTimer
                                val pausedDur = metricValue.pausedDuration
                                val zeroElapsed = metricValue.zeroElapsedRealtime
                                val zeroInstant = metricValue.zeroTime
                                when {
                                    pausedDur != null -> {
                                        frozenText = formatDuration(pausedDur.toMillis().coerceAtLeast(0L))
                                        isRunning = false
                                        parsedFromMetricApi = true
                                    }
                                    zeroElapsed != null && zeroElapsed > 0L -> {
                                        baseElapsed = zeroElapsed
                                        isRunning = !hasResume
                                        parsedFromMetricApi = true
                                    }
                                    zeroInstant != null -> {
                                        baseElapsed = SystemClock.elapsedRealtime() +
                                            (zeroInstant.toEpochMilli() - System.currentTimeMillis())
                                        isRunning = !hasResume
                                        parsedFromMetricApi = true
                                    }
                                }
                            }
                            is Notification.Metric.FixedText -> {
                                val txt = metricValue.value?.toString()?.trim()
                                val unit = metricValue.unit?.toString()?.trim()
                                if (!txt.isNullOrBlank()) {
                                    frozenText = if (!unit.isNullOrBlank()) "$txt $unit" else txt
                                    isRunning = false
                                    parsedFromMetricApi = true
                                }
                            }
                            is Notification.Metric.FixedTime -> {
                                frozenText = metricValue.value?.toString()
                                isRunning = false
                                parsedFromMetricApi = true
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.d(ModuleMain.TAG, "MetricStyle recoverBuilder failed for ${sbn.packageName}: ${t.message}")
            }
        }

        // 1b. Bundle fallback for Android 17 Notification.MetricStyle
        if (isMetricStyle && !parsedFromMetricApi) {
            val rawAny = extras.get("android.metrics")
            val firstMetric = when (rawAny) {
                is List<*> -> rawAny.firstOrNull() as? Bundle
                is Array<*> -> rawAny.firstOrNull() as? Bundle
                else -> null
            }
            if (firstMetric != null) {
                metricLabel = firstMetric.getCharSequence("label")?.toString()
                val valueBundle = firstMetric.getBundle("value")
                if (valueBundle != null) {
                    if (valueBundle.containsKey("countDown")) {
                        isCountdown = valueBundle.getBoolean("countDown", isCountdown)
                    } else if (valueBundle.containsKey("isTimer")) {
                        isCountdown = valueBundle.getBoolean("isTimer", isCountdown)
                    }
                    val pausedMs = extractDurationMillis(valueBundle.get("pausedDuration"))
                    val zeroNum = valueBundle.get("zeroElapsedRealtime") as? Number
                    val zeroInstantMs = extractInstantEpochMillis(valueBundle.get("zeroTime"))
                    val diffMs = extractDurationMillis(valueBundle.get("timeDifference"))
                        ?: extractDurationMillis(valueBundle.get("duration"))
                        ?: extractDurationMillis(valueBundle.get("remainingTime"))
                    when {
                        pausedMs != null -> {
                            frozenText = formatDuration(pausedMs.coerceAtLeast(0L))
                            isRunning = false
                        }
                        zeroNum != null && zeroNum.toLong() > 0L -> {
                            baseElapsed = zeroNum.toLong()
                            isRunning = !hasResume
                        }
                        zeroInstantMs != null -> {
                            baseElapsed = SystemClock.elapsedRealtime() +
                                (zeroInstantMs - System.currentTimeMillis())
                            isRunning = !hasResume
                        }
                        diffMs != null -> {
                            frozenText = formatDuration(diffMs.coerceAtLeast(0L))
                            isRunning = false
                        }
                        else -> {
                            val textVal = valueBundle.getCharSequence("text")?.toString()
                                ?: valueBundle.getString("value")
                            if (!textVal.isNullOrBlank()) {
                                frozenText = textVal
                            }
                        }
                    }
                }
            }
        }

        // 2. Classic chronometer notifications
        if (!parsedFromMetricApi && baseElapsed == 0L && frozenText == null && showChronometer) {
            val whenMs = notif.`when`
            if (whenMs > 0L) {
                baseElapsed = SystemClock.elapsedRealtime() + (whenMs - System.currentTimeMillis())
                isRunning = !hasResume
            }
        }

        // Freeze readout immediately if a paused notification still supplied a chronometer anchor
        if (baseElapsed > 0L && !isRunning && frozenText == null) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val diffMs = if (isCountdown) (baseElapsed - nowElapsed) else (nowElapsed - baseElapsed)
            frozenText = formatDuration(diffMs.coerceAtLeast(0L))
            baseElapsed = 0L
        }

        // 3. Fallback frozen text for paused timers or upcoming alarms
        val extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val looksPaused = hasResume || containsAnyKeyword(listOf(extraText, extraTitle), "paused")
        if (baseElapsed == 0L && frozenText == null && (isClockPackage(sbn.packageName) || isUpcomingAlarm || looksPaused)) {
            frozenText = extractClockFallbackText(extraText)
                ?: extractClockFallbackText(extraTitle)
                ?: if (looksPaused) {
                    val existing = ongoingActivities[sbn.key]
                    if (existing != null && existing.hasLiveTimer()) {
                        existing.formatTimerReadout()
                    } else {
                        existing?.frozenDisplayText
                            ?: extraText?.takeIf { it.isNotBlank() }
                            ?: "Paused"
                    }
                } else {
                    null
                }
        }

        if (baseElapsed == 0L && frozenText == null && progressMax <= 0) {
            return null
        }

        val appLabel = resolveAppLabel(ctx, sbn.packageName)
        val title = metricLabel?.takeIf { it.isNotBlank() }
            ?: extraTitle?.takeIf { it.isNotBlank() }
            ?: appLabel
        val subtitle = when {
            !extraText.isNullOrBlank() && extraText != title -> extraText
            isRunning -> if (isCountdown) "Timer running" else "$appLabel · Running"
            isUpcomingAlarm -> "$appLabel · Upcoming alarm"
            frozenText != null -> if (isCountdown) "$appLabel · Timer paused" else "$appLabel · Paused"
            else -> appLabel
        }

        val iconBitmap = loadIconWithPriority(ctx, pkgCtx, sbn, null)
        val colors = resolveActivityColors(notif, iconBitmap, sbn.packageName)

        return LiveActivity(
            id = "$NOTIF_PREFIX${sbn.key}",
            type = ActivityType.TIMER_STOPWATCH,
            title = title,
            subtitle = subtitle,
            isPlaying = isRunning,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            appIcon = iconBitmap,
            baseElapsedRealtimeMs = baseElapsed,
            isCountdown = isCountdown,
            isChronometerRunning = isRunning,
            frozenDisplayText = frozenText,
            progressValue = progressVal,
            progressMax = progressMax,
            postedTimeMs = sbn.postTime,
            contentIntent = notif.contentIntent,
            actions = actions
        )
    }

    @Suppress("DEPRECATION")
    private fun parseRecordingOrHotspotActivity(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle
    ): LiveActivity? {
        val ctx = appContext
        val pkgCtx = createPackageContextSafe(ctx, sbn.packageName)
        val appLabel = resolveAppLabel(ctx, sbn.packageName)
        val extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val showChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val actions = parseActions(notif)

        var baseElapsed = 0L
        var isRunning = false
        if (showChronometer && notif.`when` > 0L) {
            baseElapsed = SystemClock.elapsedRealtime() + (notif.`when` - System.currentTimeMillis())
            isRunning = !hasResumeAction(actions)
        }

        val isHotspot = containsAnyKeyword(
            listOf(notif.channelId, sbn.tag, extraTitle, extraText),
            "hotspot", "tether"
        )
        val title = extraTitle?.takeIf { it.isNotBlank() }
            ?: if (isHotspot) "Hotspot Active" else appLabel
        val subtitle = when {
            !extraText.isNullOrBlank() && extraText != title -> extraText
            isHotspot -> "Wi-Fi hotspot active"
            isRunning -> "$appLabel · Recording"
            else -> appLabel
        }
        val badge = if (baseElapsed == 0L) {
            if (isHotspot) "Hotspot" else "Active"
        } else {
            null
        }

        val iconBitmap = loadIconWithPriority(ctx, pkgCtx, sbn, null)
        val colors = resolveActivityColors(notif, iconBitmap, sbn.packageName)

        return LiveActivity(
            id = "$NOTIF_PREFIX${sbn.key}",
            type = ActivityType.DOWNLOAD_RECORDING,
            title = title,
            subtitle = subtitle,
            isPlaying = isRunning || !isHotspot,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            appIcon = iconBitmap,
            baseElapsedRealtimeMs = baseElapsed,
            isCountdown = false,
            isChronometerRunning = isRunning,
            statusBadgeText = badge,
            postedTimeMs = sbn.postTime,
            contentIntent = notif.contentIntent,
            actions = actions
        )
    }

    @Suppress("DEPRECATION")
    private fun parseDownloadActivity(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle
    ): LiveActivity? {
        val progressMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progressVal = extras.getInt(Notification.EXTRA_PROGRESS, 0)
        if (progressMax <= 0) return null

        val ctx = appContext
        val pkgCtx = createPackageContextSafe(ctx, sbn.packageName)
        val appLabel = resolveAppLabel(ctx, sbn.packageName)
        val extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()

        val title = extraTitle?.takeIf { it.isNotBlank() } ?: appLabel
        val subtitle = when {
            !extraText.isNullOrBlank() && extraText != title -> extraText
            !subText.isNullOrBlank() && subText != title -> subText
            else -> appLabel
        }
        val pct = ((progressVal * 100f) / progressMax).toInt().coerceIn(0, 100)

        val iconBitmap = loadIconWithPriority(ctx, pkgCtx, sbn, null)
        val colors = resolveActivityColors(notif, iconBitmap, sbn.packageName)

        return LiveActivity(
            id = "$NOTIF_PREFIX${sbn.key}",
            type = ActivityType.DOWNLOAD_RECORDING,
            title = title,
            subtitle = subtitle,
            isPlaying = pct < 100,
            dominantColor = colors.dominantColor,
            vibrantAccent = colors.vibrantAccent,
            onAccentColor = colors.onAccentColor,
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            appIcon = iconBitmap,
            progressValue = progressVal,
            progressMax = progressMax,
            statusBadgeText = "$pct%",
            postedTimeMs = sbn.postTime,
            contentIntent = notif.contentIntent,
            actions = parseActions(notif)
        )
    }

    private fun isClockPackage(packageName: String): Boolean {
        return packageName == "com.google.android.deskclock" ||
            packageName.contains("deskclock", ignoreCase = true)
    }

    private fun hasClockAlarmCue(notif: Notification, extras: Bundle): Boolean {
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val hasAlarmText = containsAnyKeyword(
            listOf(notif.channelId, title, text),
            "alarm", "timer", "stopwatch"
        )
        val hasDismiss = notif.actions?.any {
            it.title?.toString()?.contains("dismiss", ignoreCase = true) == true
        } == true
        return hasAlarmText || hasDismiss
    }

    private fun hasNavigationContent(notif: Notification, extras: Bundle): Boolean {
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val hasTurnIcon = notif.getLargeIcon() != null
        val hasEta = containsAnyKeyword(listOf(title, text), "min", "eta", "km", "mi", "ft", "turn", "exit")
        return hasTurnIcon || hasEta || extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
    }

    private fun isRecordingOrHotspotNotification(
        sbn: StatusBarNotification,
        notif: Notification,
        extras: Bundle
    ): Boolean {
        val pkg = sbn.packageName ?: return false
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val fields = listOf(notif.channelId, sbn.tag, title, text)

        if (pkg in RECORDER_PACKAGES) return true
        if (pkg == "com.android.systemui" &&
            containsAnyKeyword(fields, "screen_record", "screenrecord", "screen record", "recording")
        ) {
            return true
        }
        val isHotspotPkg = pkg == "android" ||
            pkg == "com.android.systemui" ||
            pkg.contains("settings") ||
            pkg.contains("networkstack") ||
            pkg.contains("tethering")
        if (isHotspotPkg && containsAnyKeyword(fields, "hotspot", "tether")) {
            return false
        }
        return false
    }

    private fun containsAnyKeyword(values: List<String?>, vararg keywords: String): Boolean {
        for (value in values) {
            if (value.isNullOrBlank()) continue
            val lower = value.lowercase(Locale.US)
            for (kw in keywords) {
                if (lower.contains(kw)) return true
            }
        }
        return false
    }

    private fun parseActions(notif: Notification): List<ActionItem> {
        val rawActions = notif.actions ?: return emptyList()
        val result = ArrayList<ActionItem>(rawActions.size.coerceAtMost(3))
        for (action in rawActions) {
            val label = action.title?.toString()?.trim()
            val pi = action.actionIntent
            if (!label.isNullOrBlank() && pi != null) {
                result.add(ActionItem(label, pi))
            }
            if (result.size >= 3) break
        }
        return result
    }

    private fun hasResumeAction(actions: List<ActionItem>): Boolean {
        return actions.any {
            it.label.equals("Resume", ignoreCase = true) ||
                it.label.equals("Start", ignoreCase = true)
        }
    }

    private fun extractDurationMillis(raw: Any?): Long? {
        return when (raw) {
            is Duration -> raw.toMillis()
            is Number -> raw.toLong()
            is String -> try {
                Duration.parse(raw).toMillis()
            } catch (_: Throwable) {
                raw.toLongOrNull()
            }
            else -> null
        }
    }

    private fun extractInstantEpochMillis(raw: Any?): Long? {
        return when (raw) {
            is Instant -> raw.toEpochMilli()
            is Number -> raw.toLong()
            else -> null
        }
    }

    private fun extractClockFallbackText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        return if (trimmed.any { it.isDigit() }) trimmed else null
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun createPackageContextSafe(context: Context?, packageName: String): Context? {
        if (context == null) return null
        return try {
            context.createPackageContext(packageName, 0)
        } catch (_: Throwable) {
            context
        }
    }

    private fun resolveAppLabel(context: Context?, packageName: String): String {
        if (context == null) return packageName.substringAfterLast('.')
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info)?.toString() ?: packageName
        } catch (_: Throwable) {
            packageName.substringAfterLast('.')
        }
    }

    private fun loadIconWithPriority(
        context: Context?,
        pkgCtx: Context?,
        sbn: StatusBarNotification,
        priorityIcon: Icon?
    ): Bitmap? {
        if (context == null) return null
        val loaderCtx = pkgCtx ?: context
        val notif = sbn.notification
        val drawable: Drawable? = try {
            priorityIcon?.loadDrawable(loaderCtx)
                ?: notif.getLargeIcon()?.loadDrawable(loaderCtx)
                ?: notif.smallIcon?.loadDrawable(loaderCtx)
                ?: context.packageManager.getApplicationIcon(sbn.packageName)
        } catch (_: Throwable) {
            try {
                context.packageManager.getApplicationIcon(sbn.packageName)
            } catch (_: Throwable) {
                null
            }
        }
        return drawableToBitmap(drawable, 96)
    }

    private fun drawableToBitmap(drawable: Drawable?, sizePx: Int): Bitmap? {
        if (drawable == null) return null
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
        }
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bmp
    }

    private fun resolveActivityColors(
        notif: Notification,
        iconBitmap: Bitmap?,
        packageName: String
    ): ColorExtractor.ExtractedColors {
        if (notif.color != 0) {
            return ColorExtractor.fromAccentColor(notif.color)
        }
        if (iconBitmap != null) {
            return ColorExtractor.extract(iconBitmap, "icon:$packageName")
        }
        return ColorExtractor.DEFAULT_COLORS
    }

    @Suppress("DEPRECATION")
    private fun <T : Parcelable> getParcelableCompat(bundle: Bundle, key: String, clazz: Class<T>): T? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                bundle.getParcelable(key, clazz)
            } else {
                clazz.cast(bundle.getParcelable(key))
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun priorityRank(activity: LiveActivity): Int {
        if (activity.id == transientSpotlightId) return -1
        return when (activity.type) {
            ActivityType.CALL -> 0
            ActivityType.CHARGING -> 0
            ActivityType.MEDIA -> if (activity.isPlaying) 1 else 6
            ActivityType.NAVIGATION -> 2
            ActivityType.FLASHLIGHT -> 3
            ActivityType.HOTSPOT -> 3
            ActivityType.LIVE_UPDATE -> 4
            ActivityType.TIMER_STOPWATCH -> 5
            ActivityType.DOWNLOAD_RECORDING -> 6
            ActivityType.BLUETOOTH_AUDIO -> 7
        }
    }

    private fun rebuildAndNotify() {
        val next = ArrayList<LiveActivity>(1 + ongoingActivities.size + hardwareActivities.size)
        mediaActivity?.let { next.add(it) }
        next.addAll(ongoingActivities.values)
        next.addAll(hardwareActivities.values)

        next.sortWith(
            compareBy<LiveActivity> { priorityRank(it) }
                .thenByDescending { it.postedTimeMs }
                .thenBy { it.id }
        )

        activities = next
        val spotlight = transientSpotlightId
        val currentSelected = selectedActivityId
        if (spotlight != null && next.any { it.id == spotlight }) {
            selectedActivityId = spotlight
        } else if (currentSelected == null || next.none { it.id == currentSelected }) {
            selectedActivityId = next.firstOrNull()?.id
        }
        val selected = getSelectedActivity()
        mainHandler.post {
            for (listener in listeners) {
                listener.onLiveActivitiesChanged(next, selected)
            }
        }
    }
}
