#!/bin/sh
# Signs a LibreTherm APK with the release key, rotated from the debug key that signed 2.14–2.16.x
# (APK Signature Scheme v3 with a signing lineage), so those installs update in place.
#   tools/sign_release.sh <in.apk> <out.apk>
# The key comes from LIBRETHERM_STORE_FILE / _STORE_PASSWORD / _KEY_ALIAS / _KEY_PASSWORD in
# ~/.gradle/gradle.properties (or the file in $LIBRETHERM_PROPS); the passwords reach apksigner
# through the environment, never on a command line. The lineage (debug key → release key, signed
# by both) is made once, next to the keystore as <keystore>-lineage.bin, and reused after that:
# back it up with the keystore. Needs ~/.android/debug.keystore for that first run.
set -e
in=$1; out=$2
[ -f "$in" ] && [ -n "$out" ] || { echo "usage: sign_release.sh <in.apk> <out.apk>" >&2; exit 2; }
props=${LIBRETHERM_PROPS:-$HOME/.gradle/gradle.properties}
get() { sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$props" | tail -1; }
ks=$(get LIBRETHERM_STORE_FILE); alias=$(get LIBRETHERM_KEY_ALIAS)
[ -n "$ks" ] && [ -f "$ks" ] && [ -n "$alias" ] || { echo "no release key in $props (LIBRETHERM_*)" >&2; exit 1; }
LT_STORE_PASS=$(get LIBRETHERM_STORE_PASSWORD); LT_KEY_PASS=$(get LIBRETHERM_KEY_PASSWORD)
export LT_STORE_PASS LT_KEY_PASS
tools=$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/* | sort -V | tail -1)
dbg=$HOME/.android/debug.keystore
lineage=${ks%.*}-lineage.bin

if [ ! -f "$lineage" ]; then
    [ -f "$dbg" ] || { echo "the first run needs $dbg (the key 2.14–2.16.x were signed with)" >&2; exit 1; }
    "$tools/apksigner" rotate --out "$lineage" \
        --old-signer --ks "$dbg" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android \
        --new-signer --ks "$ks" --ks-key-alias "$alias" --ks-pass env:LT_STORE_PASS --key-pass env:LT_KEY_PASS
    echo "lineage written: $lineage (back it up with the keystore)"
fi

# v3 rotation from API 28 (the app needs 29+), so every supported phone sees the release key;
# v1/v2 keep the debug key, as the lineage's oldest signer, for anything that reads only those.
"$tools/apksigner" sign --in "$in" --out "$out" --alignment-preserved \
    --lineage "$lineage" --rotation-min-sdk-version 28 \
    --ks "$dbg" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android \
    --next-signer --ks "$ks" --ks-key-alias "$alias" --ks-pass env:LT_STORE_PASS --key-pass env:LT_KEY_PASS
"$tools/apksigner" verify --min-sdk-version 29 --print-certs "$out" | grep -E "^Signer|SHA-256" || true
