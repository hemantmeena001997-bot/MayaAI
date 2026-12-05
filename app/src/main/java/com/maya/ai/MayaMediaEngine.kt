package com.maya.ai

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.media.session.MediaSessionManager
import android.net.Uri
import android.provider.Settings

object MayaMediaEngine {

    private const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    enum class Action { PLAY, PAUSE, TOGGLE, NEXT, PREVIOUS, STOP }

    data class Result(
        val success: Boolean,
        val message: String,
        val packageName: String? = null
    )

    private fun controllers(context: Context): List<MediaController>? {
        return try {
            val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE)
                    as MediaSessionManager
            manager.getActiveSessions(
                ComponentName(context, MayaMediaSessionService::class.java)
            )
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun hasNotificationAccess(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val component = ComponentName(context, MayaMediaSessionService::class.java)
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == component
        }
    }

    fun openNotificationAccessSettings(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun control(context: Context, action: Action): Result {
        val sessions = controllers(context)
            ?: return Result(
                false,
                "Media Control के लिए MAYA को Notification Access देना होगा।"
            )

        if (sessions.isEmpty()) {
            return Result(false, "अभी कोई active media session नहीं मिला।")
        }

        val controller = chooseController(sessions)
            ?: return Result(false, "किसी supported media player का session नहीं मिला।")

        return try {
            val controls = controller.transportControls
            when (action) {
                Action.PLAY -> controls.play()
                Action.PAUSE -> controls.pause()
                Action.TOGGLE -> {
                    val state = controller.playbackState?.state
                    if (state == PlaybackState.STATE_PLAYING ||
                        state == PlaybackState.STATE_BUFFERING
                    ) controls.pause() else controls.play()
                }
                Action.NEXT -> controls.skipToNext()
                Action.PREVIOUS -> controls.skipToPrevious()
                Action.STOP -> controls.stop()
            }
            Result(true, actionMessage(action), controller.packageName)
        } catch (_: SecurityException) {
            Result(false, "इस ऐप ने MAYA को Media Control की अनुमति नहीं दी।")
        } catch (_: Exception) {
            Result(false, "इस Media Action को पूरा नहीं कर पाई।")
        }
    }

    /**
     * Ensures playback only on YouTube after MAYA has opened a selected result.
     * Never redirects the Play command to another app's media session.
     */
    fun ensureYouTubePlayback(context: Context): Boolean {
        val youtube = controllers(context)
            ?.firstOrNull { it.packageName == YOUTUBE_PACKAGE }
            ?: return false
        return try {
            val playback = youtube.playbackState
            val state = playback?.state
            if (state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING
            ) {
                true
            } else if (
                playback != null &&
                (playback.actions and PlaybackState.ACTION_PLAY) != 0L
            ) {
                youtube.transportControls.play()
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun chooseController(list: List<MediaController>): MediaController? {
        fun isPlaying(controller: MediaController): Boolean {
            val state = controller.playbackState?.state
            return state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING
        }

        // When YouTube has a session, voice media commands should control it
        // even if another media app also has a paused/playing session.
        val youtubePlaying = list.firstOrNull {
            it.packageName == YOUTUBE_PACKAGE && isPlaying(it)
        }
        val youtubeSession = list.firstOrNull { it.packageName == YOUTUBE_PACKAGE }
        val otherPlaying = list.firstOrNull(::isPlaying)
        return youtubePlaying ?: youtubeSession ?: otherPlaying ?: list.firstOrNull()
    }

    private fun actionMessage(action: Action): String = when (action) {
        Action.PLAY -> "Media Play कर दिया।"
        Action.PAUSE -> "Media Pause कर दिया।"
        Action.TOGGLE -> "Media Playback command भेज दिया।"
        Action.NEXT -> "Next Track command भेज दिया।"
        Action.PREVIOUS -> "Previous Track command भेज दिया।"
        Action.STOP -> "Media Stop command भेज दिया।"
    }

    /** Returns the package name of the currently playing media session, if any. */
    fun currentlyPlayingPackage(context: Context): String? {
        return try {
            controllers(context)?.firstOrNull {
                val state = it.playbackState?.state
                state == PlaybackState.STATE_PLAYING ||
                    state == PlaybackState.STATE_BUFFERING
            }?.packageName
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Pauses the currently playing media session for MAYA's spoken reply.
     * Returns the package name only when playback was actually active.
     */
    fun pauseForAssistantSpeech(context: Context): String? {
        val controller = controllers(context)?.firstOrNull {
            val state = it.playbackState?.state
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING
        } ?: return null
        return try {
            controller.transportControls.pause()
            controller.packageName
        } catch (_: Exception) {
            null
        }
    }

    /** Resume only the same media app that was playing before MAYA spoke. */
    fun resumeAfterAssistantSpeech(context: Context, packageName: String) {
        try {
            val controller = controllers(context)
                ?.firstOrNull { it.packageName == packageName }
                ?: return
            val state = controller.playbackState?.state
            if (state == PlaybackState.STATE_PAUSED ||
                state == PlaybackState.STATE_NONE
            ) {
                controller.transportControls.play()
            }
        } catch (_: Exception) {
            // The media app may have closed or its session may have expired.
        }
    }

    /**
     * Opens YouTube search results. Actual playback depends on YouTube/app state
     * and Android's supported intents; MAYA does not promise autoplay.
     */
    fun searchYouTube(context: Context, query: String): Result {
        val clean = query.trim()
        if (clean.isEmpty()) return Result(false, "कौन-सा गाना खोजूँ?")
        return try {
            val uri = Uri.parse("https://www.youtube.com/results")
                .buildUpon()
                .appendQueryParameter("search_query", clean)
                .build()
            MayaAccessibilityService.requestYouTubeAutoplay(clean)
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            val autoPlayReady = try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                enabled.contains(
                    ComponentName(context, MayaAccessibilityService::class.java).flattenToString(),
                    ignoreCase = true
                )
            } catch (_: Exception) { false }
            Result(
                true,
                if (autoPlayReady) "YouTube पर $clean खोजकर पहला मिलता-जुलता गाना चलाने की कोशिश कर रही हूँ।"
                else "YouTube पर $clean खोज रही हूँ। पहला गाना अपने-आप चलाने के लिए MAYA Accessibility अनुमति चालू करें।"
            )
        } catch (_: Exception) {
            Result(false, "YouTube Search नहीं खुल पाई।")
        }
    }
}
