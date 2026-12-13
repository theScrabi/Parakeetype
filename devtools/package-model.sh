#!/usr/bin/env bash
# Builds the single-file model archives that users download in their browser and import
# in Parakeetype (the app itself has no network access): Parakeet Ultra from
# https://huggingface.co/mldecode/parakeet-ultra-onnx-int8 and Parakeet Lithuanian from
# https://huggingface.co/RobertasTa/android-lt (folder parakeetype/).
#
#   devtools/package-model.sh [output-dir]
#
# Downloads the model files from Hugging Face, verifies each against the SHA-256 pinned in
# ModelRegistry.kt, and
# packs each model into its own archive, parakeet-ultra-int8.zip and
# parakeet-lithuanian-int8.zip (stored, not compressed: the int8 ONNX weights do
# not compress, and stored entries make the on-device import a straight copy).
#
# The export is a sherpa-onnx bundle (separate decoder.int8.onnx and joiner.int8.onnx,
# 640-dim encoder frames). It has no nemo128.onnx preprocessor (sherpa computes the
# features natively); the front end matches Parakeet TDT 0.6B v3 (128 mel bins,
# per-feature normalisation), so the nemo128.onnx of istupakov's v3 ONNX export is packed
# alongside. tokens.txt is packed as vocab.txt. The Lithuanian files are already in this
# layout (with vocab.txt) and use the same nemo128.onnx.
#
# The archive also carries the Silero VAD v6 model (silero_vad_v6.onnx, MIT, from
# https://github.com/snakers4/silero-vad at tag v6.2.3), which the app's voice activity
# detection loads from the installed model directory, so no model weights live in the
# app's source tree.
#
# The model is licensed CC BY 4.0, which only allows redistribution together with the
# licence and an attribution notice, so the archive also contains LICENSE.txt (the full
# licence text) and NOTICE.txt (creators, sources, changes; one per model) from
# devtools/licenses/, plus
# LICENSE-silero-vad.txt (the MIT notice the Silero VAD must be distributed with).
# ModelImporter skips entries that are not model files.
#
# Upload the results as release assets of the release MODEL_ARCHIVE_RELEASE in
# ModelRegistry.kt points at (https://github.com/theScrabi/Parakeetype/releases/tag/v0.4).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Pinned revisions, so the hashes below keep matching when the repos are updated.
ULTRA_BASE="https://huggingface.co/mldecode/parakeet-ultra-onnx-int8/resolve/3282a6e32885b431c1543d58c7710e6e3412eac0"
LT_BASE="https://huggingface.co/RobertasTa/android-lt/resolve/4a413a22b1dacb0d9a9b862ac2dcc045dae87b89/parakeetype"
V3_BASE="https://huggingface.co/istupakov/parakeet-tdt-0.6b-v3-onnx/resolve/main"
SILERO_BASE="https://raw.githubusercontent.com/snakers4/silero-vad/5cd7945676eb32225748052e2e6a0580e4686a08/src/silero_vad/data"
OUT_DIR="${1:-.}"

# base  remote name  archive name  sha256
ULTRA_FILES=(
  "$ULTRA_BASE encoder.int8.onnx encoder.int8.onnx 181382735a719c75076d13658dc4418de4b566aef39935ca0f8f55da16928f4e"
  "$ULTRA_BASE decoder.int8.onnx decoder.int8.onnx 0ba8ace2de04bb2d9a6b20ed2d67138c23df4a385f268438df0ff200502de77a"
  "$ULTRA_BASE joiner.int8.onnx  joiner.int8.onnx  20ae4350c2484ba607d94f08ef25ae3ead762d8aaf70753758ffcc504e255ebb"
  "$ULTRA_BASE tokens.txt        vocab.txt         d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"
  "$V3_BASE    nemo128.onnx      nemo128.onnx      a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"
  "$SILERO_BASE silero_vad.onnx  silero_vad_v6.onnx 1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"
)
LITHUANIAN_FILES=(
  "$LT_BASE    encoder.int8.onnx encoder.int8.onnx 8f4dafb7d62ae117dc5f1133d44457b6ae8d4f91e6d899588581a519f14319dc"
  "$LT_BASE    decoder.int8.onnx decoder.int8.onnx 78246a6d979ddecf47b3c66b2c332a32cb60abef75b019692b78f2bcb3d9aad2"
  "$LT_BASE    joiner.int8.onnx  joiner.int8.onnx  0c965ab9c66720bb101ca6457c3c54dfd6d7780b668e8d0b641abef459b49cf5"
  "$LT_BASE    vocab.txt         vocab.txt         fab30a2363a8eccd053cf0def763db0b2f9e37a4b321070698f36da013e448e4"
  "$V3_BASE    nemo128.onnx      nemo128.onnx      a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"
  "$SILERO_BASE silero_vad.onnx  silero_vad_v6.onnx 1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"
)

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$OUT_DIR"

# package ARCHIVE NOTICE ENTRY... downloads and verifies the entries and packs them, with
# the licence files, into OUT_DIR/ARCHIVE.
package() {
  local archive="$1" notice="$2"
  shift 2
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

  cp "$SCRIPT_DIR/licenses/CC-BY-4.0.txt" "$dir/LICENSE.txt"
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

package parakeet-ultra-int8.zip parakeet-ultra-NOTICE.txt "${ULTRA_FILES[@]}"
package parakeet-lithuanian-int8.zip parakeet-lithuanian-NOTICE.txt "${LITHUANIAN_FILES[@]}"
