package io.github.chasedreaminfinity.voiceagent.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

// Single light scheme — Scandinavian look is intrinsically light. Dark mode
// can be added later as a separate scheme; for now the app pins to light to
// keep the warm, calm aesthetic consistent.
private val NordicLight = lightColorScheme(
    primary           = NordicForest,
    onPrimary         = NordicCream,
    primaryContainer  = NordicLinen,
    onPrimaryContainer = NordicGraphite,

    secondary         = NordicTerracotta,
    onSecondary       = NordicCream,
    secondaryContainer = NordicSand,
    onSecondaryContainer = NordicGraphite,

    background        = NordicCream,
    onBackground      = NordicGraphite,

    surface           = NordicCream,
    onSurface         = NordicGraphite,
    surfaceVariant    = NordicLinen,
    onSurfaceVariant  = NordicGraphite,

    outline           = NordicGraphiteDim,
    outlineVariant    = NordicHairline,

    error             = NordicRust,
    onError           = NordicCream,
)

@Composable
fun VoiceAgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NordicLight,
        typography = NordicTypography,
        content = content,
    )
}
