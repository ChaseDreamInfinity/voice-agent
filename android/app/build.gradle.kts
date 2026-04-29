import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Read developer-local secrets from android/local.properties. The file is
// gitignored (see repo .gitignore), so anything under it never leaves the
// machine. ELEVENLABS_API_KEY drives the cloud TTS path; if unset, the
// runtime falls open to system TTS for every locale (see RoutingTtsEngine).
val localPropertiesFile = rootProject.file("local.properties")
val localProperties = Properties().apply {
    if (localPropertiesFile.exists()) {
        FileInputStream(localPropertiesFile).use { load(it) }
    }
}
val elevenLabsApiKey: String = localProperties.getProperty("ELEVENLABS_API_KEY", "")

android {
    namespace = "io.github.chasedreaminfinity.voiceagent"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.chasedreaminfinity.voiceagent"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        // ElevenLabs API key piped in from local.properties. Empty string
        // when unset → ElevenLabsTtsEngine.initialize() returns false and
        // routing degrades to system TTS without any user-facing error.
        buildConfigField("String", "ELEVENLABS_API_KEY", "\"$elevenLabsApiKey\"")

        // Ship arm64-v8a only — our target hardware is Snapdragon
        // (S26+ in particular). The encoder + tokenizer + LiteRT-LM
        // native libs total ~50 MB per ABI; restricting to one ABI
        // alone cuts ~150 MB off the APK and avoids shipping
        // libc++_shared.so for ABIs we don't run.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sign release with the auto-generated debug keystore so
            // `:app:installRelease` works for local sideload. NOT for
            // Play Store distribution — replace with a real release
            // keystore (signingConfigs.create("release") + KEYSTORE_PATH
            // / KEYSTORE_PASSWORD wired via local.properties) before
            // any external publish.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // Required for the BuildConfig.ELEVENLABS_API_KEY field above to be
        // generated. AGP 8.x defaults this to false to encourage Compose-
        // only builds; we opt in explicitly because the TTS layer reads the
        // key at runtime.
        buildConfig = true
    }

    androidResources {
        noCompress += "litertlm"
        noCompress += "bin"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true  // extract .so to disk — required for 16KB page-size compat
        }
    }

    // android.util.Log isn't available in JVM unit tests — without this, any
    // production code path that calls Log.* throws "Method X in android.util.Log
    // not mocked." MemoryStore's migration logger trips this. Returning
    // defaults stubs Log methods to no-ops; tests stay pure-JVM (no Robolectric).
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Room schema export — KSP writes baseline schema JSON to app/schemas/ so
// future Room migrations have a canonical reference to diff against.
// Without this, AppDatabase(exportSchema = true) errors at compile time.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Strip developer hostname from JUnit XML reports so test artifacts are safe
// to publish (open-source repo, CI, contributor PRs). Gradle's built-in JUnit
// XML writer hardcodes InetAddress.getLocalHost().getHostName() with no
// config knob, so we post-process the files after each test run.
//
// Path values are captured at configuration time (plain String + File) so the
// doLast block holds no live Project/Provider references — required for
// configuration-cache compatibility (`org.gradle.configuration-cache=true`).
tasks.withType<Test>().configureEach {
    val resultsDir = layout.buildDirectory.dir("test-results/$name").get().asFile
    doLast {
        if (!resultsDir.exists()) return@doLast
        val pattern = Regex("""hostname="[^"]*"""")
        resultsDir.walkTopDown()
            .filter { it.isFile && it.extension == "xml" }
            .forEach { f ->
                val original = f.readText()
                val cleaned = pattern.replace(original, """hostname="anonymous"""")
                if (cleaned != original) f.writeText(cleaned)
            }
    }
}

dependencies {
    // On-device LLM inference
    implementation(libs.litertlm.android)

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.runtime.compose)

    // VAD — Silero variant only; YAMNet sub-artifact pulls in TFLite (libtask_audio_jni.so) which is not 16 KB-aligned
    implementation(libs.android.vad.silero)

    // ML Kit Language ID — bundled on-device model (~3 MB), no Play Services dependency
    implementation(libs.mlkit.language.id)

    // CameraX — used by voice-conversation mode's optional vision channel
    // (see voice/CameraEngine.kt). camera-core is pulled transitively.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // Room — durable typed storage for the memory tiers (facts, episodes).
    // Replaces the earlier JSON file-per-tier approach. ksp (vs kapt) keeps
    // the build fast and aligns with Kotlin 2.3.
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // HuggingFace tokenizers (via DJL's JNI wrapper over the Rust core) —
    // converts text into the integer token IDs the sentence encoder
    // expects. Loaded from the same tokenizer.json that ships alongside
    // the encoder ONNX. ~2-3 MB of arm64 native lib. The encoder model
    // itself is pushed to the device sandbox via adb (see CLAUDE.md +
    // README), mirroring how Gemma is delivered.
    //
    // The :tokenizers JAR has Java wrappers; the actual native libdjl
    // _tokenizer.so for Android lives in :tokenizer-native and must be
    // declared explicitly — without it loadLibrary fails with
    // UnsatisfiedLinkError at first encode.
    implementation(libs.djl.huggingface.tokenizers)
    implementation(libs.djl.android.tokenizer.native)

    // onnxruntime-android — already present transitively via android-vad,
    // but declared directly so the encoder's Kotlin imports compile (the
    // transitive bring-in is runtime-only). Same version that android-vad
    // resolves to, so no native-lib duplication.
    implementation(libs.onnxruntime.android)

    // JTransforms — pure-Java FFT used by SmartTurnClassifier's mel-
    // spectrogram preprocessing (smart-turn ONNX expects Whisper-style
    // log-mel features, computed on-device from raw 16 kHz PCM).
    // ~250 KB jar, no native code.
    implementation(libs.jtransforms)

    // Serialization & coroutines
    implementation(libs.kotlinx.serialization)
    implementation(libs.kotlinx.coroutines)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
