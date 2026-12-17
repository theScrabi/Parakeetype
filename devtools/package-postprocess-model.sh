#!/usr/bin/env bash
# Builds the single-file archives of the optional LLM post-processing models, which users
# download in their browser and import on Parakeetype's Post-processing > Model page (the app
# itself has no network access):
#
#   qwen3-1.7b-postprocess.zip   Qwen3 1.7B, GGUF Q4_K_M (ggml-org/Qwen3-1.7B-GGUF)
#   qwen2.5-0.5b-postprocess.zip Qwen2.5 0.5B Instruct, GGUF Q4_K_M (Qwen/Qwen2.5-0.5B-Instruct-GGUF)
#
#   devtools/package-postprocess-model.sh [output-dir]
#
# Downloads the GGUF file (packed as model.gguf) from a pinned revision, verifies it against
# the SHA-256 pinned in ModelRegistry.kt, and packs it
# stored (not compressed: 4-bit weights do not compress, and stored entries make the
# on-device import a straight copy). The models are Apache-2.0, so each archive also carries
# the licence (LICENSE.txt, from the original Qwen repository) and NOTICE.txt (source and
# the fact that the files are unmodified). ModelImporter skips entries that are not model
# files.
#
# Upload the results as release assets of the release POSTPROCESS_ARCHIVE_RELEASE in
# ModelRegistry.kt points at (https://github.com/theScrabi/Parakeetype/releases/tag/v0.8.0).
set -euo pipefail

# Pinned revisions, so the hashes below keep matching when the repos are updated.
QWEN3_BASE="https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/daeb8e2d528a760970442092f6bf1e55c3b659eb"
QWEN25_BASE="https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/9217f5db79a29953eb74d5343926648285ec7e67"
QWEN3_LICENSE="https://huggingface.co/Qwen/Qwen3-1.7B/resolve/70d244cc86ccca08cf5af4e1e306ecf908b1ad5e/LICENSE"
QWEN25_LICENSE="https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct/resolve/7ae557604adf67be50417f59c2c2f167def9a775/LICENSE"
LICENSE_SHA="832dd9e00a68dd83b3c3fb9f5588dad7dcf337a0db50f7d9483f310cd292e92e"
OUT_DIR="${1:-.}"

# base  remote name  archive name  sha256
QWEN3_FILES=(
  "$QWEN3_BASE Qwen3-1.7B-Q4_K_M.gguf model.gguf d2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5"
)
QWEN25_FILES=(
  "$QWEN25_BASE qwen2.5-0.5b-instruct-q4_k_m.gguf model.gguf 74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"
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
model.gguf is the unmodified file $remote of
$base (4-bit Q4_K_M quantisation of the original weights), renamed.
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
