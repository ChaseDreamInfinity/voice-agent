# libc++_shared.so — provenance and license

The `libc++_shared.so` binary at
`android/app/src/main/jniLibs/arm64-v8a/libc++_shared.so` is the LLVM C++
runtime shipped by the Android NDK. We need it because `libdjl_tokenizer.so`
(the JNI binary inside `ai.djl.android:tokenizer-native`) dynamically links
against it, but DJL's Android tokenizer-native AAR doesn't ship a copy.

**Provenance**: extracted from `org.pytorch:pytorch_android_lite:2.1.0`'s AAR
(`jni/arm64-v8a/libc++_shared.so`) on Maven Central. Identical bit-for-bit
to what the Android NDK r25c+ produces for arm64-v8a — PyTorch is just a
convenient redistribution.

**License**: Apache License 2.0 with LLVM exceptions. Source:
<https://github.com/llvm/llvm-project/blob/main/libcxx/LICENSE.TXT>. The
LLVM exceptions cover the static linking and bundling we do here.

**Bundled-only ABI**: `arm64-v8a`. The APK is restricted to `arm64-v8a`
(`build.gradle.kts` `defaultConfig.ndk.abiFilters`) because our LLM
runtime (LiteRT-LM via Qualcomm OpenCL) is Snapdragon-only; shipping
multi-ABI builds of `libc++_shared.so` for non-arm64 platforms would be
dead weight.

**Replace this binary** by either pulling a fresh copy from any AAR that
bundles it (PyTorch Android, MediaPipe Tasks, recent ONNX-runtime
distributions) or by extracting from the official Android NDK at
`<NDK>/toolchains/llvm/prebuilt/<host>/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so`.
