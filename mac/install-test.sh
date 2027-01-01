#!/bin/bash
# Installs the connector on this Mac as mac/install.sh would, from the package given, then checks what it does there:
# its folders, a crash, an update it takes itself and one it goes back from, an install over itself, ones that fail, and
# both ways of uninstalling. Everything it installs is in a home folder of its own, whose name has what a path may (a
# space, an &); only launchd's service has the connector's own name and port, so it refuses a Mac where that's running. The
# address it downloads from and the key it checks with are the test's own. It needs someone signed in at the Mac.
#
#   mac/install-test.sh build/couchdog-archive-mac-arm64-<version>.tar.gz
set -euo pipefail

package=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
here=$(cd "$(dirname "$0")" && pwd)
label=tv.couchdog.archive
service=gui/$(id -u)/$label
at=http://127.0.0.1:8810
releases=http://127.0.0.1:8799
fail() { echo "FAILED: $1" >&2; exit 1; }
healthy() { curl -fsS --max-time 5 "$at/health" 2> /dev/null; }
# Whether $1 has $2 in it, whole output first: grep -q leaves a pipe early, which pipefail counts as a failure.
has() { [[ $1 == *"$2"* ]]; }
# Waits up to $1 seconds for the rest to succeed.
within() { local left=$1; shift; until "$@"; do [ "$left" -gt 0 ] || return 1; left=$((left - 1)); sleep 1; done; }

if launchctl print "$service" > /dev/null 2>&1; then echo "The connector is on this Mac already" >&2; exit 2; fi

# Its whole path, as processes say it (/var is a link).
work=$(cd "$(mktemp -d)" && pwd -P)
export HOME="$work/a home & <more>"
mkdir "$HOME"
data="$HOME/Library/Application Support/Couchdog Internet Archive"
program="$data/program"
plist="$HOME/Library/LaunchAgents/$label.plist"
connector_pid() { pgrep -f '^java -cp lib/.* app.couchdog.archive.MainKt$'; }

served='' other=''
cleanup() {
    status=$?
    if [ $status -ne 0 ] && [ -f "$data/logs/connector.log" ]; then
        echo "== What it logged"
        grep -v 'Pairing code' "$data/logs/connector.log" | tail -n 60 || true
    fi
    launchctl unsetenv LAUNCHER_RELEASES || true
    for one in $served $other; do kill "$one" 2> /dev/null || true; done
    [ ! -x "$program/uninstall.sh" ] || "$program/uninstall.sh" --data || true
    rm -rf "$work"
}
trap cleanup EXIT

# A release of the test's own: its list, and its package, whose key for updates is the test's too.
mkdir "$work/site" "$work/unpacked"
openssl genrsa -out "$work/private.pem" 3072 2> /dev/null
openssl rsa -in "$work/private.pem" -pubout -out "$work/key.pem" 2> /dev/null
tar -xzf "$package" -C "$work/unpacked"
unpacked="$work/unpacked/couchdog-archive"
cmp -s "$unpacked/update-key.pem" "$here/../launcher/update-key.pem" || fail "the package's key isn't this project's"
cp "$work/key.pem" "$unpacked/update-key.pem"
code=$(sed -n 's/^code=//p' "$unpacked/app/bundle.info")
pack() { tar -czf "$work/site/package.tar.gz" -C "$work/unpacked" couchdog-archive; }
signature() { openssl dgst -sha256 -sign "$work/private.pem" "$1" | openssl base64 -A; }
sum() { shasum -a 256 "$1" | cut -d' ' -f1; }
# list <the package's signature> [<the code of a bundle to update to>]
list() {
    bundle=''
    if [ -n "${2:-}" ]; then
        bundle=$(printf ',"linux":{"path":"/%s.tar.gz","size":%s,"sha256":"%s","signature":"%s","minRuntime":1}' \
            "$2" "$(stat -f %z "$work/site/$2.tar.gz")" "$(sum "$work/site/$2.tar.gz")" "$(signature "$work/site/$2.tar.gz")")
    fi
    mkdir -p "$work/site/couchdog-tv/couchdog-archive/releases/latest/download"
    printf '{"versionCode":%s,"versionName":"0.1.%s","mac":{"path":"/package.tar.gz","sha256":"%s","signature":"%s"}%s}' \
        "${2:-$code}" "${2:-$code}" "$(sum "$work/site/package.tar.gz")" "$1" "$bundle" \
        > "$work/site/couchdog-tv/couchdog-archive/releases/latest/download/couchdog-archive.json"
}
pack
python3 -m http.server 8799 --bind 127.0.0.1 --directory "$work/site" > /dev/null 2>&1 &
served=$!
awk -v key="$work/key.pem" '
    /^-----BEGIN PUBLIC KEY-----$/ { while ((getline line < key) > 0) print line; skipping = 1 }
    !skipping { print }
    /^-----END PUBLIC KEY-----$/ { skipping = 0 }
' "$here/install.sh" | sed -e "s|^\( *github\)=.*|\1=$releases|" -e 's|"=https"|"=http"|' > "$work/install.sh"
grep -q "^ *github=$releases" "$work/install.sh" && ! grep -qF "$(sed -n 2p "$here/../launcher/update-key.pem")" "$work/install.sh" ||
    fail "the test's copy of install.sh isn't its own"
within 20 curl -fsS -o /dev/null "$releases/" 2> /dev/null || fail "nothing serves the test's release on port 8799"
# The connector reads the test's releases, never the real ones.
launchctl setenv LAUNCHER_RELEASES "$releases/couchdog-tv/couchdog-archive/releases/latest/download/couchdog-archive.json"

# Whoever installs it may have other programs by macOS's names first on their PATH (GNU's, from Homebrew), and a umask of
# their own.
mkdir "$work/bin"
for name in stat openssl tar shasum curl awk sed java; do printf '#!/bin/sh\necho "%s of the test, not macOS'"'"'s" >&2\nexit 1\n' "$name" > "$work/bin/$name"; done
chmod +x "$work/bin/"*
as_whoever() { (umask 077 && PATH="$work/bin:$PATH" sh < "$work/install.sh"); }

echo "== One whose signature isn't the key's is refused, and nothing changes"
list "$(openssl rand -base64 384 | tr -d '\n')"
if said=$(as_whoever 2>&1); then fail "installed one that isn't signed"; fi
has "$said" "isn't the one this project published" || fail "it doesn't say why: $said"
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "changed the Mac for one that isn't signed"
has "$(sh "$work/install.sh" uninstall 2>&1 || true)" "isn't installed" || fail "uninstalling with none installed doesn't say so"

echo "== Refused with sudo, and where it can't go, saying why"
list "$(signature "$work/site/package.tar.gz")"
if sudo -n true 2> /dev/null; then
    if said=$(sudo -n sh "$work/install.sh" 2>&1); then fail "installed with sudo"; fi
    has "$said" "without sudo" || fail "it doesn't say to leave sudo out: $said"
else echo "(no sudo here without a password: not tried)"; fi
mkdir -p "$HOME/Library/LaunchAgents"
chmod 555 "$HOME/Library/LaunchAgents"
if said=$(as_whoever 2>&1); then fail "installed with nowhere to put its launch agent"; fi
has "$said" "Can't write in $HOME/Library/LaunchAgents." || fail "it doesn't say which folder it can't write in: $said"
chmod 755 "$HOME/Library/LaunchAgents"
printf '{"app":"couchdog-archive","versionCode":1}' > "$work/site/health"
python3 -m http.server 8810 --bind 127.0.0.1 --directory "$work/site" > /dev/null 2>&1 &
other=$!
within 20 healthy > /dev/null || fail "nothing stands in for another connector on port 8810"
if said=$(as_whoever 2>&1); then fail "installed beside another connector"; fi
has "$said" "Another Internet Archive connector is already running" || fail "it doesn't say another is running: $said"
rm "$work/site/health"
if said=$(as_whoever 2>&1); then fail "installed with its port taken"; fi
has "$said" "using port 8810" || fail "it doesn't say its port is taken: $said"
kill "$other"
wait "$other" 2> /dev/null || true
other=''
[ ! -e "$program" ] && [ ! -e "$program.new" ] && [ ! -e "$plist" ] || fail "an install that was refused left something"

echo "== Installed, over what one stopped half way left"
mkdir -p "$program.new/app"
said=$(as_whoever) || fail "it didn't install: $said"
echo "$said"
has "$said" "The Internet Archive connector is running." || fail "the installer doesn't say it's running"
has "$said" "Enter the code from http://localhost:8810" || fail "the installer doesn't say how to pair it"
has "$(healthy)" "\"versionCode\":$code}" || fail "it isn't version $code"
pid=$(connector_pid) || fail "the connector isn't running"
has "$(lsof -a -p "$pid" -d txt -Fn)" "$program/java/" || fail "it doesn't run on its own Java"
listening=$(lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN -Fn | sed -n 's/^n//p')
[ "$listening" = 127.0.0.1:8810 ] || fail "it listens on more than this Mac: $listening"
[ "$(stat -f '%Su %Lp' "$data")" = "$(id -un) 700" ] || fail "its data folder isn't theirs alone: $(stat -f '%Su %Lp' "$data")"
[ ! -e "$program.new" ] || fail "what was left half way is still there"

echo "== Paired, as Couchdog does"
pairing_code=$(curl -fsS "$at/" | sed -n 's/.*data-code="\([0-9]\{6\}\)".*/\1/p')
[ -n "$pairing_code" ] || fail "its page shows no pairing code"
paired=$(curl -fsS -H 'Content-Type: application/json' "$at/couchdog/pair" -d '{"code":"'"$pairing_code"'",
    "couchdog":{"instance":"install-test","address":"http://localhost:8787"},"eventsToken":"'"$(openssl rand -hex 32)"'",
    "sources":[{"key":"films","sourceId":"archive"}],"space":{"kind":"library","roots":["/movies"]}}') ||
    fail "it can't be paired"
token=$(plutil -extract token raw -o - - <<< "$paired")
# Its update, as Couchdog asks: $1 is the method.
update() { curl -sS --max-time 20 -X "$1" -H "Authorization: Bearer $token" "$at/couchdog/v1/update"; }
knows_it() { [ "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $token" "$at/couchdog/v1/update")" = 200 ]; }
knows_it || fail "it doesn't take the token it gave"
[ "$(stat -f %Lp "$data/pairings.json")" = 600 ] || fail "others may read its pairings"

echo "== Ended, it starts again"
kill -9 "$pid"
again() { now=$(connector_pid || true); [ -n "$now" ] && [ "$now" != "$pid" ] && healthy > /dev/null; }
within 60 again || fail "it didn't start again"
knows_it || fail "it forgot its pairing"

# bundle <code>: an update to it, signed with the test's key: what's installed, saying it's that version.
bundle() {
    rm -rf "$work/bundle"
    cp -R "$unpacked/app" "$work/bundle"
    sed -i '' -e "s/^code=.*/code=$1/" -e "s/^version=.*/version=0.1.$1/" "$work/bundle/bundle.info"
    printf 'version=0.1.%s\ncode=%s\n' "$1" "$1" > "$work/couchdog-archive.properties"
    (cd "$work" && zip -q "$(ls "$work/bundle/lib/"couchdog-archive-*.jar)" couchdog-archive.properties)
}
pack_bundle() { tar -czf "$work/site/$1.tar.gz" -C "$work/bundle" bundle.info run.sh lib; }
ready() { has "$(update GET)" '"ready"'; }
runs() { has "$(healthy || true)" "\"versionCode\":$1}"; }
outcome() { grep -qx "result=$1" "$data/launcher/outcome" 2> /dev/null && grep -qx "version=0.1.$2" "$data/launcher/outcome"; }

echo "== Updates itself when Couchdog says"
newer=$((code + 1)) broken=$((code + 2))
bundle "$newer"
pack_bundle "$newer"
list "$(signature "$work/site/package.tar.gz")" "$newer"
update POST > /dev/null
within 60 ready || fail "it didn't get its update: $(update GET)"
update POST > /dev/null
within 90 runs "$newer" || fail "it didn't switch to its update"
within 30 outcome installed "$newer" || fail "the launcher didn't keep the update: $(cat "$data/launcher/outcome")"
knows_it || fail "the update lost its pairing"

echo "== Goes back from one that doesn't start"
bundle "$broken"
printf '#!/bin/sh\nexit 1\n' > "$work/bundle/run.sh"
pack_bundle "$broken"
list "$(signature "$work/site/package.tar.gz")" "$broken"
update POST > /dev/null
within 60 ready || fail "it didn't get the one that doesn't start: $(update GET)"
update POST > /dev/null
within 90 outcome rolled-back "$broken" || fail "the launcher didn't go back"
within 60 runs "$newer" || fail "the one before isn't running"

echo "== Installed again over itself, keeping what it kept"
list "$(signature "$work/site/package.tar.gz")"
said=$(as_whoever)
knows_it || fail "installing again lost its pairing"
runs "$newer" || fail "installing an older one over a newer one went back to it"
! has "$said" "Enter the code" || fail "the installer asks to pair what's paired"

echo "== One that fails part way leaves the one there running"
pid=$(connector_pid)
mv "$unpacked/uninstall.sh" "$work/"
pack
list "$(signature "$work/site/package.tar.gz")"
if as_whoever > /dev/null 2>&1; then fail "installed a package with a file missing"; fi
[ "$(connector_pid)" = "$pid" ] && healthy > /dev/null || fail "it isn't running after an install that failed"
[ ! -e "$program.new" ] && [ -x "$program/uninstall.sh" ] || fail "an install that failed changed the program"

echo "== One macOS won't start puts the one there back"
mv "$work/uninstall.sh" "$unpacked/"
mv "$unpacked/$label.plist" "$work/"
echo 'not a launch agent' > "$unpacked/$label.plist"
pack
list "$(signature "$work/site/package.tar.gz")"
if said=$(as_whoever 2>&1); then fail "installed one that can't start"; fi
has "$said" "Couldn't start the connector." || fail "it doesn't say it can't start: $said"
within 60 knows_it || fail "the one there isn't running after one that couldn't start"
[ ! -e "$program.old" ] && [ ! -e "$program.new" ] && [ ! -e "$program/$label.plist" ] || fail "one that couldn't start left something"
mv "$work/$label.plist" "$unpacked/"
pack
list "$(signature "$work/site/package.tar.gz")"

echo "== Uninstalled, keeping its data"
sh "$work/install.sh" uninstall
if launchctl print "$service" > /dev/null 2>&1 || connector_pid > /dev/null; then fail "it's still running"; fi
for path in "$program" "$plist" "$data/launcher" "$data/logs"; do [ ! -e "$path" ] || fail "$path is still there"; done
[ -f "$data/pairings.json" ] || fail "uninstalling lost its data"
has "$(sh "$work/install.sh" uninstall --data 2>&1 || true)" "rm -rf '$data'" || fail "uninstalling again doesn't say how to delete its data"

echo "== Installed over the data it left, then all of it deleted"
sh < "$work/install.sh" > /dev/null
knows_it || fail "installing over its data lost its pairing"
# As a power cut leaves it, between the program going and the new one coming.
mv "$program" "$program.old"
sh "$work/install.sh" uninstall --data
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "its data is still there"
echo "PASSED"
