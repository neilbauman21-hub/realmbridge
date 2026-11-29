#!/usr/bin/env bash
# Rebuild the patched ViaProxy.jar from the clean base jar + jarpatches/src,
# and install it to ~/.bedrock-realm-bridge/ViaProxy.jar.
#
# The result is fully reproducible from this repo: checkout any tag, run this.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BASE_JAR="$HERE/jars/ViaProxy-3.5.0-snapshot-b2060-base.jar"
TARGET="$HOME/.bedrock-realm-bridge/ViaProxy.jar"
OUT="$HERE/jarpatches/out"

[[ -f "$BASE_JAR" ]] || { echo "base jar missing: $BASE_JAR"; exit 1; }

rm -rf "$OUT" && mkdir -p "$OUT"
javac -proc:none --release 17 -cp "$BASE_JAR" -d "$OUT" \
  $(find "$HERE/jarpatches/src" -name '*.java')

# Build next to the target and swap it in with a rename: a bridge that is running
# keeps reading its old (still open) jar instead of having it rewritten under it.
STAGE="${STAGE:-$TARGET.new}"
cp "$BASE_JAR" "$STAGE"
(cd "$OUT" && jar -uf "$STAGE" $(find . -name '*.class'))
[[ "$STAGE" == "$TARGET.new" ]] && mv -f "$STAGE" "$TARGET"


if [[ "$STAGE" == "$TARGET.new" ]]; then echo "Patched jar installed: $TARGET"; else echo "Patched jar staged: $STAGE (not installed)"; fi
echo "Patched classes:"
(cd "$OUT" && find . -name '*.class' | sed 's|^\./|  |')
