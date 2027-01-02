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
        bundle=$(printf ',"linux":{"path":"/%s.tar.gz","size":%s,"sha256":"%s","signature":"%s","minRuntime":1,"minMacRuntime":1}' \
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

echo "== Refused on a Mac it can't run on, saying why"
# refused <what it asks the Mac> <a stand-in for the answer> <what it says>
refused() {
    sed "s/$1/$2/" "$work/install.sh" > "$work/elsewhere.sh"
    ! cmp -s "$work/install.sh" "$work/elsewhere.sh" || fail "nothing stands in for $1"
    if said=$(sh "$work/elsewhere.sh" 2>&1); then fail "installed where it can't run: $2"; fi
    has "$said" "$3" || fail "it doesn't say why it can't be installed: $said"
}
refused 'sysctl -n hw.optional.arm64' 'echo 0' 'needs a Mac with Apple silicon'
refused 'sw_vers -productVersion' 'echo 12.7.6' 'needs macOS 13 or newer'
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "changed a Mac it can't run on"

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

# changed <file in the package> <a sed expression>: the package with that file changed; whole_again puts it back.
changed() {
    cp -p "$unpacked/$1" "$work/whole"
    sed -i '' -e "$2" "$unpacked/$1"
    ! cmp -s "$work/whole" "$unpacked/$1" || fail "$2 changes nothing in $1"
    pack
    list "$(signature "$work/site/package.tar.gz")"
}
whole_again() { cp -p "$work/whole" "$unpacked/$1"; pack; list "$(signature "$work/site/package.tar.gz")"; }

echo "== A first one that never answers leaves nothing for launchd to go on starting"
changed app/run.sh 's/^exec java .*/exit 1/'
if said=$(as_whoever 2>&1); then fail "installed one that never answers"; fi
has "$said" "so it isn't installed. Its log: $data/logs/connector.log" || fail "it doesn't say it isn't installed: $said"
[ ! -e "$program" ] && [ ! -e "$plist" ] || fail "one that never answered is still there"
if launchctl print "$service" > /dev/null 2>&1; then fail "launchd still starts one that never answered"; fi
whole_again app/run.sh

echo "== Installed, over what one stopped half way left"
mkdir -p "$program.new/app"
said=$(as_whoever) || fail "it didn't install: $said"
echo "$said"
has "$said" "It isn't made by the Internet Archive." || fail "the installer doesn't say who made it"
has "$said" "If you've added Internet Archive from couchdog.tv in Couchdog, you don't need this." || fail "the installer doesn't say who it's for"
has "$said" "The Internet Archive connector is running." || fail "the installer doesn't say it's running"
has "$said" "Enter the code from http://localhost:8810, then choose Connect." || fail "the installer doesn't say how to pair it"
has "$(healthy)" "\"versionCode\":$code}" || fail "it isn't version $code"
pid=$(connector_pid) || fail "the connector isn't running"
has "$(lsof -a -p "$pid" -d txt -Fn)" "$program/java/" || fail "it doesn't run on its own Java"
listening=$(lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN -Fn | sed -n 's/^n//p')
[ "$listening" = 127.0.0.1:8810 ] || fail "it listens on more than this Mac: $listening"
[ "$(stat -f '%Su %Lp' "$data")" = "$(id -un) 700" ] || fail "its data folder isn't theirs alone: $(stat -f '%Su %Lp' "$data")"
[ ! -e "$program.new" ] || fail "what was left half way is still there"

echo "== Paired, as Couchdog does"
# pair <a Couchdog's name>: its token.
pair() {
    local pairing_code paired
    pairing_code=$(curl -fsS "$at/" | sed -n 's/.*data-code="\([0-9]\{6\}\)".*/\1/p')
    [ -n "$pairing_code" ] || fail "its page shows no pairing code"
    paired=$(curl -fsS -H 'Content-Type: application/json' "$at/couchdog/pair" -d '{"code":"'"$pairing_code"'",
        "couchdog":{"instance":"'"$1"'","address":"http://localhost:8787"},"eventsToken":"'"$(openssl rand -hex 32)"'",
        "sources":[{"key":"films","sourceId":"archive"}],"space":{"kind":"library","roots":["/movies"]}}') || fail "it can't be paired"
    plutil -extract token raw -o - - <<< "$paired"
}
token=$(pair install-test)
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
! has "$said" "you don't need this" || fail "installing again says who it's for"
! has "$said" "Enter the code" || fail "the installer asks to pair what's paired"

# still_there <what it said>: the one from before runs again, with its data, and nothing else is left.
still_there() {
    has "$1" "Couldn't start the new version. The one you had is running again." || fail "it doesn't say the one before is back: $1"
    back_in_place
}
back_in_place() {
    runs "$newer" && knows_it || fail "the one before isn't running with its pairing"
    [ ! -e "$program.old" ] && [ ! -e "$program.new" ] && [ ! -e "$program/$label.plist" ] && [ ! -e "$program/the-new-one" ] ||
        fail "one that couldn't start left something"
}
echo "== A newer one that starts and ends puts the one there back"
cp -Rp "$unpacked/app" "$work/app"
bundle $((code + 3))
rm -rf "$unpacked/app"
cp -R "$work/bundle" "$unpacked/app"
touch "$unpacked/app/the-new-one"
changed app/run.sh 's/^exec java .*/exit 1/'
if said=$(as_whoever 2>&1); then fail "installed one that starts and ends"; fi
still_there "$said"
[ ! -e "$program/app/the-new-one" ] || fail "the new one is still there"
whole_again app/run.sh

echo "== So does one that runs, changes the data, and never says it's the new version"
# Newer by its bundle.info alone: it reads and writes the data as itself, and a pairing with it is one the other reads.
changed app/bundle.info "s/^code=.*/code=$((code + 4))/"
mv "$unpacked/install.sh" "$work/install-whole.sh"
sed -e 's/^limit=240/limit=25/' -e 's/^patience=30/patience=0/' "$work/install-whole.sh" > "$unpacked/install.sh"
[ "$(diff "$work/install-whole.sh" "$unpacked/install.sh" | grep -c '^>')" = 2 ] || fail "the test's installer waits as long as the real one"
chmod 755 "$unpacked/install.sh"
pack
list "$(signature "$work/site/package.tar.gz")"
as_whoever > "$work/said" 2>&1 &
installing=$!
within 60 runs $((code + 3)) || fail "the new one doesn't run"
new_token=$(pair install-test-2)
if wait "$installing"; then fail "installed one that isn't the version it says"; fi
still_there "$(cat "$work/said")"
token=$new_token knows_it || fail "the one before can't read what the new one wrote"

# One that takes connections and never answers, and takes a few seconds to stop.
cat > "$work/silent.py" << 'SILENT'
import signal, socket, sys, time
def stop(*_):
    time.sleep(5)
    sys.exit(0)
signal.signal(signal.SIGTERM, stop)
listening = socket.create_server(("127.0.0.1", 8810))
while True:
    time.sleep(1)
SILENT
changed app/run.sh "s|^exec java .*|exec $(command -v python3) $work/silent.py|"
says() { grep -qF "$1" "$work/said"; }
# The installer in the package, which mac/install.sh runs.
installer() { pgrep -o -f '^/bin/sh \./couchdog-archive/install\.sh'; }
# installing_silent: starts installing that one, in the background.
installing_silent() {
    : > "$work/said"
    as_whoever > "$work/said" 2>&1 &
    installing=$!
    within 90 says "Starting the Internet Archive connector" || fail "it didn't come to start the new one: $(cat "$work/said")"
}
ended() { ! kill -0 "$installing" 2> /dev/null; }

echo "== So does one that takes connections and never answers, in the time it says, over what a power cut left"
# It works, so it's the one to keep, whatever was left from before it.
cp -Rp "$program" "$program.old"
cp "$plist" "$program.old/"
touch "$program.old/from-before"
installing_silent
began=$(date +%s)
within 90 says "Couldn't start the new version. Putting back the one you had." || fail "it doesn't say it's putting the one before back: $(cat "$work/said")"
took=$(($(date +%s) - began))
[ $took -ge 20 ] && [ $took -le 40 ] || fail "it waited $took seconds for the new one, not 25"
# Stopped while it does: it goes on.
kill -TERM "$(installer)"
if wait "$installing"; then fail "installed one that never answers"; fi
still_there "$(cat "$work/said")"
says "Still starting the one you had." || fail "it doesn't say it's still starting the one before"
[ ! -e "$program/from-before" ] || fail "it threw away the one that works for an older one"

echo "== Stopped, then stopped again while it puts the one there back"
installing_silent
kill -TERM "$(installer)"
within 30 says "Putting back the one you had." || fail "stopped, it doesn't say it's putting the one before back: $(cat "$work/said")"
for signal in TERM HUP TERM; do
    sleep 1
    kill "-$signal" "$(installer)" || fail "stopping it again ended it half way"
done
within 60 ended || fail "it doesn't end"
within 60 runs "$newer" || fail "stopped twice, the one before isn't running"
back_in_place

echo "== Where the one a power cut left doesn't start, the one from before it is kept"
cp -Rp "$program" "$program.old"
cp "$plist" "$program.old/"
touch "$program.old/from-before"
printf '#!/bin/sh\nexit 1\n' > "$program/Couchdog Internet Archive"
launchctl kickstart -k "$service"
# Another connector on its port doesn't pass for it: refused, with both still there for the next install.
port_free() { ! nc -z 127.0.0.1 8810 2> /dev/null; }
within 30 port_free || fail "the one that doesn't start still has its port"
printf '{"app":"couchdog-archive","versionCode":999999}' > "$work/site/health"
python3 -m http.server 8810 --bind 127.0.0.1 --directory "$work/site" > /dev/null 2>&1 &
other=$!
within 20 runs 999999 || fail "nothing stands in for another connector on port 8810"
if said=$(as_whoever 2>&1); then fail "installed beside another connector"; fi
has "$said" "Another Internet Archive connector is already running" || fail "it doesn't say another is running: $said"
[ -e "$program.old/from-before" ] && [ -e "$program" ] || fail "another connector's answer passed for the one that doesn't start"
kill "$other"
wait "$other" 2> /dev/null || true
other=''
rm "$work/site/health"
if said=$(as_whoever 2>&1); then fail "installed one that never answers"; fi
still_there "$said"
[ -e "$program/from-before" ] || fail "it kept the one that doesn't start"
rm "$program/from-before"
whole_again app/run.sh
mv "$work/install-whole.sh" "$unpacked/install.sh"
rm -rf "$unpacked/app"
mv "$work/app" "$unpacked/app"
pack
list "$(signature "$work/site/package.tar.gz")"

echo "== Installed over what a power cut left"
cp -Rp "$program" "$program.old"
as_whoever > /dev/null || fail "it didn't install over one cut short"
knows_it && [ ! -e "$program.old" ] || fail "installing over one cut short left something"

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
still_there "$said"
mv "$work/$label.plist" "$unpacked/"
pack
list "$(signature "$work/site/package.tar.gz")"

echo "== Uninstalled, keeping its data"
# With automatic login on, whoever set it for the connector is told it stays on.
changed uninstall.sh 's/defaults read [^ ]* autoLoginUser/echo someone/'
said=$(sh "$work/install.sh" uninstall)
echo "$said"
has "$said" "Your movies and shows weren't touched." || fail "uninstalling doesn't say what wasn't touched: $said"
has "$said" "This Mac still signs in automatically." || fail "uninstalling doesn't say automatic login stays on: $said"
if launchctl print "$service" > /dev/null 2>&1 || connector_pid > /dev/null; then fail "it's still running"; fi
for path in "$program" "$plist" "$data/launcher" "$data/logs"; do [ ! -e "$path" ] || fail "$path is still there"; done
[ -f "$data/pairings.json" ] || fail "uninstalling lost its data"
has "$(sh "$work/install.sh" uninstall)" "Its data is still in $data" || fail "uninstalling again doesn't say where its data is"
cp -Rp "$data" "$work/data"
sh "$work/install.sh" uninstall --data
[ ! -e "$data" ] || fail "uninstalling again with --data kept its data"
if sh "$work/install.sh" uninstall 2> /dev/null; then fail "uninstalling with nothing left doesn't say so"; fi
mv "$work/data" "$data"

echo "== Installed over the data it left, then all of it deleted"
sh < "$work/install.sh" > /dev/null
knows_it || fail "installing over its data lost its pairing"
# As a power cut leaves it, between the program going and the new one coming.
mv "$program" "$program.old"
sh "$work/install.sh" uninstall --data
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "its data is still there"

echo "== Uninstalled once its folder was deleted by hand"
sh < "$work/install.sh" > /dev/null
# It still runs, and may write a file there as the folder goes.
within 20 rm -rf "$data" 2> /dev/null || fail "its folder can't be deleted by hand"
sh "$work/install.sh" uninstall
[ ! -e "$plist" ] || fail "its launch agent is still there"
if launchctl print "$service" > /dev/null 2>&1; then fail "launchd still starts it"; fi
echo "PASSED"
