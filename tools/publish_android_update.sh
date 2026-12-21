#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 || ! $1 =~ ^[1-9][0-9]{0,9}$ ]]; then
    echo "Usage: $0 VERSION_CODE SIGNED_APK" >&2
    exit 2
fi

version=$1
apk=$2
source_commit=$(git rev-parse HEAD)
remote=$(git remote get-url origin)
branch=android-updates
tag=android-$version
build_tools="${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}/build-tools/35.0.0"

"$build_tools/apksigner" verify "$apk"
badging=$("$build_tools/aapt" dump badging "$apk")
if [[ $badging != "package: name='com.acuityframe.app' versionCode='$version'"* ]]; then
    echo "The signed APK must be Acuity Frame and match the requested version code." >&2
    exit 1
fi

feed=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/acuity-feed.XXXXXX")
trap 'rm -rf "$feed"' EXIT
git -C "$feed" init --quiet -b "$branch"
git -C "$feed" remote add origin "$remote"
if git -C "$feed" ls-remote --exit-code origin "refs/heads/$branch" >/dev/null; then
    git -C "$feed" fetch --quiet origin "refs/heads/$branch"
    git -C "$feed" checkout --quiet -B "$branch" FETCH_HEAD
    latest=$(python3 -c 'import json,sys; print(int(json.load(open(sys.argv[1]))["versionCode"]))' "$feed/acuity-frame-update.json")
    if ((version <= latest)); then
        echo "Version $version is already published or superseded by $latest."
        exit 0
    fi
else
    status=$?
    if [[ $status != 2 ]]; then
        exit "$status"
    fi
fi

cp "$apk" "$feed/acuity-frame.apk"
python3 tools/write_update_manifest.py "$version" "$apk" > "$feed/acuity-frame-update.json"
git -C "$feed" add -- acuity-frame.apk acuity-frame-update.json
git -C "$feed" -c user.name="$(git config user.name)" -c user.email="$(git config user.email)" \
    commit -m "Publish Android update $version from ${source_commit:0:12}"
git -C "$feed" tag "$tag"
git -C "$feed" push --atomic origin "refs/heads/$branch" "refs/tags/$tag"
