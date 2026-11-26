#!/bin/sh
# Build on another machine, so Gradle's memory use doesn't take down this one.
#
#   tools/remote-build.sh assembleDebug lintDebug
#
# Copies the working tree (not build output, caches or the local toolchain) to $BUILD_HOST, runs
# ./gradlew there with the arguments given, then copies app/build/outputs and app/build/reports
# back. The remote needs its own build-env/ and local.properties; see README.md.
set -eu

host=${BUILD_HOST:-gaz@brett}
dir=${BUILD_DIR:-/home/gaz/src/resample}
root=$(cd "$(dirname "$0")/.." && pwd)

rsync -a --delete \
    --exclude=/.git/ --exclude=/build-env/ --exclude=/scratchpad/ --exclude=/local.properties \
    --exclude=build/ --exclude=.gradle/ --exclude=.kotlin/ --exclude=target/ --exclude=/promo/out/ \
    "$root/" "$host:$dir/"

status=0
ssh "$host" "cd '$dir' && . build-env/env.sh && ./gradlew --console=plain $*" || status=$?

mkdir -p "$root/app/build"
rsync -a --delete "$host:$dir/app/build/outputs" "$host:$dir/app/build/reports" "$root/app/build/" \
    2>/dev/null || true
exit $status
