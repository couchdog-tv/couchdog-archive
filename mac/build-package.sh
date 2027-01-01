#!/bin/bash
# Builds what installs the connector on a Mac with Apple silicon, build/couchdog-archive-mac-arm64-<version>.tar.gz: the
# built connector (build/bundle, ./gradlew bundleDir), its launcher, a Java of its own, its launch agent, and the scripts
# that install and uninstall it. mac/install.sh downloads it, checks it and runs its install.sh. Nothing in it is compiled
# here, so it's built on Linux or a Mac.
#
#   ./gradlew bundleDir && mac/build-package.sh
set -euo pipefail

# Its Java: Eclipse Temurin's own build for a Mac, as Eclipse signed it for macOS, and of the kind the image runs on (a JRE
# of the same Java, with the same modules), so a release that runs in the image runs here. People who have the connector
# get a newer one only by installing it again. To have Couchdog tell them to (a security fix, or a release that needs it),
# raise MAC_RUNTIME (mac/package/start.sh) and minMacRuntime (build.gradle.kts) together: the image's owners hear nothing.
java=https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jre_aarch64_mac_hotspot_21.0.13.1_2.tar.gz
java_sha256=848feb1906c7de79de4f8391636042193fbd46eff86e26299506c4656f62c260

cd "$(dirname "$0")/.."
fail() { echo "$1" >&2; exit 1; }
sum() { shasum -a 256 "$1" | cut -d' ' -f1; }

[ -f build/bundle/bundle.info ] && [ -f build/bundle/run.sh ] || fail "No built connector in build/bundle (./gradlew bundleDir)"
version=$(sed -n 's/^version=//p' build/bundle/bundle.info)
[ -n "$version" ] || fail "build/bundle/bundle.info names no version"

mkdir -p build/mac
jre=build/mac/jre.tar.gz
if [ ! -f "$jre" ] || [ "$(sum "$jre")" != "$java_sha256" ]; then
    curl -fsSL --proto '=https' --retry 3 -o "$jre" "$java"
    [ "$(sum "$jre")" = "$java_sha256" ] || fail "The Java at $java isn't the one pinned here"
fi

stage=build/mac/couchdog-archive
rm -rf "$stage"
mkdir -p "$stage/java"
tar -xzf "$jre" -C "$stage/java" --strip-components 1
[ -x "$stage/java/Contents/Home/bin/java" ] || fail "No Java in $java"
cp -R build/bundle "$stage/app"
cp launcher/relaunch.sh launcher/relaunch.LICENSE launcher/health.sh launcher/update-key.pem \
    mac/package/install.sh mac/package/uninstall.sh mac/package/tv.couchdog.archive.plist "$stage/"
cp mac/package/start.sh "$stage/Couchdog Internet Archive"
chmod 755 "$stage/install.sh" "$stage/uninstall.sh" "$stage/Couchdog Internet Archive"

package=build/couchdog-archive-mac-arm64-$version.tar.gz
COPYFILE_DISABLE=1 tar -czf "$package" -C build/mac couchdog-archive
echo "$package ($(($(wc -c < "$package") / 1000000)) MB)"
