#!/usr/bin/env bash
# Downloads the post-processing models (GGUF Q4_K_M, run by llama.cpp) for the on-device
# benchmark (PostProcessDeviceBenchmark, pushed with push_postprocess_model.sh).
#
#   devtools/fetch-postprocess-models.sh [model…]      # default: both
#   PP_MODEL_DIR=/some/dir devtools/fetch-postprocess-models.sh qwen3-17b
#
# Models: qwen3-17b (Qwen3-1.7B, ggml-org), qwen25-05b (Qwen2.5-0.5B-Instruct, Qwen). Each lands
# in $PP_MODEL_DIR/<model>/model.gguf, verified against the SHA-256 pinned in ModelRegistry.kt.
set -euo pipefail

PP_MODEL_DIR="${PP_MODEL_DIR:-$HOME/.cache/parakeetype-test-model/qwen}"

# name  url (pinned revision)  sha256
MODELS=(
  "qwen3-17b  https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/daeb8e2d528a760970442092f6bf1e55c3b659eb/Qwen3-1.7B-Q4_K_M.gguf d2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5"
  "qwen25-05b https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/9217f5db79a29953eb74d5343926648285ec7e67/qwen2.5-0.5b-instruct-q4_k_m.gguf 74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"
)

want=("$@")

for entry in "${MODELS[@]}"; do
  read -r name url sha <<<"$entry"
  if [[ ${#want[@]} -gt 0 && ! " ${want[*]} " =~ " $name " ]]; then continue; fi
  dir="$PP_MODEL_DIR/$name"
  mkdir -p "$dir"
  if [[ -f "$dir/model.gguf" ]] && echo "$sha  $dir/model.gguf" | sha256sum -c --quiet 2>/dev/null; then
    echo "$name: model.gguf present"
    continue
  fi
  echo "$name: downloading $url"
  curl -fsSL --retry 3 -C - -o "$dir/model.gguf.part" "$url"
  echo "$sha  $dir/model.gguf.part" | sha256sum -c --quiet
  mv "$dir/model.gguf.part" "$dir/model.gguf"
done
