package com.sidemediapill

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.Volatile

/**
 * Shared state holder for the active [MediaController], accessible to both the
 * status bar media pill and [ExpandedMediaCard].
 */
object MediaSessionStateHolder {

    interface Listener {
        fun onMediaStateChanged(
            controller: MediaController?,
            metadata: MediaMetadata?,
            playbackState: PlaybackState?
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    private var mediaSessionManager: MediaSessionManager? = null
    private var initialized = false

    @Volatile
    var activeController: MediaController? = null
        private set

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            mainHandler.post { notifyListeners() }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            mainHandler.post { notifyListeners() }
        }

        override fun onSessionDestroyed() {
            mainHandler.post { refreshActiveSessions() }
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            mainHandler.post { selectController(controllers) }
        }

    fun init(context: Context) {
        if (initialized) {
            refreshActiveSessions()
            return
        }
        val appContext = context.applicationContext ?: context
        val manager = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        mediaSessionManager = manager
        if (manager == null) {
            Log.w(ModuleMain.TAG, "MediaSessionManager unavailable")
            return
        }
        initialized = true
        try {
            manager.addOnActiveSessionsChangedListener(sessionsChangedListener, null, mainHandler)
            refreshActiveSessions()
            LyricsRepository.init()
        } catch (t: Throwable) {
            Log.e(ModuleMain.TAG, "Failed to initialize MediaSessionStateHolder", t)
        }
    }

    fun refreshActiveSessions() {
        val manager = mediaSessionManager ?: return
        val sessions = try {
            manager.getActiveSessions(null)
        } catch (t: Throwable) {
            Log.e(ModuleMain.TAG, "getActiveSessions failed", t)
            null
        }
        selectController(sessions)
    }

    fun addListener(listener: Listener, notifyImmediately: Boolean = true) {
        listeners.add(listener)
        if (notifyImmediately) {
            val ctrl = activeController
            listener.onMediaStateChanged(ctrl, ctrl?.metadata, ctrl?.playbackState)
        }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun selectController(controllers: List<MediaController>?) {
        val chosen = pickBestController(controllers)
        if (chosen?.sessionToken != activeController?.sessionToken) {
            try {
                activeController?.unregisterCallback(controllerCallback)
            } catch (_: Throwable) {
            }
            activeController = chosen
            try {
                activeController?.registerCallback(controllerCallback, mainHandler)
            } catch (_: Throwable) {
            }
        }
        notifyListeners()
    }

    private fun pickBestController(controllers: List<MediaController>?): MediaController? {
        if (controllers.isNullOrEmpty()) return null
        return controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull {
            val state = it.playbackState?.state
            state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_BUFFERING
        } ?: controllers.firstOrNull()
    }

    private fun notifyListeners() {
        val ctrl = activeController
        val meta = ctrl?.metadata
        val state = ctrl?.playbackState
        for (listener in listeners) {
            listener.onMediaStateChanged(ctrl, meta, state)
        }
    }
}
