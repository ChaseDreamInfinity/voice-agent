package io.github.chasedreaminfinity.voiceagent

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import io.github.chasedreaminfinity.voiceagent.ui.chat.ChatScreen
import io.github.chasedreaminfinity.voiceagent.ui.theme.VoiceAgentTheme

class MainActivity : ComponentActivity() {

    // CAMERA is requested alongside RECORD_AUDIO so the user grants both up
    // front; either denial degrades the corresponding feature gracefully
    // (re-checked at the use sites in AudioCaptureEngine + CameraEngine).
    private val perms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app top bar is always light, so force dark status-bar icons regardless
        // of system theme. SystemBarStyle.light = light bar appearance = dark icons.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                scrim = Color.TRANSPARENT,
                darkScrim = Color.TRANSPARENT,
            ),
        )
        perms.launch(arrayOf(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.CAMERA,
        ))
        setContent {
            VoiceAgentTheme { ChatScreen() }
        }
    }
}
