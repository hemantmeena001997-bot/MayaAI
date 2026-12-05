package com.maya.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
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
    /**
     * Try the accessibility click first, then a clickable ancestor, and
     * finally a real tap on the original labelled element's screen bounds.
     */
    private fun performNodeClick(node: AccessibilityNodeInfo): Boolean {
        try {
            if (node.isClickable &&
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) return true

            var current: AccessibilityNodeInfo? = node.parent
            var depth = 0
            while (current != null && depth < MAX_CLICK_PARENT_DEPTH) {
                if (current.isClickable &&
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    current.recycle()
                    return true
                }
                val parent = current.parent
                current.recycle()
                current = parent
                depth++
            }
            current?.recycle()

            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.isEmpty()) return false
            val x = bounds.exactCenterX()
            val y = bounds.exactCenterY()
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 90L))
                .build()
            return dispatchGesture(gesture, null, null)
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "Accessibility click/tap failed", error)
            return false
        }
    }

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
                className.contains("ImageView", ignoreCase = true) ||
                className.contains("View", ignoreCase = true)

            if (node.isVisibleToUser && !node.isEditable &&
                !className.contains("EditText", ignoreCase = true) &&
                exactLabel && buttonLike
            ) {
                // Keep the icon node itself so a gesture fallback taps its
                // actual bounds if the parent click action is unavailable.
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
        if (System.currentTimeMillis() > pendingYouTubeQueryExpiresAt) {
            Log.i("MAYA_YOUTUBE", "Discarding expired autoplay request")
            pendingYouTubeQuery = null
            pendingYouTubeSearchSubmitted = false
            pendingYouTubeQueryExpiresAt = 0L
            return
        }

        val root = rootInActiveWindow ?: return
        try {
            // Generic genre words are not enough evidence to autoplay a
            // particular result. Keep the results page open for broad requests.
            val tokens = MayaMusicCommandParser.targetTokens(query)
            if (tokens.isEmpty()) {
                Log.i("MAYA_YOUTUBE", "No distinctive title/artist words; not autoplaying a generic result")
                pendingYouTubeQuery = null
                pendingYouTubeSearchSubmitted = false
                pendingYouTubeQueryExpiresAt = 0L
                return
            }

            var match: AccessibilityNodeInfo? = null
            if (!pendingYouTubeSearchSubmitted) {
                if (submitYouTubeSearchIfNeeded(root, tokens)) return

                // If YouTube already opened a results page, accept it only
                // when a real clickable video card is present. Otherwise wait
                // for Search submission; never click the editable search row.
                match = findBestMatchingNode(root, tokens)
                if (match == null) {
                    Log.d("MAYA_YOUTUBE", "Waiting for YouTube search submission/results")
                    return
                }
                pendingYouTubeSearchSubmitted = true
                Log.i("MAYA_YOUTUBE", "Detected YouTube results already loaded")
            }

            if (match == null) match = findBestMatchingNode(root, tokens)
            val resultNode = match ?: return
            val clicked = performNodeClick(resultNode)
            if (clicked) {
                // Clear only after Android accepted the click/tap. If it fails,
                // a later content event can retry instead of losing the query.
                pendingYouTubeQuery = null
                pendingYouTubeSearchSubmitted = false
                pendingYouTubeQueryExpiresAt = 0L
                Log.i("MAYA_YOUTUBE", "Opened first matching YouTube video card: $query")
                scheduleYouTubePlaybackCheck()
            } else {
                Log.w("MAYA_YOUTUBE", "Matching video card click/tap was rejected")
            }
            resultNode.recycle()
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
        if (pendingYouTubeSearchSubmitted) return false

        var searchField: AccessibilityNodeInfo? = null
        // Do not submit a stale or partially filled search box.
        val required = tokens.size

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

        // Prefer the Android IME's explicit Search/Enter action. Some YouTube
        // versions expose no clickable Search icon in their accessibility tree.
        val imeSubmitted = try {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                field.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "IME Search action failed; trying Search button", error)
            false
        } finally {
            field.recycle()
        }

        if (imeSubmitted) {
            markYouTubeSearchSubmitted("IME")
            return true
        }

        val searchButton = findYouTubeSearchButton(root) ?: return false
        val submitted = try {
            performNodeClick(searchButton)
        } finally {
            searchButton.recycle()
        }

        if (submitted) markYouTubeSearchSubmitted("button")
        return submitted
    }

    private fun markYouTubeSearchSubmitted(method: String) {
        pendingYouTubeSearchSubmitted = true
        Log.i("MAYA_YOUTUBE", "Submitted YouTube search using $method")
        mainHandler.postDelayed({ scheduleYouTubeResultScan() }, 1400L)
    }

    private fun findBestMatchingNode(
        root: AccessibilityNodeInfo,
        tokens: List<String>
    ): AccessibilityNodeInfo? {
        data class Candidate(
            val node: AccessibilityNodeInfo,
            val score: Int,
            val metadata: Int,
            val area: Long,
            val depth: Int
        )
        val candidates = mutableListOf<Candidate>()
        val screenArea = resources.displayMetrics.widthPixels.toLong() *
            resources.displayMetrics.heightPixels.toLong()

        fun subtreeDetails(node: AccessibilityNodeInfo): Triple<String, Int, Boolean> {
            val pieces = mutableListOf<String>()
            var count = 0
            var containsEditable = false
            fun collect(current: AccessibilityNodeInfo, depth: Int) {
                if (depth > 8) return
                if (current.isEditable ||
                    current.className?.toString()?.contains("EditText", true) == true
                ) containsEditable = true
                val value = listOfNotNull(
                    current.text?.toString(),
                    current.contentDescription?.toString()
                ).joinToString(" ").trim()
                if (value.isNotBlank()) { pieces.add(value); count++ }
                for (index in 0 until current.childCount) {
                    val child = current.getChild(index) ?: continue
                    collect(child, depth + 1)
                    child.recycle()
                }
            }
            collect(node, 0)
            return Triple(normalize(pieces.joinToString(" ")), count, containsEditable)
        }

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 24) return
            if (node.isVisibleToUser && node.isClickable && !isInsideSearchInput(node)) {
                val (combined, textCount, containsEditable) = subtreeDetails(node)
                val combinedTokens = combined.split(Regex("\\s+"))
                    .filter { it.isNotBlank() }
                    .toSet()
                val score = tokens.count { wanted ->
                    combinedTokens.any { actual ->
                        actual == wanted || (wanted.length >= 4 && actual.startsWith(wanted))
                    }
                }
                val viewId = node.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)
                val videoId = viewId.contains("video") || viewId.contains("result") ||
                    viewId.contains("compact")
                val hasMetadata = listOf(
                    "views", "view ", "ago", "लाख व्यू", "हजार व्यू", "व्यू",
                    "दिन पहले", "घंटे पहले", "मिनट पहले", "साल पहले"
                ).any { combined.contains(normalize(it)) }
                val hasDuration = Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(combined)
                val channelCard = listOf(
                    "subscribers", "view channel", "subscribe", "official channel",
                    "चैनल देखें", "सब्सक्राइब"
                ).any { combined.contains(normalize(it)) } && !hasMetadata && !hasDuration
                val playlistOrMix = listOf(
                    "mix ", "mix-", "playlist", "curated by youtube", "प्लेलिस्ट", "मिक्स"
                ).any { combined.contains(normalize(it)) }
                val searchContainer = viewId.contains("toolbar") ||
                    (viewId.contains("search") && !viewId.contains("result") &&
                        !viewId.contains("video"))
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val area = bounds.width().toLong().coerceAtLeast(0L) *
                    bounds.height().toLong().coerceAtLeast(0L)
                val plausible = area > 0L &&
                    (screenArea <= 0L || area < screenArea * 92L / 100L)
                // Every requested word must occur in the same candidate card.
                // Partial matches can select a different deity or unrelated song.
                val required = if (tokens.size <= 2) tokens.size
                    else kotlin.math.ceil(tokens.size * 0.75).toInt()

                if (score >= required && plausible && !containsEditable &&
                    !searchContainer && !channelCard && !playlistOrMix &&
                    (videoId || hasMetadata || hasDuration || textCount >= 2 ||
                        (score == tokens.size && combined.length >= 12))
                ) {
                    val metadataScore = (if (hasMetadata) 4 else 0) +
                        (if (hasDuration) 2 else 0) + (if (videoId) 1 else 0)
                    candidates.add(Candidate(
                        AccessibilityNodeInfo.obtain(node), score, metadataScore, area, depth
                    ))
                }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                visit(child, depth + 1)
                child.recycle()
            }
        }

        try {
            visit(root, 0)
            if (candidates.isEmpty()) {
                Log.d("MAYA_YOUTUBE", "No eligible individual video card found yet")
                return null
            }
            val best = candidates.sortedWith(
                compareByDescending<Candidate> { it.score }
                    .thenByDescending { it.metadata }
                    .thenBy { it.area }
                    .thenByDescending { it.depth }
            ).first()
            Log.i("MAYA_YOUTUBE",
                "Selected video candidate score=" + best.score +
                    ", metadata=" + best.metadata + ", area=" + best.area)
            candidates.filter { it !== best }.forEach { it.node.recycle() }
            return best.node
        } catch (error: Exception) {
            candidates.forEach { it.node.recycle() }
            Log.w("MAYA_YOUTUBE", "Video result ranking failed", error)
            return null
        }
    }

    private fun scheduleYouTubePlaybackCheck() {
        // The player can appear before YouTube publishes its media session.
        // Retry session discovery and only tap an explicitly visible Play control.
        val delays = longArrayOf(1400L, 2600L, 4200L, 6200L)
        delays.forEachIndexed { index, delay ->
            mainHandler.postDelayed({
                if (MayaMediaEngine.ensureYouTubePlayback(this)) {
                    Log.i("MAYA_YOUTUBE", "YouTube playback active/requested on check " + (index + 1))
                } else {
                    // Retry only an explicitly labelled Play button; never tap Pause.
                    clickVisibleYouTubePlayButton()
                    Log.d("MAYA_YOUTUBE", "Waiting for YouTube player/session, check " + (index + 1))
                }
            }, delay)
        }
    }

    private fun clickVisibleYouTubePlayButton() {
        val root = rootInActiveWindow ?: return
        try {
            val labels = setOf(
                "play", "play video", "चलाएं", "चलाएँ", "वीडियो चलाएं",
                "वीडियो चलाएँ", "चलाओ"
            )
            var button: AccessibilityNodeInfo? = null

            fun visit(node: AccessibilityNodeInfo) {
                if (button != null) return
                val className = node.className?.toString().orEmpty()
                val description = normalize(node.contentDescription?.toString().orEmpty())
                val text = normalize(node.text?.toString().orEmpty())
                val exact = description in labels || text in labels ||
                    description.startsWith("play video") ||
                    text.startsWith("play video")
                if (node.isVisibleToUser && !node.isEditable && exact &&
                    (className.contains("Button", true) ||
                        className.contains("ImageView", true) ||
                        className.contains("View", true))
                ) {
                    var candidate: AccessibilityNodeInfo? =
                        AccessibilityNodeInfo.obtain(node)
                    var depth = 0
                    while (candidate != null && !candidate.isClickable &&
                        depth < MAX_CLICK_PARENT_DEPTH
                    ) {
                        val parent = candidate.parent
                        candidate.recycle()
                        candidate = parent
                        depth++
                    }
                    if (candidate?.isClickable == true) {
                        button = AccessibilityNodeInfo.obtain(candidate)
                    }
                    candidate?.recycle()
                    if (button != null) return
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    visit(child)
                    child.recycle()
                    if (button != null) return
                }
            }

            visit(root)
            val target = button ?: return
            val clicked = performNodeClick(target)
            Log.i("MAYA_YOUTUBE", "Fallback Play button click/tap result: $clicked")
            target.recycle()
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "Fallback YouTube Play click failed", error)
        } finally {
            root.recycle()
        }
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
        MayaHindiNormalizer.repair(value.lowercase(Locale.ROOT))
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), " ")
            .replace(Regex("\\s+"), " ")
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
        private var pendingYouTubeQueryExpiresAt: Long = 0L

        @Volatile
        private var pendingYouTubeAction: String? = null

        fun requestYouTubeAutoplay(query: String) {
            pendingYouTubeQuery = query.trim().takeIf { it.isNotEmpty() }
            pendingYouTubeSearchSubmitted = false
            pendingYouTubeQueryExpiresAt =
                if (pendingYouTubeQuery == null) 0L else System.currentTimeMillis() + 25_000L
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
