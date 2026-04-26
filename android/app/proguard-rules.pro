# LiteRT-LM
-keep class com.google.mediapipe.** { *; }
-keep class com.google.ai.edge.** { *; }

# android-vad
-keep class com.konovalov.vad.** { *; }

# Hilt
-keepclassmembers class * {
    @dagger.hilt.android.lifecycle.HiltViewModel <init>(...);
}
