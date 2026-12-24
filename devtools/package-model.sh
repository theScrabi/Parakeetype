#!/usr/bin/env bash
# Builds the single-file model archives that users download in their browser and import
# in Parakeetype (the app itself has no network access): Parakeet Ultra from
# https://huggingface.co/mldecode/parakeet-ultra-onnx-int8, Parakeet Lithuanian from
# https://huggingface.co/RobertasTa/kmynas-parakeet-lt-v4-onnx and Cohere Transcribe 2 Nano
# from https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf.
#
#   devtools/package-model.sh [output-dir] [model...]
#
# model is one of ultra, lithuanian, cohere (default: all three).
#
# Downloads the model files from Hugging Face, verifies each against the SHA-256 pinned in
# ModelRegistry.kt, and packs each model into its own archive, parakeet-ultra-int8.zip,
# parakeet-lithuanian-int8.zip and cohere_models.zip (stored, not
# compressed: the quantised weights do not compress, and stored entries make the on-device
# import a straight copy).
#
# The export is a sherpa-onnx bundle (separate decoder.int8.onnx and joiner.int8.onnx,
# 640-dim encoder frames). It has no nemo128.onnx preprocessor (sherpa computes the
# features natively); the front end matches Parakeet TDT 0.6B v3 (128 mel bins,
# per-feature normalisation), so the nemo128.onnx of istupakov's v3 ONNX export is packed
# alongside. tokens.txt is packed as vocab.txt. The Lithuanian files are already in this
# layout (with vocab.txt) and use the same nemo128.onnx. Cohere's Q4_K_M GGUF is packed
# unmodified as model.gguf (CohereEngine.MODEL_FILE).
#
# Every archive also carries the Silero VAD v6 model (silero_vad_v6.onnx, MIT, from
# https://github.com/snakers4/silero-vad at commit 5cd7945), which the app's voice activity
# detection loads from the installed model directory, so no model weights live in the
# app's source tree.
#
# The Parakeet models are licensed CC BY 4.0 and Cohere under the Apache License 2.0; both
# require the licence (and an attribution / change notice) to travel with the weights, so
# each archive also contains LICENSE.txt (the full licence text) and NOTICE.txt (creators,
# sources, changes; one per model) from devtools/licenses/, plus LICENSE-silero-vad.txt
# (the MIT notice the Silero VAD must be distributed with). ModelImporter skips entries
# that are not model files.
#
# Upload the results as release assets under the names the archive URLs in ModelRegistry.kt
# use: Parakeet Ultra as parakeetype_models.zip (v0.6.0), Parakeet Lithuanian as
# parakeet-lt-kmynas-int8.zip (v0.7.0), Cohere as cohere_models.zip (v0.8.0).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Pinned revisions, so the hashes below keep matching when the repos are updated.
ULTRA_BASE="https://huggingface.co/mldecode/parakeet-ultra-onnx-int8/resolve/3282a6e32885b431c1543d58c7710e6e3412eac0"
LT_BASE="https://huggingface.co/RobertasTa/kmynas-parakeet-lt-v4-onnx/resolve/3ea20ed7b12bdeeda97bfb4603e758635f154026"
V3_BASE="https://huggingface.co/istupakov/parakeet-tdt-0.6b-v3-onnx/resolve/96a516af41686ac16739edcdf3f3292d8cab5789"
COHERE_BASE="https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf/resolve/e964315c3683c5c767418452ccce0819f455ac11"
SILERO_BASE="https://raw.githubusercontent.com/snakers4/silero-vad/5cd7945676eb32225748052e2e6a0580e4686a08/src/silero_vad/data"
OUT_DIR="${1:-.}"
shift || true
MODELS=("$@")
[ ${#MODELS[@]} -gt 0 ] || MODELS=(ultra lithuanian cohere)

SILERO="$SILERO_BASE silero_vad.onnx silero_vad_v6.onnx 1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"

# base  remote name  archive name  sha256
ULTRA_FILES=(
  "$ULTRA_BASE encoder.int8.onnx encoder.int8.onnx 181382735a719c75076d13658dc4418de4b566aef39935ca0f8f55da16928f4e"
  "$ULTRA_BASE decoder.int8.onnx decoder.int8.onnx 0ba8ace2de04bb2d9a6b20ed2d67138c23df4a385f268438df0ff200502de77a"
  "$ULTRA_BASE joiner.int8.onnx  joiner.int8.onnx  20ae4350c2484ba607d94f08ef25ae3ead762d8aaf70753758ffcc504e255ebb"
  "$ULTRA_BASE tokens.txt        vocab.txt         d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"
  "$V3_BASE    nemo128.onnx      nemo128.onnx      a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"
  "$SILERO"
)
LITHUANIAN_FILES=(
  "$LT_BASE    encoder.int8.onnx encoder.int8.onnx 8f4dafb7d62ae117dc5f1133d44457b6ae8d4f91e6d899588581a519f14319dc"
  "$LT_BASE    decoder.int8.onnx decoder.int8.onnx 78246a6d979ddecf47b3c66b2c332a32cb60abef75b019692b78f2bcb3d9aad2"
  "$LT_BASE    joiner.int8.onnx  joiner.int8.onnx  0c965ab9c66720bb101ca6457c3c54dfd6d7780b668e8d0b641abef459b49cf5"
  "$LT_BASE    vocab.txt         vocab.txt         fab30a2363a8eccd053cf0def763db0b2f9e37a4b321070698f36da013e448e4"
  "$V3_BASE    nemo128.onnx      nemo128.onnx      a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"
  "$SILERO"
)
COHERE_FILES=(
  "$COHERE_BASE cohere-transcribe-2.0-nano-Q4_K_M.gguf model.gguf 96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81"
  "$SILERO"
)

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$OUT_DIR"

# package ARCHIVE LICENCE NOTICE ENTRY... downloads and verifies the entries and packs
# them, with the licence files, into OUT_DIR/ARCHIVE.
package() {
  local archive="$1" licence="$2" notice="$3"
  shift 3
  local dir="$WORK/${archive%.zip}"
  mkdir "$dir"
  local names=() entry base remote name sha
  for entry in "$@"; do
    read -r base remote name sha <<<"$entry"
    echo "Downloading $remote…"
    curl -fL --retry 3 -o "$dir/$name" "$base/$remote"
    echo "$sha  $dir/$name" | sha256sum -c --quiet -
    names+=("$name")
  done

  cp "$SCRIPT_DIR/licenses/$licence" "$dir/LICENSE.txt"
  cp "$SCRIPT_DIR/licenses/$notice" "$dir/NOTICE.txt"
  cp "$SCRIPT_DIR/licenses/silero-vad-LICENSE.txt" "$dir/LICENSE-silero-vad.txt"
  names+=(LICENSE.txt NOTICE.txt LICENSE-silero-vad.txt)

  rm -f "$OUT_DIR/$archive"
  (cd "$dir" && zip -0 -X -q "$archive" "${names[@]}")
  mv "$dir/$archive" "$OUT_DIR/$archive"

  echo
  echo "Created $OUT_DIR/$archive"
  sha256sum "$OUT_DIR/$archive"
}

for model in "${MODELS[@]}"; do
  case "$model" in
    ultra)      package parakeet-ultra-int8.zip CC-BY-4.0.txt parakeet-ultra-NOTICE.txt "${ULTRA_FILES[@]}" ;;
    lithuanian) package parakeet-lithuanian-int8.zip CC-BY-4.0.txt parakeet-lithuanian-NOTICE.txt "${LITHUANIAN_FILES[@]}" ;;
    cohere)     package cohere_models.zip Apache-2.0.txt cohere-transcribe-2-nano-NOTICE.txt "${COHERE_FILES[@]}" ;;
    *) echo "Unknown model: $model (ultra, lithuanian, cohere)" >&2; exit 1 ;;
  esac
done
