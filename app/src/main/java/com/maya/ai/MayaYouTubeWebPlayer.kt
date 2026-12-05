package com.maya.ai

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import java.lang.ref.WeakReference

/** Routes MAYA voice commands to the visible embedded player. */
object MayaYouTubeWebPlayer {
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var playerRef: WeakReference<WebView>? = null

    fun attach(webView: WebView) { playerRef = WeakReference(webView) }
    fun detach(webView: WebView) { if (playerRef?.get() === webView) playerRef = null }
    fun isActive(): Boolean = playerRef?.get() != null

    fun control(action: String): Boolean {
        val view = playerRef?.get() ?: return false
        val javascript = when (action) {
            "PLAY" -> "if(window.player){window.player.playVideo();}"
            "PAUSE" -> "if(window.player){window.player.pauseVideo();}"
            "STOP" -> "if(window.player){window.player.stopVideo();}"
            "TOGGLE" -> "if(window.player){var s=window.player.getPlayerState();if(s===1||s===3){window.player.pauseVideo();}else{window.player.playVideo();}}"
            else -> return false
        }
        mainHandler.post { if (playerRef?.get() === view) view.evaluateJavascript(javascript, null) }
        return true
    }
}
