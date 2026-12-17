#!/usr/bin/env bash
# Builds the single-file archives of the optional LLM post-processing models, which users
# download in their browser and import on Parakeetype's Post-processing > Model page (the app
# itself has no network access):
#
#   qwen3-1.7b-postprocess.zip   Qwen3 1.7B, int4 (onnx-community/Qwen3-1.7B-ONNX)
#   qwen2.5-0.5b-postprocess.zip Qwen2.5 0.5B Instruct, int4 (onnx-community/Qwen2.5-0.5B-Instruct)
#
#   devtools/package-postprocess-model.sh [output-dir]
#
# Downloads model_q4.onnx (packed as model.onnx), tokenizer.json and config.json from pinned
# revisions, verifies each against the SHA-256 pinned in ModelRegistry.kt, and packs them
# stored (not compressed: int4 weights do not compress, and stored entries make the
# on-device import a straight copy). The models are Apache-2.0, so each archive also carries
# the licence (LICENSE.txt, from the original Qwen repository) and NOTICE.txt (source and
# the fact that the files are unmodified). ModelImporter skips entries that are not model
# files.
#
# Upload the results as release assets of the release POSTPROCESS_ARCHIVE_RELEASE in
# ModelRegistry.kt points at (https://github.com/theScrabi/Parakeetype/releases/tag/v0.8.0).
set -euo pipefail

# Pinned revisions, so the hashes below keep matching when the repos are updated.
QWEN3_BASE="https://huggingface.co/onnx-community/Qwen3-1.7B-ONNX/resolve/3231b522c6e703b2f9b3cd8ea27426a1289a02f2"
QWEN25_BASE="https://huggingface.co/onnx-community/Qwen2.5-0.5B-Instruct/resolve/22942cb7d7ba4cc81bb4673549ca4d4614469b5e"
QWEN3_LICENSE="https://huggingface.co/Qwen/Qwen3-1.7B/resolve/70d244cc86ccca08cf5af4e1e306ecf908b1ad5e/LICENSE"
QWEN25_LICENSE="https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct/resolve/7ae557604adf67be50417f59c2c2f167def9a775/LICENSE"
LICENSE_SHA="832dd9e00a68dd83b3c3fb9f5588dad7dcf337a0db50f7d9483f310cd292e92e"
OUT_DIR="${1:-.}"

# base  remote name  archive name  sha256
QWEN3_FILES=(
  "$QWEN3_BASE onnx/model_q4.onnx model.onnx     3763020b62164be3d9c31dc6b15aa042052f5a9da846e991f6c45e0f1a6dced7"
  "$QWEN3_BASE tokenizer.json     tokenizer.json e7a95fce95bf5b0946d0ddb3f9d7caa030b7e850bbe92b0edb26bcf563e9f3d5"
  "$QWEN3_BASE config.json        config.json    d443f9cfc878a105bd075083230394623e477574e47061784744534361214d00"
)
QWEN25_FILES=(
  "$QWEN25_BASE onnx/model_q4.onnx model.onnx     09235a3b1c135cd04ef570e5053b5c079e028078a2cc5f76ba6a251e91bf3296"
  "$QWEN25_BASE tokenizer.json     tokenizer.json a8506e7111b80c6d8635951a02eab0f4e1a8e4e5772da83846579e97b16f61bf"
  "$QWEN25_BASE config.json        config.json    777e01f0fbb3346eb229cb6fb278ed6533c1e4dcb9ebf4bed0f6e94ef17fa1b5"
)

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$OUT_DIR"

# package ARCHIVE LICENSE_URL SOURCE ENTRY... downloads and verifies the entries and packs
# them, with the licence and a notice, into OUT_DIR/ARCHIVE.
package() {
  local archive="$1" license_url="$2" source="$3"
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

  curl -fsSL --retry 3 -o "$dir/LICENSE.txt" "$license_url"
  echo "$LICENSE_SHA  $dir/LICENSE.txt" | sha256sum -c --quiet -
  cat >"$dir/NOTICE.txt" <<EOF
$source

Licensed under the Apache License, Version 2.0 (LICENSE.txt).
model.onnx is the int4 export onnx/model_q4.onnx of $base,
renamed; tokenizer.json and config.json are unmodified copies from the same revision.
Packaged for Parakeetype's optional on-device text post-processing.
EOF
  names+=(LICENSE.txt NOTICE.txt)

  rm -f "$OUT_DIR/$archive"
  (cd "$dir" && zip -0 -X -q "$archive" "${names[@]}")
  mv "$dir/$archive" "$OUT_DIR/$archive"

  echo
  echo "Created $OUT_DIR/$archive"
  sha256sum "$OUT_DIR/$archive"
}

package qwen3-1.7b-postprocess.zip "$QWEN3_LICENSE" "Qwen3 1.7B by the Qwen team, Alibaba Cloud (https://huggingface.co/Qwen/Qwen3-1.7B)." "${QWEN3_FILES[@]}"
package qwen2.5-0.5b-postprocess.zip "$QWEN25_LICENSE" "Qwen2.5 0.5B Instruct by the Qwen team, Alibaba Cloud (https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct)." "${QWEN25_FILES[@]}"
