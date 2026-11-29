#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p app/libs app/src/main/assets app/src/main/jniLibs
fetch() {
  local url="$1" target="$2" digest="$3"
  if ! echo "$digest  $target" | sha256sum -c --status 2>/dev/null; then
    curl -fsSL --retry 3 "$url" -o "$target.part"
    echo "$digest  $target.part" | sha256sum -c
    mv "$target.part" "$target"
  fi
}
fetch 'https://huggingface.co/csukuangfj/sherpa-onnx-libs/resolve/8d4c5a32ac023c588e1a6532f187e0d17e46765e/android/aar/1.12.20/sherpa-onnx-static-link-onnxruntime-1.12.20.aar' app/libs/sherpa.aar f12576580e15149fb8727b7027f424c20392ef50edf4cbcb02bdf2985d9ea2ea
fetch 'https://raw.githubusercontent.com/mush42/libtashkeel/9b91c2dbc3dc4085dc4f77a9e250e5dd095d7d0c/crates/core/data/ort/model.onnx' app/src/main/assets/tashkeel.onnx 52c40d42ca094ff9ff07a091d0a1eafd7baa5cf2388e60a9cc89bacd8e5e955f
fetch 'https://repo.maven.apache.org/maven2/com/fpliu/ndk/pkg/prefab/android/21/lame/3.100/lame-3.100.aar' app/libs/lame.aar 92f07c23ab728f9dc5ec74a5ccc3ef4a06a325adccb5e7dc3d381e0b194abd46
for abi in arm64-v8a x86_64; do
  mkdir -p "app/src/main/jniLibs/$abi"
  unzip -p app/libs/lame.aar "prefab/modules/libmp3lame.so/libs/android.$abi/libmp3lame.so" > "app/src/main/jniLibs/$abi/libmp3lame.so"
done
