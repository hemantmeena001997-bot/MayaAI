package com.maya.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Handles explicit MAYA YouTube voice-play requests.
 *
 * Search results are inspected after the UI settles. A result is clicked only
 * when its visible label strongly matches the requested artist/song; otherwise
 * the request remains pending for the next accessibility event.
 */
class MayaAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var scanScheduled = false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName?.toString() != YOUTUBE_PACKAGE) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) return

        scheduleYouTubeResultScan()
    }

    private fun scheduleYouTubeResultScan() {
        if (scanScheduled || (pendingYouTubeQuery.isNullOrBlank() &&
                pendingYouTubeAction.isNullOrBlank())) return
        scanScheduled = true
        mainHandler.postDelayed({
            scanScheduled = false
            if (!pendingYouTubeAction.isNullOrBlank()) performPendingYouTubeAction()
            else selectMatchingYouTubeResult()
        }, RESULT_SCAN_DELAY_MS)
    }

    private fun performPendingYouTubeAction() {
        val action = pendingYouTubeAction?.trim().orEmpty()
        if (action.isBlank()) return

        if (action == "short_next" || action == "short_previous") {
            val metrics = resources.displayMetrics
            val x = metrics.widthPixels * 0.5f
            val fromY = if (action == "short_next") metrics.heightPixels * 0.82f else metrics.heightPixels * 0.22f
            val toY = if (action == "short_next") metrics.heightPixels * 0.22f else metrics.heightPixels * 0.82f
            val path = Path().apply { moveTo(x, fromY); lineTo(x, toY) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 320))
                .build()
            if (dispatchGesture(gesture, null, null)) {
                pendingYouTubeAction = null
                Log.i("MAYA_YOUTUBE", "Shorts swipe dispatched: $action")
            }
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            val labels = when {
                action == "like" -> listOf("like this video", "like", "पसंद करें", "वीडियो पसंद")
                action == "unlike" -> listOf("unlike", "remove like", "लाइक हटाएं", "पसंद हटाएं")
                action == "subscribe" -> listOf("subscribe", "सदस्यता लें", "सब्सक्राइब")
                action == "unsubscribe" -> listOf("subscribed", "unsubscribe", "सदस्यता ली", "सब्सक्राइब किया")
                action == "unsubscribe_confirm" -> listOf("unsubscribe", "सदस्यता समाप्त", "अनसब्सक्राइब")
                action == "playlist_save" || action.startsWith("playlist:") -> listOf("save", "save to playlist", "सेव", "प्लेलिस्ट में सेव")
                action.startsWith("playlist_select:") -> listOf(action.substringAfter("playlist_select:"))
                else -> emptyList()
            }
            if (labels.isEmpty()) return
            val node = findActionNode(root, labels, action) ?: return
            var clickable: AccessibilityNodeInfo? = node
            var depth = 0
            while (clickable != null && !clickable.isClickable && depth < MAX_CLICK_PARENT_DEPTH) {
                val parent = clickable.parent
                if (clickable !== node) clickable.recycle()
                clickable = parent
                depth++
            }
            val clicked = clickable?.isClickable == true &&
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (clickable !== node) clickable?.recycle()
            node.recycle()

            if (clicked) {
                pendingYouTubeAction = when {
                    action == "unsubscribe" -> "unsubscribe_confirm"
                    action.startsWith("playlist:") -> "playlist_select:${action.substringAfter("playlist:")}"
                    else -> null
                }
                Log.i("MAYA_YOUTUBE", "YouTube action clicked: $action")
            }
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "YouTube voice action failed: $action", error)
        } finally {
            root.recycle()
        }
    }

    private fun findActionNode(
        root: AccessibilityNodeInfo,
        labels: List<String>,
        action: String
    ): AccessibilityNodeInfo? {
        var match: AccessibilityNodeInfo? = null
        fun visit(node: AccessibilityNodeInfo) {
            if (match != null) return
            val raw = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                .joinToString(" ").lowercase(Locale.ROOT).trim()
            val normalized = normalize(raw)
            val found = labels.any { label ->
                val candidate = normalize(label)
                candidate.isNotBlank() && normalized.contains(candidate)
            }
            val safeLikeMatch = action != "like" ||
                (!normalized.contains("unlike") && !normalized.contains("dislike"))
            if (found && safeLikeMatch) {
                match = AccessibilityNodeInfo.obtain(node)
                return
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                visit(child)
                child.recycle()
                if (match != null) return
            }
        }
        visit(root)
        return match
    }

    /**
     * Find YouTube's actual search action, not the editable search field or
     * its surrounding search-box row. Those can also expose the label
     * "Search" and clicking them only reopens the keyboard.
     */
    private fun findYouTubeSearchButton(
        root: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        var match: AccessibilityNodeInfo? = null
        val labels = setOf("search", "खोज", "खोजें", "खोजिए")

        fun visit(node: AccessibilityNodeInfo) {
            if (match != null) return

            val className = node.className?.toString().orEmpty()
            val description = normalize(node.contentDescription?.toString().orEmpty())
            val text = normalize(node.text?.toString().orEmpty())
            val exactLabel = description in labels || text in labels
            val buttonLike = className.contains("Button", ignoreCase = true) ||
                className.contains("ImageView", ignoreCase = true)
            if (node.isVisibleToUser && !node.isEditable &&
                !className.contains("EditText", ignoreCase = true) &&
                node.isClickable && exactLabel && buttonLike
            ) {
                match = AccessibilityNodeInfo.obtain(node)
                return
            }

            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                visit(child)
                child.recycle()
                if (match != null) return
            }
        }

        visit(root)
        return match
    }

    private fun selectMatchingYouTubeResult() {
        val query = pendingYouTubeQuery?.trim().orEmpty()
        if (query.isBlank()) return

        val root = rootInActiveWindow ?: return
        try {
            val tokens = normalize(query)
                .split(Regex("\\s+"))
                .filter { it.length >= 2 }
                .distinct()
            if (tokens.isEmpty()) return

            if (submitYouTubeSearchIfNeeded(root, tokens)) return

            val match = findBestMatchingNode(root, tokens) ?: return
            var clickable: AccessibilityNodeInfo? = match
            var depth = 0
            while (clickable != null && !clickable.isClickable && depth < MAX_CLICK_PARENT_DEPTH) {
                val parent = clickable.parent
                clickable.recycle()
                clickable = parent
                depth++
            }

            if (clickable?.isClickable == true) {
                val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) {
                    // Clear only after Android accepted the click. If the click
                    // fails, a later content event can retry instead of losing it.
                    pendingYouTubeQuery = null
                    pendingYouTubeSearchSubmitted = false
                    Log.i("MAYA_YOUTUBE", "Clicked a YouTube result matching: $query")
                } else {
                    Log.w("MAYA_YOUTUBE", "Matching result was found but its click was rejected")
                }
            } else {
                Log.d("MAYA_YOUTUBE", "Matching text found; waiting for a clickable result card")
            }
            clickable?.recycle()
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "YouTube result selection failed", error)
        } finally {
            root.recycle()
        }
    }

    /**
     * YouTube sometimes opens with the requested text prefilled in its search
     * box but does not submit the query. Submit only when that editable field
     * contains the requested words; never press Enter on arbitrary page text.
     */
    private fun submitYouTubeSearchIfNeeded(
        root: AccessibilityNodeInfo,
        tokens: List<String>
    ): Boolean {
        if (pendingYouTubeSearchSubmitted) {
            return false
        }

        var searchField: AccessibilityNodeInfo? = null
        val required = if (tokens.size == 1) 1 else
            kotlin.math.ceil(tokens.size * 0.75).toInt()

        fun visit(node: AccessibilityNodeInfo) {
            if (searchField != null) return
            if (node.isVisibleToUser && node.isEditable) {
                val label = normalize(
                    listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                        .joinToString(" ")
                )
                val score = tokens.count { token -> label.contains(token) }
                if (score >= required) {
                    searchField = AccessibilityNodeInfo.obtain(node)
                    return
                }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                visit(child)
                child.recycle()
                if (searchField != null) return
            }
        }

        visit(root)
        val field = searchField ?: return false
        field.recycle()

        // Use YouTube's visible Search button instead of an unsupported IME action.
        val searchButton = findYouTubeSearchButton(root) ?: return false

        var clickable: AccessibilityNodeInfo? = searchButton
        var depth = 0
        while (clickable != null && !clickable.isClickable && depth < MAX_CLICK_PARENT_DEPTH) {
            val parent = clickable.parent
            if (clickable !== searchButton) clickable.recycle()
            clickable = parent
            depth++
        }

        val submitted = try {
            clickable?.isClickable == true &&
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "Could not click YouTube's Search button", error)
            false
        } finally {
            if (clickable !== searchButton) clickable?.recycle()
            searchButton.recycle()
        }

        if (submitted) {
            pendingYouTubeSearchSubmitted = true
            Log.i("MAYA_YOUTUBE", "Clicked YouTube's Search button")
            mainHandler.postDelayed({ scheduleYouTubeResultScan() }, 900L)
        }
        return submitted
    }

    private fun findBestMatchingNode(
        root: AccessibilityNodeInfo,
        tokens: List<String>
    ): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0

        fun visit(node: AccessibilityNodeInfo) {
            val label = normalize(
                listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
                    .joinToString(" ")
            )
            // Never treat the search box itself (or anything inside it) as a
            // video result. Otherwise MAYA can click the query field after
            // seeing "Arijit Singh" there and never open a video.
            val isSearchInput = isInsideSearchInput(node)
            if (label.isNotBlank() && node.isVisibleToUser && !isSearchInput) {
                val score = tokens.count { token -> label.contains(token) }
                // For a multi-word request require at least 75% of its terms.
                val required = if (tokens.size == 1) 1 else
                    kotlin.math.ceil(tokens.size * 0.75).toInt()
                if (score >= required && score > bestScore) {
                    best?.recycle()
                    best = AccessibilityNodeInfo.obtain(node)
                    bestScore = score
                }
            }

            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                visit(child)
                child.recycle()
            }
        }

        visit(root)
        return best
    }

    private fun isInsideSearchInput(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        var depth = 0
        while (current != null && depth < MAX_CLICK_PARENT_DEPTH) {
            val className = current.className?.toString().orEmpty()
            val isSearch = current.isEditable ||
                className.contains("EditText", ignoreCase = true)
            val parent = if (isSearch) null else current.parent
            current.recycle()
            if (isSearch) return true
            current = parent
            depth++
        }
        current?.recycle()
        return false
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    override fun onInterrupt() = Unit

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    companion object {
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        private const val RESULT_SCAN_DELAY_MS = 450L
        private const val MAX_CLICK_PARENT_DEPTH = 7

        @Volatile
        var instance: MayaAccessibilityService? = null
            private set

        @Volatile
        private var pendingYouTubeQuery: String? = null

        @Volatile
        private var pendingYouTubeSearchSubmitted: Boolean = false

        @Volatile
        private var pendingYouTubeAction: String? = null

        fun requestYouTubeAutoplay(query: String) {
            pendingYouTubeQuery = query.trim().takeIf { it.isNotEmpty() }
            pendingYouTubeSearchSubmitted = false
            pendingYouTubeAction = null
        }

        fun requestYouTubeAction(action: String): Boolean {
            val service = instance ?: return false
            pendingYouTubeQuery = null
            pendingYouTubeSearchSubmitted = false
            pendingYouTubeAction = action.trim().takeIf { it.isNotEmpty() }
            service.mainHandler.post { service.scheduleYouTubeResultScan() }
            return pendingYouTubeAction != null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i("MAYA_YOUTUBE", "MAYA Accessibility connected")
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        scanScheduled = false
        if (instance === this) instance = null
        super.onDestroy()
    }
}
