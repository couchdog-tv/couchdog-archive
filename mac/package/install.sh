#!/bin/sh
# Installs the Internet Archive connector for whoever runs this on their Mac, or updates it, from the unpacked package
# this is in (mac/build-package.sh). mac/install.sh downloads and checks the package, then runs this: as themselves, never
# with sudo, and safe to run again. All of it is in ~/Library: "Application Support/Couchdog Internet Archive" (its data,
# theirs alone, with the program in program/) and the launch agent. What it keeps (its pairings, its titles' ids) is never
# changed.
set -eu
# macOS's own programs, never another by the same name first on the PATH of whoever runs this.
PATH=/usr/bin:/bin:/usr/sbin:/sbin
export PATH

label=tv.couchdog.archive
session=gui/$(id -u)
data="$HOME/Library/Application Support/Couchdog Internet Archive"
program="$data/program"
agents="$HOME/Library/LaunchAgents"
plist="$agents/$label.plist"
page=http://localhost:8810
from=$(cd "$(dirname "$0")" && pwd)

fail() { echo "$1" >&2; exit 1; }
loaded() { launchctl print "$session/$label" > /dev/null 2>&1; }
health() { curl -q -fsS --max-time 2 http://127.0.0.1:8810/health 2> /dev/null; }

[ "$(id -u)" != 0 ] || fail "Couldn't install the connector. Install it again without sudo."
# Over ssh, with nobody signed in as them at the Mac: there's nowhere to run it.
launchctl print "$session" > /dev/null 2>&1 || fail "Couldn't install the connector. Sign in on the Mac itself, then install again."

# Another program's installer, run with sudo, can have left a LaunchAgents folder that isn't theirs.
for folder in "$data" "$data/logs" "$agents"; do
    mkdir -p "$folder" 2> /dev/null && [ -w "$folder" ] ||
        fail "Couldn't install the connector. Can't write in $folder. Check that the folder is yours and this Mac has enough free space, then try again."
done
chmod 700 "$data"

# What an install that swapped it in left behind; without a program there, it's the one to put back.
[ ! -e "$program" ] || rm -rf "$program.old"

# Whatever ends this early, the connector that was there is back in its place, and running.
put_back() {
    if [ -e "$program.old" ]; then
        rm -rf "$program"
        mv "$program.old" "$program"
        [ ! -f "$program/$label.plist" ] || mv "$program/$label.plist" "$plist"
    fi
    rm -rf "$program.new"
    [ ! -f "$plist" ] || [ ! -e "$program" ] || loaded || launchctl bootstrap "$session" "$plist" 2> /dev/null || true
}
trap put_back EXIT
trap 'exit 1' HUP INT TERM

# The program, copied beside the one there while that one still runs: this is what can fail (a full disk).
rm -rf "$program.new"
mkdir "$program.new"
cp -R "$from/Couchdog Internet Archive" "$from/app" "$from/java" "$from/relaunch.sh" "$from/relaunch.LICENSE" "$from/health.sh" \
    "$from/update-key.pem" "$from/uninstall.sh" "$program.new/" ||
    fail "Couldn't install the connector. Check that this Mac has enough free space, then try again."
# The data folder as text in a plist, and as sed takes it.
folder=$(printf '%s' "$data" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/[\\&|]/\\&/g')
sed "s|@DATA@|$folder|g" "$from/$label.plist" > "$program.new/$label.plist"

# Stopped while what it runs is replaced.
if loaded; then
    launchctl bootout "$session/$label" 2> /dev/null || true
    waited=0
    while loaded; do
        [ $waited -lt 60 ] || fail "Couldn't stop the connector. Restart this Mac, then install again."
        sleep 1
        waited=$((waited + 1))
    done
fi

case $(health) in
    # Started by hand or in a container, or someone else's who is signed in to this Mac too.
    *'"couchdog-archive"'*) fail "Couldn't install the connector. Another Internet Archive connector is already running on this Mac. Stop that one, then install again." ;;
esac
if nc -z -G 2 127.0.0.1 8810 2> /dev/null; then
    fail "Couldn't start the connector. Another program on this Mac is using port 8810. Quit that program, then install again."
fi

if [ -e "$program" ]; then
    # Its launch agent goes with it, to put back with it.
    [ ! -f "$plist" ] || cp "$plist" "$program/"
    mv "$program" "$program.old"
fi
mv "$program.new" "$program"
mv "$program/$label.plist" "$plist"
launchctl enable "$session/$label"
launchctl bootstrap "$session" "$plist" 2> /dev/null || fail "Couldn't start the connector. Restart this Mac, then install again."
trap - EXIT HUP INT TERM
rm -rf "$program.old"

echo "Starting the Internet Archive connector"
waited=0
# As long as the launcher gives a version on trial (its LAUNCHER_HEALTH_TIMEOUT), and the one before it a start after that.
until health > /dev/null; do
    [ $waited -lt 240 ] || fail "The connector didn't start. Its log: $data/logs/connector.log"
    sleep 1
    waited=$((waited + 1))
done

echo
echo "The Internet Archive connector is running."

# It starts when they sign in, so whatever restarts the Mac stops it until someone does. Only what this Mac doesn't do yet
# is said.
echo
echo "The connector runs while you're signed in to this Mac."
if fdesetup isactive > /dev/null 2>&1; then
    echo
    echo "After this Mac restarts, sign in to start it again."
    echo "FileVault is on, so this Mac can't sign you in automatically."
elif [ "$(defaults read /Library/Preferences/com.apple.loginwindow autoLoginUser 2> /dev/null)" != "$(id -un)" ]; then
    echo
    echo "To start it when this Mac restarts, turn on automatic login:"
    echo "  Go to System Settings > Users & Groups."
    echo "  Next to \"Automatically log in as\", choose your name."
    echo "Anyone who can get to this Mac can then use it."
fi

# Paired already, there's nothing more to do.
case $(plutil -extract pairings raw -o - "$data/pairings.json" 2> /dev/null) in '' | 0) ;; *[!0-9]*) ;; *) exit 0 ;; esac
echo
echo "To connect it to Couchdog:"
echo "  In Couchdog, go to You > This Couchdog > Sources."
echo "  Choose Internet Archive."
echo "  Enter the code from $page"

# That page, in the browser of whoever is installing it at a terminal (a script's run opens nothing), once they've read
# this: the browser covers it.
[ -t 1 ] || exit 0
echo
printf 'Press Return to see the code in your browser. '
read -r _ 2> /dev/null < /dev/tty && open "$page" || true
