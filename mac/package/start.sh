#!/bin/sh
# What the launch agent runs (tv.couchdog.archive.plist): the connector's launcher, relaunch (launcher/relaunch.sh), with
# its settings for a Mac, as the Dockerfile's are for the image. It's installed as "Couchdog Internet Archive", the name
# macOS shows under System Settings > Login Items. Everything it needs is beside it, in the data folder's program/.
set -eu
program=$(cd "$(dirname "$0")" && pwd)
data=$(dirname "$program")

# A log grown big starts afresh. launchd opened it to append, so what follows goes on from its start.
log="$data/logs/connector.log"
if [ "$(stat -f %z "$log" 2> /dev/null || echo 0)" -gt 10000000 ]; then : > "$log"; fi

# This Mac only: nothing else on the network reaches it, and the firewall never asks.
export HOST=127.0.0.1 PORT=8810 DATA_DIR="$data"
# Its own Java first: a version starts itself with `java` (the bundle's run.sh, build.gradle.kts).
export PATH="$program/java/Contents/Home/bin:/usr/bin:/bin:/usr/sbin:/sbin"
# This runtime's number, a Mac's own (build.gradle.kts, minMacRuntime): raised with a newer Java, or anything else here a
# release needs. The connector never takes a release that needs a higher one, and says to install it again. relaunch.sh
# compares only the image's number (minRuntime), which says nothing of a Mac, so here it's given one no release reaches.
export MAC_RUNTIME=1 LAUNCHER_RUNTIME=999999
# The program an install has just replaced, there until this one has answered (install.sh): until then, nothing it couldn't
# read is written.
export MAC_REPLACED="$program.old"
# The version that runs is unpacked in the data folder, as macOS deletes what sits in its temporary folder for days.
export LAUNCHER_APP=couchdog-archive LAUNCHER_HOME="$data/launcher" LAUNCHER_RUN="$data/launcher/run" \
    LAUNCHER_BUNDLED="$program/app" LAUNCHER_PUBLIC_KEY="$program/update-key.pem"
export LAUNCHER_COMMAND="sh run.sh"
# Read by a shell of its own, so the path stays a variable, whatever is in it.
export HEALTH_SCRIPT="$program/health.sh"
# shellcheck disable=SC2016
export LAUNCHER_HEALTH_CHECK='sh "$HEALTH_SCRIPT"'
exec /bin/sh "$program/relaunch.sh"
