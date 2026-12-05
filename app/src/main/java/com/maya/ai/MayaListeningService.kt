package com.maya.ai

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import android.net.Uri
import android.util.Log
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.provider.ContactsContract
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.getFeatureConfig

class MayaListeningService : Service() {

    companion object {
        const val CHANNEL_ID = "maya_listening_channel_v3"
        const val NOTIFICATION_ID = 1001
        const val ACTION_WAKE_WORD = "com.maya.ai.ACTION_WAKE_WORD"
        const val ACTION_UI_UPDATE = "com.maya.ai.ACTION_UI_UPDATE"
        const val EXTRA_MESSAGE = "extra_message"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var wakeListening = false

    @Volatile
    private var serviceStopping = false

    @Volatile
    private var conversationMode = false

    @Volatile
    private var mediaPackagePlayingAtWake: String? = null

    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private var listeningWakeLock: PowerManager.WakeLock? = null
    private var recognizer: SpeechRecognizer? = null
    private var speaker: TextToSpeech? = null
    private var speechPlayer: MediaPlayer? = null
    private var speechFile: File? = null
    private var ttsReady = false
    @Volatile
    private var speakerInitializationStarted = false
    private var pendingSpeech: String? = null

    private val conversationTimeout = 30_000L
    private val conversationHandler = Handler(Looper.getMainLooper())
    private var conversationRunnable: Runnable? = null

    private val workerUrl =
        "https://maya-ai-brain.hemantmeena001997.workers.dev/"

    private fun publishToApp(message: String) {
        val intent = Intent(ACTION_UI_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_MESSAGE, message)
        }
        sendBroadcast(intent)
    }

    private fun publishReplyToApp(message: String) {
        MayaSecureStorage.saveLastReply(this, message)
        publishToApp(message)
    }

    private fun acquireListeningWakeLock() {
        try {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            if (listeningWakeLock?.isHeld == true) return
            listeningWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:MAYA_LISTENING"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i("MAYA_VOICE", "Partial wake lock acquired for continuous listening")
        } catch (error: Exception) {
            Log.e("MAYA_VOICE", "Could not acquire listening wake lock", error)
        }
    }

    private fun releaseListeningWakeLock() {
        try {
            listeningWakeLock?.let { if (it.isHeld) it.release() }
        } catch (error: Exception) {
            Log.w("MAYA_VOICE", "Could not release listening wake lock", error)
        } finally {
            listeningWakeLock = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceStopping = false
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        // Android may recreate a START_STICKY service with a null Intent after
        // process death, while the app is in the background. A microphone FGS
        // cannot be newly started from that state because RECORD_AUDIO is
        // while-in-use. Never attempt startForeground() for a stale/null start.
        if (intent == null) {
            Log.w("MAYA_VOICE", "Ignoring null service restart; microphone FGS requires a visible user launch")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // A microphone foreground service must never start without RECORD_AUDIO.
        // This also prevents Android from restoring a stale listening notification.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            publishToApp("माइक्रोफोन की अनुमति नहीं है। MAYA अभी सुन नहीं रही है।")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        val activeChannel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.getNotificationChannel(CHANNEL_ID)
        } else null
        Log.i(
            "MAYA_VOICE",
            "Notification diagnostics: appEnabled=${notificationManager.areNotificationsEnabled()}, channelImportance=${activeChannel?.importance ?: -1}"
        )

        try {
            val notification = makeNotification("MAYA Voice Service शुरू हो रही है...")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: SecurityException) {
            Log.e("MAYA_VOICE", "Microphone foreground-service permission rejected", error)
            publishToApp("Microphone permission के कारण Voice Service शुरू नहीं हो सकी।")
            stopSelf(startId)
            return START_NOT_STICKY
        } catch (error: RuntimeException) {
            Log.e("MAYA_VOICE", "Foreground service could not start", error)
            publishToApp("MAYA Voice Service शुरू नहीं हो सकी: ${error.javaClass.simpleName} — ${error.message ?: "कारण उपलब्ध नहीं"}")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Keep a failure in optional voice initialization from terminating the
        // Android app process. The foreground service reports the exact stage
        // and shuts itself down cleanly while the main MAYA screen stays open.
        try {
            acquireListeningWakeLock()
            publishToApp("MAYA Voice Service foreground में चालू है।")

            if (!speakerInitializationStarted) {
                speakerInitializationStarted = true
                try {
                    initializeSpeaker()
                } catch (error: Throwable) {
                    speakerInitializationStarted = false
                    Log.e("MAYA_VOICE", "Text-to-speech initialization failed", error)
                    publishToApp("MAYA की आवाज़ शुरू नहीं हो सकी: ${error.javaClass.simpleName}")
                }
            }

            if (!wakeListening && audioThread?.isAlive != true) {
                startWakeWordListening()
            }
        } catch (error: Throwable) {
            Log.e("MAYA_VOICE", "Voice service startup failed safely", error)
            publishToApp("MAYA Voice शुरू नहीं हो सकी: ${error.javaClass.simpleName} — ${error.message ?: "कारण उपलब्ध नहीं"}")
            wakeListening = false
            releaseListeningWakeLock()
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (cleanupError: Throwable) {
                Log.w("MAYA_VOICE", "Foreground cleanup failed", cleanupError)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Do not let Android relaunch a microphone FGS after process death.
        // The user must reopen MAYA, making the app eligible to use the mic.
        return START_NOT_STICKY
    }

    private fun initializeSpeaker() {
        speaker = TextToSpeech(this) { status ->
            try {
                if (status == TextToSpeech.SUCCESS && !serviceStopping) {
                    speaker?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    val result = speaker?.setLanguage(Locale("hi", "IN"))
                    ttsReady = result != null && result >= TextToSpeech.LANG_AVAILABLE

                    speaker?.setOnUtteranceProgressListener(
                        object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}

                            override fun onDone(utteranceId: String?) {
                                mainHandler.post {
                                    if (!serviceStopping) playSynthesizedReply()
                                }
                            }

                            override fun onError(utteranceId: String?) {
                                mainHandler.post {
                                    speechFile?.delete()
                                    speechFile = null
                                    finishSpeechPlayback()
                                }
                            }
                        }
                    )

                    if (ttsReady && pendingSpeech != null) {
                        val reply = pendingSpeech!!
                        pendingSpeech = null
                        speakReply(reply)
                    } else if (!ttsReady) {
                        publishToApp("Hindi Text-to-Speech उपलब्ध नहीं है। Voice सुनना फिर भी जारी रहेगा।")
                    }
                } else {
                    ttsReady = false
                    Log.e("MAYA_VOICE", "Android TextToSpeech initialization status=$status")
                    publishToApp("फोन का Text-to-Speech शुरू नहीं हो सका।")
                }
            } catch (error: Throwable) {
                ttsReady = false
                Log.e("MAYA_VOICE", "Text-to-speech callback failed safely", error)
                publishToApp("MAYA की बोलने वाली आवाज़ शुरू नहीं हो सकी: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun cancelConversationTimeout() {
        conversationRunnable?.let {
            conversationHandler.removeCallbacks(it)
        }
        conversationRunnable = null
    }

    private fun resetConversationTimeout() {
        cancelConversationTimeout()

        val task = Runnable {
            conversationRunnable = null

            if (conversationMode && !serviceStopping) {
                conversationMode = false
                recognizer?.cancel()
                recognizer?.destroy()
                recognizer = null

                updateNotification("MAYA फिर से Wake Word सुन रही है...")
                startWakeWordListening()
            }
        }

        conversationRunnable = task
        conversationHandler.postDelayed(task, conversationTimeout)
    }

    private fun startWakeWordListening() {

        if (serviceStopping || wakeListening) return

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            publishToApp("माइक्रोफोन की अनुमति नहीं है। MAYA अभी सुन नहीं रही है।")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // Remember the media session that was playing before wake-word capture.
        // Android's SpeechRecognizer may transiently pause media when it takes the mic.
        mediaPackagePlayingAtWake = MayaMediaEngine.currentlyPlayingPackage(this)
        wakeListening = true
        updateNotification("MAYA Wake Word मॉडल लोड कर रही है...")

        audioThread = Thread {

            var detected = false
            var recorder: AudioRecord? = null
            var localSpotter: KeywordSpotter? = null

            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                updateNotification("Wake Word मॉडल की configuration तैयार हो रही है...")
                // Use the exact model paths bundled in app/src/main/assets/gigaspeech-model.
                // Sherpa's sample helper getKwsModelConfig(1) points to a different
                // upstream folder name and non-INT8 filenames, which are not in this APK.
                val modelDir = "gigaspeech-model"
                val encoderPath = "$modelDir/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
                val decoderPath = "$modelDir/decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
                val joinerPath = "$modelDir/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
                val tokensPath = "$modelDir/tokens.txt"
                val keywordsPath = "$modelDir/keywords.txt"

                // Fail safely with a useful message if any packaged asset is missing.
                listOf(encoderPath, decoderPath, joinerPath, tokensPath, keywordsPath).forEach { assetPath ->
                    assets.open(assetPath).use { }
                }

                val modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = encoderPath,
                        decoder = decoderPath,
                        joiner = joinerPath
                    ),
                    tokens = tokensPath,
                    modelType = "zipformer2",
                    provider = "cpu",
                    numThreads = 2
                )

                val config = KeywordSpotterConfig(
                    featConfig = getFeatureConfig(16000, 80),
                    modelConfig = modelConfig,
                    keywordsFile = keywordsPath,
                    keywordsScore = 1.5f,
                    keywordsThreshold = 0.15f
                )

                updateNotification("MAYA Voice Model लोड हो गया। Microphone शुरू कर रही है...")
                val spotter = KeywordSpotter(
                    assetManager = assets,
                    config = config
                )

                localSpotter = spotter
                val stream = spotter.createStream()

                try {
                    updateNotification("Microphone AudioRecord तैयार हो रहा है...")
                    val minBuffer = AudioRecord.getMinBufferSize(
                        16000,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )

                    if (minBuffer <= 0) {
                        throw Exception("Audio buffer उपलब्ध नहीं है")
                    }

                    val bufferBytes = maxOf(minBuffer * 2, 8192)
                    val audioSources = intArrayOf(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        MediaRecorder.AudioSource.MIC,
                        MediaRecorder.AudioSource.DEFAULT
                    )
                    var lastAudioError: Exception? = null

                    for (source in audioSources) {
                        var candidate: AudioRecord? = null
                        try {
                            candidate = AudioRecord(
                                source,
                                16000,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufferBytes
                            )
                            if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                                throw IllegalStateException("AudioRecord source $source initialize नहीं हुआ")
                            }
                            candidate.startRecording()
                            if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                                throw IllegalStateException("AudioRecord source $source recording शुरू नहीं कर पाया")
                            }
                            recorder = candidate
                            audioRecord = candidate
                            Log.i("MAYA_VOICE", "Microphone started with audio source $source")
                            lastAudioError = null
                            break
                        } catch (audioError: Exception) {
                            lastAudioError = audioError
                            Log.w("MAYA_VOICE", "Audio source $source failed; trying fallback", audioError)
                            try {
                                candidate?.let {
                                    if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                                    it.release()
                                }
                            } catch (_: Exception) {}
                        }
                    }

                    recorder = recorder ?: throw Exception(
                        "माइक्रोफोन शुरू नहीं हुआ: ${lastAudioError?.message ?: "सभी audio source विफल"}"
                    )
                    audioRecord = recorder
                    updateNotification("MAYA सुन रही है...")
                    val shortBuffer = ShortArray(1024)

                    while (wakeListening && !serviceStopping) {

                        val count = recorder.read(
                            shortBuffer,
                            0,
                            shortBuffer.size
                        )

                        if (count < 0) {
                            throw Exception("Microphone पढ़ने में समस्या")
                        }

                        if (count > 0) {
                            val samples = FloatArray(count) { i ->
                                shortBuffer[i] / 32768.0f
                            }

                            stream.acceptWaveform(samples, 16000)

                            while (spotter.isReady(stream)) {
                                spotter.decode(stream)

                                val result = spotter.getResult(stream)

                                if (result.keyword.isNotEmpty()) {
                                    detected = true
                                    wakeListening = false
                                    conversationMode = true

                                    updateNotification("HELLO MAYA पहचाना गया!")
                                    break
                                }
                            }
                        }
                    }
                } finally {
                    stream.release()
                }

            } catch (e: Exception) {
                Log.e("MAYA_VOICE", "Wake-word initialization failed", e)
                if (!serviceStopping) {
                    updateNotification(
                        "Voice समस्या: ${e.message ?: e.javaClass.simpleName}"
                    )
                }
            } catch (e: LinkageError) {
                Log.e("MAYA_VOICE", "Sherpa native library/model failed", e)
                if (!serviceStopping) {
                    updateNotification("Voice Engine शुरू नहीं हुआ: ${e.javaClass.simpleName}")
                    publishToApp("Voice Engine शुरू नहीं हुआ। ऐप को बंद करके दोबारा खोलें।")
                }
            } finally {
                wakeListening = false

                recorder?.let {
                    try {
                        if (it.recordingState ==
                            AudioRecord.RECORDSTATE_RECORDING
                        ) {
                            it.stop()
                        }
                    } catch (_: Exception) {}

                    it.release()
                }

                if (audioRecord === recorder) {
                    audioRecord = null
                }

                try {
                    localSpotter?.release()
                } catch (releaseError: Exception) {
                    Log.w("MAYA_VOICE", "KeywordSpotter release failed", releaseError)
                }
            }

            if (detected && !serviceStopping) {
    mainHandler.post {
        startCommandListening()
    }
} else if (!serviceStopping && !conversationMode) {
    mainHandler.postDelayed({
        if (
            !serviceStopping &&
            !conversationMode &&
            !wakeListening &&
            audioThread?.isAlive != true
        ) {
            startWakeWordListening()
        }
    }, 3000)
            }
        }.apply {
            name = "MAYA-WakeWord"
        }

        audioThread?.start()
    }

    private fun handleYouTubeVoiceCommand(command: String): Boolean {
        val c = command.lowercase(Locale.ROOT).trim()
        val isShortsCommand = c.contains("short") || c.contains("शॉर्ट")
        val isVideoAction = c.contains("this video") || c.contains("इस वीडियो") ||
            c.contains("इस गाने") || c.contains("youtube") || c.contains("यूट्यूब") ||
            isShortsCommand

        // Route simple YouTube playback commands through Android MediaSession.
        // Search requests such as "play Hanuman Chalisa" are deliberately left
        // to MayaMusicCommandParser and are never mistaken for transport controls.
        val controlText = c
            .replace(Regex("(?i)\\b(youtube|यूट्यूब|this video|the video|video|this song|the song|song|music|please|now)\\b"), " ")
            .replace(Regex("(इस वीडियो|इस गाने|यह वीडियो|ये गाना|गाना|गाने|म्यूजिक|म्यूज़िक|वीडियो|कृपया|अभी|पर|को|का|की|के|में)"), " ")
            .replace(Regex("(?i)\\b(play|pause|resume|continue|start|stop|next|previous|track|skip|the|to|it)\\b"), " ")
            .replace(Regex("(चलाओ|चला दो|शुरू करो|प्ले करो|बजाओ|रोक दो|रोक|पॉज़|पॉज|बंद करो|बंद|अगला|अगली|आगे|पिछला|पिछली|पीछे|करो|कर|दो|दे)"), " ")
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}]"), "")
        val isSimpleYouTubeControl = isVideoAction && controlText.isEmpty()
        if (isSimpleYouTubeControl && !isShortsCommand) {
            val mediaAction = when {
                c.contains("stop") || c.contains("बंद") -> MayaMediaEngine.Action.STOP
                c.contains("pause") || c.contains("रोक") || c.contains("पॉज़") ||
                    c.contains("पॉज") -> MayaMediaEngine.Action.PAUSE
                c.contains("next") || c.contains("अगला") || c.contains("आगे") ->
                    MayaMediaEngine.Action.NEXT
                c.contains("previous") || c.contains("पिछला") || c.contains("पीछे") ->
                    MayaMediaEngine.Action.PREVIOUS
                c.contains("play") || c.contains("resume") || c.contains("continue") ||
                    c.contains("start") || c.contains("चलाओ") || c.contains("चला दो") ||
                    c.contains("बजाओ") || c.contains("प्ले") || c.contains("शुरू") ->
                    MayaMediaEngine.Action.PLAY
                else -> null
            }
            if (mediaAction != null) {
                val result = MayaMediaEngine.controlYouTube(this, mediaAction)
                speakReply(result.message)
                return true
            }
        }

        val action: String
        val reply: String
        when {
            isShortsCommand && (c.contains("next") || c.contains("अगला") ||
                c.contains("आगे") || c.contains("ऊपर")) -> {
                action = "short_next"
                reply = "अगला Short दिखा रही हूँ।"
            }
            isShortsCommand && (c.contains("previous") || c.contains("पिछला") ||
                c.contains("पीछे") || c.contains("वापस")) -> {
                action = "short_previous"
                reply = "पिछला Short दिखा रही हूँ।"
            }
            (c.contains("unsubscribe") || c.contains("अनसब्सक्राइब") ||
                c.contains("सदस्यता हटाओ") || c.contains("सब्सक्रिप्शन हटाओ")) &&
                (isVideoAction || c.contains("channel") || c.contains("चैनल")) -> {
                action = "unsubscribe"
                reply = "Unsubscribe करने की कोशिश कर रही हूँ।"
            }
            (c.contains("subscribe") || c.contains("सब्सक्राइब") ||
                c.contains("सदस्यता लो")) &&
                (isVideoAction || c.contains("channel") || c.contains("चैनल")) -> {
                action = "subscribe"
                reply = "Channel Subscribe करने की कोशिश कर रही हूँ।"
            }
            (c.contains("unlike") || c.contains("अनलाइक") ||
                c.contains("लाइक हटाओ")) && isVideoAction -> {
                action = "unlike"
                reply = "Video से Like हटाने की कोशिश कर रही हूँ।"
            }
            (c.contains("like") || c.contains("लाइक")) && isVideoAction -> {
                action = "like"
                reply = "Video Like करने की कोशिश कर रही हूँ।"
            }
            (c.contains("playlist") || c.contains("प्लेलिस्ट")) &&
                (c.contains("add") || c.contains("जोड़") || c.contains("डाल")) -> {
                val marker = if (c.contains("playlist")) "playlist" else "प्लेलिस्ट"
                val playlistName = c.substringAfter(marker, "")
                    .replace(Regex("(?i)^\\s*(में|to|का नाम|नाम)\\s*"), "")
                    .replace(Regex("(?i)^(please|add|this video|video)\\s*"), "")
                    .trim()
                if (playlistName.isBlank()) {
                    speakReply("किस Playlist में जोड़ना है? Playlist का नाम बोलिए।")
                    return true
                }
                action = "playlist:$playlistName"
                reply = "$playlistName Playlist में जोड़ने की कोशिश कर रही हूँ।"
            }
            else -> return false
        }

        if (!MayaAccessibilityService.requestYouTubeAction(action)) {
            speakReply("YouTube के लिए MAYA Accessibility चालू नहीं है या YouTube स्क्रीन उपलब्ध नहीं है।")
            return true
        }
        speakReply(reply)
        return true
    }

    /**
     * Speech services may return several hypotheses. Prefer the candidate with
     * intact Hindi word groups instead of blindly taking the first result.
     * NFC normalization also joins canonically equivalent Devanagari sequences.
     */
    private fun chooseBestRecognitionResult(candidates: List<String>): String {
        fun score(candidate: String): Int {
            val normalized = MayaHindiNormalizer.repair(candidate)
            if (normalized.isBlank()) return Int.MIN_VALUE

            val tokens = normalized.split(Regex("\\s+")).filter { it.isNotBlank() }
            val devanagariTokens = tokens.filter { token ->
                token.any { it.code in 0x0900..0x097F }
            }
            val isolatedHindiTokens = devanagariTokens.count { token ->
                token.count { it.code in 0x0900..0x097F } <= 1
            }
            val intactHindiTokens = devanagariTokens.count { token ->
                token.count { it.code in 0x0900..0x097F } >= 3
            }

            // Strongly penalize character-by-character Hindi output such as
            // "ह र ट ब र क ल फ", while preferring intact multi-letter words.
            return (intactHindiTokens * 5) -
                (isolatedHindiTokens * 4) +
                minOf(tokens.size, 12) +
                minOf(normalized.length / 12, 5)
        }

        val selected = candidates
            .filter { it.isNotBlank() }
            .maxByOrNull { score(it) }
            ?: return ""

        return MayaHindiNormalizer.repair(selected)
    }

    private fun startCommandListening() {

        if (serviceStopping) return

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateNotification("Speech Recognition उपलब्ध नहीं है")
            cancelConversationTimeout()
            conversationMode = false
            startWakeWordListening()
            return
        }

        updateNotification("जी, बोलिए। मैं सुन रही हूँ...")

        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)

            recognizer?.setRecognitionListener(
                object : RecognitionListener {

                    override fun onReadyForSpeech(params: android.os.Bundle?) {
                        updateNotification("जी, बोलिए...")
                        // Restore only the same app that was playing before "Hello Maya".
                        // Never start a different media app and never toggle playback.
                        val playingPackage = mediaPackagePlayingAtWake
                        mediaPackagePlayingAtWake = null
                        if (playingPackage != null) {
                            mainHandler.postDelayed({
                                if (!serviceStopping) {
                                    MayaMediaEngine.resumeAfterAssistantSpeech(
                                        this@MayaListeningService,
                                        playingPackage
                                    )
                                }
                            }, 250)
                        }
                    }

                    override fun onBeginningOfSpeech() {
                        cancelConversationTimeout()
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        updateNotification("आपकी बात समझ रही हूँ...")
                        if (conversationMode) {
                            resetConversationTimeout()
                        }
                    }

                    override fun onError(error: Int) {
                        recognizer?.destroy()
                        recognizer = null

                        if (serviceStopping) return

                        // A no-match or speech-timeout ends this command window.
                        // Return to wake-word listening instead of reopening the
                        // SpeechRecognizer repeatedly while media is playing.
                        if (conversationMode && (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                                error == SpeechRecognizer.ERROR_NO_MATCH)) {
                            // Do not continuously recreate SpeechRecognizer while media is playing.
                            // A no-speech/no-match result ends this command window and returns to
                            // the lightweight wake-word listener instead of repeatedly reopening
                            // Android's microphone capture session.
                            conversationMode = false
                            cancelConversationTimeout()
                            updateNotification("आवाज़ साफ़ नहीं मिली। MAYA फिर से Wake Word सुन रही है...")

                            mainHandler.postDelayed({
                                if (
                                    !serviceStopping &&
                                    !conversationMode &&
                                    !wakeListening &&
                                    audioThread?.isAlive != true
                                ) {
                                    startWakeWordListening()
                                }
                            }, 700)
                            return
                        }

                        conversationMode = false
                        cancelConversationTimeout()
                        updateNotification("फिर से Wake Word सुनने के लिए तैयार हूँ")

                        mainHandler.postDelayed({
                            if (!serviceStopping) {
                                startWakeWordListening()
                            }
                        }, 1000)
                    }

                    override fun onResults(results: android.os.Bundle?) {
                        val candidates = results
                            ?.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION
                            )
                        val words = candidates?.let {
                            chooseBestRecognitionResult(it)
                        }

                        recognizer?.destroy()
                        recognizer = null
                        cancelConversationTimeout()

                        // Keep the command session open after a recognized
                        // command. TTS completion restarts listening and the
                        // inactivity timer returns to wake-word mode.
                        if (!words.isNullOrBlank()) {

                            val command = words.lowercase(Locale.ROOT)
                            
                            when {
                                handleYouTubeVoiceCommand(command) -> {
                                }

                                handleAdvancedSettingCommand(command) -> {
                                }
    
    command.contains("number") ||
    command.contains("mobile number") ||
    command.contains("नंबर") ||
    command.contains("मोबाइल") -> {

        val contactName = command
            .replace(
                Regex("(?i)find|search|look up|number|phone number|mobile number|contact|contacts|in my contacts|in contacts|please|tell me|what is|show me|it"),
                ""
            )
            .replace(
                Regex("नंबर|मोबाइल|फोन|कॉन्टैक्ट|कॉन्टेक्ट|खोजो|खोज|ढूंढो|मुझे|बताओ|मेरे|में|का|की|के|को|है|बता"),
                ""
            )
            .replace(Regex("(?i)'s|\\bka\\b|\\bki\\b|\\bke\\b"), "")
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

        when (val lookup = searchContactLookup(contactName)) {
            is MayaContactEngine.LookupResult.Unique ->
                speakReply("${lookup.contact.name} का नंबर है ${lookup.contact.number}")
            is MayaContactEngine.LookupResult.Multiple ->
                speakReply("इस नाम से एक से अधिक नंबर मिले हैं। कृपया पूरा नाम बोलें।")
            MayaContactEngine.LookupResult.PermissionRequired ->
                speakReply("Contacts की अनुमति नहीं मिली है।")
            MayaContactEngine.LookupResult.NotFound ->
                speakReply("यह कॉन्टैक्ट नहीं मिला।")
        }
    }

    command.contains("contacts") ||
    command.contains("contact") ||
    command.contains("कॉन्टैक्ट") ||
    command.contains("कांटेक्ट") ||
    command.contains("संपर्क") -> {
        if (openMayaApp("contacts")) {
            speakReply("Contacts खोल रही हूँ।")
        } else {
            speakReply("Contacts ऐप नहीं मिल रहा है।")
        }
    }


    (command.contains("battery") || command.contains("बैटरी")) &&
    !command.contains("battery settings") &&
    !command.contains("battery saver") &&
    !command.contains("बैटरी सेटिंग") &&
    !command.contains("बैटरी सेवर") -> {
    val batteryManager =
        getSystemService(BATTERY_SERVICE) as android.os.BatteryManager

    val level = batteryManager.getIntProperty(
        android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY
    )

    if (level in 0..100) {
        speakReply("आपके फोन की बैटरी $level प्रतिशत है।")
    } else {
        speakReply("माफ कीजिए, बैटरी प्रतिशत पता नहीं चल पाया।")
    }
    }
                                command.contains("flashlight") ||
                                command.contains("फ्लैशलाइट") ||
                                command.contains("torch") ||
                                command.contains("टॉर्च") ||
                                command.contains("लाइट") -> {

                                    val turnOn =
                                        command.contains("on") ||
                                        command.contains("चालू") ||
                                        command.contains("जलाओ")

                                    val turnOff =
                                        command.contains("off") ||
                                        command.contains("बंद")

                                    when {
                                        turnOn -> {
                                            speakReply(
                                                MayaAndroidControl.setFlashlight(this@MayaListeningService, true)
                                            )
                                        }

                                        turnOff -> {
                                            speakReply(
                                                MayaAndroidControl.setFlashlight(this@MayaListeningService, false)
                                            )
                                        }

                                        else -> {
                                            speakReply("बताइए, Flashlight चालू करनी है या बंद?")
                                        }
                                    }
                                }
                                
                                
                                MayaMusicCommandParser.extractSearchQuery(command) != null -> {
                                    val searchQuery = MayaMusicCommandParser.extractSearchQuery(command).orEmpty()
                                    searchAndPlayYouTube(searchQuery)
                                }

                                MayaMusicCommandParser.isGenericMediaPlayCommand(command) -> {
                                    val result = MayaMediaEngine.control(
                                        this@MayaListeningService,
                                        MayaMediaEngine.Action.PLAY
                                    )
                                    speakReply(result.message)
                                }

                                command.contains("stop music") ||
                                command.contains("stop the music") ||
                                command.contains("म्यूजिक बंद") ||
                                command.contains("म्यूज़िक बंद") ||
                                command.contains("गाना बंद") ||
                                command.contains("संगीत बंद") -> {
                                    val result = MayaMediaEngine.control(
                                        this@MayaListeningService,
                                        MayaMediaEngine.Action.STOP
                                    )
                                    speakReply(result.message)
                                }

                                command.contains("pause") ||
                                command.contains("pause music") ||
                                command.contains("रोक") ||
                                command.contains("पॉज़") ||
                                command.contains("रोक दो") ||
                                command.contains("बंद कर दो") ||
                                command.contains("पॉज") -> {
                                    val result = MayaMediaEngine.control(
                                        this@MayaListeningService,
                                        MayaMediaEngine.Action.PAUSE
                                    )
                                    speakReply(result.message)
                                }

                                command.contains("resume") ||
                                command.contains("continue") ||
                                command.contains("play") ||
                                command.contains("फिर से चलाओ") ||
                                command.contains("फिर चलाओ") ||
                                command.contains("दोबारा चलाओ") ||
                                command.contains("गाना चालू करो") ||
                                command.contains("गाना चलाओ") ||
                                command.contains("म्यूजिक चालू करो") ||
                                command.contains("म्यूज़िक चालू करो") ||
                                command.contains("संगीत चालू करो") ||
                                command.contains("गाना शुरू करो") ||
                                command.contains("म्यूजिक शुरू करो") ||
                                command.contains("प्ले करो") -> {
                                    val result = MayaMediaEngine.control(
                                        this@MayaListeningService,
                                        MayaMediaEngine.Action.PLAY
                                    )
                                    speakReply(result.message)
                                }


                                command.contains("next track") ||
                                command.contains("next song") ||
                                command.contains("अगला गाना") ||
                                command.contains("अगला ट्रैक") -> {
                                    val result = MayaMediaEngine.control(
                                        this@MayaListeningService,
                                        MayaMediaEngine.Action.NEXT
                                    )
                                    speakReply(result.message)
                                }

                                command.contains("previous track") ||
                                command.contains("previous song") ||
                                command.contains("पिछला गाना") ||
                                command.contains("पिछला ट्रैक") -> {
                                    val result = MayaMediaEngine.control(
                                        this@MayaListeningService,
                                        MayaMediaEngine.Action.PREVIOUS
                                    )
                                    speakReply(result.message)
                                }

                                command.contains("youtube") ||
                                command.contains("यूट्यूब") -> {
                                    if (openMayaApp("youtube")) {
                                        speakReply("YouTube खोल रही हूँ।")
                                    } else {
                                        speakReply("YouTube नहीं मिला।")
                                    }
                                }

                                command.contains("chrome") ||
                                command.contains("क्रोम") -> {
                                    if (openMayaApp("chrome")) {
                                        speakReply("Chrome खोल रही हूँ।")
                                    } else {
                                        speakReply("Chrome नहीं मिला।")
                                    }
                                }

                                (command.contains("whatsapp") || command.contains("व्हाट्सएप") || command.contains("व्हाट्स ऐप")) &&
                                    (command.contains("message") || command.contains("msg") || command.contains("text") || command.contains("मैसेज")) -> {
                                    val englishMatch = Regex(
                                        """(?i)(?:whatsapp|व्हाट्सएप|व्हाट्स ऐप)\s+(?:message|msg|text|मैसेज)\s+(?:to\s+)?(.+?)\s+(?:saying|that says|लिखो|बोलो)\s+(.+)"""
                                    ).find(words)
                                    val hindiMatch = Regex(
                                        """(?i)(?:whatsapp|व्हाट्सएप|व्हाट्स ऐप)\s+(.+?)\s+को\s+(?:message|मैसेज)\s+(?:भेजो|भेजना है|भेज दो)\s+(.+)"""
                                    ).find(words)
                                    val match = englishMatch ?: hindiMatch
                                    if (match == null) {
                                        speakReply("कृपया कहें: WhatsApp message to नाम saying संदेश, या WhatsApp नाम को message भेजो संदेश।")
                                    } else {
                                        val contactName = match.groupValues[1].trim()
                                        val messageText = match.groupValues[2].trim()
                                        handleContactLookup(contactName) { contact ->
                                            var digits = contact.number.filter { it.isDigit() }
                                            if (digits.length == 10) digits = "91$digits"
                                            if (digits.startsWith("0") && digits.length == 11) digits = digits.drop(1)
                                            if (digits.length < 10) {
                                                speakReply("इस कॉन्टैक्ट का WhatsApp नंबर सही नहीं लग रहा।")
                                            } else {
                                                try {
                                                    val uri = Uri.parse("https://wa.me/$digits")
                                                        .buildUpon()
                                                        .appendQueryParameter("text", messageText)
                                                        .build()
                                                    startActivity(
                                                        Intent(Intent.ACTION_VIEW, uri)
                                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    )
                                                    speakReply("संदेश तैयार है। भेजने से पहले WhatsApp में नाम और संदेश जाँचकर Send दबाइए।")
                                                } catch (error: Exception) {
                                                    Log.e("MAYA_CONTACT", "Could not prepare WhatsApp message", error)
                                                    speakReply("WhatsApp संदेश तैयार नहीं हो पाया।")
                                                }
                                            }
                                        }
                                    }
                                }

                                command.contains("whatsapp") ||
                                command.contains("व्हाट्सएप") ||
                                command.contains("व्हाट्स ऐप") -> {
                                    if (openMayaApp("whatsapp")) {
                                        speakReply("WhatsApp खोल रही हूँ।")
                                    } else {
                                        speakReply("WhatsApp नहीं मिला।")
                                    }
                                }

                                command.contains("camera") ||
                                command.contains("कैमरा") -> {
                                    if (openMayaApp("camera")) {
                                        speakReply("Camera खोल रही हूँ।")
                                    } else {
                                        speakReply("Camera नहीं मिला।")
                                    }
                                }

                                command.contains("google maps") ||
                                command.contains("गूगल मैप") ||
                                command.contains("मैप्स") -> {
                                    if (openMayaApp("maps")) {
                                        speakReply("Google Maps खोल रही हूँ।")
                                    } else {
                                        speakReply("Google Maps नहीं मिला।")
                                    }
                                }

                                command.contains("gmail") ||
                                command.contains("जीमेल") -> {
                                    if (openMayaApp("gmail")) {
                                        speakReply("Gmail खोल रही हूँ।")
                                    } else {
                                        speakReply("Gmail नहीं मिला।")
                                    }
                                }

                                command.contains("google") ||
                                command.contains("गूगल") -> {
                                    if (openMayaApp("google")) {
                                        speakReply("Google खोल रही हूँ।")
                                    } else {
                                        speakReply("Google नहीं मिला।")
                                    }
                                }

                                command.contains("gallery") ||
                                command.contains("गैलरी") ||
                                command.contains("photos") ||
                                command.contains("फोटो") -> {
                                    if (openMayaApp("gallery")) {
                                        speakReply("Gallery खोल रही हूँ।")
                                    } else {
                                        speakReply("Gallery नहीं मिली।")
                                    }
                                }

                                (command.startsWith("call ") || command.startsWith("dial ") ||
                                    command.startsWith("कॉल करो ") || command.startsWith("कॉल लगाओ ") ||
                                    command.contains(" को कॉल करो") || command.contains(" को फोन करो")) -> {
                                    val contactName = command
                                        .replace(Regex("(?i)^(please\\s+)?(call|dial)\\s+"), "")
                                        .replace(Regex("(\\s+को)?\\s*(कॉल करो|कॉल लगाओ|फोन करो)$"), "")
                                        .trim()
                                    handleContactLookup(contactName) { contact ->
                                        try {
                                            startActivity(
                                                Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", contact.number, null))
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                            speakReply("${contact.name} का नंबर डायलर में तैयार है। कॉल करने से पहले नंबर जाँचकर Call दबाइए।")
                                        } catch (error: Exception) {
                                            Log.e("MAYA_CONTACT", "Could not open dialer for contact", error)
                                            speakReply("डायलर नहीं खुल पाया।")
                                        }
                                    }
                                }

                                command.contains("phone") ||
                                command.contains("dialer") ||
                                command.contains("फोन") ||
                                command.contains("डायलर") -> {
                                    if (openMayaApp("phone")) {
                                        speakReply("Phone खोल रही हूँ।")
                                    } else {
                                        speakReply("Phone नहीं मिला।")
                                    }
                                }

                                command.contains("messages") ||
                                command.contains("message") ||
                                command.contains("मैसेज") -> {
                                    if (openMayaApp("messages")) {
                                        speakReply("Messages खोल रही हूँ।")
                                    } else {
                                        speakReply("Messages नहीं मिले।")
                                    }
                                }

                                command.contains("play store") ||
                                command.contains("playstore") ||
                                command.contains("प्ले स्टोर") -> {
                                    if (openMayaApp("playstore")) {
                                        speakReply("Play Store खोल रही हूँ।")
                                    } else {
                                        speakReply("Play Store नहीं मिला।")
                                    }
                                }

                                command.contains("calculator") ||
                                command.contains("कैलकुलेटर") -> {
                                    if (openMayaApp("calculator")) {
                                        speakReply("Calculator खोल रही हूँ।")
                                    } else {
                                        speakReply("Calculator नहीं मिला।")
                                    }
                                }

                                command.contains("clock") ||
                                command.contains("घड़ी") ||
                                command.contains("अलार्म") -> {
                                    if (openMayaApp("clock")) {
                                        speakReply("Clock खोल रही हूँ।")
                                    } else {
                                        speakReply("Clock नहीं मिली।")
                                    }
                                }

                                command.contains("file manager") ||
                                command.contains("filemanager") ||
                                command.contains("फाइल मैनेजर") -> {
                                    if (openMayaApp("filemanager")) {
                                        speakReply("File Manager खोल रही हूँ।")
                                    } else {
                                        speakReply("File Manager नहीं मिला।")
                                    }
                                }
                                
                                // Contact-number requests are handled once near the top of this command router.
                                // Keep "open phone" available for the Phone app launcher.
                                
                                // Device settings are routed centrally by handleAdvancedSettingCommand().

                                command.contains("settings") ||
    command.contains("सेटिंग") -> {
    if (openMayaApp("settings")) {
        speakReply("फोन की Settings खोल रही हूँ।")
    } else {
        speakReply("Settings नहीं खोल पाई।")
    }
    }

command.trim() in setOf(
    "home", "go home", "go to home", "open home",
    "open home screen", "go to home screen", "home screen",
    "होम", "होम स्क्रीन", "होम स्क्रीन पर जाओ", "होम पर जाओ"
) ||
command.contains("go home") ||
command.contains("home screen") ||
command.contains("होम स्क्रीन") -> {
    val accessibility = MayaAccessibilityService.instance
    if (accessibility?.goHome() == true) {
        speakReply("Home Screen खोल रही हूँ।")
    } else {
        speakReply("Home command के लिए Android Settings में MAYA Accessibility Service चालू करें।")
    }
}
 
                                isAppLaunchCommand(command) -> {
                                    val openedApp = launchInstalledAppFromVoice(command)
                                    if (openedApp != null) {
                                        speakReply("$openedApp खोल रही हूँ।")
                                    } else {
                                        speakReply("यह ऐप फोन में नहीं मिला या इसे खोला नहीं जा सका।")
                                    }
                                }

                                else -> askMaya(words)
                            }

                        } else {
                            speakReply("माफ कीजिए, फिर से बोलिए।")
                        }
                    }

                    override fun onPartialResults(
                        partialResults: android.os.Bundle?
                    ) {}

                    override fun onEvent(
                        eventType: Int,
                        params: android.os.Bundle?
                    ) {}
                }
            )

            val speechIntent = Intent(
                RecognizerIntent.ACTION_RECOGNIZE_SPEECH
            ).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                // Keep command recognition fixed to Hindi. Automatic language
                // detection/switching can fragment Devanagari words or switch
                // scripts mid-utterance on some Android speech providers.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }

            recognizer?.startListening(speechIntent)

            if (conversationMode && conversationRunnable == null) {
                resetConversationTimeout()
            }

        } catch (e: Exception) {
            recognizer?.destroy()
            recognizer = null
            conversationMode = false
            cancelConversationTimeout()

            updateNotification("सुनने में समस्या हुई; Wake Word का इंतज़ार है")

            mainHandler.postDelayed({
                if (!serviceStopping) {
                    if (conversationMode) {
                        startCommandListening()
                    } else {
                        startWakeWordListening()
                    }
                }
            }, 1000)
        }
    }

    private fun openDeviceSettings(action: String, name: String) {
        // Some OEM builds do not expose the dedicated Battery Saver screen.
        // Try the standard power-usage page and finally Android Settings.
        val actions = if (action == android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS) {
            listOf(
                android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS,
                "android.intent.action.POWER_USAGE_SUMMARY",
                android.provider.Settings.ACTION_SETTINGS
            )
        } else {
            listOf(action)
        }

        for (candidate in actions) {
            try {
                val intent = Intent(candidate).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                speakReply("$name खोल रही हूँ।")
                return
            } catch (error: Exception) {
                Log.w("MAYA_SETTINGS", "$name action unavailable: $candidate", error)
            }
        }
        speakReply("$name नहीं खोल पाई।")
    }

private fun handleAdvancedSettingCommand(command: String): Boolean {

    val c = command.lowercase(Locale.ROOT)

    fun open(action: String, name: String) {
        openDeviceSettings(action, name)
    }

    when {

        // Wi-Fi
(
    c.contains("wifi") ||
    c.contains("wi-fi") ||
    c.contains("wi fi") ||
    c.contains("वाईफाई") ||
    c.contains("वाई फाई") ||
    c.contains("वाई-फाई") ||
    c.contains("वाइ-फाई")
) &&
!c.contains("hotspot") &&
!c.contains("हॉटस्पॉट") -> {
    try {
        open(
            android.provider.Settings.ACTION_WIFI_SETTINGS,
            "Wi-Fi Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_WIFI", "Wi-Fi Settings Error", e)
        speakReply("Wi-Fi Settings नहीं खुल पाईं।")
    }
}

        // Bluetooth
c.contains("bluetooth") ||
c.contains("ब्लूटूथ") -> {
    try {
        open(
            android.provider.Settings.ACTION_BLUETOOTH_SETTINGS,
            "Bluetooth Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_BLUETOOTH", "Bluetooth Settings Error", e)
        speakReply("Bluetooth Settings नहीं खुल पाईं।")
    }
}

   // Hotspot
c.contains("hotspot") ||
c.contains("wi-fi hotspot") ||
c.contains("personal hotspot") ||
c.contains("हॉटस्पॉट") ||
c.contains("वाईफाई हॉटस्पॉट") ||
c.contains("पर्सनल हॉटस्पॉट") -> {
    try {
        val intent = Intent("android.settings.TETHER_SETTINGS")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
            speakReply("Personal Hotspot Settings खोल रही हूँ।")
        } else {
            open(
                android.provider.Settings.ACTION_WIRELESS_SETTINGS,
                "Wireless Settings"
            )
        }
    } catch (e: Exception) {
        Log.e("MAYA_HOTSPOT", "Hotspot Settings Error", e)
        speakReply("Hotspot Settings नहीं खुल पाईं।")
    }
}

        // Airplane Mode
c.contains("airplane") ||
c.contains("flight mode") ||
c.contains("एयरप्लेन") ||
c.contains("फ्लाइट मोड") -> {
    try {
        open(
            android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS,
            "Airplane Mode Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_AIRPLANE", "Airplane Settings Error", e)
        speakReply("Airplane Mode Settings नहीं खुल पाईं।")
    }
}

        // Mobile Network and SIM
        c.contains("mobile network") ||
        c.contains("mobile data") ||
        c.contains("sim settings") ||
        c.contains("मोबाइल नेटवर्क") ||
        c.contains("मोबाइल डेटा") ||
        c.contains("सिम सेटिंग") -> {
          try {
            open(
            android.provider.Settings.ACTION_NETWORK_OPERATOR_SETTINGS,
            "Mobile Network Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_NETWORK", "Network Settings Error", e)
        speakReply("Mobile Network Settings नहीं खुल पाईं।")
    }
}

        // Location
c.contains("location") ||
c.contains("gps") ||
c.contains("लोकेशन") ||
c.contains("जीपीएस") -> {
    try {
        open(
            android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "Location Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_LOCATION", "Location Settings Error", e)
        speakReply("Location Settings नहीं खुल पाईं।")
    }
}

        // Brightness
c.contains("brightness") ||
c.contains("ब्राइटनेस") -> {
    try {
        val percent = Regex("""\d{1,3}""")
            .find(c)?.value?.toIntOrNull()

        if (percent == null) {
            open(
                android.provider.Settings.ACTION_DISPLAY_SETTINGS,
                "Display Settings"
            )
        } else if (!android.provider.Settings.System.canWrite(this)) {
            val intent = Intent(
                android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                android.net.Uri.parse("package:$packageName")
            )
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            speakReply("Brightness बदलने की अनुमति दीजिए।")
        } else {
            val safePercent = percent.coerceIn(0, 100)
            val level = (safePercent * 255) / 100

            android.provider.Settings.System.putInt(
                contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
                level
            )

            speakReply("Brightness $safePercent प्रतिशत कर दी है।")
        }
    } catch (e: Exception) {
        Log.e("MAYA_BRIGHTNESS", "Brightness Error", e)
        speakReply("Brightness Error: ${e.javaClass.simpleName}")
    }
}

        // Volume
c.contains("volume") ||
c.contains("वॉल्यूम") ||
c.contains("आवाज बढ़ाओ") ||
c.contains("आवाज कम") -> {

    val audio = getSystemService(
        android.content.Context.AUDIO_SERVICE
    ) as android.media.AudioManager

    val percent = Regex("""\d{1,3}""")
        .find(c)?.value?.toIntOrNull()

    when {
        percent != null -> {
            val maxVolume = audio.getStreamMaxVolume(
                android.media.AudioManager.STREAM_MUSIC
            )

            val level = (maxVolume * percent.coerceIn(0, 100)) / 100

            audio.setStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                level,
                0
            )

            speakReply("Volume $percent प्रतिशत कर दिया है।")
        }

        c.contains("बढ़ाओ") -> {
            audio.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.ADJUST_RAISE,
                0
            )
            speakReply("Volume बढ़ा दिया है।")
        }

        c.contains("कम") -> {
            audio.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.ADJUST_LOWER,
                0
            )
            speakReply("Volume कम कर दिया है।")
        }

        else -> {
            open(android.provider.Settings.ACTION_SOUND_SETTINGS, "Sound Settings")
        }
    }
}

        // Do Not Disturb
        c.contains("do not disturb") ||
        c.contains("dnd") ||
        c.contains("d n d") ||
        c.contains("डीएनडी") ||
        c.contains("डीनडी") ||
        c.contains("डू नॉट डिस्टर्ब") ||
        c.contains("परेशान न करें") -> {
            val manager = getSystemService(
                android.content.Context.NOTIFICATION_SERVICE
            ) as android.app.NotificationManager

            if (!manager.isNotificationPolicyAccessGranted) {
                try {
                    val intent = Intent(
                        android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
                    )
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    speakReply("Do Not Disturb की अनुमति चालू कीजिए।")
                } catch (e: Exception) {
                    Log.e("MAYA_DND", "DND Settings Error", e)
                    speakReply("DND Error: ${e.javaClass.simpleName}")
                }
            } else {
                try {
                    val turnOff =
                        c.contains("बंद") ||
                        c.contains("off") ||
                        c.contains("ऑफ") ||
                        c.contains("disable") ||
                        c.contains("डिसेबल") ||
                        c.contains("stop")

                    manager.setInterruptionFilter(
                        if (turnOff)
                            android.app.NotificationManager.INTERRUPTION_FILTER_ALL
                        else
                            android.app.NotificationManager.INTERRUPTION_FILTER_NONE
                    )

                    val isOff =
                        manager.currentInterruptionFilter ==
                            android.app.NotificationManager.INTERRUPTION_FILTER_ALL

                    Log.i(
                        "MAYA_DND",
                        "Command='$c', requestedOff=$turnOff, currentFilter=${manager.currentInterruptionFilter}"
                    )

                    speakReply(
                        if (turnOff && isOff) "Do Not Disturb बंद कर दिया।"
                        else if (!turnOff && !isOff) "Do Not Disturb चालू कर दिया।"
                        else "DND की setting बदलने की कोशिश की, लेकिन फोन ने बदलाव की पुष्टि नहीं की।"
                    )
                } catch (e: Exception) {
                    Log.e("MAYA_DND", "DND Change Error", e)
                    speakReply("DND Error: ${e.javaClass.simpleName}")
                }
            }
        }

        // Display
        c.contains("display") ||
        c.contains("dark mode") ||
        c.contains("screen timeout") ||
        c.contains("डिस्प्ले") ||
        c.contains("डार्क मोड") ||
        c.contains("स्क्रीन सेटिंग") -> {
            open(android.provider.Settings.ACTION_DISPLAY_SETTINGS, "Display Settings")
        }

        // Sound
        c.contains("sound") ||
        c.contains("ringtone") ||
        c.contains("साउंड") ||
        c.contains("रिंगटोन") -> {
            open(android.provider.Settings.ACTION_SOUND_SETTINGS, "Sound Settings")
        }

                // Battery Settings only
        c.contains("battery settings") ||
        c.contains("battery saver") ||
        c.contains("बैटरी सेटिंग") ||
        c.contains("बैटरी सेवर") -> {
            open(
                android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS,
                "Battery Settings"
            )
        }
        // Privacy
        c.contains("privacy") ||
        c.contains("प्राइवेसी") -> {
            open(android.provider.Settings.ACTION_PRIVACY_SETTINGS, "Privacy Settings")
        }

        // Security
        c.contains("security") ||
        c.contains("सिक्योरिटी") -> {
            open(android.provider.Settings.ACTION_SECURITY_SETTINGS, "Security Settings")
        }

        // Apps
        c.contains("app settings") ||
        c.contains("applications") ||
        c.contains("ऐप सेटिंग") -> {
            open(android.provider.Settings.ACTION_APPLICATION_SETTINGS, "App Settings")
        }

        // Notifications
c.contains("notification") ||
c.contains("नोटिफिकेशन") -> {
    open(
        android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,
        "Notification Settings"
    )
}

        // Storage
        c.contains("storage") ||
        c.contains("स्टोरेज") -> {
            open(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "Storage Settings")
        }

        // Date and Time
        c.contains("date and time") ||
        c.contains("तारीख") ||
        c.contains("समय सेटिंग") -> {
            open(android.provider.Settings.ACTION_DATE_SETTINGS, "Date and Time Settings")
        }

        // Language
        c.contains("language settings") ||
        c.contains("भाषा सेटिंग") -> {
            open(android.provider.Settings.ACTION_LOCALE_SETTINGS, "Language Settings")
        }

        // Accessibility
        c.contains("accessibility") ||
        c.contains("एक्सेसिबिलिटी") -> {
            open(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, "Accessibility Settings")
        }

        // NFC
c.contains("nfc") ||
c.contains("एनएफसी") -> {
    try {
        open(
            android.provider.Settings.ACTION_NFC_SETTINGS,
            "NFC Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_NFC", "NFC Settings Error", e)
        speakReply("NFC Settings नहीं खुल पाईं।")
    }
}

        // VPN
c.contains("vpn") ||
c.contains("वीपीएन") -> {
    try {
        open(
            android.provider.Settings.ACTION_VPN_SETTINGS,
            "VPN Settings"
        )
    } catch (e: Exception) {
        Log.e("MAYA_VPN", "VPN Settings Error", e)
        speakReply("VPN Settings नहीं खुल पाईं।")
    }
}

        // Main Settings
        c == "settings" ||
c == "सेटिंग" ||
c == "सेटिंग्स" ||
c.contains("फोन की सेटिंग") -> {
    if (openMayaApp("settings")) {
        speakReply("फोन की Settings खोल रही हूँ।")
    } else {
        speakReply("Settings नहीं खोल पाई।")
    }
}

        else -> return false
    }

    return true
}

    
    

private fun openMayaApp(appName: String): Boolean {

    val packageNames = when (appName.lowercase()) {

        "youtube" -> listOf("com.google.android.youtube")

        "chrome" -> listOf("com.android.chrome")

        "whatsapp" -> listOf("com.whatsapp")

        "settings" -> listOf("com.android.settings")

        "google" -> listOf("com.google.android.googlequicksearchbox")

        "gmail" -> listOf("com.google.android.gm")

        "maps" -> listOf("com.google.android.apps.maps")

        "gallery" -> listOf(
            "com.coloros.gallery3d",
            "com.oplus.gallery",
            "com.google.android.apps.photos"
        )

        "phone" -> listOf(
            "com.coloros.dialer",
            "com.oplus.dialer",
            "com.android.dialer",
            "com.google.android.dialer"
        )

        "messages" -> listOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.coloros.mms"
        )

        "playstore" -> listOf("com.android.vending")

        "calculator" -> listOf(
            "com.coloros.calculator",
            "com.oplus.calculator",
            "com.google.android.calculator"
        )

        "clock" -> listOf(
            "com.coloros.alarmclock",
            "com.oplus.alarmclock",
            "com.google.android.deskclock"
        )

        "filemanager" -> listOf(
            "com.coloros.filemanager",
            "com.oplus.filemanager"
        )

        "contacts" -> listOf(
            "com.android.contacts",
            "com.google.android.contacts",
            "com.coloros.contacts"
        )

        "camera" -> listOf(
    "com.oplus.camera",
    "com.coloros.camera",
    "com.android.camera"
)

        else -> return false
    }

    return try {
        for (packageName in packageNames) {

            val launchIntent =
                packageManager.getLaunchIntentForPackage(packageName)

            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
                return true
            }
        }

        false

    } catch (e: Exception) {
        false
    }
}



    

private fun isAppLaunchCommand(command: String): Boolean {
    val c = command.lowercase(Locale.ROOT).trim()
    return c.startsWith("open ") ||
        c.startsWith("launch ") ||
        c.startsWith("start ") ||
        c.startsWith("run ") ||
        c.startsWith("ओपन ") ||
        c.endsWith(" खोलो") ||
        c.endsWith(" खोल दो") ||
        c.endsWith(" ओपन करो") ||
        c.endsWith(" kholo") ||
        c.endsWith(" khol do") ||
        c.endsWith(" chalao")
}

private fun launchInstalledAppFromVoice(command: String): String? {
    val cleaned = command.lowercase(Locale.ROOT)
        .replace(Regex("(?i)\\b(open|launch|start|run|please|app|application)\\b"), " ")
        .replace(Regex("खोल दो|खोलो|ओपन करो|ओपन|ऐप खोलो|ऐप|चालू करो|खोलना है"), " ")
        .replace(Regex("\\b(kholo|khol do|chalao)\\b"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    val aliases = mapOf(
        "इंस्टाग्राम" to "instagram", "इंस्टा" to "instagram",
        "फेसबुक" to "facebook", "फेस बुक" to "facebook",
        "टेलीग्राम" to "telegram", "स्नैपचैट" to "snapchat",
        "ट्विटर" to "twitter", "टिकटॉक" to "tiktok",
        "लिंक्डइन" to "linkedin", "रेडिट" to "reddit",
        "डिस्कॉर्ड" to "discord", "पिंटरेस्ट" to "pinterest",
        "थ्रेड्स" to "threads", "स्पॉटिफाई" to "spotify",
        "व्हाट्सएप" to "whatsapp", "व्हाट्स ऐप" to "whatsapp"
    )
    val requested = aliases[cleaned] ?: cleaned
    val normalizedRequest = requested.replace(Regex("[^\\p{L}\\p{N}]"), "")
    if (normalizedRequest.length < 2) return null

    val packageAliases = mapOf(
        "instagram" to "com.instagram.android",
        "facebook" to "com.facebook.katana",
        "telegram" to "org.telegram.messenger",
        "snapchat" to "com.snapchat.android",
        "twitter" to "com.twitter.android",
        "x" to "com.twitter.android",
        "tiktok" to "com.zhiliaoapp.musically",
        "threads" to "com.instagram.barcelona",
        "linkedin" to "com.linkedin.android",
        "reddit" to "com.reddit.frontpage",
        "pinterest" to "com.pinterest",
        "discord" to "com.discord",
        "spotify" to "com.spotify.music",
        "sharechat" to "in.mohalla.sharechat",
        "whatsapp" to "com.whatsapp",
        "whatsappbusiness" to "com.whatsapp.w4b"
    )

    return try {
        val preferredPackage = packageAliases[normalizedRequest]
        if (preferredPackage != null) {
            val preferredIntent = packageManager.getLaunchIntentForPackage(preferredPackage)
            if (preferredIntent != null) {
                preferredIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(preferredIntent)
                return packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(preferredPackage, 0)
                ).toString()
            }
        }

        val installedApps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        val match = installedApps.firstOrNull { info ->
            val label = packageManager.getApplicationLabel(info).toString()
            label.replace(Regex("[^\\p{L}\\p{N}]"), "")
                .equals(normalizedRequest, ignoreCase = true)
        } ?: installedApps.firstOrNull { info ->
            val label = packageManager.getApplicationLabel(info).toString()
                .replace(Regex("[^\\p{L}\\p{N}]"), "")
            label.length >= 3 && normalizedRequest.length >= 3 &&
                (label.contains(normalizedRequest, ignoreCase = true) ||
                    normalizedRequest.contains(label, ignoreCase = true))
        } ?: return null

        val launchIntent = packageManager.getLaunchIntentForPackage(match.packageName)
            ?: return null
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launchIntent)
        packageManager.getApplicationLabel(match).toString()
    } catch (e: Exception) {
        Log.e("MAYA_APP_LAUNCH", "Could not open requested app", e)
        null
    }
}

private fun searchContactLookup(name: String): MayaContactEngine.LookupResult =
    MayaContactEngine.find(this, name)

private fun handleContactLookup(
    spokenName: String,
    onUnique: (MayaContactEngine.ContactMatch) -> Unit
) {
    when (val result = searchContactLookup(spokenName)) {
        is MayaContactEngine.LookupResult.Unique -> onUnique(result.contact)
        is MayaContactEngine.LookupResult.Multiple -> {
            val names = result.contacts.map { it.name }.distinct().take(3).joinToString(", ")
            Log.i("MAYA_CONTACT", "Ambiguous contact query='$spokenName', matches=$names")
            speakReply("इस नाम से एक से अधिक संपर्क मिले हैं। कृपया पूरा नाम बोलें।")
        }
        MayaContactEngine.LookupResult.PermissionRequired ->
            speakReply("Contacts की अनुमति नहीं मिली है। कृपया MAYA को Contacts की अनुमति दें।")
        MayaContactEngine.LookupResult.NotFound -> {
            Log.i("MAYA_CONTACT", "No contact match for query='$spokenName'")
            speakReply("यह कॉन्टैक्ट नहीं मिला। नाम दोबारा बोलिए।")
        }
    }
}

private fun attemptYouTubeAutoPlay(attempt: Int = 0) {
    if (serviceStopping) return
    if (attempt >= 45) {
        Log.w("MAYA_YOUTUBE", "Auto-play timed out: YouTube MediaSession did not become PLAYING")
        publishToApp("YouTube ने अभी playback शुरू नहीं किया। वीडियो खुला है तो एक बार Play दबाएँ; उसके बाद MAYA Media Control संभाल लेगी।")
        return
    }

    // YouTube may publish its MediaSession after the player screen is visible.
    // Keep checking for a longer window, but send PLAY only to YouTube's session.
    val delay = if (attempt == 0) 1000L else 800L
    mainHandler.postDelayed({
        if (serviceStopping) return@postDelayed

        val commandSent = MayaMediaEngine.ensureYouTubePlayback(this)
        if (!commandSent) {
            Log.d("MAYA_YOUTUBE", "YouTube MediaSession not available yet; retry=$attempt")
            attemptYouTubeAutoPlay(attempt + 1)
            return@postDelayed
        }

        mainHandler.postDelayed({
            if (!serviceStopping && !MayaMediaEngine.isYouTubePlaying(this)) {
                Log.d("MAYA_YOUTUBE", "YouTube has not entered PLAYING state; retry=$attempt")
                attemptYouTubeAutoPlay(attempt + 1)
            }
        }, 1200L)
    }, delay)
}

/**
 * Searches the official YouTube Data API through MAYA's authenticated
 * Cloudflare Worker, then opens the returned watch URL in the YouTube app.
 * No Accessibility Service is used. If the API is unavailable, fall back
 * to a normal YouTube search and clearly report that autoplay was not done.
 */
/**
 * Searches the official YouTube Data API through MAYA's authenticated
 * Cloudflare Worker, then opens the returned watch URL in the YouTube app.
 * No Accessibility Service is used. If the API is unavailable, fall back
 * to a normal YouTube search and clearly report that autoplay was not done.
 */
private fun searchAndPlayYouTube(query: String) {
    val cleanQuery = query.trim().take(200)
    if (cleanQuery.isBlank()) {
        speakReply("कौन-सा गाना चलाना है?")
        return
    }

    updateNotification("MAYA YouTube पर गाना खोज रही है...")

    networkExecutor.execute {
        var connection: HttpURLConnection? = null
        try {
            val apiToken = MayaSecureStorage.getApiToken(this)
                ?: throw Exception("MAYA का सुरक्षित Cloudflare token उपलब्ध नहीं है।")

            connection = URL(workerUrl).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $apiToken")

            val body = JSONObject()
                .put("action", "youtubeSearch")
                .put("query", cleanQuery)
                .toString()

            connection.outputStream.use {
                it.write(body.toByteArray(Charsets.UTF_8))
            }

            val statusCode = connection.responseCode
            val responseStream = if (statusCode in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val responseText = responseStream
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?: throw Exception("YouTube Search से जवाब नहीं मिला।")

            val json = JSONObject(responseText)
            val videoId = json.optString("videoId").trim()
            if (statusCode !in 200..299 ||
                json.optString("status") != "success" ||
                !videoId.matches(Regex("[A-Za-z0-9_-]{6,20}"))
            ) {
                val reason = json.optString(
                    "message",
                    "YouTube पर सही गाना नहीं मिला।"
                )
                throw Exception(reason)
            }

            val title = json.optString("title").ifBlank { cleanQuery }

            mainHandler.post {
                try {
                    val watchUri = Uri.parse("https://www.youtube.com/watch")
                        .buildUpon()
                        .appendQueryParameter("v", videoId)
                        .build()

                    // Prefer YouTube's native video deep link so the app opens
                    // directly in its player. Once its MediaSession is published,
                    // attemptYouTubeAutoPlay() sends the Android PLAY transport command.
                    val nativeYouTubeUri = Uri.parse("vnd.youtube:$videoId")
                    val nativeIntent = Intent(Intent.ACTION_VIEW, nativeYouTubeUri).apply {
                        setPackage("com.google.android.youtube")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }

                    try {
                        startActivity(nativeIntent)
                    } catch (nativeError: Exception) {
                        Log.w("MAYA_YOUTUBE", "Native YouTube deep link unavailable; using watch URL", nativeError)
                        val webIntent = Intent(Intent.ACTION_VIEW, watchUri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(webIntent)
                    }

                    speakReply("$title चला रही हूँ।")
                    // YouTube can publish its MediaSession several seconds after
                    // the watch activity opens. Retry and verify real playback.
                    attemptYouTubeAutoPlay()
                } catch (error: Exception) {
                    Log.e("MAYA_YOUTUBE", "Could not open selected YouTube video", error)
                    val fallback = MayaMediaEngine.searchYouTube(this, cleanQuery)
                    speakReply("गाना सीधे नहीं खुल पाया। ${fallback.message}")
                }
            }
        } catch (error: Exception) {
            Log.w("MAYA_YOUTUBE", "YouTube autoplay search unavailable: ${error.message}")
            mainHandler.post {
                val fallback = MayaMediaEngine.searchYouTube(this, cleanQuery)
                speakReply("अभी ऑटो-प्ले उपलब्ध नहीं है। ${fallback.message}")
            }
        } finally {
            connection?.disconnect()
        }
    }
}

private fun askMaya(question: String) {

        updateNotification("MAYA सोच रही है...")

        networkExecutor.execute {

            try {
                val apiToken = MayaSecureStorage.getApiToken(this)
                    ?: throw Exception("पहले MAYA में Cloudflare API token सेव करें")
                val connection =
                    URL(workerUrl).openConnection() as HttpURLConnection

                val reply: String

                try {
                    connection.requestMethod = "POST"
                    connection.connectTimeout = 30000
                    connection.readTimeout = 60000
                    connection.doOutput = true

                    connection.setRequestProperty(
                        "Content-Type",
                        "application/json"
                    )
                    connection.setRequestProperty("Authorization", "Bearer $apiToken")

                    val body = JSONObject()
            .put("message", question)
                        .toString()

                    connection.outputStream.use {
                        it.write(body.toByteArray(Charsets.UTF_8))
                    }

                    val code = connection.responseCode

                    val responseStream =
                        if (code in 200..299) {
                            connection.inputStream
                        } else {
                            connection.errorStream
                        }

                    val response = responseStream
                        ?.bufferedReader()
                        ?.use { it.readText() }
                        ?: throw Exception("सर्वर से जवाब नहीं मिला")

                    val json = JSONObject(response)

                    if (code !in 200..299) {
                        throw Exception(
                            json.optString(
                                "details",
                                "AI सेवा में समस्या है"
                            )
                        )
                    }

                    reply = json.optString(
                        "reply",
                        "अभी जवाब नहीं मिला।"
                    )

                } finally {
                    connection.disconnect()
                }

                val cleanReply = reply
                    .replace(Regex("[*_#`~]"), "")
                    .replace(Regex("(?m)^\\s*[-•]\\s*"), "")
                    .replace(Regex("\\s+"), " ")
                    .trim()

                mainHandler.post {
                    publishReplyToApp(cleanReply)
                    speakReply(cleanReply)
                }

            } catch (e: Exception) {
                mainHandler.post {
                    val errorMessage =
                        "कनेक्शन में समस्या है। ${e.message ?: "दोबारा कोशिश करें"}"

                    publishReplyToApp(errorMessage)
                    speakReply(errorMessage)
                }
            }
        }
    }

    private fun speakReply(text: String) {

        if (!ttsReady) {
            pendingSpeech = text
            updateNotification("MAYA जवाब तैयार कर रही है...")
            return
        }

        // Keep assistant replies independent from media transport controls.
        // Sending pause/play to YouTube around every reply can cause playback toggling.
        updateNotification("MAYA जवाब दे रही है...")

        speaker?.setPitch(1.05f)
        speaker?.setSpeechRate(0.93f)

        // Synthesize first, then play without requesting Android audio focus.
        // This lets YouTube/media playback continue underneath MAYA's reply.
        speechPlayer?.release()
        speechPlayer = null
        speechFile?.delete()
        val output = File(cacheDir, "maya_reply_${System.currentTimeMillis()}.wav")
        speechFile = output

        val result = speaker?.synthesizeToFile(
            text,
            android.os.Bundle(),
            output,
            "maya_reply"
        )

        if (result != TextToSpeech.SUCCESS) {
            speechFile?.delete()
            speechFile = null
            finishSpeechPlayback()
        }
    }

    private fun playSynthesizedReply() {
        val output = speechFile ?: run {
            finishSpeechPlayback()
            return
        }

        try {
            val player = MediaPlayer()
            speechPlayer = player
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(output.absolutePath)
            player.setOnCompletionListener {
                it.release()
                if (speechPlayer === it) speechPlayer = null
                output.delete()
                if (speechFile == output) speechFile = null
                finishSpeechPlayback()
            }
            player.setOnErrorListener { mp, _, _ ->
                mp.release()
                if (speechPlayer === mp) speechPlayer = null
                output.delete()
                if (speechFile == output) speechFile = null
                finishSpeechPlayback()
                true
            }
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
        } catch (_: Exception) {
            speechPlayer?.release()
            speechPlayer = null
            output.delete()
            if (speechFile == output) speechFile = null
            finishSpeechPlayback()
        }
    }

    private fun finishSpeechPlayback() {
        if (serviceStopping) return

        // A single wake-word activation should open one command-recognition
        // session only. Recreating SpeechRecognizer after every reply repeatedly
        // switches Android's microphone capture session while media is playing.
        // End the command window after MAYA speaks and return to the lightweight
        // Sherpa wake-word listener; the next command starts with "Hello MAYA".
        conversationMode = false
        cancelConversationTimeout()

        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (error: Exception) {
            Log.w("MAYA_VOICE", "SpeechRecognizer cleanup after reply failed", error)
        } finally {
            recognizer = null
        }

        startWakeWordListening()
    }

    private fun makeNotification(message: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("MAYA AI")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(contentIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun updateNotification(message: String) {

        val manager = getSystemService(
            NotificationManager::class.java
        )

        manager.notify(
            NOTIFICATION_ID,
            makeNotification(message)
        )

        publishToApp(message)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MAYA Voice Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ongoing status for MAYA microphone and wake-word listening"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }

            val manager =
                getSystemService(NotificationManager::class.java)

            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        serviceStopping = true
        wakeListening = false
        conversationMode = false
        cancelConversationTimeout()

        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }

        try {
            speaker?.stop()
            speaker?.shutdown()
        } catch (_: Exception) {
        }

        try {
            speechPlayer?.stop()
        } catch (_: Exception) {
        }
        speechPlayer?.release()
        speechPlayer = null
        speechFile?.delete()
        speechFile = null

        networkExecutor.shutdownNow()
        releaseListeningWakeLock()

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}
