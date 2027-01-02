#!/bin/sh
# Installs the Internet Archive connector for Couchdog on this Mac, or updates it:
#   curl -fsSL https://github.com/couchdog-tv/couchdog-archive/releases/latest/download/install.sh | sh
# It downloads the newest release's Mac package from GitHub, checks that it's the one this project signed, and runs the
# installer in it (mac/package/install.sh), as whoever runs this: no sudo, nothing outside their own Library. Safe to run
# again. Each release carries this file, so the command is always the newest release's.
#
# To uninstall it, keeping its data:   … | sh -s -- uninstall
# To delete its data too:              … | sh -s -- uninstall --data
set -eu

fail() { echo "$1" >&2; exit 1; }
fetch() { curl -q -fL --proto "=https" --retry 3 "$@"; }
field() { plutil -extract "$1" raw -o - list.json 2> /dev/null; }

# All in a function, so a download of this cut short runs none of it.
main() {
    readme=https://github.com/couchdog-tv/couchdog-archive#installing-it
    [ "$(uname -s)" = Darwin ] || fail "This installs the Internet Archive connector on a Mac. For other computers: $readme"
    # macOS's own programs, never another by the same name first on the PATH of whoever runs this.
    PATH=/usr/bin:/bin:/usr/sbin:/sbin
    export PATH
    [ "$(id -u)" != 0 ] || fail "Run this again without sudo."

    # What's installed uninstalls itself. Without it (its folder deleted by hand, or uninstalled before), what's left goes.
    if [ $# -gt 0 ]; then
        case "$*" in uninstall | 'uninstall --data') ;; *) fail "Can't do \"$*\". Add nothing to install it, or: uninstall [--data]" ;; esac
        shift
        data="$HOME/Library/Application Support/Couchdog Internet Archive"
        # Beside the program, what an install cut short was putting in or taking out.
        for program in program program.old program.new; do
            [ ! -x "$data/$program/uninstall.sh" ] || exec "$data/$program/uninstall.sh" "$@"
        done
        left=''
        agent="$HOME/Library/LaunchAgents/tv.couchdog.archive.plist"
        service=gui/$(id -u)/tv.couchdog.archive
        loaded() { launchctl print "$service" > /dev/null 2>&1; }
        if [ -e "$agent" ] || loaded; then
            left=true
            launchctl bootout "$service" 2> /dev/null || true
            waited=0
            while loaded; do
                [ $waited -lt 60 ] || fail "Couldn't stop the connector. Restart this Mac, then try again."
                sleep 1
                waited=$((waited + 1))
            done
            rm -f "$agent"
        fi
        if [ -d "$data" ] && [ "${1:-}" = --data ]; then
            rm -rf "$data"
            echo "The Internet Archive connector and its data are deleted. Your movies and shows weren't touched."
        elif [ -d "$data" ]; then
            echo "The Internet Archive connector is uninstalled. Your movies and shows weren't touched."
            echo "Its data is still in $data."
            echo "To delete it too, run the same command with --data at the end."
        elif [ -n "$left" ]; then
            echo "The Internet Archive connector is uninstalled."
        else
            fail "The Internet Archive connector isn't installed for $(id -un) on this Mac."
        fi
        return 0
    fi

    [ "$(sysctl -n hw.optional.arm64 2> /dev/null || echo 0)" = 1 ] ||
        fail "The Internet Archive connector needs a Mac with Apple silicon (M1 or newer). For other computers: $readme"
    [ "$(sw_vers -productVersion | cut -d. -f1)" -ge 13 ] ||
        fail "The Internet Archive connector needs macOS 13 or newer. To update, go to System Preferences > Software Update."

    github=https://github.com
    work=$(mktemp -d)
    trap 'rm -rf "$work"' EXIT
    cd "$work"

    fetch -sS -o list.json "$github/couchdog-tv/couchdog-archive/releases/latest/download/couchdog-archive.json" ||
        fail "Couldn't reach GitHub. Check this Mac's connection and try again."
    version=$(field versionName) || fail "Couldn't read the newest release. Try again."
    path=$(field mac.path) || fail "Version $version isn't available for Mac. See $readme"

    if [ ! -e "$HOME/Library/Application Support/Couchdog Internet Archive/program" ]; then
        echo "The Internet Archive connector adds free movies and shows from the Internet Archive to Couchdog. It isn't made by the Internet Archive."
        echo
        echo "If you've added Internet Archive from couchdog.tv in Couchdog, you don't need this. It's for people who want to run it themselves, on the Mac that runs Couchdog."
        echo
    fi
    echo "Downloading the Internet Archive connector $version"
    fetch -# -o package.tar.gz "$github$path" || fail "Couldn't download it. Check this Mac's connection and try again."

    # The key this project signs its releases with (launcher/update-key.pem), whose private half only its release workflow has.
    cat > key.pem << 'KEY'
-----BEGIN PUBLIC KEY-----
MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAohe1vRFnKhx44kLdzyUI
k3g0cEYlM1id3UIdWEnm52O/ss/mtO/p+DD1APCdnY5XenceIXYV67SxWTqu65nB
/6s2YUSioJjamn3wZszg24bCF4NmU33Ph7iZzT5KitsAEkjMslJv+TMH1zeQaVFp
mrCfKnRTc7+F5qHx3FAxAnF8oinhREGi/KbaDFf6QgIjQaL1wtH4vYfLO8Z/BFh4
EXmmxp21jCrj/3wJT3JBipvhfjGn8astZ2V8ru1ZBCV7jelzNH/U7nEm5BkGZQ6r
U/KFleLmut1Pw5/r+EOe3psu+xUei5UF2P33SNTTPkWcRlBtmWbdMhG10aDb1+Hi
rEnVCwtXDFJD4bDhms/pmhWu88G/lzNDdElLuYLDI07E9uW0rUGd1SDXOiI5W0rg
Vjpfj5odE2JsLJdYBt38J01wy3Xu1WloKvP8NW3hq/WCx3zQHWIr4QK6reI/F1Ab
9zAdp1e48nE5EcahMKhLi9cWpeYGsIACmr8F/O6AqicnAgMBAAE=
-----END PUBLIC KEY-----
KEY
    field mac.signature | openssl base64 -d -A > signature || fail "Couldn't check the download. Try again."
    [ "$(shasum -a 256 package.tar.gz | cut -d' ' -f1)" = "$(field mac.sha256)" ] &&
        openssl dgst -sha256 -verify key.pem -signature signature package.tar.gz > /dev/null 2>&1 ||
        fail "Couldn't install the Internet Archive connector. The download isn't the one this project published. Try again."

    tar -xzf package.tar.gz --no-same-owner
    ./couchdog-archive/install.sh < /dev/null
}

main "$@"
