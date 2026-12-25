#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NCNN_DIR="$ROOT_DIR/third_party/ncnn-android-vulkan"
MODELS_DIR="$ROOT_DIR/app/src/main/assets/models"
RIFE_MODEL_DIR="$MODELS_DIR/rife-v4.6"
TMP_DIR="${TMPDIR:-/tmp}/topaz_deps"

mkdir -p "$NCNN_DIR" "$MODELS_DIR" "$RIFE_MODEL_DIR" "$TMP_DIR"

echo "=== 1. Fetching latest ncnn-android-vulkan-shared release ==="
RELEASE_JSON=$(curl -fsSL "https://api.github.com/repos/Tencent/ncnn/releases/latest")
NCNN_URL=$(echo "$RELEASE_JSON" | grep -oE '"browser_download_url":\s*"[^"]*ncnn-[^"]*-android-vulkan-shared\.zip"' | head -n 1 | cut -d'"' -f4)

if [[ -z "$NCNN_URL" ]]; then
    echo "Error: Could not find ncnn-android-vulkan-shared.zip in latest Tencent/ncnn release."
    exit 1
fi

echo "Downloading: $NCNN_URL"
NCNN_ZIP="$TMP_DIR/ncnn-android-vulkan-shared.zip"
curl -fSL "$NCNN_URL" -o "$NCNN_ZIP"

echo "Extracting to $NCNN_DIR..."
rm -rf "$TMP_DIR/ncnn_extract"
unzip -q "$NCNN_ZIP" -d "$TMP_DIR/ncnn_extract"

# Handle nested top-level folder inside the zip
EXTRACTED_SUBDIR=$(find "$TMP_DIR/ncnn_extract" -mindepth 1 -maxdepth 1 -type d | head -n 1)
rm -rf "$NCNN_DIR"
mkdir -p "$NCNN_DIR"
cp -a "$EXTRACTED_SUBDIR"/. "$NCNN_DIR"/

echo "=== 2. Downloading Real-ESRGAN NCNN model files ==="
REALESRGAN_URL="https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-ubuntu.zip"
REALESRGAN_ZIP="$TMP_DIR/realesrgan-ncnn-vulkan.zip"
curl -fSL "$REALESRGAN_URL" -o "$REALESRGAN_ZIP"
unzip -j -o "$REALESRGAN_ZIP" \
    "models/realesr-animevideov3-x4.param" "models/realesr-animevideov3-x4.bin" \
    "models/realesrgan-x4plus.param" "models/realesrgan-x4plus.bin" \
    -d "$MODELS_DIR"

echo "=== 2b. Downloading compact fast photo model (realesr-general-x4v3) ==="
GENERAL_V3_PARAM_URL="https://huggingface.co/tumuyan2/realsr-models/resolve/main/models-RealeSR-general-v3/x4.param"
GENERAL_V3_BIN_URL="https://huggingface.co/tumuyan2/realsr-models/resolve/main/models-RealeSR-general-v3/x4.bin"
curl -fSL "$GENERAL_V3_PARAM_URL" -o "$MODELS_DIR/realesr-general-x4v3.param"
curl -fSL "$GENERAL_V3_BIN_URL" -o "$MODELS_DIR/realesr-general-x4v3.bin"
if [[ -s "$MODELS_DIR/realesr-general-x4v3.param" ]] && [[ -n "$(tail -c1 "$MODELS_DIR/realesr-general-x4v3.param")" ]]; then
    printf '\n' >> "$MODELS_DIR/realesr-general-x4v3.param"
fi
if [[ ! -s "$MODELS_DIR/realesr-general-x4v3.param" || ! -s "$MODELS_DIR/realesr-general-x4v3.bin" ]]; then
    echo "Error: realesr-general-x4v3 model download failed or produced empty file."
    exit 1
fi

echo "=== 3. Fetching latest RIFE NCNN model (rife-v4.6) ==="
RIFE_RELEASE_JSON=$(curl -fsSL "https://api.github.com/repos/nihui/rife-ncnn-vulkan/releases/latest")
RIFE_URL=$(echo "$RIFE_RELEASE_JSON" | grep -oE '"browser_download_url":\s*"[^"]*rife-ncnn-vulkan-[^"]*-ubuntu\.zip"' | head -n 1 | cut -d'"' -f4)

if [[ -z "$RIFE_URL" ]]; then
    echo "Error: Could not find ubuntu release asset in latest nihui/rife-ncnn-vulkan release."
    exit 1
fi

echo "Downloading: $RIFE_URL"
RIFE_ZIP="$TMP_DIR/rife-ncnn-vulkan.zip"
curl -fSL "$RIFE_URL" -o "$RIFE_ZIP"
unzip -j -o "$RIFE_ZIP" \
    "*/rife-v4.6/flownet.param" "*/rife-v4.6/flownet.bin" \
    -d "$RIFE_MODEL_DIR"

echo "=== Done! ==="
echo "ncnn installed at: $NCNN_DIR"
echo "Models installed at: $MODELS_DIR"
ls -lh "$MODELS_DIR" "$RIFE_MODEL_DIR"
