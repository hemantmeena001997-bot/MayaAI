package com.maya.ai

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log
import java.util.Locale

/**
 * Supports explicit MAYA voice actions. YouTube autoplay is attempted only
 * after the user asks MAYA to play a named song and Accessibility is enabled.
 */
class MayaAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != "com.google.android.youtube") return
        val query = pendingYouTubeQuery ?: return
        val root = rootInActiveWindow ?: return
        try {
            val tokens = query.lowercase(Locale.ROOT)
                .split(Regex("\\s+"))
                .filter { it.length >= 3 }
                .distinct()
            if (tokens.isEmpty()) return
            val match = findMatchingVideo(root, tokens)
            if (match != null) {
                var clickable: AccessibilityNodeInfo? = match
                var depth = 0
                while (clickable != null && !clickable.isClickable && depth < 7) {
                    clickable = clickable.parent
                    depth++
                }
                if (clickable?.isClickable == true && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    pendingYouTubeQuery = null
                    Log.i("MAYA_YOUTUBE", "Selected a matching YouTube result for voice playback")
                }
            }
        } catch (e: Exception) {
            Log.w("MAYA_YOUTUBE", "Could not select YouTube result", e)
        } finally {
            root.recycle()
        }
    }

    private fun findMatchingVideo(
        node: AccessibilityNodeInfo,
        tokens: List<String>
    ): AccessibilityNodeInfo? {
        val label = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        val matched = tokens.count { label.contains(it) }
        if (label.isNotBlank() && matched >= ((tokens.size + 1) / 2).coerceAtLeast(1)) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findMatchingVideo(child, tokens)
            child.recycle()
            if (result != null) return result
        }
        return null
    }

    override fun onInterrupt() = Unit

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    companion object {
        @Volatile var instance: MayaAccessibilityService? = null
            private set
        @Volatile private var pendingYouTubeQuery: String? = null

        fun requestYouTubeAutoplay(query: String) {
            pendingYouTubeQuery = query
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}
