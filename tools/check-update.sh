#!/bin/sh
# Fails unless update.json is signed with the key the server and the apps have
# the public half of: one they'd all refuse mustn't be published.
#   tools/check-update.sh update.json
set -eu
root=$(dirname "$0")/..
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
openssl rsa -RSAPublicKey_in -inform DER -in "$root/server/src/update_key.der" -pubout -out "$tmp/key.pem" 2>/dev/null
jq -r .manifest "$1" | base64 -d > "$tmp/manifest"
jq -r .signature "$1" | base64 -d > "$tmp/signature"
openssl dgst -sha256 -verify "$tmp/key.pem" -signature "$tmp/signature" "$tmp/manifest"
key=$(grep -v -- ----- "$tmp/key.pem" | tr -d '+\n')
tr -d '" +\n' < "$root/android/app/src/main/java/com/alayshoo/nuo/update/Release.kt" | grep -qF "$key" ||
  { echo "Release.kt has another key than the server" >&2; exit 1; }
