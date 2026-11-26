package com.sidemediapill

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import kotlin.concurrent.Volatile

/**
 * Fetches, parses, caches, and tracks time-synced LRC lyrics from LRCLIB
 * (`https://lrclib.net/api/get`) for the active media session.
 */
object LyricsRepository : MediaSessionStateHolder.Listener, PillPreferences.Listener {

    data class LyricLine(
        val positionMs: Long,
        val lineText: String
    )

    interface Listener {
        fun onLyricsUpdated(
            trackKey: String?,
            lines: List<LyricLine>,
            activeLine: String?
        )
    }

    private const val LRCLIB_ENDPOINT = "https://lrclib.net/api/get"
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 6000
    private const val MAX_CACHE_ENTRIES = 64
    private const val TICK_INTERVAL_MS = 250L
    private const val TRACK_INTRO_TITLE_MS = 3000L
    private const val INSTRUMENTAL_GAP_MIN_MS = 10_000L
    private const val LYRIC_HOLD_BEFORE_GAP_MS = 5_500L
    private const val INSTRUMENTAL_RESUME_MARGIN_MS = 2_500L
    private const val OUTRO_HOLD_MS = 8_500L

    private val LRC_TIMESTAMP_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]""")
    private val ENHANCED_WORD_TAG_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
    private val LRC_OFFSET_REGEX = Regex("""^\[offset:\s*([+-]?\d+)\s*\]$""", RegexOption.IGNORE_CASE)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SideMediaPill-Lyrics").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArraySet<Listener>()

    private val cacheLock = Any()
    private val lyricsCache = object : LinkedHashMap<String, List<LyricLine>>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<LyricLine>>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }
    private val inFlightKeys = HashSet<String>()

    private var initialized = false
    private var tickerScheduled = false

    @Volatile
    private var lastTitle: String = ""

    @Volatile
    private var lastArtist: String = ""

    @Volatile
    private var currentPlaybackState: PlaybackState? = null

    @Volatile
    var currentTrackKey: String? = null
        private set

    @Volatile
    var currentLines: List<LyricLine> = emptyList()
        private set

    @Volatile
    var currentActiveLine: String? = null
        private set

    @Volatile
    var currentActivePillLine: String? = null
        private set

    private val positionTicker = object : Runnable {
        override fun run() {
            tickerScheduled = false
            if (!shouldRunTicker()) return
            val pos = computePlaybackPositionMs(currentPlaybackState)
            updateActiveLineForPosition(pos)
            scheduleNextTick()
        }
    }

    fun init() {
        if (initialized) return
        initialized = true
        MediaSessionStateHolder.addListener(this, notifyImmediately = true)
        PillPreferences.addListener(this, notifyImmediately = true)
    }

    fun addListener(listener: Listener, notifyImmediately: Boolean = true) {
        init()
        listeners.add(listener)
        if (notifyImmediately) {
            listener.onLyricsUpdated(currentTrackKey, currentLines, currentActiveLine)
        }
        syncTickerState()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        syncTickerState()
    }

    fun hasLyrics(): Boolean = currentLines.any { it.lineText.isNotBlank() }

    fun getLineAt(positionMs: Long): String? = findLineAt(currentLines, positionMs)

    fun getPillLineAt(positionMs: Long): String? = findPillLineAt(currentLines, positionMs)

    /**
     * Allows external playback tickers (such as [ExpandedMediaCard]'s progress ticker) to
     * synchronize the active lyric line at an exact interpolated or scrubbed playback position.
     */
    fun syncPlaybackPosition(positionMs: Long): String? {
        val nextLine = findLineAt(currentLines, positionMs)
        val nextPillLine = findPillLineAt(currentLines, positionMs)
        if (nextLine != currentActiveLine || nextPillLine != currentActivePillLine) {
            currentActiveLine = nextLine
            currentActivePillLine = nextPillLine
            notifyListeners()
        }
        return nextLine
    }

    fun computePlaybackPositionMs(state: PlaybackState? = currentPlaybackState): Long {
        if (state == null) return 0L
        val basePos = state.position
        val pos = if (state.state == PlaybackState.STATE_PLAYING && state.lastPositionUpdateTime > 0L) {
            val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            basePos + (elapsed * state.playbackSpeed).toLong()
        } else {
            basePos
        }
        return pos.coerceAtLeast(0L)
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        if (snapshot.showSyncedLyrics && lastTitle.isNotBlank() && lastArtist.isNotBlank()) {
            val key = currentTrackKey
            if (key != null) {
                val cached = synchronized(cacheLock) { lyricsCache[key] }
                if (cached == null) {
                    requestFetchIfNeeded(key, lastTitle, lastArtist)
                } else if (currentLines !== cached) {
                    val pos = computePlaybackPositionMs(currentPlaybackState)
                    currentLines = cached
                    currentActiveLine = findLineAt(cached, pos)
                    currentActivePillLine = findPillLineAt(cached, pos)
                    notifyListeners()
                }
            }
        }
        syncTickerState()
    }

    override fun onMediaStateChanged(
        controller: MediaController?,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?
    ) {
        currentPlaybackState = playbackState

        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = (
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            )?.trim().orEmpty()

        val metadataChanged = title != lastTitle || artist != lastArtist
        if (metadataChanged) {
            lastTitle = title
            lastArtist = artist

            if (title.isBlank() || artist.isBlank()) {
                currentTrackKey = null
                currentLines = emptyList()
                currentActiveLine = null
                currentActivePillLine = null
                notifyListeners()
            } else {
                val key = buildTrackKey(title, artist)
                currentTrackKey = key
                val cached = synchronized(cacheLock) { lyricsCache[key] }
                if (cached != null) {
                    val pos = computePlaybackPositionMs(playbackState)
                    currentLines = cached
                    currentActiveLine = findLineAt(cached, pos)
                    currentActivePillLine = findPillLineAt(cached, pos)
                    notifyListeners()
                } else {
                    currentLines = emptyList()
                    currentActiveLine = null
                    currentActivePillLine = null
                    notifyListeners()
                    if (PillPreferences.current.showSyncedLyrics) {
                        requestFetchIfNeeded(key, title, artist)
                    }
                }
            }
        } else if (currentLines.isNotEmpty()) {
            updateActiveLineForPosition(computePlaybackPositionMs(playbackState))
        }

        syncTickerState()
    }

    private fun requestFetchIfNeeded(key: String, title: String, artist: String) {
        synchronized(cacheLock) {
            if (lyricsCache.containsKey(key) || !inFlightKeys.add(key)) {
                return
            }
        }

        networkExecutor.execute {
            val result = fetchFromLrclib(title, artist)
            synchronized(cacheLock) {
                inFlightKeys.remove(key)
                if (result != null) {
                    lyricsCache[key] = result
                }
            }

            if (result == null) return@execute

            mainHandler.post {
                if (currentTrackKey == key) {
                    val pos = computePlaybackPositionMs(currentPlaybackState)
                    currentLines = result
                    currentActiveLine = findLineAt(result, pos)
                    currentActivePillLine = findPillLineAt(result, pos)
                    notifyListeners()
                    syncTickerState()
                }
            }
        }
    }

    private fun fetchFromLrclib(title: String, artist: String): List<LyricLine>? {
        var conn: HttpURLConnection? = null
        return try {
            val encodedTrack = URLEncoder.encode(title, "UTF-8")
            val encodedArtist = URLEncoder.encode(artist, "UTF-8")
            val url = URL("$LRCLIB_ENDPOINT?track_name=$encodedTrack&artist_name=$encodedArtist")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "SideMediaPill/1.0 (https://github.com/sidemediapill)")
            }

            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return emptyList()
            }
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(ModuleMain.TAG, "LRCLIB returned HTTP $code for \"$title\" - \"$artist\"")
                return null
            }

            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val json = JSONObject(body)
            if (json.isNull("syncedLyrics")) {
                return emptyList()
            }
            val syncedLrc = json.optString("syncedLyrics", "").trim()
            if (syncedLrc.isEmpty()) {
                return emptyList()
            }
            parseLrc(syncedLrc)
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "Failed to fetch LRCLIB lyrics for \"$title\": ${t.message}")
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun parseLrc(lrc: String): List<LyricLine> {
        val parsed = ArrayList<LyricLine>()
        var offsetMs = 0L

        for (rawLine in lrc.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val offsetMatch = LRC_OFFSET_REGEX.matchEntire(trimmed)
            if (offsetMatch != null) {
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }

            val timestamps = LRC_TIMESTAMP_REGEX.findAll(trimmed).toList()
            if (timestamps.isEmpty()) continue

            val cleanText = LRC_TIMESTAMP_REGEX.replace(trimmed, "")
                .replace(ENHANCED_WORD_TAG_REGEX, "")
                .trim()

            for (match in timestamps) {
                val mins = match.groupValues[1].toLongOrNull() ?: continue
                val secs = match.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = match.groupValues[3]
                val fracMs = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val posMs = (mins * 60_000L + secs * 1000L + fracMs + offsetMs).coerceAtLeast(0L)
                parsed.add(LyricLine(posMs, cleanText))
            }
        }

        parsed.sortBy { it.positionMs }
        return parsed
    }

    private fun findLineIndexAt(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        var low = 0
        var high = lines.lastIndex
        var matchIndex = -1

        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].positionMs <= positionMs) {
                matchIndex = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return matchIndex
    }

    private fun findLineAt(lines: List<LyricLine>, positionMs: Long): String? {
        val matchIndex = findLineIndexAt(lines, positionMs)
        if (matchIndex < 0) return null
        return lines[matchIndex].lineText.takeIf { it.isNotBlank() }
    }

    private fun findPillLineAt(lines: List<LyricLine>, positionMs: Long): String? {
        if (lines.isEmpty() || positionMs < TRACK_INTRO_TITLE_MS) return null
        val matchIndex = findLineIndexAt(lines, positionMs)
        if (matchIndex < 0) return null

        val current = lines[matchIndex]
        val text = current.lineText.takeIf { it.isNotBlank() } ?: return null
        val elapsedSinceLine = positionMs - current.positionMs

        if (matchIndex < lines.lastIndex) {
            val nextPos = lines[matchIndex + 1].positionMs
            val gapMs = nextPos - current.positionMs
            val timeUntilNext = nextPos - positionMs
            if (gapMs >= INSTRUMENTAL_GAP_MIN_MS &&
                elapsedSinceLine >= LYRIC_HOLD_BEFORE_GAP_MS &&
                timeUntilNext >= INSTRUMENTAL_RESUME_MARGIN_MS
            ) {
                return null
            }
        } else if (elapsedSinceLine >= OUTRO_HOLD_MS) {
            return null
        }

        return text
    }

    private fun updateActiveLineForPosition(positionMs: Long) {
        val next = findLineAt(currentLines, positionMs)
        val nextPill = findPillLineAt(currentLines, positionMs)
        if (next != currentActiveLine || nextPill != currentActivePillLine) {
            currentActiveLine = next
            currentActivePillLine = nextPill
            notifyListeners()
        }
    }

    private fun shouldRunTicker(): Boolean {
        return PillPreferences.current.showSyncedLyrics &&
            currentPlaybackState?.state == PlaybackState.STATE_PLAYING &&
            currentLines.isNotEmpty() &&
            listeners.isNotEmpty()
    }

    private fun syncTickerState() {
        if (shouldRunTicker()) {
            if (!tickerScheduled) {
                scheduleNextTick()
            }
        } else if (tickerScheduled) {
            mainHandler.removeCallbacks(positionTicker)
            tickerScheduled = false
        }
    }

    private fun scheduleNextTick() {
        if (tickerScheduled) return
        tickerScheduled = true
        mainHandler.postDelayed(positionTicker, TICK_INTERVAL_MS)
    }

    private fun notifyListeners() {
        val key = currentTrackKey
        val lines = currentLines
        val active = currentActiveLine
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (listener in listeners) {
                listener.onLyricsUpdated(key, lines, active)
            }
        } else {
            mainHandler.post {
                for (listener in listeners) {
                    listener.onLyricsUpdated(key, lines, active)
                }
            }
        }
    }

    private fun buildTrackKey(title: String, artist: String): String {
        return "${title.lowercase(Locale.US)}|${artist.lowercase(Locale.US)}"
    }
}
