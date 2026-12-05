package com.maya.ai

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Foreground-only YouTube IFrame Player. No Accessibility or Shizuku required. */
class MayaYouTubePlayerActivity : Activity() {
    companion object {
        const val EXTRA_VIDEO_ID = "maya.youtube.video_id"
        const val EXTRA_TITLE = "maya.youtube.title"
        private const val TAG = "MAYA_YT_EMBED"
        fun isValidVideoId(value: String): Boolean =
            value.matches(Regex("[A-Za-z0-9_-]{6,20}"))
    }

    private var webView: WebView? = null
    private var statusView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val videoId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().take(180)
        if (!isValidVideoId(videoId)) { finish(); return }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(12, 16, 38))
            setPadding(12, 12, 12, 12)
        }
        root.addView(TextView(this).apply {
            text = "MAYA MUSIC PLAYER"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4, 8, 4, 8)
        })
        root.addView(TextView(this).apply {
            text = title.ifBlank { "YouTube Video" }
            setTextColor(Color.LTGRAY)
            textSize = 14f
            setPadding(4, 4, 4, 10)
        })
        statusView = TextView(this).apply {
            text = "YouTube Player लोड हो रहा है..."
            setTextColor(Color.rgb(180, 205, 255))
            textSize = 13f
            setPadding(4, 4, 4, 8)
        }
        root.addView(statusView)

        val playerWebView = WebView(this)
        webView = playerWebView
        playerWebView.setBackgroundColor(Color.BLACK)
        playerWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        playerWebView.webChromeClient = WebChromeClient()
        playerWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val uri = request.url
                val host = uri.host.orEmpty().lowercase()
                return !(uri.scheme == "https" &&
                    (host == "youtube.com" || host.endsWith(".youtube.com") ||
                     host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")))
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame) {
                    updateStatus("YouTube Player लोड नहीं हुआ। Internet connection जाँचें।")
                    Log.w(TAG, "Main frame load error: ${error.description}")
                }
            }
        }
        playerWebView.addJavascriptInterface(PlayerBridge(), "MayaBridge")
        root.addView(playerWebView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        controls.addView(Button(this).apply {
            text = "Play"
            setOnClickListener { MayaYouTubeWebPlayer.control("PLAY") }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(Button(this).apply {
            text = "Pause"
            setOnClickListener { MayaYouTubeWebPlayer.control("PAUSE") }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(Button(this).apply {
            text = "YouTube App"
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$videoId")))
                } catch (_: Exception) { updateStatus("YouTube App नहीं खुल पाई।") }
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(controls)
        setContentView(root)

        MayaYouTubeWebPlayer.attach(playerWebView)
        playerWebView.loadDataWithBaseURL(
            "https://www.youtube.com/", buildPlayerHtml(videoId), "text/html", "UTF-8", null
        )
    }

    private fun buildPlayerHtml(videoId: String): String = """
        <!doctype html><html><head>
        <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
        <style>html,body,#player{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}</style>
        </head><body><div id="player"></div><script>
        var player;
        function notifyMaya(message){try{MayaBridge.onStatus(String(message));}catch(e){}}
        var tag=document.createElement('script');tag.src='https://www.youtube.com/iframe_api';
        document.head.appendChild(tag);
        function onYouTubeIframeAPIReady(){
          player=new YT.Player('player',{
            width:'100%',height:'100%',videoId:'$videoId',
            playerVars:{autoplay:1,playsinline:1,controls:1,rel:0,enablejsapi:1,origin:'https://www.youtube.com'},
            events:{
              onReady:function(event){notifyMaya('Player तैयार है; autoplay शुरू करने की कोशिश हो रही है।');event.target.playVideo();},
              onStateChange:function(event){
                if(event.data===1)notifyMaya('गाना चल रहा है।');
                else if(event.data===2)notifyMaya('गाना Pause है।');
                else if(event.data===0)notifyMaya('गाना समाप्त हो गया।');
                else if(event.data===3)notifyMaya('गाना Buffer हो रहा है।');
              },
              onAutoplayBlocked:function(){notifyMaya('YouTube ने autoplay रोक दिया। वीडियो में Play दबाएँ।');},
              onError:function(event){notifyMaya('YouTube Player error: '+event.data);}
            }
          });
        }
        </script></body></html>
    """.trimIndent()

    private fun updateStatus(message: String) {
        runOnUiThread { statusView?.text = message }
    }

    private inner class PlayerBridge {
        @JavascriptInterface fun onStatus(message: String) { updateStatus(message.take(160)) }
    }

    override fun onDestroy() {
        webView?.let { view ->
            MayaYouTubeWebPlayer.detach(view)
            view.stopLoading()
            view.removeJavascriptInterface("MayaBridge")
            view.loadUrl("about:blank")
            view.destroy()
        }
        webView = null
        super.onDestroy()
    }
}
