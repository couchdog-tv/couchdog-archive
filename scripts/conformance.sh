#!/usr/bin/env bash
# Runs the Couchdog source protocol's conformance kit against this connector, at the revision pinned here (KIT_REF):
# builds both, starts the connector with a small catalogue read from the Internet Archive, waits for its first reads,
# reads the pairing code from its page, and runs the kit. Exits as the kit does (0 when every check passed). The kit's
# report and the connector's log are left in build/conformance/.
set -euo pipefail

KIT_REF="${KIT_REF:-code-on-request}"
PORT="${PORT:-8789}"
WAIT_SECONDS="${WAIT_SECONDS:-300}"
root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/build/conformance"
work="$(mktemp -d)"
rm -rf "$out" && mkdir -p "$out"

pid=""
finish() {
  [ -n "$pid" ] && kill "$pid" 2>/dev/null || true
  rm -rf "$work"
}
trap finish EXIT

echo "Building the kit at $KIT_REF, and the connector"
git clone --quiet --depth 1 --branch "$KIT_REF" https://github.com/couchdog-tv/couchdog-source-protocol.git "$work/protocol"
(cd "$work/protocol/kit" && ./gradlew --no-daemon --quiet shadowJar)
(cd "$root" && ./gradlew --no-daemon --quiet installDist)

echo "Starting the connector on port $PORT, with a small catalogue"
DATA_DIR="$work/data" HOST=0.0.0.0 PORT="$PORT" ANNOUNCE=off \
  MAX_TITLES=5 MAX_CANDIDATES=300 MAX_SHOWS=3 MAX_SHOW_CANDIDATES=300 \
  "$root/build/install/couchdog-archive/bin/couchdog-archive" > "$out/connector.log" 2>&1 &
pid=$!

# Its first reads of films and shows, so the kit has titles to read.
waited=0
until grep -q "Read the catalogue:" "$out/connector.log" && grep -q "Read the shows:" "$out/connector.log"; do
  if ! kill -0 "$pid" 2>/dev/null; then echo "The connector stopped:"; tail -n 30 "$out/connector.log"; exit 2; fi
  if grep -q "Couldn't read the catalogue\|Couldn't read the shows" "$out/connector.log"; then
    echo "The connector couldn't read the Internet Archive:"; grep "Couldn't read the" "$out/connector.log"; exit 2
  fi
  if [ "$waited" -ge "$WAIT_SECONDS" ]; then echo "Its first reads took over $WAIT_SECONDS s"; tail -n 30 "$out/connector.log"; exit 2; fi
  sleep 2; waited=$((waited + 2))
done

code="$(curl -fsS "http://127.0.0.1:$PORT/" | sed -n 's/.*data-code="\([0-9]\{6\}\)".*/\1/p' | head -n 1)"
[ -n "$code" ] || { echo "Its page shows no pairing code"; exit 2; }

java -jar "$work/protocol/kit/build/libs/couchdog-conformance.jar" \
  --address "http://127.0.0.1:$PORT" --code "$code" --ci --json "$out/report.json"
