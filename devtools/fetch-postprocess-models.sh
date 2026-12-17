#!/usr/bin/env bash
# Downloads the Qwen post-processing candidate models (int4 ONNX exports from onnx-community)
# for the post-processing benchmark (PostProcessBenchmarkTest / PostProcessDeviceBenchmark).
# Without them the benchmark skips itself.
#
#   devtools/fetch-postprocess-models.sh [model…]      # default: all three
#   PP_MODEL_DIR=/some/dir devtools/fetch-postprocess-models.sh qwen25-05b
#
# Models: qwen25-05b (Qwen2.5-0.5B-Instruct), qwen25-15b (Qwen2.5-1.5B-Instruct),
#         qwen3-17b (Qwen3-1.7B). Each lands in $PP_MODEL_DIR/<model>/ as
#         model.onnx + tokenizer.json + config.json, verified against the pinned SHA-256.
set -euo pipefail

PP_MODEL_DIR="${PP_MODEL_DIR:-$HOME/.cache/parakeetype-test-model/qwen}"

# name  repo  onnx-file  sha256
MODELS=(
  "qwen25-05b onnx-community/Qwen2.5-0.5B-Instruct onnx/model_q4.onnx 09235a3b1c135cd04ef570e5053b5c079e028078a2cc5f76ba6a251e91bf3296"
  "qwen25-15b onnx-community/Qwen2.5-1.5B-Instruct onnx/model_q4.onnx 70c24509f760fed9a8f50391165c46a87660197028a42c4547763f1c173ddea6"
  "qwen3-17b  onnx-community/Qwen3-1.7B-ONNX       onnx/model_q4.onnx 3763020b62164be3d9c31dc6b15aa042052f5a9da846e991f6c45e0f1a6dced7"
)

want=("$@")

for entry in "${MODELS[@]}"; do
  read -r name repo file sha <<<"$entry"
  if [[ ${#want[@]} -gt 0 && ! " ${want[*]} " =~ " $name " ]]; then continue; fi
  dir="$PP_MODEL_DIR/$name"
  mkdir -p "$dir"
  base="https://huggingface.co/$repo/resolve/main"
  if [[ -f "$dir/model.onnx" ]] && echo "$sha  $dir/model.onnx" | sha256sum -c --quiet 2>/dev/null; then
    echo "$name: model.onnx present"
  else
    echo "$name: downloading $repo/$file"
    curl -fsSL --retry 3 -C - -o "$dir/model.onnx.part" "$base/$file"
    echo "$sha  $dir/model.onnx.part" | sha256sum -c --quiet
    mv "$dir/model.onnx.part" "$dir/model.onnx"
  fi
  for f in tokenizer.json config.json; do
    [[ -s "$dir/$f" ]] || curl -fsSL --retry 3 -o "$dir/$f" "$base/$f"
  done
done
echo "Models in $PP_MODEL_DIR"
