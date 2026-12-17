#!/usr/bin/env bash
# Streams one post-processing benchmark model (see fetch-postprocess-models.sh) plus the
# benchmark corpus into the DEBUG app's internal storage (files/pp-models/<model>/), for
# PostProcessDeviceBenchmark. Streams through run-as, so no staging copy on the device
# (the 1.7B model is >2 GB). Emulator only: set ANDROID_SERIAL=emulator-….
#
#   ANDROID_SERIAL=emulator-5554 devtools/push_postprocess_model.sh qwen25-05b
#   ANDROID_SERIAL=emulator-5554 devtools/push_postprocess_model.sh --remove qwen25-05b
set -euo pipefail

PACKAGE="org.schabi.parakeetype"
PP_MODEL_DIR="${PP_MODEL_DIR:-$HOME/.cache/parakeetype-test-model/qwen}"
CORPUS="$(dirname "$0")/../app/src/test/resources/postprocess/corpus.tsv"

[[ "${ANDROID_SERIAL:-}" == emulator-* ]] || { echo "Set ANDROID_SERIAL=emulator-… (emulator only)"; exit 1; }

if [[ "${1:-}" == "--remove" ]]; then
  adb shell "run-as $PACKAGE rm -rf files/pp-models/$2"
  echo "Removed $2"; exit 0
fi

# adb shell (protocol v2) forwards stdin up to EOF; adb exec-in truncated files.
push() { # <local> <remote, relative to the app dir>
  adb shell "run-as $PACKAGE sh -c 'cat > $2'" < "$1"
  local want got
  want="$(sha256sum "$1" | cut -d' ' -f1)"
  got="$(adb shell "run-as $PACKAGE sha256sum $2" | cut -d' ' -f1)"
  [[ "$want" == "$got" ]] || { echo "Checksum mismatch for $2"; exit 1; }
}

name="$1"
src="$PP_MODEL_DIR/$name"
adb shell "run-as $PACKAGE mkdir -p files/pp-models/$name"
for f in model.onnx tokenizer.json config.json; do
  echo "→ $name/$f ($(du -h "$src/$f" | cut -f1))"
  push "$src/$f" "files/pp-models/$name/$f"
done
push "$CORPUS" files/pp-models/corpus.tsv
adb shell "run-as $PACKAGE ls -la files/pp-models/$name"
