#!/usr/bin/env bash
# Fails if a built APK breaks a privacy promise. Usage: check-apk.sh <apk>...
set -euo pipefail

sdk="${ANDROID_HOME:?Set ANDROID_HOME}"
aapt2="$(ls -d "$sdk"/build-tools/*/aapt2 | sort -V | tail -1)"
[ $# -gt 0 ] || { echo "No APKs given" >&2; exit 2; }

failed=0
for apk in "$@"; do
    permissions="$("$aapt2" dump permissions "$apk")"
    manifest="$("$aapt2" dump xmltree --file AndroidManifest.xml "$apk")"

    if grep -qE 'android\.permission\.(INTERNET|ACCESS_NETWORK_STATE)' <<<"$permissions"; then
        echo "FAIL $apk requests network access"; failed=1
    fi
    if ! grep -qE 'allowBackup.*=false' <<<"$manifest"; then
        echo "FAIL $apk allows Android backup"; failed=1
    fi
    # Disguised launcher icons must never reach the Play build.
    if [[ "$apk" == *play* ]] && grep -q 'E: activity-alias' <<<"$manifest"; then
        echo "FAIL $apk contains a launcher alias"; failed=1
    fi
    echo "checked $apk"
done
exit $failed
