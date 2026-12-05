
package com.maya.ai

import android.Manifest
import android.net.Uri
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.util.Log
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    companion object {
        // A native engine load failure must not prevent the main Android app from opening.
        private val nativeEngineAvailable: Boolean = try {
            System.loadLibrary("maya_native")
            true
        } catch (error: LinkageError) {
            Log.e("MAYA_NATIVE", "Offline native engine could not be loaded", error)
            false
        } catch (error: SecurityException) {
            Log.e("MAYA_NATIVE", "Native engine load was blocked", error)
            false
        }
    }

    external fun getNativeMessage(): String
        external fun generateOffline(modelPath: String, userPrompt: String): String

    private val messageState = mutableStateOf(
        "नमस्ते! मैं MAYA हूँ। कुछ भी पूछिए।"
    )
    private val apiTokenConfiguredState = mutableStateOf(false)

    private var receiverRegistered = false
    private var voiceStartupRequested = false
    private var contactsPermissionAsked = false
    private var cameraPermissionAsked = false
    private var offlineModelPath: String = ""

private val modelPicker =
    registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )

                val input = contentResolver.openInputStream(uri)
    ?: throw Exception("Model file open nahi hui")

val outputFile = java.io.File(filesDir, "maya-model.gguf")

input.use { source ->
    outputFile.outputStream().use { destination ->
        source.copyTo(destination)
    }
}

if (!outputFile.exists() || outputFile.length() < 100_000_000L) {
    throw Exception("Model file incomplete hai")
}

offlineModelPath = outputFile.absolutePath

messageState.value =
    "MAYA Offline Model तैयार है: ${outputFile.length() / (1024 * 1024)} MB"
            } catch (e: Exception) {
                messageState.value = "Model error: ${e.message}"
            }
        }
    }

    private val mayaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == MayaListeningService.ACTION_UI_UPDATE) {
                val message = intent.getStringExtra(
                    MayaListeningService.EXTRA_MESSAGE
                )
                if (!message.isNullOrBlank()) {
                    messageState.value = message
                }
            }
        }
    }

        private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { _ ->
            continueToMicrophonePermission()
        }

    private val contactsPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (!granted) {
                Log.w("MAYA_PERMISSION", "Contacts permission denied; contact commands will remain unavailable")
            }
            requestCameraPermissionOrStart()
        }

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                messageState.value = "माइक्रोफोन अनुमति मिल गई। बाकी आवश्यक अनुमति जाँची जा रही है..."
                // Finish optional permission dialogs before starting the
                // microphone foreground service. This keeps the Activity
                // visible when Android validates the microphone FGS start.
                requestOptionalPermissionsThenStart()
            } else {
                // Microphone is optional for opening and using MAYA's non-voice features.
                // Never close the Activity or start a microphone foreground service after denial.
                messageState.value = "माइक्रोफोन अनुमति नहीं मिली। MAYA खुली रहेगी; Voice सुनने के लिए अनुमति दें। Offline Model और Phone Information उपलब्ध हैं।"
                Log.w("MAYA_PERMISSION", "RECORD_AUDIO denied; keeping MAYA UI available")
                showMicrophonePermissionNotification()
            }
        }

    private val cameraPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                messageState.value = "Camera Permission मिल गई।"
            } else {
                Log.w("MAYA_PERMISSION", "Camera permission denied; flashlight commands will be unavailable")
            }
            // Camera is optional; voice startup must continue either way.
            startMayaService()
        }

        override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
    // Do not restore an old reply into the startup/permission status area.
    // A stale "Microphone permission is required" message can hide the live state.
    messageState.value = "MAYA तैयार है। माइक्रोफोन की स्थिति जाँची जा रही है..."
    apiTokenConfiguredState.value = !MayaSecureStorage.getApiToken(this).isNullOrBlank()
    val savedReply = MayaSecureStorage.getLastReply(this)
    if (!savedReply.isNullOrBlank()) {
        Log.d("MAYA_STARTUP", "A saved MAYA reply exists; live startup status takes precedence.")
    }
    
    setContent {
        MayaScreen(
            message = messageState.value,
            apiTokenConfigured = apiTokenConfiguredState.value,
            onSaveApiToken = { token ->
                if (MayaSecureStorage.saveApiToken(this, token)) {
                    apiTokenConfiguredState.value = true
                    messageState.value = "Cloudflare API token सुरक्षित रूप से सेव हो गया।"
                } else {
                    messageState.value = "Token सेव नहीं हुआ। सही token डालकर दोबारा प्रयास करें।"
                }
            },
            onTalk = {
                messageState.value = "TALK दबाया गया — MAYA microphone permission जाँच रही है..."
                Log.i("MAYA_STARTUP", "Talk button pressed")
                checkMicrophonePermission()
            },
            onSelectModel = {
                modelPicker.launch(arrayOf("*/*"))
            },
            onAskOffline = { question ->
    askOfflineMaya(question)
},
onDeviceInfo = {
    messageState.value =
        MayaAndroidControl.getDeviceInfo()
},
            onMediaAccess = {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            },
            onAccessibilityAccess = {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        )
    }

        // Voice startup is intentionally deferred to onStart(), after the
        // UI receiver is registered, so the first service status is never lost.
    }

    private fun autoStartMayaVoice() {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else {
            continueToMicrophonePermission()
        }
    }

    override fun onDestroy() {
    super.onDestroy()
    }
        override fun onStart() {
        super.onStart()

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                mayaReceiver,
                IntentFilter(MayaListeningService.ACTION_UI_UPDATE),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }

    }

    override fun onResume() {
        super.onResume()

        // Start only after the Activity is fully resumed and visible.
        // Android 14+ restricts microphone foreground services to visible-app
        // contexts when using while-in-use microphone permission.
        if (!voiceStartupRequested) {
            voiceStartupRequested = true
            Log.i("MAYA_STARTUP", "Activity resumed; requesting voice foreground service")
            autoStartMayaVoice()
        }
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(mayaReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun checkCameraPermission() {
    if (
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    ) {
        messageState.value = "Camera Permission तैयार है।"
    } else {
        cameraPermissionLauncher.launch(
            Manifest.permission.CAMERA
        )
    }
    }
        private fun checkMicrophonePermission() {
        val microphoneGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        Log.i("MAYA_STARTUP", "Talk pressed; RECORD_AUDIO granted=$microphoneGranted")

        messageState.value = if (microphoneGranted) {
            "माइक्रोफोन अनुमति मिल गई। MAYA Voice Service शुरू कर रही है..."
        } else {
            "माइक्रोफोन अनुमति नहीं मिली। Android permission माँगी जा रही है..."
        }

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
            return
        }
        continueToMicrophonePermission()
    }

    private fun continueToMicrophonePermission() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        Log.i("MAYA_STARTUP", "continueToMicrophonePermission; granted=$granted")

        if (granted) {
            messageState.value = "माइक्रोफोन अनुमति मिल गई। बाकी आवश्यक अनुमति जाँची जा रही है..."
            requestOptionalPermissionsThenStart()
        } else {
            messageState.value = "माइक्रोफोन अनुमति माँगी जा रही है..."
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun requestOptionalPermissionsThenStart() {
        if (
            !contactsPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            contactsPermissionAsked = true
            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
            return
        }
        requestCameraPermissionOrStart()
    }

    private fun requestCameraPermissionOrStart() {
        if (
            !cameraPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionAsked = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }

        // All optional permission prompts are complete (granted or denied).
        // Start the microphone service only while this Activity is visible.
        startMayaService()
    }

    private fun showMicrophonePermissionNotification() {
        // Android 13+ blocks drawer notifications when POST_NOTIFICATIONS is denied.
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("MAYA_NOTIFICATION", "Cannot show permission reminder: notifications permission is denied")
            return
        }

        try {
            val channelId = "maya_permission_status"
            val manager = getSystemService(android.app.NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                manager.getNotificationChannel(channelId) == null
            ) {
                manager.createNotificationChannel(
                    android.app.NotificationChannel(
                        channelId,
                        "MAYA Status",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "MAYA readiness and permission status"
                        setShowBadge(false)
                    }
                )
            }

            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = android.app.PendingIntent.getActivity(
                this,
                1103,
                openIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(this, channelId)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("MAYA AI तैयार है")
                .setContentText("Voice चालू करने के लिए Microphone permission दें।")
                .setContentIntent(pendingIntent)
                .setAutoCancel(false)
                .setOngoing(true)
                .build()

            manager.notify(1103, notification)
        } catch (error: Exception) {
            Log.e("MAYA_NOTIFICATION", "Could not show MAYA permission notification", error)
        }
    }

    private fun startMayaService() {
        if (isFinishing || isDestroyed) return

        messageState.value = "MAYA Voice Service शुरू करने का अनुरोध भेज रही हूँ..."

        try {
            val serviceIntent = Intent(
                this,
                MayaListeningService::class.java
            )

            ContextCompat.startForegroundService(
                this,
                serviceIntent
            )

            Log.i("MAYA_STARTUP", "Foreground service start request submitted")
        } catch (e: Exception) {
            Log.e("MAYA_STARTUP", "Foreground service start request failed", e)
            messageState.value =
                "MAYA Voice Service शुरू नहीं हुई: ${e.javaClass.simpleName} - ${e.message ?: "कारण उपलब्ध नहीं"}"
        }
    }
    private fun askOfflineMaya(question: String) {
    if (!nativeEngineAvailable) {
        messageState.value = "MAYA Offline Engine इस फोन पर शुरू नहीं हो पाया। Online MAYA और बाकी सुविधाएँ उपलब्ध रहेंगी।"
        return
    }

    if (offlineModelPath.isBlank()) {
        messageState.value = "पहले Offline Model चुनिए।"
        return
    }

    messageState.value = "MAYA Offline में जवाब तैयार कर रही है..."

    Thread {
        val reply = try {
            generateOffline(offlineModelPath, question)
        } catch (e: Exception) {
            "Offline AI Error: ${e.message}"
        } catch (e: LinkageError) {
            "Offline AI Native Error: ${e.message}"
        }

        runOnUiThread {
            messageState.value = reply
        }
    }.start()
    }
}

@Composable
fun MayaScreen(
    message: String,
    apiTokenConfigured: Boolean,
    onSaveApiToken: (String) -> Unit,
    onTalk: () -> Unit,
    onSelectModel: () -> Unit,
    onAskOffline: (String) -> Unit,
    onDeviceInfo: () -> Unit,
    onMediaAccess: () -> Unit,
    onAccessibilityAccess: () -> Unit
) {

    val purple = Color(0xFF7C4DFF)
    val blue = Color(0xFF2979FF)
    var offlineQuestion by remember { mutableStateOf("") }
    var apiTokenInput by remember { mutableStateOf("") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF100B2B),
                        Color(0xFF172554),
                        Color(0xFF090E20)
                    )
                )
            )
            .padding(22.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(35.dp))

            Text("MAYA AI", color = Color.White, fontSize = 32.sp)

            Text(
                "YOUR PERSONAL AI ASSISTANT",
                color = Color.LightGray,
                fontSize = 12.sp
            )

            Spacer(Modifier.height(55.dp))

            Box(
                modifier = Modifier
                    .size(155.dp)
                    .background(
                        Brush.linearGradient(listOf(purple, blue)),
                        CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text("M", color = Color.White, fontSize = 75.sp)
            }

            Spacer(Modifier.height(28.dp))

            Text(
                "Hello, I'm Maya",
                color = Color.White,
                fontSize = 25.sp
            )

            Text(
                "मैं आपकी सहायता के लिए तैयार हूँ",
                color = Color.LightGray,
                fontSize = 15.sp
            )

            Spacer(Modifier.height(35.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = Color(0xFF222B50)
                ),
                shape = RoundedCornerShape(18.dp)
            ) {
                Text(
                    text = message,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 500.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    color = Color.White,
                    fontSize = 16.sp
                )
            }

            Spacer(Modifier.height(25.dp))

            Button(
                onClick = onTalk,
                colors = ButtonDefaults.buttonColors(
                    containerColor = purple
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(55.dp)
            ) {
                Text("🎙 TALK TO MAYA", fontSize = 17.sp)
            }
            Spacer(Modifier.height(12.dp))

Button(
    onClick = onSelectModel,
    colors = ButtonDefaults.buttonColors(
        containerColor = blue
    ),
    modifier = Modifier
        .fillMaxWidth()
        .height(55.dp)
) {
    Text("📂 SELECT OFFLINE MODEL", fontSize = 16.sp)
}
Spacer(Modifier.height(12.dp))

OutlinedTextField(
    value = offlineQuestion,
    onValueChange = { offlineQuestion = it },
    label = { Text("MAYA से सवाल पूछें") },
    modifier = Modifier.fillMaxWidth(),
    singleLine = false
)

Button(
    onClick = {
        if (offlineQuestion.isNotBlank()) {
            onAskOffline(offlineQuestion)
        }
    },
    modifier = Modifier.fillMaxWidth()
) {
    Text("ASK MAYA OFFLINE")
}
Spacer(Modifier.height(12.dp))

Button(
    onClick = onDeviceInfo,
    modifier = Modifier
        .fillMaxWidth()
        .height(55.dp),
    colors = ButtonDefaults.buttonColors(
        containerColor = Color(0xFF00897B)
    )
) {
    Text("📱 PHONE INFORMATION")
}

            Spacer(Modifier.height(12.dp))

            Button(
                onClick = onMediaAccess,
                modifier = Modifier.fillMaxWidth().height(55.dp),
                colors = ButtonDefaults.buttonColors(containerColor = blue)
            ) {
                Text("🎵 ENABLE MEDIA CONTROL")
            }

            Spacer(Modifier.height(12.dp))

            Button(
                onClick = onAccessibilityAccess,
                modifier = Modifier.fillMaxWidth().height(55.dp),
                colors = ButtonDefaults.buttonColors(containerColor = purple)
            ) {
                Text("🏠 ENABLE HOME CONTROL")
            }

            Spacer(Modifier.height(18.dp))

            Text(
                "SECURE CLOUD CONNECTION",
                color = Color.White,
                fontSize = 13.sp
            )
            OutlinedTextField(
                value = apiTokenInput,
                onValueChange = { apiTokenInput = it },
                label = { Text("Cloudflare API token") },
                supportingText = {
                    Text(
                        if (apiTokenConfigured) "Token फोन में encrypted रूप से सेव है। बदलने के लिए नया token डालें।"
                        else "Worker secret से मिला token यहाँ डालें।",
                        color = Color.LightGray
                    )
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = {
                    if (apiTokenInput.isNotBlank()) {
                        onSaveApiToken(apiTokenInput.trim())
                        apiTokenInput = ""
                    }
                },
                enabled = apiTokenInput.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = purple)
            ) {
                Text("SAVE SECURE API TOKEN")
            }

            Spacer(Modifier.height(15.dp))

            Text(
                "GEMINI AI • VOICE ASSISTANT",
                color = Color.LightGray,
                fontSize = 11.sp
            )
        }
    }
}
