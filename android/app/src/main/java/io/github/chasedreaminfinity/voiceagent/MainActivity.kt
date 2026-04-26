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

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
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
        micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        setContent {
            VoiceAgentTheme { ChatScreen() }
        }
    }
}
