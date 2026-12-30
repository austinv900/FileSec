#!/usr/bin/env bash
# Writes docs/.well-known/assetlinks.json from the release certificate, which passkeys require.
# Usage: write-assetlinks.sh <keystore> <alias>     (asks for the keystore password)
#
# List only the release certificate. Anyone holding a listed key could sign an app that is
# allowed to use FileSec passkeys, so never add a debug or shared key.
set -euo pipefail
[ $# -eq 2 ] || { sed -n '2,3p' "$0" >&2; exit 2; }

fingerprint="$(keytool -list -v -keystore "$1" -alias "$2" | sed -n 's/^[[:space:]]*SHA256: //p' | head -1)"
[[ "$fingerprint" =~ ^([0-9A-F]{2}:){31}[0-9A-F]{2}$ ]] || { echo "Could not read the certificate" >&2; exit 1; }

out="$(dirname "$0")/../docs/.well-known/assetlinks.json"
mkdir -p "$(dirname "$out")"
cat > "$out" <<JSON
[
  {
    "relation": [
      "delegate_permission/common.handle_all_urls",
      "delegate_permission/common.get_login_creds"
    ],
    "target": {
      "namespace": "android_app",
      "package_name": "club.vandersluis.filesec",
      "sha256_cert_fingerprints": ["$fingerprint"]
    }
  }
]
JSON
echo "Wrote $out for $fingerprint"
