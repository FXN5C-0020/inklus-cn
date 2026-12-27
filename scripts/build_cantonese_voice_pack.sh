#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${RUNNER_TEMP:-/tmp}/cantonese-voice-pack"
MODEL_REPO="typangaa/canto-tts-nano"
MODEL_REV="fe17418a293d9be85685ddf750b0cfef9c88abb4"
G2P_REV="22e69def2cebb367301830b8bcc9964964cc2058"
CANTO_TTS_REV="6137dcb8dd029efcee72b5e3ead8de4469e4843a"
OUT="$ROOT/release-assets/cantonese-voice-pack-v1.0.1.zip"

rm -rf "$WORK"
mkdir -p "$WORK/model" "$WORK/g2p" "$WORK/licenses" "$ROOT/release-assets"
python3 -m venv "$WORK/venv"
PY="$WORK/venv/bin/python"
"$PY" -m pip install --disable-pip-version-check 'huggingface_hub==0.34.4' 'ToJyutping==3.2.0'
"$PY" - "$MODEL_REPO" "$MODEL_REV" "$WORK/model" <<'PY'
import sys
from huggingface_hub import snapshot_download
snapshot_download(repo_id=sys.argv[1], revision=sys.argv[2], local_dir=sys.argv[3])
PY

git clone --quiet https://github.com/typangaa/canto-hk-g2p.git "$WORK/g2p-src"
git -C "$WORK/g2p-src" checkout --quiet "$G2P_REV"
"$PY" "$WORK/g2p-src/scripts/fetch_data.py"
"$PY" "$WORK/g2p-src/scripts/build_dict.py"
for f in word.bin char.bin word_source.bin separable.bin classifier_words.bin romanized_slang.bin; do
  test -s "$WORK/g2p-src/python/canto_hk_g2p/data/$f"
  cp "$WORK/g2p-src/python/canto_hk_g2p/data/$f" "$WORK/g2p/$f"
done

cat > "$WORK/VOICE-PACK-LICENSES.txt" <<EOF
Cantonese Translator Voice Pack (v1.0.1)

Cantonese TTS model: $MODEL_REPO, revision $MODEL_REV — Apache License 2.0
https://huggingface.co/$MODEL_REPO

Cantonese G2P data and implementation: typangaa/canto-hk-g2p, revision $G2P_REV — Apache License 2.0
https://github.com/typangaa/canto-hk-g2p

Canto-TTS Rust inference implementation: typangaa/canto-tts — Apache License 2.0
https://github.com/typangaa/canto-tts

ONNX Runtime Android is distributed separately by Microsoft under MIT license.
EOF
cp "$WORK/g2p-src/LICENSE" "$WORK/G2P-LICENSE.txt"
cp "$WORK/g2p-src/NOTICE" "$WORK/G2P-NOTICE.txt"
curl -fsSL "https://raw.githubusercontent.com/typangaa/canto-tts/$CANTO_TTS_REV/LICENSE" -o "$WORK/licenses/CANTO-TTS-LICENSE.txt"
cp "$WORK/g2p-src/LICENSE" "$WORK/licenses/CANTO-HK-G2P-LICENSE.txt"
cp "$WORK/g2p-src/NOTICE" "$WORK/licenses/CANTO-HK-G2P-NOTICE.txt"
(
  cd "$WORK"
  find model g2p licenses -type f -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS
  zip -qr -0 "$OUT" model g2p licenses VOICE-PACK-LICENSES.txt G2P-LICENSE.txt G2P-NOTICE.txt SHA256SUMS
)
(cd "$(dirname "$OUT")" && sha256sum "$(basename "$OUT")" > "$(basename "$OUT").sha256")
ls -lh "$OUT" "$OUT.sha256"
