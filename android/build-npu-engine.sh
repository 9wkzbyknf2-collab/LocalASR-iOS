#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
build="$RUNNER_TEMP/localasr-qnn"
mkdir -p "$build" "$root/android/app/libs" "$root/android/app/src/main/jniLibs/arm64-v8a"
out="$root/android/app/src/main/jniLibs/arm64-v8a"
cd "$build"
sdk=2.40.0.251030
url="https://softwarecenter.qualcomm.com/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/$sdk/v$sdk.zip"
curl -fL --retry 3 --connect-timeout 30 "$url" -o qairt.zip
unzip -q qairt.zip
export QNN_SDK_ROOT="$build/qairt/$sdk"
test -d "$QNN_SDK_ROOT/lib/aarch64-android"
export ANDROID_NDK="$ANDROID_HOME/ndk/27.0.11718014"
test -f "$ANDROID_NDK/build/cmake/android.toolchain.cmake"
git clone --depth 1 --branch v2.0.3 https://github.com/k2-fsa/sherpa-onnx.git
cd sherpa-onnx
export SHERPA_ONNX_ENABLE_QNN=ON
export SHERPA_ONNX_ENABLE_BINARY=OFF
export SHERPA_ONNX_ENABLE_TTS=OFF
export SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF
export SHERPA_ONNX_ANDROID_PLATFORM=android-26
export BUILD_SHARED_LIBS=ON
bash build-android-arm64-v8a.sh
cp build-android-arm64-v8a/install/lib/libsherpa-onnx-jni.so "$out/"
cp build-android-arm64-v8a/install/lib/libonnxruntime.so "$out/"
for lib in libQnnHtp.so libQnnHtpPrepare.so libQnnSystem.so libQnnHtpV81Stub.so; do
 cp "$QNN_SDK_ROOT/lib/aarch64-android/$lib" "$out/"
done
cp "$QNN_SDK_ROOT/lib/hexagon-v81/unsigned/libQnnHtpV81Skel.so" "$out/"
# JNI classes must be matched with the exact native sherpa release; do not package the generic CPU AAR's .so.
curl -fL --retry 3 https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar -o "$build/classes.aar"
unzip -p "$build/classes.aar" classes.jar > "$root/android/app/libs/sherpa-classes.jar"
test -s "$root/android/app/libs/sherpa-classes.jar"
ls -lh "$out"
