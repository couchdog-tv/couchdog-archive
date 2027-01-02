#!/bin/sh
# Uninstalls the Internet Archive connector from this Mac, as whoever installed it: the program, the versions it updated
# itself to, its log and its launch agent. People run it as `install.sh uninstall` (mac/install.sh). What it keeps (its
# pairings, its titles' ids) stays for a later install, unless --data says to delete it too.
set -eu
# macOS's own programs, never another by the same name first on the PATH of whoever runs this.
PATH=/usr/bin:/bin:/usr/sbin:/sbin
export PATH

label=tv.couchdog.archive
service=gui/$(id -u)/$label
data="$HOME/Library/Application Support/Couchdog Internet Archive"

fail() { echo "$1" >&2; exit 1; }
loaded() { launchctl print "$service" > /dev/null 2>&1; }

case ${1:-} in '' | --data) ;; *) fail "Can't uninstall with \"$1\". Add nothing to keep its data, or: --data" ;; esac
[ "$(id -u)" != 0 ] || fail "Couldn't uninstall the connector. Uninstall it again without sudo."

if loaded; then
    launchctl bootout "$service" 2> /dev/null || true
    waited=0
    while loaded; do
        [ $waited -lt 60 ] || fail "Couldn't stop the connector. Restart this Mac, then try again."
        sleep 1
        waited=$((waited + 1))
    done
fi
rm -f "$HOME/Library/LaunchAgents/$label.plist"

if [ "${1:-}" = --data ]; then
    rm -rf "$data"
    echo "The Internet Archive connector and its data are deleted. Your movies and shows weren't touched."
else
    rm -rf "$data/program" "$data/program.new" "$data/program.old" "$data/launcher" "$data/logs"
    echo "The Internet Archive connector is uninstalled. Your movies and shows weren't touched."
    echo "Its data is still in $data."
    echo "To delete it too, run the same command with --data at the end."
fi
# They may have set it for the connector, and it lets in anyone who walks up.
if [ -n "$(defaults read /Library/Preferences/com.apple.loginwindow autoLoginUser 2> /dev/null)" ]; then
    echo
    echo "This Mac still signs in automatically. To have it ask for a password again, go to System Settings > Users & Groups."
    echo "Next to \"Automatically log in as\", choose Off."
fi
