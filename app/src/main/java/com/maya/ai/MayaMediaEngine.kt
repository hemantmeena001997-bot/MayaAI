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
        if (MayaYouTubeWebPlayer.isActive()) {
            if (action == Action.NEXT || action == Action.PREVIOUS) {
                return Result(false, "अगला/पिछला गाना चलाने के लिए playlist उपलब्ध नहीं है।")
            }
            if (MayaYouTubeWebPlayer.control(action.name)) {
                val message = when (action) {
                    Action.PLAY -> "MAYA Player में गाना Play कर दिया।"
                    Action.PAUSE -> "MAYA Player में गाना Pause कर दिया।"
                    Action.STOP -> "MAYA Player में गाना Stop कर दिया।"
                    Action.TOGGLE -> "MAYA Player का Playback बदल दिया।"
                    else -> actionMessage(action)
                }
                return Result(true, message, "com.maya.ai")
            }
        }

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
     * Controls only an active YouTube media session. This works without the
     * Accessibility Service; Android Notification Access is required to read
     * active media sessions. It does not select a search result or start a
     * video that has not created a YouTube media session.
     */
    fun controlYouTube(context: Context, action: Action): Result {
        val sessions = controllers(context)
            ?: return Result(
                false,
                "YouTube Media Control के लिए MAYA को Notification Access देना होगा।"
            )
        val youtube = sessions.firstOrNull { it.packageName == YOUTUBE_PACKAGE }
            ?: return Result(
                false,
                "YouTube का active media session नहीं मिला। YouTube में पहले कोई गाना या वीडियो शुरू करें।"
            )

        return try {
            val playback = youtube.playbackState
            val state = playback?.state
            val actions = playback?.actions ?: 0L
            val isPlaying = state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING

            when (action) {
                Action.PLAY -> {
                    if (!isPlaying) {
                        if ((actions and PlaybackState.ACTION_PLAY) == 0L) {
                            return Result(false, "YouTube ने अभी Play control उपलब्ध नहीं कराया।")
                        }
                        youtube.transportControls.play()
                    }
                }
                Action.PAUSE -> {
                    if (isPlaying) {
                        if ((actions and PlaybackState.ACTION_PAUSE) == 0L) {
                            return Result(false, "YouTube ने अभी Pause control उपलब्ध नहीं कराया।")
                        }
                        youtube.transportControls.pause()
                    }
                }
                Action.TOGGLE -> {
                    if (isPlaying) youtube.transportControls.pause()
                    else youtube.transportControls.play()
                }
                Action.NEXT -> {
                    if ((actions and PlaybackState.ACTION_SKIP_TO_NEXT) == 0L) {
                        return Result(false, "YouTube ने Next Track control उपलब्ध नहीं कराया।")
                    }
                    youtube.transportControls.skipToNext()
                }
                Action.PREVIOUS -> {
                    if ((actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS) == 0L) {
                        return Result(false, "YouTube ने Previous Track control उपलब्ध नहीं कराया।")
                    }
                    youtube.transportControls.skipToPrevious()
                }
                Action.STOP -> youtube.transportControls.stop()
            }
            Result(true, actionMessage(action), youtube.packageName)
        } catch (_: SecurityException) {
            Result(false, "Android ने YouTube Media Control की अनुमति नहीं दी।")
        } catch (_: Exception) {
            Result(false, "YouTube Media Action पूरा नहीं हो पाया।")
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
            val state = youtube.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING
            ) {
                true
            } else {
                // YouTube may publish its session before the action bitmask is
                // populated. Send PLAY to this YouTube-only controller and let
                // the caller verify the actual playback state.
                youtube.transportControls.play()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isYouTubePlaying(context: Context): Boolean {
        return try {
            val state = controllers(context)
                ?.firstOrNull { it.packageName == YOUTUBE_PACKAGE }
                ?.playbackState?.state
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING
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
            // Search with YouTube's supported external URL only. Do not request
            // Accessibility access or imply that it is required for MAYA.
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            Result(
                true,
                "YouTube पर $clean के परिणाम खोल रही हूँ। गाना चलाने के लिए परिणाम चुनें; Play/Pause के लिए MAYA का Media Control इस्तेमाल करें।"
            )
        } catch (_: Exception) {
            Result(false, "YouTube Search नहीं खुल पाई।")
        }
    }
}
