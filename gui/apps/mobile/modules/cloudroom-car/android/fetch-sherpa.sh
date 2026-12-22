#!/usr/bin/env bash
# The speech engine for the on-phone Whisper option (https://github.com/k2-fsa/sherpa-onnx, Apache 2.0). Run once
# before building. Only the phone's arm64 library is kept.
set -euo pipefail
cd "$(dirname "$0")"
aar="$(mktemp -d)/sherpa.aar"
curl -sfL -o "$aar" https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  $aar" | sha256sum -c -
mkdir -p libs src/main/jniLibs/arm64-v8a
unzip -p "$aar" classes.jar > libs/sherpa-onnx.jar
unzip -p "$aar" jni/arm64-v8a/libsherpa-onnx-jni.so > src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so
